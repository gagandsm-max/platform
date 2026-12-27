package syslogintegration

import (
	"context"
	"encoding/json"
	"net/netip"
	"os"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
)

func TestCoreTypedWireFixture(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 65536})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	bindings, err := NewBindingRegistry(SourceBinding{SourceAddr: netip.MustParseAddr("127.0.0.1"), SensorID: "sensor-net-01", TenantID: "11111111-1111-1111-1111-111111111111", SourceEntityID: "22222222-2222-2222-2222-222222222222"})
	if err != nil {
		t.Fatal(err)
	}
	cfg := sinkConfig()
	cfg.SensorID = "sensor-net-01"
	cfg.Bindings = bindings
	sink, err := NewDurableSink(cfg, parserConfig(), disk)
	if err != nil {
		t.Fatal(err)
	}
	if err = sink.Accept(context.Background(), parseEvent(t, "<13>Sep  7 12:30:00 untrusted-host app[123]: source evidence", "127.0.0.1:55123")); err != nil {
		t.Fatal(err)
	}
	batch, err := disk.ReadBatch(1, 65536)
	if err != nil || len(batch.Records) != 1 {
		t.Fatalf("batch=%+v err=%v", batch, err)
	}
	wire, err := json.Marshal(batch.Records[0])
	if err != nil {
		t.Fatal(err)
	}
	t.Log("CORE_TYPED_WIRE=" + string(wire))
	expected, err := os.ReadFile("../../../../core/src/test/resources/typed-evidence/syslog-go-spool.json")
	if err != nil {
		t.Fatal(err)
	}
	if strings.TrimSpace(string(expected)) != string(wire) {
		t.Fatalf("Go source wire drifted from independently consumed Core fixture: %s", wire)
	}
}
