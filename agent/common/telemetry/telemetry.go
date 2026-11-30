package telemetry

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"

	"platform/agent/common/identity"
)

const SchemaVersion = 1

const (
	maxMetricKey = 128
	maxUnit      = 32
	maxLabels    = 16
	maxLabelKey  = 64
	maxLabelVal  = 128
)

type Sample struct {
	MetricKey string
	Value     float64
	// Counter64 carries an exact cumulative unsigned counter. When present,
	// Value must remain zero and is omitted from the wire representation.
	Counter64 *uint64
	Unit      string
	Labels    map[string]string
}

type Observation struct {
	SchemaVersion   int               `json:"schemaVersion"`
	ObservationID   string            `json:"observationId"`
	TenantID        string            `json:"tenantId"`
	AgentID         string            `json:"agentId"`
	HostID          string            `json:"hostId"`
	ObservedAt      time.Time         `json:"observedAt"`
	MetricKey       string            `json:"metricKey"`
	Value           float64           `json:"value"`
	Unit            string            `json:"unit"`
	Labels          map[string]string `json:"labels,omitempty"`
	Source          string            `json:"source"`
	Collector       string            `json:"collector"`
	ObservationKind string            `json:"-"`
	CounterValue    *string           `json:"-"`
}

const ObservationKindCounter64 = "COUNTER64"

// MarshalJSON keeps the legacy numeric observation wire shape unchanged and
// emits exact Counter64 values as canonical decimal strings with no numeric
// value field. The latter is required because JSON numbers cannot represent
// the complete unsigned 64-bit domain exactly.
func (o Observation) MarshalJSON() ([]byte, error) {
	if o.ObservationKind == "" && o.CounterValue == nil {
		type legacyObservation Observation
		return json.Marshal(legacyObservation(o))
	}

	type wireObservation struct {
		SchemaVersion   int               `json:"schemaVersion"`
		ObservationID   string            `json:"observationId"`
		TenantID        string            `json:"tenantId"`
		AgentID         string            `json:"agentId"`
		HostID          string            `json:"hostId"`
		ObservedAt      time.Time         `json:"observedAt"`
		MetricKey       string            `json:"metricKey"`
		Value           *float64          `json:"value,omitempty"`
		Unit            string            `json:"unit"`
		Labels          map[string]string `json:"labels,omitempty"`
		Source          string            `json:"source"`
		Collector       string            `json:"collector"`
		ObservationKind string            `json:"observationKind,omitempty"`
		CounterValue    *string           `json:"counterValue,omitempty"`
	}

	value := &o.Value // retain legacy gauge zero as an explicit numeric value
	switch {
	case o.ObservationKind == ObservationKindCounter64 && o.CounterValue != nil:
		if o.Value != 0 {
			return nil, errors.New("TELEMETRY_COUNTER_CONFLICT: Counter64 observation also has a numeric value")
		}
		if _, err := parseCanonicalCounter64(*o.CounterValue); err != nil {
			return nil, err
		}
		value = nil
	default:
		return nil, errors.New("TELEMETRY_COUNTER_INVALID: Counter64 kind and exact value must be supplied together")
	}
	return json.Marshal(wireObservation{
		SchemaVersion: o.SchemaVersion, ObservationID: o.ObservationID,
		TenantID: o.TenantID, AgentID: o.AgentID, HostID: o.HostID,
		ObservedAt: o.ObservedAt, MetricKey: o.MetricKey, Value: value,
		Unit: o.Unit, Labels: o.Labels, Source: o.Source, Collector: o.Collector,
		ObservationKind: o.ObservationKind, CounterValue: o.CounterValue,
	})
}

