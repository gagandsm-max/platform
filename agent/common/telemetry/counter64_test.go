package telemetry

import (
	"encoding/json"
	"strconv"
	"testing"
	"time"

	"platform/agent/common/identity"
)

func TestNormalizeCounter64PreservesExactOne(t *testing.T) {
	ident := &identity.AgentIdentity{AgentID: "agent-01", TenantID: "tenant-01", HostID: "host-01"}
	values := []uint64{1}
	for _, value := range values {
		t.Run(strconv.FormatUint(value, 10), func(t *testing.T) {
			got, err := Normalize(ident, "network", time.Unix(1, 0), Sample{
				MetricKey: "system.network.rx.bytes", Counter64: &value, Unit: "bytes",
			})
			if err != nil {
				t.Fatalf("Normalize: %v", err)
			}
			if got.ObservationKind != ObservationKindCounter64 || got.CounterValue == nil || *got.CounterValue != strconv.FormatUint(value, 10) {
				t.Fatalf("exact counter not retained: kind=%q counter=%v", got.ObservationKind, got.CounterValue)
			}
			encoded, err := json.Marshal(got)
			if err != nil {
				t.Fatalf("MarshalJSON: %v", err)
			}
			var fields map[string]json.RawMessage
			if err := json.Unmarshal(encoded, &fields); err != nil {
				t.Fatalf("decode marshaled observation: %v", err)
			}
			if _, exists := fields["value"]; exists {
				t.Fatalf("Counter64 must not emit numeric value: %s", encoded)
			}
			var gotString string
			if err := json.Unmarshal(fields["counterValue"], &gotString); err != nil || gotString != strconv.FormatUint(value, 10) {
				t.Fatalf("counterValue must be exact JSON string: %s (%v)", encoded, err)
			}
			var kind string
			if err := json.Unmarshal(fields["observationKind"], &kind); err != nil || kind != ObservationKindCounter64 {
				t.Fatalf("observationKind=%q, err=%v, body=%s", kind, err, encoded)
			}
			var decoded Observation
			if err := json.Unmarshal(encoded, &decoded); err != nil {
				t.Fatalf("UnmarshalJSON: %v", err)
			}
			if decoded.ObservationKind != ObservationKindCounter64 || decoded.CounterValue == nil || *decoded.CounterValue != strconv.FormatUint(value, 10) {
				t.Fatalf("Counter64 lost on JSON round trip: kind=%q counter=%v", decoded.ObservationKind, decoded.CounterValue)
			}
			reencoded, err := json.Marshal(decoded)
			if err != nil || string(reencoded) != string(encoded) {
				t.Fatalf("JSON round trip changed wire body: got=%s want=%s err=%v", reencoded, encoded, err)
			}
		})
	}
}

func TestObservationNumericZeroWireCompatibility(t *testing.T) {
	got := Observation{
		SchemaVersion: 1, ObservationID: "obs-test", TenantID: "tenant-01", AgentID: "agent-01", HostID: "host-01",
		ObservedAt: time.Unix(1, 0).UTC(), MetricKey: "system.cpu.utilization", Value: 0, Unit: "%",
		Source: "AGENT_HOST", Collector: "cpu",
	}
	encoded, err := json.Marshal(got)
	if err != nil {
		t.Fatalf("MarshalJSON: %v", err)
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(encoded, &fields); err != nil {
		t.Fatalf("decode marshaled observation: %v", err)
	}
	if string(fields["value"]) != "0" {
		t.Fatalf("legacy zero gauge must remain explicit: %s", encoded)
	}
	if _, exists := fields["counterValue"]; exists {
		t.Fatalf("legacy gauge unexpectedly has counterValue: %s", encoded)
	}
	if _, exists := fields["observationKind"]; exists {
		t.Fatalf("legacy gauge unexpectedly has observationKind: %s", encoded)
	}
}

func TestNormalizeCounter64RejectsDualNumericValue(t *testing.T) {
	ident := &identity.AgentIdentity{AgentID: "agent-01", TenantID: "tenant-01", HostID: "host-01"}
	value := uint64(1 << 53)
	if _, err := Normalize(ident, "network", time.Unix(1, 0), Sample{
		MetricKey: "system.network.rx.bytes", Counter64: &value, Value: 1, Unit: "bytes",
	}); err == nil {
		t.Fatal("expected conflicting numeric and Counter64 values to be rejected")
	}
}

func TestObservationMarshalRejectsMalformedCounterState(t *testing.T) {
	valid := "18446744073709551615"
	for _, tc := range []struct {
		name string
		obs  Observation
	}{
		{name: "kind_without_value", obs: Observation{ObservationKind: ObservationKindCounter64}},
		{name: "value_without_kind", obs: Observation{CounterValue: &valid}},
		{name: "leading_zero", obs: Observation{ObservationKind: ObservationKindCounter64, CounterValue: stringPtr("01")}},
		{name: "out_of_range", obs: Observation{ObservationKind: ObservationKindCounter64, CounterValue: stringPtr("18446744073709551616")}},
		{name: "dual_value", obs: Observation{ObservationKind: ObservationKindCounter64, CounterValue: &valid, Value: 1}},
		{name: "unknown_kind", obs: Observation{ObservationKind: "COUNTER32", CounterValue: &valid}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := json.Marshal(tc.obs); err == nil {
				t.Fatal("expected malformed Counter64 state to fail serialization")
			}
		})
	}
}

func stringPtr(s string) *string { return &s }

func TestObservationUnmarshalRejectsMalformedCounter64JSON(t *testing.T) {
	validCounterFields := `"observationKind":"COUNTER64","counterValue":"18446744073709551615"`
	for _, tc := range []struct {
		name string
		json string
	}{
		{name: "counter_as_json_number", json: `{"observationKind":"COUNTER64","counterValue":18446744073709551615}`},
		{name: "hex_string", json: `{"observationKind":"COUNTER64","counterValue":"0x10"}`},
		{name: "exponent_string", json: `{"observationKind":"COUNTER64","counterValue":"1e5"}`},
		{name: "signed_string", json: `{"observationKind":"COUNTER64","counterValue":"+42"}`},
		{name: "nonnumeric_string", json: `{"observationKind":"COUNTER64","counterValue":"abc"}`},
		{name: "empty_string", json: `{"observationKind":"COUNTER64","counterValue":""}`},
		{name: "leading_zero", json: `{"observationKind":"COUNTER64","counterValue":"01"}`},
		{name: "uint64_overflow", json: `{"observationKind":"COUNTER64","counterValue":"18446744073709551616"}`},
		{name: "dual_numeric_and_counter", json: `{"value":1,` + validCounterFields + `}`},
		{name: "counter_value_without_kind", json: `{"counterValue":"1","value":1}`},
		{name: "counter_kind_without_value", json: `{"observationKind":"COUNTER64","value":null}`},
		{name: "counter_with_null_numeric_value", json: `{"observationKind":"COUNTER64","counterValue":"1","value":null}`},
		{name: "numeric_kind_with_counter", json: `{"observationKind":"NUMERIC","counterValue":"1","value":1}`},
		{name: "legacy_numeric_missing_value", json: `{"metricKey":"system.cpu.utilization"}`},
		{name: "legacy_numeric_null_counter_value", json: `{"counterValue":null,"value":1}`},
		{name: "legacy_numeric_null_observation_kind", json: `{"observationKind":null,"value":1}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var got Observation
			if err := json.Unmarshal([]byte(tc.json), &got); err == nil {
				t.Fatalf("expected malformed observation to be rejected; decoded=%+v", got)
			}
		})
	}
}
