package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"regexp"
	"strings"
	"time"
)

const millisecondUTC = "2006-01-02T15:04:05.000Z"

var (
	uuidText = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	utcText  = regexp.MustCompile(`^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,3})?Z$`)
	eetText  = regexp.MustCompile(`^([01][0-9]|2[0-3]):[0-5][0-9]:([0-5][0-9]|60)$`)
)

type sample struct {
	SampleID   string   `json:"sample_id"`
	ReceivedAt string   `json:"received_at"`
	AX         float64  `json:"ax"`
	AY         float64  `json:"ay"`
	AZ         float64  `json:"az"`
	Latitude   *float64 `json:"latitude"`
	Longitude  *float64 `json:"longitude"`
	EET        *string  `json:"eet"`
	Satellites *uint32  `json:"satellites"`
}

type measurement struct {
	ID uint64 `json:"id"`
	sample
}

func decodeSample(body io.Reader) (sample, error) {
	var s sample
	type field struct {
		value    any
		nullable bool
	}
	fields := map[string]field{
		"sample_id": {&s.SampleID, false}, "received_at": {&s.ReceivedAt, false},
		"ax": {&s.AX, false}, "ay": {&s.AY, false}, "az": {&s.AZ, false},
		"latitude": {&s.Latitude, true}, "longitude": {&s.Longitude, true},
		"eet": {&s.EET, true}, "satellites": {&s.Satellites, true},
	}
	decoder := json.NewDecoder(body)
	start, err := decoder.Token()
	if err != nil {
		return s, err
	}
	if start != json.Delim('{') {
		return s, errors.New("expected one JSON object")
	}
	for decoder.More() {
		key, err := decoder.Token()
		if err != nil {
			return s, err
		}
		name := key.(string) // A JSON object token at this position is a key.
		field, ok := fields[name]
		if !ok {
			return s, errors.New("unknown or repeated measurement field")
		}
		delete(fields, name)
		var value json.RawMessage
		if err := decoder.Decode(&value); err != nil {
			return s, err
		}
		if (!field.nullable && string(value) == "null") || json.Unmarshal(value, field.value) != nil {
			return s, fmt.Errorf("invalid value for %s", name)
		}
	}
	if _, err := decoder.Token(); err != nil {
		return s, err
	}
	if _, err := decoder.Token(); !errors.Is(err, io.EOF) {
		if err != nil {
			return s, err
		}
		return s, errors.New("expected one JSON object")
	}
	if len(fields) != 0 {
		return s, errors.New("all nine measurement fields are required")
	}
	return s, nil
}

func parseUTC(text string) (time.Time, error) {
	if utcText.MatchString(text) {
		value, err := time.Parse(time.RFC3339Nano, text)
		if err == nil && value.Year() >= 1000 {
			return value, nil
		}
	}
	return time.Time{}, errors.New("expected an RFC 3339 UTC timestamp ending in Z with at most three fractional digits")
}

func (s *sample) validate() (time.Time, error) {
	if !uuidText.MatchString(s.SampleID) {
		return time.Time{}, errors.New("sample_id must be a hyphenated UUID")
	}
	s.SampleID = strings.ToLower(s.SampleID)
	received, err := parseUTC(s.ReceivedAt)
	if err != nil || len(s.ReceivedAt) != len(millisecondUTC) {
		return time.Time{}, errors.New("received_at must be UTC with exactly three fractional digits and a Z suffix")
	}
	for _, acceleration := range []float64{s.AX, s.AY, s.AZ} {
		if math.IsNaN(acceleration) || math.IsInf(acceleration, 0) {
			return time.Time{}, errors.New("acceleration must be finite")
		}
	}
	if s.Latitude == nil && s.Longitude == nil && s.EET == nil && s.Satellites == nil {
		return received, nil
	}
	if s.Latitude == nil || s.Longitude == nil || s.EET == nil || s.Satellites == nil {
		return time.Time{}, errors.New("GPS fields must all be null or all be populated")
	}
	if *s.Latitude < -90 || *s.Latitude > 90 || *s.Longitude < -180 || *s.Longitude > 180 {
		return time.Time{}, errors.New("GPS coordinates are outside their allowed ranges")
	}
	if !eetText.MatchString(*s.EET) {
		return time.Time{}, errors.New("eet must use HH:mm:ss with seconds from 00 to 60")
	}
	return received, nil
}

func (s sample) insertArgs(received time.Time) []any {
	return []any{s.SampleID, received, s.AX, s.AY, s.AZ, s.Latitude, s.Longitude, s.EET, s.Satellites}
}

func equalOptional[T comparable](left, right *T) bool {
	if left == nil || right == nil {
		return left == right
	}
	return *left == *right
}

func (s sample) equal(other sample) bool {
	return s.SampleID == other.SampleID && s.ReceivedAt == other.ReceivedAt &&
		s.AX == other.AX && s.AY == other.AY && s.AZ == other.AZ &&
		equalOptional(s.Latitude, other.Latitude) && equalOptional(s.Longitude, other.Longitude) &&
		equalOptional(s.EET, other.EET) && equalOptional(s.Satellites, other.Satellites)
}
