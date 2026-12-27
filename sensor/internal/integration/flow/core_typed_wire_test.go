package flowintegration

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"os"
	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
	"time"
)

func TestCoreTypedWireFixture(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	bindings, err := NewBindingRegistry(ExporterBinding{ExporterAddr: netip.MustParseAddr("192.0.2.1"), SensorID: "sensor-net-01", TenantID: "11111111-1111-1111-1111-111111111111", ExporterEntityID: "22222222-2222-2222-2222-222222222222"})
	if err != nil {
		t.Fatal(err)
	}
	sink, err := NewDurableSink(SinkConfig{SensorID: "sensor-net-01", IngressContext: "fixture", Bindings: bindings, MaxPacketBytes: 65536, MaxEnvelopeBytes: 131072}, disk)
	if err != nil {
		t.Fatal(err)
	}
	packet, err := protocolflow.DefaultParser().ParseV5(buildV5Wire(1), protocolflow.TransportProvenance{SensorID: "sensor-net-01", ReceivedAt: time.Date(2026, 12, 7, 0, 0, 0, 0, time.UTC), CollectorAddress: net.ParseIP("192.0.2.2"), CollectorPort: 2055, IngressContext: "fixture"}, protocolflow.ExporterProvenance{ExporterAddress: net.ParseIP("192.0.2.1"), ExporterPort: 40000, RoutingDomain: "fixture"})
	if err != nil {
		t.Fatal(err)
	}
	if err = sink.AcceptV5(context.Background(), packet); err != nil {
		t.Fatal(err)
	}
	batch, err := disk.ReadBatch(1, 131072)
	if err != nil || len(batch.Records) != 1 {
		t.Fatalf("batch=%+v err=%v", batch, err)
	}
	wire, err := json.Marshal(batch.Records[0])
	if err != nil {
		t.Fatal(err)
	}
	t.Log("CORE_TYPED_WIRE=" + string(wire))
	expected, err := os.ReadFile("../../../../core/src/test/resources/typed-evidence/flow-go-spool.json")
	if err != nil {
		t.Fatal(err)
	}
	if strings.TrimSpace(string(expected)) != string(wire) {
		t.Fatalf("Go source wire drifted from independently consumed Core fixture: %s", wire)
	}
}
