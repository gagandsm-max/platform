package coreclient

import (
	"encoding/json"
	"strings"
	"testing"
)

// AC-C64 Sensor leaf: Agent COUNTER64 observations ride as opaque RawMessage
// through Sensor→Core agent-telemetry. Re-encode must not coerce UInt64 max
// into a JSON number / float64.
func TestAgentIngressRecordPreservesCounter64DecimalString(t *testing.T) {
	const maxU64 = "18446744073709551615"
	nested := json.RawMessage(`[{"sequence":1,"id":"r1","payload":{"observations":[{"metricKey":"system.network.rx.bytes","observationKind":"COUNTER64","counterValue":"` + maxU64 + `"}]}}]`)
	rec := AgentIngressRecord{
		SensorIngressSequence: 1,
		SensorIngressRecordID: "rec-1",
		TenantID:              "tenant-1",
		AgentID:               "agent-1",
		AcceptingSensorID:     "sensor-1",
		AssignmentGeneration:  1,
		AgentFirstSequence:    1,
		AgentLastSequence:     1,
		AgentBatchID:          "b1",
		CorrelationID:         "c1",
		AcceptedAt:            "2026-11-30T00:00:00Z",
		Records:               nested,
	}
	encoded, err := json.Marshal(rec)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(encoded), `"counterValue":"`+maxU64+`"`) {
		t.Fatalf("Counter64 decimal string lost or coerced: %s", encoded)
	}
	if strings.Contains(string(encoded), `"counterValue":18446744073709551615`) {
		t.Fatalf("Counter64 must not be a JSON number: %s", encoded)
	}
	var round AgentIngressRecord
	if err := json.Unmarshal(encoded, &round); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(round.Records), `"counterValue":"`+maxU64+`"`) {
		t.Fatalf("round-trip Records lost Counter64 string: %s", round.Records)
	}
}
