package syslogintegration

import (
	"context"
	"encoding/json"
	"net/netip"
	"os"
	"path/filepath"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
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
	cfg := sinkConfig()
	cfg.MaxEventBytes = 1 << 20
	cfg.MaxEnvelopeBytes = 2 << 20
	parser := parserConfig()
	parser.MaxMessageBytes = 1 << 20
	s, err := NewDurableSink(cfg, parser, a)
	if err != nil {
		t.Fatal(err)
	}
	event := parseEvent(t, "<13>Sep  7 12:30:00 host app[123]: evidence", "127.0.0.1:55123")
	event.Message = strings.Repeat("x", 400000)
	err = s.Accept(context.Background(), event)
	if CodeOf(err) != CodeResourceLimit || a.calls != 0 || s.Snapshot().Accepted != 0 {
		t.Fatalf("error=%v appendCalls=%d snapshot=%+v", err, a.calls, s.Snapshot())
	}
}

func TestCoreWireBoundaryActualSpool(t *testing.T) {
	a := &wireBoundAppender{}
	cfg := sinkConfig()
	cfg.SensorID = "sensor-net-01"
	cfg.MaxEventBytes = 1 << 20
	cfg.MaxEnvelopeBytes = 2 << 20
	var err error
	cfg.Bindings, err = NewBindingRegistry(SourceBinding{SourceAddr: netip.MustParseAddr("127.0.0.1"), SensorID: "sensor-net-01", TenantID: "11111111-1111-1111-1111-111111111111", SourceEntityID: "22222222-2222-2222-2222-222222222222"})
	if err != nil {
		t.Fatal(err)
	}
	parser := parserConfig()
	parser.MaxMessageBytes = 1 << 20
	s, err := NewDurableSink(cfg, parser, a)
	if err != nil {
		t.Fatal(err)
	}
	event := parseEvent(t, "<13>Sep  7 12:30:00 host app[123]: evidence", "127.0.0.1:55123")
	accept := func(n int) error {
		event.Message = strings.Repeat("x", n)
		return s.Accept(context.Background(), event)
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
	path := "../../../../core/src/test/resources/typed-evidence/syslog-boundary-go-spool.json"
	if dir := os.Getenv("PLATFORM_TYPED_FIXTURE_EXPORT_DIR"); dir != "" {
		if err = os.WriteFile(filepath.Join(dir, "syslog-boundary-go-spool.json"), wire, 0600); err != nil {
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
