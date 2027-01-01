package flowintegration

import (
	"context"
	"log/slog"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
)

func TestBindingRegistryCrossTenantIsolation(t *testing.T) {
	reg, err := NewBindingRegistry(
		ExporterBinding{
			ExporterAddr: netip.MustParseAddr("198.51.100.10"), CollectorPort: uint16Ptr(2055),
			SensorID: "sensor-a", TenantID: "tenant-a", ExporterEntityID: "exp-a",
		},
		ExporterBinding{
			ExporterAddr: netip.MustParseAddr("198.51.100.10"), CollectorPort: uint16Ptr(2056),
			SensorID: "sensor-a", TenantID: "tenant-b", ExporterEntityID: "exp-b",
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	a, err := reg.Resolve(BindingLookup{
		ExporterAddr: netip.MustParseAddr("198.51.100.10"), ExporterPort: 40000,
		CollectorAddr: netip.MustParseAddr("192.0.2.1"), CollectorPort: 2055, SensorID: "sensor-a",
	})
	if err != nil || a.TenantID != "tenant-a" {
		t.Fatalf("tenant-a resolve: %+v err=%v", a, err)
	}
	b, err := reg.Resolve(BindingLookup{
		ExporterAddr: netip.MustParseAddr("198.51.100.10"), ExporterPort: 40000,
		CollectorAddr: netip.MustParseAddr("192.0.2.1"), CollectorPort: 2056, SensorID: "sensor-a",
	})
	if err != nil || b.TenantID != "tenant-b" {
		t.Fatalf("tenant-b resolve: %+v err=%v", b, err)
	}
}

func TestBindingRegistryUnboundAndAmbiguous(t *testing.T) {
	reg, err := NewBindingRegistry(
		ExporterBinding{
			ExporterAddr: netip.MustParseAddr("203.0.113.1"), TenantID: "t1", ExporterEntityID: "e1",
		},
		ExporterBinding{
			ExporterAddr: netip.MustParseAddr("203.0.113.1"), TenantID: "t2", ExporterEntityID: "e2",
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	_, err = reg.Resolve(BindingLookup{ExporterAddr: netip.MustParseAddr("203.0.113.1"), ExporterPort: 1})
	if CodeOf(err) != CodeExporterAmbiguous {
		t.Fatalf("want ambiguous, got %v", err)
	}
	empty, err := NewBindingRegistry()
	if err != nil {
		t.Fatal(err)
	}
	_, err = empty.Resolve(BindingLookup{ExporterAddr: netip.MustParseAddr("203.0.113.9"), ExporterPort: 1})
	if CodeOf(err) != CodeExporterUnbound {
		t.Fatalf("want unbound, got %v", err)
	}
}

func TestBindingRegistryUnspecifiedCollectorMatchesIPv6LocalAddress(t *testing.T) {
	reg, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr:     netip.MustParseAddr("127.0.0.1"),
		CollectorAddr:    netip.MustParseAddr("0.0.0.0"),
		SensorID:         "sensor-a",
		TenantID:         "t1",
		ExporterEntityID: "e1",
	})
	if err != nil {
		t.Fatal(err)
	}
	got, err := reg.Resolve(BindingLookup{
		ExporterAddr:  netip.MustParseAddr("127.0.0.1"),
		ExporterPort:  40000,
		CollectorAddr: netip.MustParseAddr("::"),
		CollectorPort: 2055,
		SensorID:      "sensor-a",
	})
	if err != nil || got.TenantID != "t1" || got.ExporterEntityID != "e1" {
		t.Fatalf("unspecified collector binding did not match dual-stack local address: %+v err=%v", got, err)
	}
}

func TestBindingRegistryConcurrentResolve(t *testing.T) {
	reg, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr: netip.MustParseAddr("192.0.2.50"), TenantID: "tenant-c", ExporterEntityID: "exp-c",
	})
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for i := 0; i < 32; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 64; j++ {
				res, rerr := reg.Resolve(BindingLookup{
					ExporterAddr: netip.MustParseAddr("192.0.2.50"), ExporterPort: uint16(j + 1),
				})
				if rerr != nil || res.TenantID != "tenant-c" {
					t.Errorf("concurrent resolve: %+v err=%v", res, rerr)
				}
			}
		}()
	}
	wg.Wait()
}

