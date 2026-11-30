package client

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	"platform/agent/common/identity"
	"platform/agent/common/queue"
	"platform/agent/common/telemetry"
)

func TestCounter64ExactOneSurvivesQueueReopenAndHTTPSTransport(t *testing.T) {
	_, _, _, clientTLS, serverTLS := generateTestCertificates(t, "agent-01")
	var requestBody []byte
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer r.Body.Close()
		var err error
		requestBody, err = io.ReadAll(r.Body)
		if err != nil {
			t.Errorf("read request body: %v", err)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		var env DeliveryEnvelope
		if err := json.Unmarshal(requestBody, &env); err != nil {
			t.Errorf("decode envelope: %v", err)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		_ = json.NewEncoder(w).Encode(DeliveryAck{
			Status: "ACCEPTED", AcceptedThroughSequence: env.LastSequence,
			AgentID: env.AgentID, BatchID: env.BatchID, CorrelationID: env.CorrelationID,
		})
	}))
	server.TLS = serverTLS
	server.StartTLS()
	defer server.Close()

	tr, err := NewHTTPSTransportForTest(HTTPSConfig{SensorURL: server.URL, AgentID: "agent-01", TenantID: "tenant-01"}, clientTLS)
	if err != nil {
		t.Fatalf("NewHTTPSTransportForTest: %v", err)
	}
	ident := &identity.AgentIdentity{AgentID: "agent-01", TenantID: "tenant-01", HostID: "host-01"}
	values := []uint64{1}
	observations := make([]telemetry.Observation, 0, len(values)+1)
	for _, value := range values {
		obs, err := telemetry.Normalize(ident, "network", time.Unix(2, 0), telemetry.Sample{
			MetricKey: "system.network.rx.bytes", Counter64: &value, Unit: "bytes",
		})
		if err != nil {
			t.Fatalf("Normalize(%d): %v", value, err)
		}
		observations = append(observations, obs)
	}
	zeroGauge, err := telemetry.Normalize(ident, "cpu", time.Unix(2, 0), telemetry.Sample{
		MetricKey: "system.cpu.utilization", Value: 0, Unit: "%",
	})
	if err != nil {
		t.Fatalf("Normalize(zero gauge): %v", err)
	}
	observations = append(observations, zeroGauge)
	payload, err := json.Marshal(telemetry.CollectionBatch{SchemaVersion: 1, TenantID: ident.TenantID, AgentID: ident.AgentID, HostID: ident.HostID, Observations: observations})
	if err != nil {
		t.Fatalf("marshal collection batch: %v", err)
	}

	queueDir := t.TempDir()
	q, err := queue.NewDurableQueue(queueDir, 10, 1<<20, 1<<18)
	if err != nil {
		t.Fatalf("NewDurableQueue: %v", err)
	}
	if _, err := q.Enqueue(payload); err != nil {
		t.Fatalf("Enqueue: %v", err)
	}
	// Reopen the durable queue to exercise its persisted JSON payload.
	reopened, err := queue.NewDurableQueue(queueDir, 10, 1<<20, 1<<18)
	if err != nil {
		t.Fatalf("reopen queue: %v", err)
	}
	records, err := reopened.ReadBatch(10, 1<<20)
	if err != nil || len(records) != 1 {
		t.Fatalf("ReadBatch records=%d err=%v", len(records), err)
	}
	if !bytes.Equal(records[0].Payload, payload) {
		t.Fatalf("durable payload changed across reopen\nwant %s\n got %s", payload, records[0].Payload)
	}

	batch := testBatch("agent-01", records...)
	ack, err := tr.Deliver(context.Background(), batch)
	if err != nil {
		t.Fatalf("Deliver: %v", err)
	}
	if ack.AcceptedThrough != records[0].Sequence || ack.BatchID != batch.BatchID {
		t.Fatalf("unexpected batch-bound ACK: %+v", ack)
	}
	var envelope struct {
		Records []struct {
			Payload json.RawMessage `json:"payload"`
		} `json:"records"`
	}
	if err := json.Unmarshal(requestBody, &envelope); err != nil {
		t.Fatalf("decode captured HTTPS body: %v", err)
	}
	if len(envelope.Records) != 1 || !bytes.Equal(envelope.Records[0].Payload, payload) {
		t.Fatalf("HTTPS transport changed durable payload: %s", requestBody)
	}
	var collection struct {
		Observations []json.RawMessage `json:"observations"`
	}
	if err := json.Unmarshal(envelope.Records[0].Payload, &collection); err != nil {
		t.Fatalf("decode collection payload: %v", err)
	}
	if len(collection.Observations) != len(values)+1 {
		t.Fatalf("observation count=%d, want %d", len(collection.Observations), len(values)+1)
	}
	for i, value := range values {
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(collection.Observations[i], &fields); err != nil {
			t.Fatalf("decode observation %d: %v", i, err)
		}
		if _, exists := fields["value"]; exists {
			t.Fatalf("Counter64 observation %d has numeric value: %s", i, collection.Observations[i])
		}
		var got string
		if err := json.Unmarshal(fields["counterValue"], &got); err != nil || got != strconv.FormatUint(value, 10) {
			t.Fatalf("Counter64 observation %d value=%q err=%v body=%s", i, got, err, collection.Observations[i])
		}
	}
	var zeroFields map[string]json.RawMessage
	if err := json.Unmarshal(collection.Observations[len(values)], &zeroFields); err != nil {
		t.Fatalf("decode zero gauge: %v", err)
	}
	if string(zeroFields["value"]) != "0" {
		t.Fatalf("zero gauge lost legacy numeric representation: %s", collection.Observations[len(values)])
	}
}
