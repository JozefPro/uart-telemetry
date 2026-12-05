package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/go-sql-driver/mysql"
)

const (
	defaultLimit = 200
	maxLimit     = 1000
	maxBodyBytes = 4096
	queryTimeout = 2 * time.Minute
	columns      = "id, sample_id, received_at, ax, ay, az, latitude, longitude, eet, satellites"
	insertPrefix = `INSERT INTO measurements
		(sample_id, received_at, ax, ay, az, latitude, longitude, eet, satellites) VALUES `
	insertRow = "(?, ?, ?, ?, ?, ?, ?, ?, ?)"
)

type measurementAPI struct{ db *sql.DB }

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeError(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]string{"error": message})
}

func methodNotAllowed(w http.ResponseWriter, allow string) {
	w.Header().Set("Allow", allow)
	writeError(w, http.StatusMethodNotAllowed, "method not allowed")
}

func (api measurementAPI) ready(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		methodNotAllowed(w, http.MethodGet)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 3*time.Second)
	defer cancel()
	if err := api.db.PingContext(ctx); err != nil {
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ready"})
}

func (api measurementAPI) measurements(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodPost:
		api.insert(w, r)
	case http.MethodGet:
		api.history(w, r)
	default:
		methodNotAllowed(w, "GET, POST")
	}
}

func jsonBody(w http.ResponseWriter, r *http.Request, maxBytes int64, sizeError string) (io.Reader, bool) {
	mediaType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || mediaType != "application/json" {
		writeError(w, http.StatusUnsupportedMediaType, "Content-Type must be application/json")
		return nil, false
	}
	if r.ContentLength > maxBytes {
		writeError(w, http.StatusRequestEntityTooLarge, sizeError)
		return nil, false
	}
	return http.MaxBytesReader(w, r.Body, maxBytes), true
}

func writeDecodeError(w http.ResponseWriter, err error, sizeError, jsonError string) {
	var tooLarge *http.MaxBytesError
	var syntax *json.SyntaxError
	switch {
	case errors.As(err, &tooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, sizeError)
	case errors.As(err, &syntax), errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		writeError(w, http.StatusBadRequest, jsonError)
	default:
		writeError(w, http.StatusBadRequest, err.Error())
	}
}

func (api measurementAPI) insert(w http.ResponseWriter, r *http.Request) {
	const sizeError = "measurement body exceeds 4096 bytes"
	body, ok := jsonBody(w, r, maxBodyBytes, sizeError)
	if !ok {
		return
	}
	input, err := decodeSample(body)
	if err != nil {
		writeDecodeError(w, err, sizeError, "invalid JSON measurement")
		return
	}
	received, err := input.validate()
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), queryTimeout)
	defer cancel()
	result, err := api.db.ExecContext(ctx, insertPrefix+insertRow, input.insertArgs(received)...)
	if err == nil {
		id, err := result.LastInsertId()
		if err != nil {
			writeError(w, http.StatusServiceUnavailable, "database unavailable")
			return
		}
		writeJSON(w, http.StatusCreated, measurement{ID: uint64(id), sample: input})
		return
	}
	var mysqlError *mysql.MySQLError
	if !errors.As(err, &mysqlError) || mysqlError.Number != 1062 {
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
		return
	}

	// The unique index arbitrates concurrent requests. Compare the committed row after a duplicate.
	existing, err := scanMeasurement(api.db.QueryRowContext(ctx,
		"SELECT "+columns+" FROM measurements WHERE sample_id = ?", input.SampleID))
	if err != nil {
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
		return
	}
	if !input.equal(existing.sample) {
		writeError(w, http.StatusConflict, "sample_id already belongs to a different measurement")
		return
	}
	writeJSON(w, http.StatusOK, existing)
}

func historyQuery(rawQuery string) (string, []any, error) {
	params, err := url.ParseQuery(rawQuery)
	if err != nil {
		return "", nil, errors.New("invalid history query")
	}
	for name, values := range params {
		if len(values) != 1 || (name != "from" && name != "to" && name != "limit") {
			return "", nil, errors.New("history accepts from, to, and limit once each")
		}
	}
	limit := defaultLimit
	if params.Has("limit") {
		limit, err = strconv.Atoi(params.Get("limit"))
		if err != nil || limit < 1 || limit > maxLimit {
			return "", nil, errors.New("limit must be an integer from 1 to 1000")
		}
	}
	query := "SELECT " + columns + " FROM measurements"
	var filters []string
	var args []any
	for _, bound := range []struct{ name, filter string }{{"from", "received_at >= ?"}, {"to", "received_at <= ?"}} {
		if params.Has(bound.name) {
			value, err := parseUTC(params.Get(bound.name))
			if err != nil {
				return "", nil, err
			}
			filters = append(filters, bound.filter)
			args = append(args, value)
		}
	}
	if len(args) == 2 && args[0].(time.Time).After(args[1].(time.Time)) {
		return "", nil, errors.New("from must be at or before to")
	}
	if len(filters) != 0 {
		query += " WHERE " + strings.Join(filters, " AND ")
	}
	query += " ORDER BY received_at DESC, id DESC LIMIT ?"
	return query, append(args, limit), nil
}

func (api measurementAPI) history(w http.ResponseWriter, r *http.Request) {
	query, args, err := historyQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), queryTimeout)
	defer cancel()
	rows, err := api.db.QueryContext(ctx, query, args...)
	if err != nil {
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
		return
	}
	defer rows.Close()
	measurements := make([]measurement, 0)
	for rows.Next() {
		value, err := scanMeasurement(rows)
		if err != nil {
			writeError(w, http.StatusServiceUnavailable, "database unavailable")
			return
		}
		measurements = append(measurements, value)
	}
	if err := rows.Err(); err != nil {
		writeError(w, http.StatusServiceUnavailable, "database unavailable")
		return
	}
	slices.Reverse(measurements)
	writeJSON(w, http.StatusOK, measurements)
}

func scanMeasurement(row interface{ Scan(...any) error }) (measurement, error) {
	var value measurement
	var received time.Time
	err := row.Scan(&value.ID, &value.SampleID, &received, &value.AX, &value.AY, &value.AZ,
		&value.Latitude, &value.Longitude, &value.EET, &value.Satellites)
	value.ReceivedAt = received.UTC().Format(millisecondUTC)
	return value, err
}
