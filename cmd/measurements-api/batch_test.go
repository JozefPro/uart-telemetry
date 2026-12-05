package main

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"
)

func testPointer[T any](value T) *T { return &value }

func testSample(index int) sample {
	return sample{
		SampleID:   fmt.Sprintf("acacacac-1234-4abc-8abc-%012x", index),
		ReceivedAt: "1997-01-01T00:00:00.321Z", AX: 0.125, AY: -0.25, AZ: 1,
	}
}

func batchJSON(t *testing.T, items ...sample) []byte {
	t.Helper()
	body, err := json.Marshal(map[string][]sample{"measurements": items})
	if err != nil {
		t.Fatal(err)
	}
	return body
}

func TestDecodeBatch(t *testing.T) {
	items := make([]sample, maxBatchSize)
	for i := range items {
		items[i] = testSample(i)
	}
	items[0].SampleID = strings.ToUpper(items[0].SampleID)
	items[1].Latitude, items[1].Longitude = testPointer(12.5), testPointer(-135.125)
	items[1].EET, items[1].Satellites = testPointer("08:09:60"), testPointer(uint32(5))
	decoded, err := decodeBatch(bytes.NewReader(batchJSON(t, items...)))
	if err != nil || len(decoded) != maxBatchSize {
		t.Fatalf("valid batch: count=%d, error=%v", len(decoded), err)
	}
	if decoded[0].SampleID != testSample(0).SampleID || decoded[0].Latitude != nil ||
		!decoded[1].sample.equal(items[1]) || decoded[1].received.Format(millisecondUTC) != items[1].ReceivedAt {
		t.Fatal("normalized UUID, GPS fields or timestamp changed")
	}

	partialGPS := testSample(60)
	partialGPS.Latitude = testPointer(1.0)
	valid := string(batchJSON(t, testSample(0)))
	for _, test := range []struct{ name, body string }{
		{"empty", `{"measurements":[]}`},
		{"null", `{"measurements":null}`},
		{"root array", `[]`},
		{"unknown field", strings.TrimSuffix(valid, "}") + `,"other":[]}`},
		{"second array", strings.TrimSuffix(valid, "}") + `,"measurements":[]}`},
		{"trailing object", valid + ` {}`},
		{"too many", string(batchJSON(t, append(items, testSample(31))...))},
		{"case insensitive duplicate", string(batchJSON(t, items[0], testSample(0)))},
		{"invalid item", string(batchJSON(t, items[0], partialGPS))},
		{"missing GPS key", strings.Replace(valid, `"latitude":null,`, "", 1)},
	} {
		t.Run(test.name, func(t *testing.T) {
			if _, err := decodeBatch(strings.NewReader(test.body)); err == nil {
				t.Fatal("invalid batch was accepted")
			}
		})
	}
}

func TestBatchHTTPRejectedBeforeStorage(t *testing.T) {
	api := measurementAPI{} // Rejected requests must not access the database.
	for _, test := range []struct {
		method, mediaType, body string
		unknownLength           bool
		want                    int
	}{
		{http.MethodGet, "", "", false, http.StatusMethodNotAllowed},
		{http.MethodPost, "text/plain", "{}", false, http.StatusUnsupportedMediaType},
		{http.MethodPost, "application/json", `{"measurements":[]}`, false, http.StatusBadRequest},
		{http.MethodPost, "application/json", strings.Repeat(" ", maxBatchBodyBytes+1), false, http.StatusRequestEntityTooLarge},
		{http.MethodPost, "application/json", strings.Repeat(" ", maxBatchBodyBytes+1), true, http.StatusRequestEntityTooLarge},
	} {
		request := httptest.NewRequest(test.method, "/measurements/batch", strings.NewReader(test.body))
		request.Header.Set("Content-Type", test.mediaType)
		if test.unknownLength {
			request.ContentLength = -1
		}
		response := httptest.NewRecorder()
		api.measurementBatch(response, request)
		if response.Code != test.want {
			t.Fatalf("want HTTP %d, got %d: %s", test.want, response.Code, response.Body)
		}
	}
}

