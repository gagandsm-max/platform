//go:build linux

package collector

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"math"
	"os"
	"runtime"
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

func TestNativeNetworkCollectReportsMalformedEligibleRows(t *testing.T) {
	const source = "" +
		"Inter-| Receive | Transmit\n" +
		" face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed\n" +
		" eth0: 101 2 3 4 0 0 0 0 201 5 6 7 0 0 0 0\n" +
		" ethbad: 1 malformed 0 0 0 0 0 0 1 1 0 0 0 0 0 0\n" +
		" ethoverflow: 18446744073709551616 1 0 0 0 0 0 0 1 1 0 0 0 0 0 0\n"
	samples := collectNativeNetworkFixture(t, source)
	assertInvalidRowsQuality(t, samples, "system.network.collection.invalid_rows", 2)
	assertNativeCounterSamples(t, samples, map[string]uint64{
		"system.network.rx.bytes":   101,
		"system.network.tx.bytes":   201,
		"system.network.rx.packets": 2,
		"system.network.tx.packets": 5,
		"system.network.rx.errors":  3,
		"system.network.tx.errors":  6,
		"system.network.rx.dropped": 4,
		"system.network.tx.dropped": 7,
	}, "interface", "eth0")
	assertNoCounterForInterface(t, samples, "ethbad")
	assertNoCounterForInterface(t, samples, "ethoverflow")
}

func TestNativeNetworkCollectAllInvalidAndNoApplicableAreDistinct(t *testing.T) {
	allInvalid := collectNativeNetworkFixture(t, "ethbad: invalid 1 0 0 0 0 0 0 1 1 0 0 0 0 0 0\n")
	assertInvalidRowsQuality(t, allInvalid, "system.network.collection.invalid_rows", 1)
	assertNoNetworkCounters(t, allInvalid)

	noApplicable := collectNativeNetworkFixture(t, "Inter-| Receive | Transmit\n face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed\nlo: 1 1 0 0 0 0 0 0 1 1 0 0 0 0 0 0\n")
	if len(noApplicable) != 0 {
		t.Fatalf("header-only/excluded-only input must remain a legitimate empty collection, got %+v", noApplicable)
	}
}

func TestNativeDiskCollectReportsMalformedEligibleRows(t *testing.T) {
	const source = "" +
		"8 0 sda 1 0 2 3 4 0 5 6 0 7 8\n" +
		"8 1 sdb invalid 0 1 1 1 0 1 1 0 1 1\n" +
		"8 2 sdc 1 0 18446744073709551616 1 1 0 1 1 0 1 1\n" +
		"7 0 loop0 1 0 2 3 4 0 5 6 0 7 8\n"
	samples := collectNativeDiskFixture(t, source)
	assertInvalidRowsQuality(t, samples, "system.disk.collection.invalid_rows", 2)
	assertNativeCounterSamples(t, samples, map[string]uint64{
		"system.disk.read.operations":  1,
		"system.disk.read.bytes":       1024,
		"system.disk.write.operations": 4,
		"system.disk.read.time":        3,
		"system.disk.write.time":       6,
		"system.disk.io.time":          7,
		"system.disk.io.weighted_time": 8,
		"system.disk.write.bytes":      2560,
	}, "device", "sda")
	assertNoDiskCounters(t, samples, "sdb")
	assertNoDiskCounters(t, samples, "sdc")
}

func TestNativeDiskCollectAllInvalidAndNoApplicableAreDistinct(t *testing.T) {
	allInvalid := collectNativeDiskFixture(t, "8 0 sda invalid 0 1 1 1 0 1 1 0 1 1\n")
	assertInvalidRowsQuality(t, allInvalid, "system.disk.collection.invalid_rows", 1)
	assertNoDiskCounters(t, allInvalid, "sda")

	noApplicable := collectNativeDiskFixture(t, "7 0 loop0 1 0 2 3 4 0 5 6 0 7 8\n")
	if len(noApplicable) != 0 {
		t.Fatalf("excluded-only input must remain a legitimate empty collection, got %+v", noApplicable)
	}
}

