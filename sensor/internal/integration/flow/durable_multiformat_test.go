package flowintegration

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/netip"
	"testing"
	"time"

	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
)

// Durable sink must normalize NetFlow v9 / IPFIX / sFlow v5 onto ClassFlow with
// distinct record types (integration path beyond protocol UDP parse coverage).
func TestDurableSinkAcceptsV9IPFIXAndSFlow(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })

	exporter := netip.MustParseAddr("198.51.100.20")
	bindings, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr:     exporter,
		SensorID:         "sensor-multi",
		TenantID:         "tenant-multi",
		ExporterEntityID: "entity-multi",
	})
	if err != nil {
		t.Fatal(err)
	}
	sink, err := NewDurableSink(SinkConfig{
		SensorID: "sensor-multi", IngressContext: "lab", Bindings: bindings,
		MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20,
	}, disk)
	if err != nil {
		t.Fatal(err)
	}

	src := netip.AddrPortFrom(exporter, 40000)
	collector := netip.AddrPortFrom(netip.MustParseAddr("192.0.2.10"), 2055)
	now := time.Now().UTC()

	v9 := &protocolflow.V9RecordPacket{
		Key: protocolflow.V9StreamKey{
			Source: src, Collector: collector, SourceID: 1,
		},
		ReceivedAt: now,
		Sets:       []protocolflow.V9RecordSet{{TemplateID: 256, Count: 2}},
	}
	if err := sink.AcceptV9(context.Background(), v9); err != nil {
		t.Fatalf("AcceptV9: %v", err)
	}

	ipfix := &protocolflow.IPFIXRecordPacket{
		Key: protocolflow.IPFIXTemplateStreamKey{
			ExporterBinding: "bind-1", Source: src, Collector: collector, ObservationDomainID: 7,
		},
		ReceivedAt: now,
		DataSets: []*protocolflow.IPFIXRawDataSet{{
			TemplateID: 256,
			Records:    []protocolflow.IPFIXRawDataRecord{{}},
		}},
	}
	if err := sink.AcceptIPFIX(context.Background(), ipfix); err != nil {
		t.Fatalf("AcceptIPFIX: %v", err)
	}

	sflow := &protocolflow.SFlowV5Observation{
		Key: protocolflow.SFlowV5StreamKey{
			TenantID: "tenant-multi", ExporterBinding: "bind-1", VantageID: "v1",
			Source: src, Collector: collector, AgentAddress: exporter, SubAgentID: 1,
		},
		Datagram: &protocolflow.SFlowV5Datagram{
			AgentAddress: exporter, SubAgentID: 1, SequenceNumber: 1,
			Samples: []protocolflow.SFlowV5Sample{{Format: 1}},
		},
	}
	if err := sink.AcceptSFlow(context.Background(), sflow); err != nil {
		t.Fatalf("AcceptSFlow: %v", err)
	}

	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 3 {
		t.Fatalf("records=%d want 3", len(batch.Records))
	}
	want := []struct {
		typ, proto string
	}{
		{RecordTypeNetFlowV9Packet, string(protocolflow.ProtocolNetFlowV9)},
		{RecordTypeIPFIXPacket, string(protocolflow.ProtocolIPFIX)},
		{RecordTypeSFlowV5Packet, string(protocolflow.ProtocolSFlowV5)},
	}
	for i, w := range want {
		rec := batch.Records[i]
		if rec.Class != spool.ClassFlow || rec.Type != w.typ {
			t.Fatalf("[%d] class=%s type=%s want type=%s", i, rec.Class, rec.Type, w.typ)
		}
		var env map[string]any
		if err := json.Unmarshal(rec.Payload, &env); err != nil {
			t.Fatal(err)
		}
		if env["protocol"] != w.proto || env["tenantId"] != "tenant-multi" {
			t.Fatalf("[%d] env=%v want protocol=%s", i, env, w.proto)
		}
	}
}
