package syntheticintegration

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"testing"
	"time"

	"platform/sensor/internal/observation"
	protocolsynthetic "platform/sensor/internal/protocol/synthetic"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

func testSyntheticLimits() protocolsynthetic.Limits {
	return protocolsynthetic.Limits{
		MaxTimeout: 2 * time.Second, MaxSchedulerPayloadBytes: 16 << 10, MaxResultBytes: 16 << 10,
		MaxTargetBytes: 512, MaxURLBytes: 2048, MaxDNSAnswers: 8, MaxRedirects: 4,
		MaxResponseBytes: 4096, MaxExpectedStatuses: 8, MaxExpectedContentBytes: 1024,
		MaxHeaders: 16, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 1024,
		MaxCABundleBytes: 32 << 10, MaxCertificateChain: 4, MaxSANs: 16, MaxDiagnosticTextBytes: 1024,
		// Test-only: assignment-owned loopback fixture listeners. Production bootstrap
		// leaves AllowLoopbackTargets false; this does not change destination policy.
		AllowLoopbackTargets: true,
	}
}

func openDurableTCPHarness(t *testing.T) (*spool.DiskSpool, *DurableExecutor) {
	t.Helper()
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	collector, err := protocolsynthetic.NewCollector(testSyntheticLimits())
	if err != nil {
		t.Fatal(err)
	}
	durable, err := NewDurableExecutor(protocolsynthetic.NewExecutor(collector), sink, DurableConfig{
		SensorID: "sensor-syn-1", MaxEnvelopeBytes: 1 << 20,
	})
	if err != nil {
		t.Fatal(err)
	}
	return disk, durable
}

func readSingleEnvelope(t *testing.T, disk *spool.DiskSpool) observation.Envelope {
	t.Helper()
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
	return env
}

// SEN-FC037 positive: real dial to an assignment-owned loopback listener succeeds
// and durable custody preserves identity + COLLECTED status.
func TestDurableSyntheticTCPAvailableSpoolsObservation(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	accepted := make(chan error, 1)
	go func() {
		conn, e := ln.Accept()
		if e != nil {
			accepted <- e
			return
		}
		defer conn.Close()
		_ = conn.SetReadDeadline(time.Now().Add(time.Second))
		buf := make([]byte, 1)
		_, e = conn.Read(buf)
		accepted <- e
	}()
	port := ln.Addr().(*net.TCPAddr).Port
	disk, durable := openDurableTCPHarness(t)
	payload, _ := json.Marshal(map[string]any{
		"schemaVersion": 1, "target": "127.0.0.1", "port": port, "timeoutMillis": 1000,
	})
	_, err = durable.Execute(context.Background(), scheduler.Job{
		JobID: "job-avail-1", AssignmentKey: "asg-1", TenantID: "tenant-syn-1", EntityID: "entity-syn-1",
		Kind: protocolsynthetic.JobKindTCP, Class: scheduler.ClassSynthetic, AssignmentVersion: 1, Payload: payload, Attempt: 1,
	})
	if err != nil {
		t.Fatalf("expected TCP collection success: %v", err)
	}
	env := readSingleEnvelope(t, disk)
	if env.Protocol != string(protocolsynthetic.JobKindTCP) || env.TenantID != "tenant-syn-1" || env.EntityID != "entity-syn-1" || env.Status != "COLLECTED" {
		t.Fatalf("envelope=%+v", env)
	}
	var tcp protocolsynthetic.TCPResult
	if err := json.Unmarshal(env.ProtocolPayload, &tcp); err != nil {
		t.Fatal(err)
	}
	if !tcp.Success || tcp.Target != "127.0.0.1" || tcp.Port != port || tcp.DurationMicros < 0 {
		t.Fatalf("tcp payload=%+v", tcp)
	}
	select {
	case e := <-accepted:
		if e != nil && !errors.Is(e, io.EOF) {
			t.Fatalf("listener accept/close: %v", e)
		}
	case <-time.After(time.Second):
		t.Fatal("listener did not observe connection")
	}
}

// SEN-FC037 negative: real dial to an assignment-owned closed local port produces
// COLLECTION_FAILED durable custody without dial injection or TEST-NET assumptions.
func TestDurableSyntheticTCPFailureSpoolsObservation(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	if err := ln.Close(); err != nil {
		t.Fatal(err)
	}
	disk, durable := openDurableTCPHarness(t)
	payload, _ := json.Marshal(map[string]any{
		"schemaVersion": 1, "target": "127.0.0.1", "port": port, "timeoutMillis": 500,
	})
	_, err = durable.Execute(context.Background(), scheduler.Job{
		JobID: "job-unavail-1", AssignmentKey: "asg-1", TenantID: "tenant-syn-1", EntityID: "entity-syn-1",
		Kind: protocolsynthetic.JobKindTCP, Class: scheduler.ClassSynthetic, AssignmentVersion: 1, Payload: payload, Attempt: 1,
	})
	if err == nil {
		t.Fatal("expected TCP collection failure against closed local port")
	}
	env := readSingleEnvelope(t, disk)
	if env.Protocol != string(protocolsynthetic.JobKindTCP) || env.TenantID != "tenant-syn-1" || env.EntityID != "entity-syn-1" || env.Status != "COLLECTION_FAILED" {
		t.Fatalf("envelope=%+v", env)
	}
	if env.SensorID != "sensor-syn-1" {
		t.Fatalf("sensor identity=%s", env.SensorID)
	}
}
