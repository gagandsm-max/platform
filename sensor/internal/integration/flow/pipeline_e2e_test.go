package flowintegration

import (
	"context"
	"encoding/json"
	"log/slog"
	"net"
	"net/netip"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
	"platform/sensor/internal/uploader"
)

type recordingTransport struct {
	batches []coreclient.Batch
}

func (r *recordingTransport) Upload(_ context.Context, b coreclient.Batch) (coreclient.UploadAck, error) {
	r.batches = append(r.batches, b)
	seq := b.LastSequence
	return coreclient.UploadAck{
		Status:                  "ACCEPTED",
		AcceptedThroughSequence: &seq,
		SensorIdentity:          b.SensorID,
	}, nil
}

func TestFlowUDPV5UploaderCoreDeliveryE2E(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })

	bindings, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr:     netip.MustParseAddr("127.0.0.1"),
		SensorID:         "sensor-flow-core-1",
		TenantID:         "tenant-flow-core-1",
		ExporterEntityID: "entity-flow-core-1",
	})
	if err != nil {
		t.Fatal(err)
	}
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: protocolflow.UDPConfig{
			BindAddress:      "127.0.0.1",
			Port:             0,
			MaxDatagramBytes: protocolflow.DefaultMaxDatagramBytes,
			ReadTimeout:      200 * time.Millisecond,
			ShutdownGrace:    time.Second,
			SensorID:         "sensor-flow-core-1",
			IngressContext:   "lab",
		},
		Sink: SinkConfig{
			SensorID:         "sensor-flow-core-1",
			IngressContext:   "lab",
			Bindings:         bindings,
			MaxPacketBytes:   1 << 20,
			MaxEnvelopeBytes: 1 << 20,
		},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	if err := component.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = component.Shutdown(context.Background()) })

	listen := component.Snapshot().Receiver.ListenAddress
	dst, err := net.ResolveUDPAddr("udp", listen)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := conn.Write(buildV5Wire(1)); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if component.Snapshot().Receiver.SinkSuccess == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := component.Snapshot().Receiver; snap.ParsedV5 != 1 || snap.SinkSuccess != 1 {
		t.Fatalf("receiver=%+v", snap)
	}

	tr := &recordingTransport{}
	up, err := uploader.New(uploader.Config{
		SensorID:             "sensor-flow-core-1",
		StreamID:             disk.StreamID(),
		MaxBatchRecords:      10,
		MaxBatchPayloadBytes: 1 << 20,
		MaxRequestBytes:      2 << 20,
		MaxAttempts:          3,
		InitialBackoff:       50 * time.Millisecond,
		MaxBackoff:           200 * time.Millisecond,
		JitterFraction:       0.1,
		IdleInterval:         100 * time.Millisecond,
	}, disk, tr)
	if err != nil {
		t.Fatal(err)
	}
	uploaded, err := up.RunOnce(context.Background())
	if err != nil || !uploaded {
		t.Fatalf("upload=%v err=%v", uploaded, err)
	}
	if len(tr.batches) != 1 || len(tr.batches[0].Records) != 1 {
		t.Fatalf("batches=%+v", tr.batches)
	}
	var rec spool.Record
	if err := json.Unmarshal(tr.batches[0].Records[0], &rec); err != nil {
		t.Fatal(err)
	}
	if rec.Class != spool.ClassFlow || rec.Type != RecordTypeNetFlowV5Packet {
		t.Fatalf("wire class=%s type=%s", rec.Class, rec.Type)
	}
	var env map[string]any
	if err := json.Unmarshal(rec.Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env["protocol"] != string(protocolflow.ProtocolNetFlowV5) || env["tenantId"] != "tenant-flow-core-1" {
		t.Fatalf("envelope=%v", env)
	}
	post, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if post.RecordCount != 0 {
		t.Fatalf("spool not drained after ACK: %+v", post)
	}
}
