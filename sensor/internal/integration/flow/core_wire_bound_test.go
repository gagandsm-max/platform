package flowintegration

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
	"time"
)

type wireBoundAppender struct {
	calls int
	last  spool.AppendRequest
}

func (a *wireBoundAppender) Append(req spool.AppendRequest) (spool.Record, error) {
	a.calls++
	a.last = req
	return spool.Record{}, nil
}
func TestCoreWireBoundRejectsBeforeDurableAcceptance(t *testing.T) {
	a := &wireBoundAppender{}
	s := &DurableSink{cfg: SinkConfig{SensorID: "sensor-net-01", MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20}, spool: a}
	err := s.appendNormalized(context.Background(), "NETFLOW_V5", RecordTypeNetFlowV5Packet, 1, time.Now(), BindingResolution{}, map[string]string{"padding": strings.Repeat("x", 400000)})
	if CodeOf(err) != CodeResourceLimit || a.calls != 0 || s.Snapshot().AcceptedFlow != 0 {
		t.Fatalf("error=%v appendCalls=%d snapshot=%+v", err, a.calls, s.Snapshot())
	}
}

func TestCoreWireBoundaryActualSpool(t *testing.T) {
	a := &wireBoundAppender{}
	s := &DurableSink{cfg: SinkConfig{SensorID: "sensor-net-01", MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20}, spool: a}
	original, err := os.ReadFile("../../../../core/src/test/resources/typed-evidence/flow-go-spool.json")
	if err != nil {
		t.Fatal(err)
	}
	var rec spool.Record
	if err = json.Unmarshal(original, &rec); err != nil {
		t.Fatal(err)
	}
	var env struct {
		Packet map[string]any `json:"packet"`
	}
	if err = json.Unmarshal(rec.Payload, &env); err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 12, 7, 0, 0, 0, 0, time.UTC)
	resolution := BindingResolution{TenantID: "11111111-1111-1111-1111-111111111111", ExporterEntityID: "22222222-2222-2222-2222-222222222222"}
	accept := func(n int) error {
		env.Packet["fixturePadding"] = strings.Repeat("x", n)
		return s.appendNormalized(context.Background(), "NETFLOW_V5", RecordTypeNetFlowV5Packet, 1, at, resolution, env.Packet)
	}
	lo, hi := 0, 600000
	for lo < hi {
		mid := (lo + hi + 1) / 2
		if accept(mid) == nil {
			lo = mid
		} else {
			hi = mid - 1
		}
	}
	if lo == 0 {
		t.Fatal("no admissible record")
	}
	if err = accept(lo); err != nil {
		t.Fatal(err)
	}
	req := a.last
	calls := a.calls
	if err = accept(lo + 1); CodeOf(err) != CodeResourceLimit || a.calls != calls {
		t.Fatalf("next payload must refuse without Append: %v", err)
	}
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	actual, err := disk.Append(req)
	if err != nil {
		t.Fatal(err)
	}
	wire, err := json.Marshal(actual)
	if err != nil {
		t.Fatal(err)
	}
	if len(wire) > 512*1024 || len(wire) < 512*1024-64 {
		t.Fatalf("boundary size %d", len(wire))
	}
	path := "../../../../core/src/test/resources/typed-evidence/flow-boundary-go-spool.json"
	if dir := os.Getenv("PLATFORM_TYPED_FIXTURE_EXPORT_DIR"); dir != "" {
		if err = os.WriteFile(filepath.Join(dir, "flow-boundary-go-spool.json"), wire, 0600); err != nil {
			t.Fatal(err)
		}
		return
	}
	expected, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(expected) != string(wire) {
		t.Fatal("boundary Go/Core wire fixture drift")
	}
}