// UnmarshalJSON restores both legacy numeric observations and exact Counter64
// observations. Counter64 wire values are validated before entering the typed
// representation so a decode/encode cycle cannot silently lose precision.
func (o *Observation) UnmarshalJSON(data []byte) error {
	type wireObservation struct {
		SchemaVersion   int               `json:"schemaVersion"`
		ObservationID   string            `json:"observationId"`
		TenantID        string            `json:"tenantId"`
		AgentID         string            `json:"agentId"`
		HostID          string            `json:"hostId"`
		ObservedAt      time.Time         `json:"observedAt"`
		MetricKey       string            `json:"metricKey"`
		Value           *float64          `json:"value"`
		Unit            string            `json:"unit"`
		Labels          map[string]string `json:"labels,omitempty"`
		Source          string            `json:"source"`
		Collector       string            `json:"collector"`
		ObservationKind string            `json:"observationKind"`
		CounterValue    *string           `json:"counterValue"`
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(data, &fields); err != nil {
		return err
	}
	var hasObservationKind, hasCounterValue, hasValue bool
	for name := range fields {
		switch {
		case strings.EqualFold(name, "observationKind"):
			hasObservationKind = true
		case strings.EqualFold(name, "counterValue"):
			hasCounterValue = true
		case strings.EqualFold(name, "value"):
			hasValue = true
		}
	}
	var wire wireObservation
	if err := json.Unmarshal(data, &wire); err != nil {
		return err
	}
	if wire.ObservationKind == ObservationKindCounter64 {
		if wire.CounterValue == nil || hasValue {
			return errors.New("TELEMETRY_COUNTER_INVALID: Counter64 requires counterValue and forbids numeric value")
		}
		if _, err := parseCanonicalCounter64(*wire.CounterValue); err != nil {
			return err
		}
	} else if hasObservationKind || hasCounterValue || wire.Value == nil {
		return errors.New("TELEMETRY_COUNTER_INVALID: numeric observation requires value and forbids Counter64 fields")
	}

	value := 0.0
	if wire.Value != nil {
		value = *wire.Value
	}
	*o = Observation{
		SchemaVersion: wire.SchemaVersion, ObservationID: wire.ObservationID,
		TenantID: wire.TenantID, AgentID: wire.AgentID, HostID: wire.HostID,
		ObservedAt: wire.ObservedAt, MetricKey: wire.MetricKey, Value: value,
		Unit: wire.Unit, Labels: wire.Labels, Source: wire.Source, Collector: wire.Collector,
		ObservationKind: wire.ObservationKind, CounterValue: wire.CounterValue,
	}
	return nil
}

func parseCanonicalCounter64(value string) (uint64, error) {
	n, err := strconv.ParseUint(value, 10, 64)
	if err != nil || strconv.FormatUint(n, 10) != value {
		return 0, errors.New("TELEMETRY_COUNTER_INVALID: Counter64 must be canonical unsigned decimal")
	}
	return n, nil
}

type CollectorError struct {
	Collector string `json:"collector"`
	Code      string `json:"code"`
	Summary   string `json:"summary"`
}

type CollectionBatch struct {
	SchemaVersion int              `json:"schemaVersion"`
	SourceType    string           `json:"sourceType"`
	TenantID      string           `json:"tenantId"`
	AgentID       string           `json:"agentId"`
	SiteID        string           `json:"siteId,omitempty"`
	AgentVersion  string           `json:"agentVersion,omitempty"`
	HostID        string           `json:"hostId"`
	Hostname      string           `json:"hostname"`
	OS            string           `json:"os"`
	Arch          string           `json:"arch"`
	CollectedAt   time.Time        `json:"collectedAt"`
	DurationMs    int64            `json:"durationMs"`
	Observations  []Observation    `json:"observations"`
	Errors        []CollectorError `json:"errors,omitempty"`
}

func Normalize(ident *identity.AgentIdentity, collector string, observedAt time.Time, sample Sample) (Observation, error) {
	if ident == nil || ident.AgentID == "" || ident.TenantID == "" || ident.HostID == "" {
		return Observation{}, errors.New("TELEMETRY_IDENTITY_INVALID: Agent identity context is incomplete")
	}
	collector = strings.TrimSpace(collector)
	if collector == "" || len(collector) > 64 || hasControl(collector) {
		return Observation{}, errors.New("TELEMETRY_COLLECTOR_INVALID: collector name is outside bounds")
	}
	key := strings.TrimSpace(sample.MetricKey)
	if key == "" || len(key) > maxMetricKey || hasControl(key) {
		return Observation{}, errors.New("TELEMETRY_METRIC_INVALID: metric key is outside bounds")
	}
	unit := strings.TrimSpace(sample.Unit)
	if unit == "" || len(unit) > maxUnit || hasControl(unit) {
		return Observation{}, errors.New("TELEMETRY_UNIT_INVALID: unit is outside bounds")
	}
	if math.IsNaN(sample.Value) || math.IsInf(sample.Value, 0) {
		return Observation{}, errors.New("TELEMETRY_VALUE_INVALID: non-finite metric values are prohibited")
	}
	var observationKind string
	var counterValue *string
	if sample.Counter64 != nil {
		if sample.Value != 0 {
			return Observation{}, errors.New("TELEMETRY_COUNTER_CONFLICT: Counter64 sample also has a numeric value")
		}
		v := strconv.FormatUint(*sample.Counter64, 10)
		observationKind, counterValue = ObservationKindCounter64, &v
	}
	labels, err := normalizeLabels(sample.Labels)
	if err != nil {
		return Observation{}, err
	}
	id, err := observationID()
	if err != nil {
		return Observation{}, err
	}
	return Observation{
		SchemaVersion:   SchemaVersion,
		ObservationID:   id,
		TenantID:        ident.TenantID,
		AgentID:         ident.AgentID,
		HostID:          ident.HostID,
		ObservedAt:      observedAt.UTC(),
		MetricKey:       key,
		Value:           sample.Value,
		Unit:            unit,
		Labels:          labels,
		Source:          "AGENT_HOST",
		Collector:       collector,
		ObservationKind: observationKind,
		CounterValue:    counterValue,
	}, nil
}

func normalizeLabels(in map[string]string) (map[string]string, error) {
	if len(in) > maxLabels {
		return nil, errors.New("TELEMETRY_CARDINALITY_LIMIT: too many labels on one observation")
	}
	if len(in) == 0 {
		return nil, nil
	}
	keys := make([]string, 0, len(in))
	for key := range in {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	out := make(map[string]string, len(in))
	for _, key := range keys {
		value := in[key]
		key = strings.TrimSpace(key)
		value = strings.TrimSpace(value)
		if key == "" || len(key) > maxLabelKey || len(value) > maxLabelVal || hasControl(key) || hasControl(value) {
			return nil, errors.New("TELEMETRY_LABEL_INVALID: label key/value is outside bounds")
		}
		if _, exists := out[key]; exists {
			return nil, errors.New("TELEMETRY_LABEL_INVALID: duplicate normalized label key")
		}
		out[key] = value
	}
	return out, nil
}

func observationID() (string, error) {
	buf := make([]byte, 16)
	if _, err := rand.Read(buf); err != nil {
		return "", fmt.Errorf("TELEMETRY_ID_FAILED: %w", err)
	}
	return "obs-" + hex.EncodeToString(buf), nil
}

func hasControl(v string) bool {
	return strings.IndexFunc(v, unicode.IsControl) >= 0
}
