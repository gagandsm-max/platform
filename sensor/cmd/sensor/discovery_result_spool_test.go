package main

import (
	"platform/sensor/internal/config"
	"platform/sensor/internal/spool"
	"testing"
)

func TestDiscoveryResultSpoolUsesIndependentDurableStream(t *testing.T) {
	rt := config.RuntimeConfig{SpoolPath: t.TempDir()}
	telemetry, err := spool.Open(spool.Config{Dir: rt.SpoolPath, MaxRecordBytes: 1024 * 1024})
	if err != nil {
		t.Fatal(err)
	}
	defer telemetry.Close()
	result, err := openDiscoveryResultSpool(rt, nil)
	if err != nil {
		t.Fatal(err)
	}
	if result.StreamID() == telemetry.StreamID() {
		t.Fatal("result and telemetry must have distinct durable stream identities")
	}
	for _, target := range []*spool.DiskSpool{telemetry, result} {
		if _, err := target.Append(spool.AppendRequest{Class: spool.ClassOperational, Type: "synthetic-result", Payload: []byte(`{"fixture":true}`)}); err != nil {
			t.Fatal(err)
		}
	}
	stream := result.StreamID()
	if err := result.AcknowledgeThrough(1); err != nil {
		t.Fatal(err)
	}
	if err := result.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := openDiscoveryResultSpool(rt, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if reopened.StreamID() != stream {
		t.Fatal("result stream identity changed across restart")
	}
	if ack, err := reopened.AckedThrough(); err != nil || ack != 1 {
		t.Fatalf("durable result ACK: %d %v", ack, err)
	}
	if ack, err := telemetry.AckedThrough(); err != nil || ack != 0 {
		t.Fatalf("result ACK affected telemetry custody: %d %v", ack, err)
	}
	batch, err := telemetry.ReadBatch(10, 1024)
	if err != nil || len(batch.Records) != 1 {
		t.Fatalf("telemetry evidence must remain pending: %#v %v", batch, err)
	}
}