func TestBatchMySQL(t *testing.T) {
	baseURL := os.Getenv("UART_TELEMETRY_TEST_URL")
	if baseURL == "" {
		t.Skip("set UART_TELEMETRY_TEST_URL to an API where synthetic test rows may be stored")
	}
	client := &http.Client{Timeout: 125 * time.Second}
	timestamp := time.Date(1997, 1, 1, 0, 0, 0, 321000000, time.UTC).
		Add(time.Duration(time.Now().Unix()%31_000_000) * time.Second).Format(millisecondUTC)
	makeSample := func() sample {
		var b [16]byte
		rand.Read(b[:])
		b[6] = b[6]&0x0f | 0x40
		b[8] = b[8]&0x3f | 0x80
		input := testSample(0)
		input.SampleID = fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
		input.ReceivedAt = timestamp
		return input
	}
	type result struct {
		status int
		body   []byte
		err    error
	}
	request := func(path string, body []byte) result {
		var response *http.Response
		var err error
		if body == nil {
			response, err = client.Get(baseURL + path)
		} else {
			response, err = client.Post(baseURL+path, "application/json", bytes.NewReader(body))
		}
		if err != nil {
			return result{err: err}
		}
		defer response.Body.Close()
		data, err := io.ReadAll(response.Body)
		return result{response.StatusCode, data, err}
	}
	assertStatus := func(response result, want int) {
		t.Helper()
		if response.err != nil || response.status != want {
			t.Fatalf("want status %d, got %d: %s (%v)", want, response.status, response.body, response.err)
		}
	}
	assertBatch := func(response result, wanted ...sample) []measurement {
		t.Helper()
		assertStatus(response, http.StatusOK)
		var decoded batchResponse
		if err := json.Unmarshal(response.body, &decoded); err != nil || len(decoded.Records) != len(wanted) {
			t.Fatalf("bad response: %s (%v)", response.body, err)
		}
		for i, record := range decoded.Records {
			if record.ID == 0 || !record.sample.equal(wanted[i]) {
				t.Fatalf("wrong record at response index %d: %s", i, response.body)
			}
		}
		return decoded.Records
	}
	postTogether := func(first, second []byte) (result, result) {
		start := make(chan struct{})
		replies := [2]chan result{make(chan result, 1), make(chan result, 1)}
		for i, body := range [][]byte{first, second} {
			go func() {
				<-start
				replies[i] <- request("/measurements/batch", body)
			}()
		}
		close(start)
		return <-replies[0], <-replies[1]
	}
	batchPath := "/measurements/batch"
	assertStatus(request("/readyz", nil), http.StatusOK)
	fix, wait := makeSample(), makeSample()
	fix.Latitude, fix.Longitude, fix.EET, fix.Satellites = testPointer(12.5), testPointer(-135.125), testPointer("08:09:60"), testPointer(uint32(5))
	first := assertBatch(request(batchPath, batchJSON(t, fix, wait)), fix, wait)
	replay := assertBatch(request(batchPath, batchJSON(t, fix, wait)), fix, wait)
	for i := range first {
		if first[i].ID != replay[i].ID {
			t.Fatal("identical batch did not return original IDs")
		}
	}
	singleBody, err := json.Marshal(wait)
	if err != nil {
		t.Fatal(err)
	}
	single := request("/measurements", singleBody)
	assertStatus(single, http.StatusOK)
	var singleRecord measurement
	if err := json.Unmarshal(single.body, &singleRecord); err != nil || singleRecord.ID != first[1].ID {
		t.Fatalf("legacy POST did not return batch ID: %s (%v)", single.body, err)
	}
	rejected := makeSample()
	changed := fix
	changed.AX++
	assertStatus(request(batchPath, batchJSON(t, rejected, changed)), http.StatusConflict)

	shared, left, right := makeSample(), makeSample(), makeSample()
	leftReply, rightReply := postTogether(batchJSON(t, left, shared), batchJSON(t, shared, right))
	leftRecords := assertBatch(leftReply, left, shared)
	rightRecords := assertBatch(rightReply, shared, right)
	if leftRecords[1].ID != rightRecords[0].ID {
		t.Fatal("overlapping requests got different IDs for their shared UUID")
	}

	contested, winnerOnly, loserCandidate := makeSample(), makeSample(), makeSample()
	contestedChanged := contested
	contestedChanged.AZ++
	a, b := postTogether(batchJSON(t, winnerOnly, contested), batchJSON(t, loserCandidate, contestedChanged))
	var winning []measurement
	if a.status == http.StatusOK {
		winning = assertBatch(a, winnerOnly, contested)
		assertStatus(b, http.StatusConflict)
	} else {
		assertStatus(a, http.StatusConflict)
		winning = assertBatch(b, loserCandidate, contestedChanged)
	}
	query := url.Values{"from": {timestamp}, "to": {timestamp}}
	history := request("/measurements?"+query.Encode(), nil)
	assertStatus(history, http.StatusOK)
	var rows []measurement
	if err := json.Unmarshal(history.body, &rows); err != nil {
		t.Fatal(err)
	}
	wanted := map[string]measurement{}
	for _, record := range append(append(append(first, leftRecords...), rightRecords...), winning...) {
		wanted[record.SampleID] = record
	}
	if len(rows) != len(wanted) || len(rows) != 7 {
		t.Fatalf("want seven committed records, got %d: %s", len(rows), history.body)
	}
	for _, record := range rows {
		if expected, ok := wanted[record.SampleID]; !ok || record.ID != expected.ID || !record.sample.equal(expected.sample) {
			t.Fatalf("unexpected committed row, or a rejected batch leaked a row: %s", history.body)
		}
	}
	t.Logf("verified mixed GPS/WAIT, replay, legacy POST, rollback and overlapping batches; synthetic received_at=%s", timestamp)
}
