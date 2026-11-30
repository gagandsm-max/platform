//go:build linux

package collector

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"math"
	"strconv"
	"strings"
	"testing"
	"time"

	"platform/agent/common/identity"
	"platform/agent/common/queue"
	"platform/agent/common/telemetry"
)

func TestNativeNetworkCounter64SamplesRemainExactOnWire(t *testing.T) {
	const maxUint64 = "18446744073709551615"
	collector := NewNetCollector()
	collector.openNetDev = func() (io.ReadCloser, error) {
		return io.NopCloser(strings.NewReader("" +
			"Inter-| Receive | Transmit\n" +
			" face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed\n" +
			"  eth-c64: 9007199254740993 9007199254740992 9007199254740991 1 0 0 0 0 " + maxUint64 + " 4294967295 0 3 0 0 0 0\n" +
			"  eth-bad: 18446744073709551616 1 0 0 0 0 0 0 1 1 0 0 0 0 0 0\n")), nil
	}
	collector.operstateReader = func(string) string { return "up" }
	samples, err := collector.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]uint64{
		"system.network.rx.bytes":   9007199254740993,
		"system.network.rx.packets": 9007199254740992,
		"system.network.rx.errors":  9007199254740991,
		"system.network.rx.dropped": 1,
		"system.network.tx.bytes":   math.MaxUint64,
		"system.network.tx.packets": 4294967295,
		"system.network.tx.errors":  0,
		"system.network.tx.dropped": 3,
	}
	assertNativeCounterSamples(t, samples, want, "interface", "eth-c64")
}

func TestNativeBlockCounter64SamplesRemainExactOnWire(t *testing.T) {
	const maxUint64 = "18446744073709551615"
	collector := NewDiskIOCollector()
	collector.openDiskstats = func() (io.ReadCloser, error) {
		return io.NopCloser(strings.NewReader("" +
			"8 0 nvme-c64 " + maxUint64 + " 0 17592186044417 9007199254740993 4294967295 0 3 0 2 " + maxUint64 + " 9007199254740992\n" +
			"8 1 nvme-bad 18446744073709551616 0 1 1 1 0 1 1 0 1 1\n")), nil
	}
	samples, err := collector.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]uint64{
		"system.disk.read.operations":  math.MaxUint64,
		"system.disk.read.bytes":       9007199254741504,
		"system.disk.read.time":        9007199254740993,
		"system.disk.write.operations": 4294967295,
		"system.disk.write.bytes":      1536,
		"system.disk.write.time":       0,
		"system.disk.io.time":          math.MaxUint64,
		"system.disk.io.weighted_time": 9007199254740992,
	}
	assertNativeCounterSamples(t, samples, want, "device", "nvme-c64")
	for _, sample := range samples {
		if sample.MetricKey == "system.disk.io.in_progress" {
			if sample.Counter64 != nil || sample.Value != 2 {
				t.Fatalf("in-progress gauge lost numeric scalar compatibility: %+v", sample)
			}
			assertNativeScalarWire(t, sample, "device", "nvme-c64")
			return
		}
	}
	t.Fatal("expected in-progress gauge sample")
}