func TestNativeNetworkCollectPreservesHeaderNamedInterfaces(t *testing.T) {
	const source = "" +
		"Inter-| Receive | Transmit\n" +
		" face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed\n" +
		" face0: 11 12 13 14 0 0 0 0 21 22 23 24 0 0 0 0\n" +
		" Inter-x: 31 32 33 34 0 0 0 0 41 42 43 44 0 0 0 0\n" +
		" eth0: 51 52 53 54 0 0 0 0 61 62 63 64 0 0 0 0\n"
	samples := collectNativeNetworkFixture(t, source)
	for _, item := range []struct {
		iface string
		rx    uint64
		tx    uint64
	}{{"face0", 11, 21}, {"Inter-x", 31, 41}, {"eth0", 51, 61}} {
		assertInterfaceCounterSamples(t, samples, item.iface, map[string]uint64{
			"system.network.rx.bytes": item.rx,
			"system.network.tx.bytes": item.tx,
		})
	}
}

func TestNativeDiskCollectSectorByteBoundary(t *testing.T) {
	const maxSectors = "36028797018963967" // floor(MaxUint64/512)
	const nextSectors = "36028797018963968"
	samples := collectNativeDiskFixture(t, ""+
		"8 0 boundary "+"1 0 "+maxSectors+" 1 1 0 1 1 0 1 1\n"+
		"8 1 overflow 1 0 "+nextSectors+" 1 1 0 1 1 0 1 1\n")
	assertDeviceCounterSamples(t, samples, "boundary", map[string]uint64{
		"system.disk.read.operations":  1,
		"system.disk.read.bytes":       18446744073709551104,
		"system.disk.read.time":        1,
		"system.disk.write.operations": 1,
		"system.disk.write.bytes":      512,
		"system.disk.write.time":       1,
		"system.disk.io.time":          1,
		"system.disk.io.weighted_time": 1,
	})
	overflowSeen := false
	for _, sample := range samples {
		if sample.Labels["device"] == "overflow" && sample.MetricKey == "system.disk.read.bytes" {
			t.Fatalf("unrepresentable sector count emitted wrapped bytes: %+v", sample)
		}
		if sample.Labels["device"] == "overflow" && sample.MetricKey == "system.disk.counter_overflow" {
			overflowSeen = true
			if sample.Value != 1 {
				t.Fatalf("overflow accounting=%+v, want one rejected derived field", sample)
			}
		}
	}
	if !overflowSeen {
		t.Fatalf("next sector value after MaxUint64/512 must emit bounded overflow evidence: %+v", samples)
	}
}

func TestNativeLiveCounter64ProductionConstructors(t *testing.T) {
	if os.Getenv("PLATFORM_RUN_NATIVE_COUNTER64_LIVE") != "1" {
		t.Skip("live /proc source observation runs only when explicitly enabled")
	}
	ident := &identity.AgentIdentity{AgentID: "agent-live-counter64", TenantID: "tenant-live-counter64", HostID: "host-live-counter64"}
	for _, item := range []struct {
		name      string
		collector HostCollector
		source    string
	}{{"net", NewNetCollector(), "/proc/net/dev"}, {"diskio", NewDiskIOCollector(), "/proc/diskstats"}} {
		samples, err := item.collector.Collect(context.Background())
		if err != nil {
			t.Fatalf("production %s Collect from %s: %v", item.name, item.source, err)
		}
		count := 0
		for _, sample := range samples {
			if sample.Counter64 == nil {
				continue
			}
			count++
			observation, err := telemetry.Normalize(ident, item.name, time.Now(), sample)
			if err != nil {
				t.Fatalf("Normalize %s sample %+v: %v", item.name, sample, err)
			}
			wire, err := json.Marshal(observation)
			if err != nil {
				t.Fatalf("marshal %s observation: %v", item.name, err)
			}
			var fields map[string]json.RawMessage
			if err := json.Unmarshal(wire, &fields); err != nil {
				t.Fatalf("decode %s observation: %v", item.name, err)
			}
			var got string
			want := strconv.FormatUint(*sample.Counter64, 10)
			if err := json.Unmarshal(fields["counterValue"], &got); err != nil || got != want {
				t.Fatalf("%s source=%s metric=%s wire counter=%q err=%v want=%s", item.name, item.source, sample.MetricKey, got, err, want)
			}
		}
		if count == 0 {
			t.Fatalf("production %s Collect from %s emitted no Counter64 samples", item.name, item.source)
		}
		t.Logf("live_source_verified os=%s/%s source=%s counter64_samples=%d", runtime.GOOS, runtime.GOARCH, item.source, count)
	}
}

