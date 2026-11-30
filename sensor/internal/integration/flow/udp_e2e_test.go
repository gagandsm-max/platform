package flowintegration

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"log/slog"
	"net"
	"net/netip"
	"testing"
	"time"

	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
)

func buildV5Wire(count uint16) []byte {
	total := protocolflow.NetFlowV5HeaderBytes + int(count)*protocolflow.NetFlowV5RecordBytes
	buf := make([]byte, total)
	binary.BigEndian.PutUint16(buf[0:2], 5)
	binary.BigEndian.PutUint16(buf[2:4], count)
	binary.BigEndian.PutUint32(buf[4:8], 1000)
	binary.BigEndian.PutUint32(buf[8:12], 1763640000)
	binary.BigEndian.PutUint32(buf[16:20], 7)
	for i := 0; i < int(count); i++ {
		off := protocolflow.NetFlowV5HeaderBytes + i*protocolflow.NetFlowV5RecordBytes
		buf[off] = 10
		buf[off+1] = 0
		buf[off+2] = 1
		buf[off+3] = byte(i + 1)
		buf[off+4] = 10
		buf[off+5] = 0
		buf[off+6] = 2
		buf[off+7] = byte(i + 1)
		binary.BigEndian.PutUint32(buf[off+16:off+20], uint32(10+i))
		binary.BigEndian.PutUint32(buf[off+20:off+24], uint32(1500*(10+i)))
		buf[off+38] = 6
	}
	return buf
}

func TestFlowUDPV5DurableSpoolE2E(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })

	bindings, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr:     netip.MustParseAddr("127.0.0.1"),
		SensorID:         "sensor-flow-1",
		TenantID:         "tenant-flow-1",
		ExporterEntityID: "entity-flow-1",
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
			SensorID:         "sensor-flow-1",
			IngressContext:   "lab",
		},
		Sink: SinkConfig{
			SensorID:         "sensor-flow-1",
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
	if _, err := conn.Write(buildV5Wire(2)); err != nil {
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

	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 {
		t.Fatalf("records=%d", len(batch.Records))
	}
	rec := batch.Records[0]
	if rec.Class != spool.ClassFlow || rec.Type != RecordTypeNetFlowV5Packet {
		t.Fatalf("class=%s type=%s", rec.Class, rec.Type)
	}
	var env map[string]any
	if err := json.Unmarshal(rec.Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env["protocol"] != string(protocolflow.ProtocolNetFlowV5) {
		t.Fatalf("protocol=%v", env["protocol"])
	}
	if env["tenantId"] != "tenant-flow-1" || env["sensorId"] != "sensor-flow-1" {
		t.Fatalf("scope=%v", env)
	}
}