func TestDurableSinkQuarantinesUnboundWithoutTenantAttribution(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	reg, err := NewBindingRegistry()
	if err != nil {
		t.Fatal(err)
	}
	sink, err := NewDurableSink(SinkConfig{
		SensorID: "sensor-q", Bindings: reg, MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20,
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	pkt := &protocolflow.PacketV5{
		Transport: protocolflow.TransportProvenance{
			CollectorAddress: net.ParseIP("127.0.0.1"), CollectorPort: 2055,
			ReceivedAt: time.Now().UTC(), SensorID: "sensor-q",
		},
		Exporter: protocolflow.ExporterProvenance{
			ExporterAddress: net.ParseIP("198.51.100.99"), ExporterPort: 9999,
		},
	}
	before, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if err := sink.AcceptV5(context.Background(), pkt); err != nil {
		t.Fatal(err)
	}
	after, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if after.RecordCount != before.RecordCount || after.NextSequence != before.NextSequence {
		t.Fatalf("unbound drop wrote spool: before=%+v after=%+v", before, after)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 0 {
		t.Fatalf("unbound drop stored records=%d", len(batch.Records))
	}
	snap := sink.Snapshot()
	if snap.UnboundDropped != 1 || snap.UnboundReason != CodeExporterUnbound || snap.Quarantined != 0 || snap.AcceptedFlow != 0 || snap.Degraded {
		t.Fatalf("snap=%+v", snap)
	}
}

func TestDurableSinkUnboundDropDoesNotClearStorageFailure(t *testing.T) {
	reg, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr: netip.MustParseAddr("198.51.100.20"), TenantID: "tenant-a", ExporterEntityID: "exp-a",
	})
	if err != nil {
		t.Fatal(err)
	}
	sink, err := NewDurableSink(SinkConfig{
		SensorID: "sensor-q", Bindings: reg, MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20,
	}, failingSpool{})
	if err != nil {
		t.Fatal(err)
	}
	bound := &protocolflow.PacketV5{
		Transport: protocolflow.TransportProvenance{
			CollectorAddress: net.ParseIP("127.0.0.1"), CollectorPort: 2055,
			ReceivedAt: time.Now().UTC(), SensorID: "sensor-q",
		},
		Exporter: protocolflow.ExporterProvenance{
			ExporterAddress: net.ParseIP("198.51.100.20"), ExporterPort: 9999,
		},
	}
	if err := sink.AcceptV5(context.Background(), bound); err == nil {
		t.Fatal("bound append failure was accepted")
	}
	failed := sink.Snapshot()
	if !failed.Degraded || failed.LastErrorCode == "" {
		t.Fatalf("storage failure not recorded: %+v", failed)
	}
	unbound := &protocolflow.PacketV5{
		Transport: bound.Transport,
		Exporter: protocolflow.ExporterProvenance{
			ExporterAddress: net.ParseIP("198.51.100.99"), ExporterPort: 9999,
		},
	}
	if err := sink.AcceptV5(context.Background(), unbound); err != nil {
		t.Fatal(err)
	}
	after := sink.Snapshot()
	if !after.Degraded || after.LastErrorCode != failed.LastErrorCode || after.UnboundDropped != 1 {
		t.Fatalf("drop cleared storage failure: before=%+v after=%+v", failed, after)
	}
}

func TestDurableSinkDropsAmbiguousWithoutPoisoningSpool(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	reg, err := NewBindingRegistry(
		ExporterBinding{
			ExporterAddr: netip.MustParseAddr("198.51.100.40"), TenantID: "tenant-1", ExporterEntityID: "entity-1",
		},
		ExporterBinding{
			ExporterAddr: netip.MustParseAddr("198.51.100.40"), TenantID: "tenant-2", ExporterEntityID: "entity-2",
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	sink, err := NewDurableSink(SinkConfig{
		SensorID: "sensor-amb", Bindings: reg, MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20,
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	pkt := &protocolflow.PacketV5{
		Transport: protocolflow.TransportProvenance{
			CollectorAddress: net.ParseIP("127.0.0.1"), CollectorPort: 2055,
			ReceivedAt: time.Now().UTC(), SensorID: "sensor-amb",
		},
		Exporter: protocolflow.ExporterProvenance{
			ExporterAddress: net.ParseIP("198.51.100.40"), ExporterPort: 40000,
		},
	}
	if err := sink.AcceptV5(context.Background(), pkt); err != nil {
		t.Fatal(err)
	}
	stats, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if stats.RecordCount != 0 || stats.NextSequence != 1 {
		t.Fatalf("ambiguous flow packet wrote to spool: %+v", stats)
	}
	snap := sink.Snapshot()
	if snap.AmbiguousDropped != 1 || snap.Quarantined != 0 || snap.AcceptedFlow != 0 {
		t.Fatalf("unexpected ambiguous sink snapshot: %+v", snap)
	}
}

type failingSpool struct{}

func (failingSpool) Append(spool.AppendRequest) (spool.Record, error) {
	return spool.Record{}, errString("spool unavailable")
}

type errString string

func (e errString) Error() string { return string(e) }

func TestDurableSinkDropsAndCountsOversizedBoundFlowWithoutPoisoningSpool(t *testing.T) {
	exporter := netip.MustParseAddr("198.51.100.10")
	reg, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr:     exporter,
		CollectorPort:    uint16Ptr(2055),
		SensorID:         "sensor-net-01",
		TenantID:         "018f0e0a-0000-7000-8000-000000000001",
		ExporterEntityID: "018f0e0a-0000-7000-8000-000000000011",
	})
	if err != nil {
		t.Fatal(err)
	}
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()

	// Append a valid polling record before the oversized flow arrives.
	if _, err := disk.Append(spool.AppendRequest{
		Class:   spool.ClassMetric,
		Type:    "SNMP_OBSERVATION",
		Payload: []byte(`{"metric":"ok"}`),
	}); err != nil {
		t.Fatal(err)
	}

	sink, err := NewDurableSink(SinkConfig{
		SensorID:         "sensor-net-01",
		IngressContext:   "flow-udp",
		Bindings:         reg,
		MaxPacketBytes:   MaxCoreSafeEnvelopeBytes,
		MaxEnvelopeBytes: MaxCoreSafeEnvelopeBytes,
	}, disk)
	if err != nil {
		t.Fatal(err)
	}

	// Build a bound IPFIX packet whose JSON serialization exceeds MaxCoreSafeEnvelopeBytes (>383 KiB).
	records := make([]protocolflow.IPFIXRawDataRecord, 35000)
	pkt := &protocolflow.IPFIXRecordPacket{
		Key: protocolflow.IPFIXTemplateStreamKey{
			ExporterBinding:     "b-oversized",
			Source:              netip.AddrPortFrom(exporter, 40000),
			Collector:           netip.AddrPortFrom(netip.MustParseAddr("192.0.2.1"), 2055),
			ObservationDomainID: 1,
		},
		ReceivedAt: time.Now().UTC(),
		DataSets:   []*protocolflow.IPFIXRawDataSet{{TemplateID: 256, Records: records}},
	}
	err = sink.AcceptIPFIX(context.Background(), pkt)
	if CodeOf(err) != CodeResourceLimit {
		t.Fatalf("expected CodeResourceLimit for oversized flow, got %v", err)
	}
	snap := sink.Snapshot()
	if snap.OversizedDropped != 1 || snap.AcceptedFlow != 0 || snap.Degraded {
		t.Fatalf("unexpected sink snapshot: %+v", snap)
	}

	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassMetric {
		t.Fatalf("spool must contain only the polling metric record, got %+v", batch.Records)
	}
}

func uint16Ptr(v uint16) *uint16 { return &v }
