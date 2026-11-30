package snmptrap

import (
	"context"
	"encoding/json"
	"log/slog"
	"net"
	"net/netip"
	"strconv"
	"testing"
	"time"

	"github.com/gosnmp/gosnmp"
	"platform/sensor/internal/coreclient"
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

func TestTrapUDPV2cUploaderCoreDeliveryE2E(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })

	bindings, err := NewBindingRegistry(SourceBinding{
		SourceAddr:       netip.MustParseAddr("127.0.0.1"),
		SensorID:         "sensor-trap-core-1",
		TenantID:         "tenant-trap-core-1",
		NotifierEntityID: "entity-trap-core-1",
	})
	if err != nil {
		t.Fatal(err)
	}
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: UDPConfig{
			BindAddress: "127.0.0.1", Port: 0, MaxDatagramBytes: 65535,
			ReadTimeout: 200 * time.Millisecond, ShutdownGrace: time.Second, SensorID: "sensor-trap-core-1",
		},
		Sink: SinkConfig{SensorID: "sensor-trap-core-1", Bindings: bindings, MaxEnvelopeBytes: 1 << 20},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	if err := component.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = component.Shutdown(context.Background()) })

	listen := component.Snapshot().Receiver.ListenAddress
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	client := &gosnmp.GoSNMP{
		Target: host, Port: uint16(port), Version: gosnmp.Version2c, Community: "public",
		Timeout: time.Second, Retries: 1,
	}
	if err := client.Connect(); err != nil {
		t.Fatal(err)
	}
	defer client.Conn.Close()
	_, err = client.SendTrap(gosnmp.SnmpTrap{
		Variables: []gosnmp.SnmpPDU{
			{Name: ".1.3.6.1.2.1.1.3.0", Type: gosnmp.TimeTicks, Value: uint32(42)},
			{Name: ".1.3.6.1.6.3.1.1.4.1.0", Type: gosnmp.ObjectIdentifier, Value: ".1.3.6.1.6.3.1.1.5.1"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if component.Snapshot().Receiver.Accepted == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := component.Snapshot().Receiver; snap.Accepted != 1 {
		t.Fatalf("receiver=%+v", snap)
	}

	tr := &recordingTransport{}
	up, err := uploader.New(uploader.Config{
		SensorID:             "sensor-trap-core-1",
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
	if rec.Class != spool.ClassEvent || rec.Type != RecordTypeV2cTrap {
		t.Fatalf("wire class=%s type=%s", rec.Class, rec.Type)
	}
	var env map[string]any
	if err := json.Unmarshal(rec.Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env["tenantId"] != "tenant-trap-core-1" || env["community"] != "" {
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
