package syntheticintegration

import (
	"context"
	"encoding/json"
	"log/slog"
	"testing"
	"time"

	"platform/sensor/internal/observation"
	protocolsynthetic "platform/sensor/internal/protocol/synthetic"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

func TestDurableSyntheticTCPFailureSpoolsObservation(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	collector, err := protocolsynthetic.NewCollector(protocolsynthetic.Limits{
		MaxTimeout: 2 * time.Second, MaxSchedulerPayloadBytes: 16 << 10, MaxResultBytes: 16 << 10,
		MaxTargetBytes: 512, MaxURLBytes: 2048, MaxDNSAnswers: 8, MaxRedirects: 4,
		MaxResponseBytes: 4096, MaxExpectedStatuses: 8, MaxExpectedContentBytes: 1024,
		MaxHeaders: 16, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 1024,
		MaxCABundleBytes: 32 << 10, MaxCertificateChain: 4, MaxSANs: 16, MaxDiagnosticTextBytes: 1024,
	})
	if err != nil {
		t.Fatal(err)
	}
	durable, err := NewDurableExecutor(protocolsynthetic.NewExecutor(collector), sink, DurableConfig{
		SensorID: "sensor-syn-1", MaxEnvelopeBytes: 1 << 20,
	})
	if err != nil {
		t.Fatal(err)
	}
	// TEST-NET-1 destination: permitted by destination policy, fails to connect
	// (exercises durable failure spool without authorizing Sensor-local loopback).
	payload, _ := json.Marshal(map[string]any{
		"schemaVersion": 1, "target": "192.0.2.1", "port": 1, "timeoutMillis": 50,
	})
	_, err = durable.Execute(context.Background(), scheduler.Job{
		JobID: "job-1", AssignmentKey: "asg-1", TenantID: "tenant-syn-1", EntityID: "entity-syn-1",
		Kind: protocolsynthetic.JobKindTCP, Class: scheduler.ClassSynthetic, AssignmentVersion: 1, Payload: payload, Attempt: 1,
	})
	if err == nil {
		t.Fatal("expected TCP collection failure")
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 {
		t.Fatalf("records=%d", len(batch.Records))
	}
	if batch.Records[0].Type != RecordType {
		t.Fatalf("type=%s", batch.Records[0].Type)
	}
	var env observation.Envelope
	if err := json.Unmarshal(batch.Records[0].Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env.Protocol != string(protocolsynthetic.JobKindTCP) || env.TenantID != "tenant-syn-1" || env.Status != "COLLECTION_FAILED" {
		t.Fatalf("envelope=%+v", env)
	}
}