func assertNativeCounterSamples(t *testing.T, samples []telemetry.Sample, want map[string]uint64, labelKey, labelValue string) {
	t.Helper()
	ident := &identity.AgentIdentity{AgentID: "agent-native-counter64", TenantID: "tenant-native-counter64", HostID: "host-native-counter64"}
	seen := make(map[string]bool, len(samples))
	observations := make([]telemetry.Observation, 0, len(want))
	for _, sample := range samples {
		exact, ok := want[sample.MetricKey]
		if !ok {
			if sample.Counter64 != nil {
				t.Fatalf("unexpected Counter64 sample: %+v", sample)
			}
			continue // unrelated scalar gauges, such as interface state, stay numeric.
		}
		if seen[sample.MetricKey] {
			t.Fatalf("duplicate counter sample: %+v", sample)
		}
		seen[sample.MetricKey] = true
		if sample.Counter64 == nil || *sample.Counter64 != exact || sample.Value != 0 {
			t.Fatalf("%s exact=%v value=%v want Counter64=%d", sample.MetricKey, sample.Counter64, sample.Value, exact)
		}
		if sample.Labels[labelKey] != labelValue {
			t.Fatalf("%s dimensions=%v, want %s=%s", sample.MetricKey, sample.Labels, labelKey, labelValue)
		}
		observation, err := telemetry.Normalize(ident, "native-counter64", time.Unix(1, 0), sample)
		if err != nil {
			t.Fatalf("Normalize(%s): %v", sample.MetricKey, err)
		}
		wire, err := json.Marshal(observation)
		if err != nil {
			t.Fatalf("Marshal(%s): %v", sample.MetricKey, err)
		}
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(wire, &fields); err != nil {
			t.Fatalf("Unmarshal(%s): %v", sample.MetricKey, err)
		}
		var got string
		if err := json.Unmarshal(fields["counterValue"], &got); err != nil || got != strconv.FormatUint(exact, 10) {
			t.Fatalf("%s wire counterValue=%q err=%v want=%d wire=%s", sample.MetricKey, got, err, exact, wire)
		}
		if _, hasValue := fields["value"]; hasValue {
			t.Fatalf("%s Counter64 wire contains numeric value: %s", sample.MetricKey, wire)
		}
		observations = append(observations, observation)
	}
	if len(seen) != len(want) {
		t.Fatalf("Counter64 samples seen=%d want=%d; wanted=%v", len(seen), len(want), want)
	}
	batch := telemetry.CollectionBatch{SchemaVersion: telemetry.SchemaVersion, TenantID: ident.TenantID, AgentID: ident.AgentID, HostID: ident.HostID, Observations: observations}
	payload, err := json.Marshal(batch)
	if err != nil {
		t.Fatalf("marshal native Counter64 batch: %v", err)
	}
	dir := t.TempDir()
	stored, err := queue.NewDurableQueue(dir, 10, 1<<20, 1<<18)
	if err != nil {
		t.Fatalf("open durable queue: %v", err)
	}
	if _, err := stored.Enqueue(payload); err != nil {
		t.Fatalf("durably admit native Counter64 batch: %v", err)
	}
	reopened, err := queue.NewDurableQueue(dir, 10, 1<<20, 1<<18)
	if err != nil {
		t.Fatalf("reopen native Counter64 queue: %v", err)
	}
	records, err := reopened.ReadBatch(10, 1<<20)
	if err != nil || len(records) != 1 || !bytes.Equal(records[0].Payload, payload) {
		t.Fatalf("reopened exact queue payload records=%d err=%v", len(records), err)
	}
	if reopened.Stats().ActiveCount != 1 {
		t.Fatalf("unacknowledged native Counter64 record was lost: %+v", reopened.Stats())
	}
}

func assertNativeScalarWire(t *testing.T, sample telemetry.Sample, labelKey, labelValue string) {
	t.Helper()
	if sample.Counter64 != nil || sample.Labels[labelKey] != labelValue {
		t.Fatalf("scalar compatibility sample changed: %+v", sample)
	}
	ident := &identity.AgentIdentity{AgentID: "agent-native-counter64", TenantID: "tenant-native-counter64", HostID: "host-native-counter64"}
	observation, err := telemetry.Normalize(ident, "native-counter64", time.Unix(1, 0), sample)
	if err != nil {
		t.Fatalf("Normalize scalar: %v", err)
	}
	wire, err := json.Marshal(observation)
	if err != nil {
		t.Fatalf("Marshal scalar: %v", err)
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(wire, &fields); err != nil {
		t.Fatalf("Unmarshal scalar: %v", err)
	}
	if string(fields["value"]) != "2" || fields["counterValue"] != nil || fields["observationKind"] != nil {
		t.Fatalf("ordinary scalar wire shape changed: %s", wire)
	}
}

func TestNativeLinuxCounterCollectorsReportMissingSources(t *testing.T) {
	net := NewNetCollector()
	net.openNetDev = func() (io.ReadCloser, error) { return nil, errors.New("missing netdev fixture") }
	if _, err := net.Collect(context.Background()); err == nil {
		t.Fatal("network collector concealed missing source")
	}
	disk := NewDiskIOCollector()
	disk.openDiskstats = func() (io.ReadCloser, error) { return nil, errors.New("missing diskstats fixture") }
	if _, err := disk.Collect(context.Background()); err == nil {
		t.Fatal("disk collector concealed missing source")
	}
}
