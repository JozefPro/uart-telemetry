package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"slices"
	"strings"
	"time"

	"github.com/go-sql-driver/mysql"
)

const (
	maxBatchSize      = 30
	maxBatchBodyBytes = 64 * 1024
)

var errBatchConflict = errors.New("sample_id already belongs to a different measurement")

type batchItem struct {
	sample
	received time.Time
}

type batchResponse struct {
	Records []measurement `json:"records"`
}

func decodeBatch(body io.Reader) ([]batchItem, error) {
	decoder := json.NewDecoder(body)
	// Expect exactly one object with exactly one array member.
	for _, expected := range []json.Token{json.Delim('{'), "measurements", json.Delim('[')} {
		token, err := decoder.Token()
		if err != nil {
			return nil, err
		}
		if token != expected {
			return nil, errors.New("expected an object with a measurements array")
		}
	}
	items := make([]batchItem, 0, maxBatchSize)
	seen := make(map[string]struct{}, maxBatchSize)
	for decoder.More() {
		if len(items) == maxBatchSize {
			return nil, errors.New("a batch must contain 1 to 30 measurements")
		}
		var raw json.RawMessage
		if err := decoder.Decode(&raw); err != nil {
			return nil, err
		}
		input, err := decodeSample(bytes.NewReader(raw))
		if err != nil {
			return nil, fmt.Errorf("measurement %d: %w", len(items)+1, err)
		}
		received, err := input.validate()
		if err != nil {
			return nil, fmt.Errorf("measurement %d: %w", len(items)+1, err)
		}
		if _, ok := seen[input.SampleID]; ok {
			return nil, errors.New("duplicate sample_id in batch")
		}
		seen[input.SampleID] = struct{}{}
		items = append(items, batchItem{sample: input, received: received})
	}
	for _, expected := range []json.Delim{']', '}'} {
		token, err := decoder.Token()
		if err != nil {
			return nil, err
		}
		if token != expected {
			return nil, errors.New("expected only the measurements array")
		}
	}
	if _, err := decoder.Token(); !errors.Is(err, io.EOF) {
		if err != nil {
			return nil, err
		}
		return nil, errors.New("expected one JSON object")
	}
	if len(items) == 0 {
		return nil, errors.New("a batch must contain 1 to 30 measurements")
	}
	return items, nil
}

func (api measurementAPI) measurementBatch(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		methodNotAllowed(w, http.MethodPost)
		return
	}
	const sizeError = "batch body exceeds 65536 bytes"
	body, ok := jsonBody(w, r, maxBatchBodyBytes, sizeError)
	if !ok {
		return
	}
	items, err := decodeBatch(body)
	if err != nil {
		writeDecodeError(w, err, sizeError, "invalid JSON batch")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), queryTimeout)
	defer cancel()
	records, err := api.storeBatch(ctx, items)
	switch {
	case errors.Is(err, errBatchConflict):
		writeError(w, http.StatusConflict, err.Error())
	case err != nil:
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
	default:
		writeJSON(w, http.StatusOK, batchResponse{Records: records})
	}
}

func (api measurementAPI) storeBatch(ctx context.Context, items []batchItem) ([]measurement, error) {
	ids := make([]any, len(items))
	for i, item := range items {
		ids[i] = item.SampleID
	}
	query := "SELECT " + columns + " FROM measurements WHERE sample_id IN (" +
		strings.Repeat("?,", len(ids)-1) + "?)"
	for attempt := 0; ; attempt++ {
		records, retry, err := api.tryBatch(ctx, items, query, ids)
		if !retry {
			return records, err
		}
		// A failed insert may have raced a single POST or another batch. Roll back
		// before taking a fresh view. Never retry a failed or ambiguous COMMIT here.
		pause := time.NewTimer(time.Duration(1<<min(attempt, 5)) * 5 * time.Millisecond)
		select {
		case <-ctx.Done():
			pause.Stop()
			return nil, ctx.Err()
		case <-pause.C:
		}
	}
}

func (api measurementAPI) tryBatch(ctx context.Context, items []batchItem, query string, ids []any) ([]measurement, bool, error) {
	tx, err := api.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return nil, false, err
	}
	defer tx.Rollback()

	stored, err := batchRecords(ctx, tx, query, ids)
	if err != nil {
		return nil, false, err
	}
	missing := make([]batchItem, 0, len(items))
	for _, item := range items {
		if existing, ok := stored[item.SampleID]; !ok {
			missing = append(missing, item)
		} else if !item.equal(existing.sample) {
			return nil, false, errBatchConflict
		}
	}
	if len(missing) != 0 {
		// Acquire unique-index locks in a consistent order across batches.
		slices.SortFunc(missing, func(a, b batchItem) int { return strings.Compare(a.SampleID, b.SampleID) })
		args := make([]any, 0, 9*len(missing))
		for _, item := range missing {
			args = append(args, item.insertArgs(item.received)...)
		}
		statement := insertPrefix + strings.Repeat(insertRow+",", len(missing)-1) + insertRow
		if _, err := tx.ExecContext(ctx, statement, args...); err != nil {
			var mysqlError *mysql.MySQLError
			retry := errors.As(err, &mysqlError) &&
				(mysqlError.Number == 1062 || mysqlError.Number == 1205 || mysqlError.Number == 1213)
			return nil, retry, err
		}
		stored, err = batchRecords(ctx, tx, query, ids)
		if err != nil {
			return nil, false, err
		}
	}
	records := make([]measurement, len(items))
	for i, item := range items {
		record, ok := stored[item.SampleID]
		if !ok {
			return nil, false, errors.New("missing stored measurement")
		}
		records[i] = record
	}
	if err := tx.Commit(); err != nil {
		return nil, false, err
	}
	return records, false, nil
}

func batchRecords(ctx context.Context, tx *sql.Tx, query string, ids []any) (map[string]measurement, error) {
	rows, err := tx.QueryContext(ctx, query, ids...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	stored := make(map[string]measurement, len(ids))
	for rows.Next() {
		record, err := scanMeasurement(rows)
		if err != nil {
			return nil, err
		}
		stored[record.SampleID] = record
	}
	return stored, rows.Err()
}