func collectNativeNetworkFixture(t *testing.T, source string) []telemetry.Sample {
	t.Helper()
	c := NewNetCollector()
	c.openNetDev = func() (io.ReadCloser, error) { return io.NopCloser(strings.NewReader(source)), nil }
	c.operstateReader = func(string) string { return "up" }
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatalf("production NetCollector.Collect: %v", err)
	}
	return samples
}

func collectNativeDiskFixture(t *testing.T, source string) []telemetry.Sample {
	t.Helper()
	c := NewDiskIOCollector()
	c.openDiskstats = func() (io.ReadCloser, error) { return io.NopCloser(strings.NewReader(source)), nil }
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatalf("production DiskIOCollector.Collect: %v", err)
	}
	return samples
}

func assertInvalidRowsQuality(t *testing.T, samples []telemetry.Sample, key string, want float64) {
	t.Helper()
	found := 0
	for _, sample := range samples {
		if sample.MetricKey == key {
			found++
			if sample.Value != want || sample.Unit != "count" || sample.Counter64 != nil || len(sample.Labels) != 1 || sample.Labels["quality"] != "PARTIAL" {
				t.Fatalf("invalid-row quality sample=%+v want count=%v, quality=PARTIAL", sample, want)
			}
			ident := &identity.AgentIdentity{TenantID: "tenant-quality", AgentID: "agent-quality", HostID: "host-quality"}
			if _, err := telemetry.Normalize(ident, "collector-quality", time.Unix(1, 0), sample); err != nil {
				t.Fatalf("Normalize invalid-row quality evidence: %v", err)
			}
		}
	}
	if found != 1 {
		t.Fatalf("bounded invalid-row quality sample count=%d want=1 for %q in %+v", found, key, samples)
	}
}

func assertNoCounterForInterface(t *testing.T, samples []telemetry.Sample, iface string) {
	t.Helper()
	for _, sample := range samples {
		if sample.Labels["interface"] == iface && strings.HasPrefix(sample.MetricKey, "system.network.") {
			t.Fatalf("invalid interface row fabricated a metric: %+v", sample)
		}
	}
}

func assertInterfaceCounterSamples(t *testing.T, samples []telemetry.Sample, iface string, want map[string]uint64) {
	t.Helper()
	for key, expected := range want {
		found := false
		for _, sample := range samples {
			if sample.MetricKey != key || sample.Labels["interface"] != iface {
				continue
			}
			if sample.Counter64 == nil || *sample.Counter64 != expected || sample.Value != 0 {
				t.Fatalf("interface=%s metric=%s sample=%+v want exact Counter64=%d", iface, key, sample, expected)
			}
			found = true
		}
		if !found {
			t.Fatalf("missing metric=%s for interface=%s; samples=%+v", key, iface, samples)
		}
	}
}

func assertDeviceCounterSamples(t *testing.T, samples []telemetry.Sample, device string, want map[string]uint64) {
	t.Helper()
	for key, expected := range want {
		found := false
		for _, sample := range samples {
			if sample.MetricKey != key || sample.Labels["device"] != device {
				continue
			}
			if sample.Counter64 == nil || *sample.Counter64 != expected || sample.Value != 0 {
				t.Fatalf("device=%s metric=%s sample=%+v want exact Counter64=%d", device, key, sample, expected)
			}
			found = true
		}
		if !found {
			t.Fatalf("missing metric=%s for device=%s; samples=%+v", key, device, samples)
		}
	}
}

func assertNoNetworkCounters(t *testing.T, samples []telemetry.Sample) {
	t.Helper()
	for _, sample := range samples {
		if strings.HasPrefix(sample.MetricKey, "system.network.rx.") || strings.HasPrefix(sample.MetricKey, "system.network.tx.") {
			t.Fatalf("invalid-only source fabricated a network counter: %+v", sample)
		}
	}
}

func assertNoDiskCounters(t *testing.T, samples []telemetry.Sample, device string) {
	t.Helper()
	for _, sample := range samples {
		if sample.Labels["device"] == device && strings.HasPrefix(sample.MetricKey, "system.disk.") {
			t.Fatalf("invalid disk row fabricated a metric: %+v", sample)
		}
	}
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
