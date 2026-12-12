//go:build windows

package collector

import (
	"context"
	"errors"
	"fmt"
	"math"
	"strings"
	"testing"
	"time"
	"unicode/utf16"
	"unsafe"

	"golang.org/x/sys/windows"
)

type windowsProviderFunc func(context.Context, string, int) (windowsSnapshot, error)

func (f windowsProviderFunc) read(ctx context.Context, source string, limit int) (windowsSnapshot, error) {
	return f(ctx, source, limit)
}

func TestWindowsDefaultRegistryUsesRealBoundedCollector(t *testing.T) {
	collectors := NewDefaultCollectors(0)
	if len(collectors) != 5 {
		t.Fatalf("default collector count=%d want 5", len(collectors))
	}
	want := []string{"windows_cpu", "windows_memory", "windows_volumes", "windows_network", "windows_os"}
	for i, name := range want {
		if collectors[i].Name() != name {
			t.Fatalf("collector[%d]=%q want %q", i, collectors[i].Name(), name)
		}
	}
	if len(collectors) > MaxRegisteredCollectors {
		t.Fatalf("collector count=%d exceeds registry bound %d", len(collectors), MaxRegisteredCollectors)
	}
	seen := map[string]bool{}
	for _, c := range collectors {
		if seen[c.Name()] {
			t.Fatalf("duplicate collector name %q", c.Name())
		}
		seen[c.Name()] = true
	}
	if got := NewDefaultCollectors(1000); len(got) != len(collectors) {
		t.Fatalf("unbounded maxFilesystems changed collector count: %d", len(got))
	}
}

func TestMIBIfRow2LayoutMatchesWindowsABI(t *testing.T) {
	if unsafe.Sizeof(uintptr(0)) != 8 {
		t.Skip("ABI assertion currently targets Windows amd64")
	}
	if got := unsafe.Sizeof(mibIfRow2{}); got != 1352 {
		t.Fatalf("MIB_IF_ROW2 size=%d want 1352", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.inOctets); got != 1208 {
		t.Fatalf("MIB_IF_ROW2 InOctets offset=%d want 1208", got)
	}
}

func TestWindowsCollectorEmitsSupportedHostScalars(t *testing.T) {
	up := float64(42)
	call := 0
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		call++
		cpu := cpuTimes{idle: 80, total: 100}
		if call > 1 {
			cpu = cpuTimes{idle: 160, total: 200}
		}
		return windowsSnapshot{
			uptimeSeconds: &up, logicalProcessors: 8, cpu: &cpu,
			memory:     &memoryFacts{total: 1000, available: 250, commitLimit: 2000, commitAvailable: 500},
			volumes:    []volumeFacts{{mount: "C:\\", total: 1000, available: 250}},
			interfaces: []interfaceFacts{{id: "guid-ethernet", name: "Ethernet", rxBytes: 12, txBytes: 34}},
		}, nil
	}), 4)
	first, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if len(first) == 0 {
		t.Fatal("first collection emitted no evidence")
	}
	second, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]float64{}
	for _, s := range second {
		got[s.MetricKey] = s.Value
	}
	for k, want := range map[string]float64{"system.uptime": 42, "system.cpu.count": 8, "system.cpu.utilization": 20, "system.memory.total": 1000, "system.memory.used": 750, "system.windows.memory.commit_limit": 2000, "system.filesystem.total": 1000} {
		if got[k] != want {
			t.Errorf("%s=%v want %v", k, got[k], want)
		}
	}
	var sawRX bool
	for _, sample := range second {
		if sample.MetricKey == "system.network.rx.bytes" {
			sawRX = true
			if sample.Counter64 == nil || *sample.Counter64 != 12 || sample.Value != 0 {
				t.Fatalf("network RX must remain exact Counter64: %+v", sample)
			}
		}
	}
	if !sawRX {
		t.Fatal("network RX evidence missing")
	}
	if _, ok := got["system.filesystem.inodes.total"]; ok {
		t.Fatal("Windows inode count must not be represented as Linux inode evidence")
	}
}

func TestWindowsCollectorCounterResetAndWrapDoNotCreateFalseUtilization(t *testing.T) {
	max := ^uint64(0)
	values := []cpuTimes{{idle: 10, total: 20}, {idle: 15, total: 30}, {idle: 2, total: 4}, {idle: 3, total: 5}, {idle: max - 4, total: max - 2}, {idle: 2, total: 3}, {idle: 3, total: 4}}
	i := 0
	c := newWindowsHostCollector("windows_cpu", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		v := values[i]
		i++
		return windowsSnapshot{logicalProcessors: 4, cpu: &v}, nil
	}), 1)
	for n, want := range []bool{false, true, false, true, true, false, true} {
		samples, err := c.Collect(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		found := false
		for _, s := range samples {
			if s.MetricKey == "system.cpu.utilization" {
				found = true
				if math.IsNaN(s.Value) || math.IsInf(s.Value, 0) {
					t.Fatalf("invalid CPU value %v", s.Value)
				}
			}
		}
		if found != want {
			t.Fatalf("sample %d utilization=%v want %v", n, found, want)
		}
	}
}

func TestWindowsCollectorBoundsAndDeduplicatesSources(t *testing.T) {
	up := float64(1)
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{uptimeSeconds: &up,
			volumes:    []volumeFacts{{mount: "c:\\", total: 100, available: 20}, {mount: "C:\\", total: 200, available: 10}, {mount: "D:\\", total: 50, available: 5}},
			interfaces: []interfaceFacts{{id: "guid-a", name: "NIC", rxBytes: 1}, {id: "guid-b", name: "nic", rxBytes: 2}, {id: "guid-c", name: "Other", rxBytes: 3}},
		}, nil
	}), 1)
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	vols, nics := map[string]bool{}, map[string]bool{}
	for _, s := range samples {
		if s.MetricKey == "system.filesystem.total" {
			vols[s.Labels["mount"]] = true
		}
		if s.MetricKey == "system.network.rx.bytes" {
			nics[s.Labels["interface"]] = true
		}
	}
	if len(vols) != 1 || len(nics) != 3 {
		t.Fatalf("volume/interface bounds failed: %v %v", vols, nics)
	}
	if len(dedupeVolumes([]volumeFacts{{mount: "D:\\"}, {mount: "d:\\"}}, 8)) != 1 {
		t.Fatal("duplicate Windows volumes survived normalization")
	}
}

// This unit assertion covers the local Collect return only. The generic
// scheduler drops these samples on error; end-to-end partial-source recovery
// remains a scoped blocker requiring an existing contract or scheduler scope.
func TestWindowsCollectorReturnsPartialSnapshotWithProviderError(t *testing.T) {
	resetWindowsBackoff()
	defer resetWindowsBackoff()
	up := float64(5)
	providerErr := errors.New("WINDOWS_VOLUME_UNAVAILABLE: C: access denied")
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{uptimeSeconds: &up}, providerErr
	}), 2)
	samples, err := c.Collect(context.Background())
	if !errors.Is(err, providerErr) {
		t.Fatalf("error=%v want provider error", err)
	}
	if len(samples) != 1 || samples[0].MetricKey != "system.uptime" {
		t.Fatalf("partial evidence=%+v", samples)
	}
	if samples[0].Value == 0 {
		t.Fatal("missing source was converted to a false zero")
	}
	for _, sample := range samples {
		if strings.HasPrefix(sample.MetricKey, "system.filesystem.") {
			t.Fatalf("inaccessible volume emitted false data: %+v", sample)
		}
	}
}

func TestWindowsCollectorMissingNICDoesNotEmitFalseZero(t *testing.T) {
	up := float64(5)
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{uptimeSeconds: &up}, nil
	}), 2)
	samples, err := c.Collect(context.Background())
	if err != nil && !strings.Contains(err.Error(), "NO_EVIDENCE") {
		t.Fatal(err)
	}
	for _, sample := range samples {
		if strings.HasPrefix(sample.MetricKey, "system.network.") {
			t.Fatalf("missing NIC emitted %s=%v", sample.MetricKey, sample.Value)
		}
	}
}

func TestWindowsCollectorFailuresAreIsolatedBySource(t *testing.T) {
	provider := windowsProviderFunc(func(_ context.Context, source string, _ int) (windowsSnapshot, error) {
		switch source {
		case "windows_volumes":
			return windowsSnapshot{volumes: []volumeFacts{{mount: "C:\\", total: 100, available: 25}}}, errors.New("volume denied")
		case "windows_memory":
			return windowsSnapshot{memory: &memoryFacts{total: 100, available: 40}}, nil
		case "windows_network":
			return windowsSnapshot{interfaces: []interfaceFacts{{id: "guid-a", name: "Ethernet", rxBytes: 9}}}, nil
		default:
			return windowsSnapshot{}, nil
		}
	})
	volumes := newWindowsHostCollector("windows_volumes", provider, 8)
	if samples, err := volumes.Collect(context.Background()); err == nil || len(samples) == 0 {
		t.Fatalf("volume error evidence not surfaced: samples=%v err=%v", samples, err)
	}
	for _, source := range []string{"windows_memory", "windows_network"} {
		samples, err := newWindowsHostCollector(source, provider, 8).Collect(context.Background())
		if err != nil || len(samples) == 0 {
			t.Fatalf("source %s suppressed by volume error: samples=%v err=%v", source, samples, err)
		}
	}
}

func TestWindowsNICIdentitySurvivesAliasCollisionTruncationAndRename(t *testing.T) {
	long := strings.Repeat("x", 140)
	rows := []interfaceFacts{{id: "luid-1", name: long, rxBytes: 1}, {id: "luid-2", name: long + "a", rxBytes: 2}, {id: "luid-1", name: "Renamed", rxBytes: 3}}
	got := boundedInterfaces(rows)
	if len(got) != 2 {
		t.Fatalf("NIC identity collisions produced %d rows: %+v", len(got), got)
	}
	if got[0].id == got[1].id || got[0].name == got[1].name {
		t.Fatalf("distinct NICs conflated: %+v", got)
	}
	if got[0].name != "Renamed" {
		t.Fatalf("same stable interface identity did not replace renamed alias: %+v", got)
	}
}

func TestWindowsZeroGUIDInterfacesUseDistinctLUIDIdentity(t *testing.T) {
	zero := windows.GUID{}
	rows := []interfaceFacts{
		{id: windowsInterfaceID(zero, 0x101), name: "Ethernet One", rxBytes: 11},
		{id: windowsInterfaceID(zero, 0x202), name: "Ethernet Two", rxBytes: 22},
	}
	got := boundedInterfaces(rows)
	if len(got) != 2 || got[0].id == got[1].id {
		t.Fatalf("zero-GUID interfaces collapsed: %+v", got)
	}
	if got[0].id != "luid-0000000000000101" || got[1].id != "luid-0000000000000202" {
		t.Fatalf("unexpected zero-GUID fallback identity: %+v", got)
	}
}

func TestWindowsVolumeMountPathParsesAllMultiSZItems(t *testing.T) {
	encode := func(items ...string) []uint16 {
		var out []uint16
		for _, item := range items {
			out = append(out, utf16.Encode([]rune(item))...)
			out = append(out, 0)
		}
		return append(out, 0)
	}
	got, err := parseVolumeMountPaths(encode("C:\\", "C:\\mount\\alpha\\", "C:\\mount\\beta\\"))
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 3 || got[0] != "C:\\" || got[1] != "C:\\mount\\alpha\\" || got[2] != "C:\\mount\\beta\\" {
		t.Fatalf("MULTI_SZ paths=%q", got)
	}
	empty, err := parseVolumeMountPaths([]uint16{0, 0})
	if err != nil || len(empty) != 0 {
		t.Fatalf("empty MULTI_SZ paths=%q err=%v", empty, err)
	}
}

func TestWindowsProviderPanicIsContainedAndReleasesAdmission(t *testing.T) {
	resetWindowsBackoff()
	defer resetWindowsBackoff()
	calls := 0
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		calls++
		if calls == 1 {
			panic("deterministic provider panic")
		}
		return windowsSnapshot{uptimeSeconds: ptrFloat64(7)}, nil
	}), 1)
	if _, err := c.Collect(context.Background()); err == nil || !strings.Contains(err.Error(), "WINDOWS_SOURCE_PANIC") {
		t.Fatalf("provider panic was not converted to a source error: %v", err)
	}
	if got := len(windowsSourceGates["windows_test"]); got != 0 {
		t.Fatalf("source gate leaked after panic: len=%d", got)
	}
	if got := len(windowsOrphanBudget); got != 0 {
		t.Fatalf("global orphan budget leaked after panic: len=%d", got)
	}
	resetWindowsBackoff()
	samples, err := c.Collect(context.Background())
	if err != nil || len(samples) != 1 || samples[0].Value != 7 {
		t.Fatalf("source did not recover after contained panic: samples=%v err=%v", samples, err)
	}
}

func TestMissingWindowsVolumeProcedureIsTypedAndDoesNotLeakAdmission(t *testing.T) {
	original := findVolumeProcedure
	t.Cleanup(func() { findVolumeProcedure = original })
	findVolumeProcedure = func(p *windows.LazyProc) error {
		if p == procGetDiskFreeSpaceEx {
			return errors.New("procedure not found")
		}
		return nil
	}
	_, err := readFixedVolumes(context.Background(), 1)
	var sourceErr *volumeSourceError
	if !errors.As(err, &sourceErr) || sourceErr.procedure != procGetDiskFreeSpaceEx.Name || !strings.Contains(err.Error(), "WINDOWS_VOLUME_API_UNAVAILABLE") {
		t.Fatalf("missing procedure did not produce typed volume-source error: %T %v", err, err)
	}
	if got := len(volumeCallGate); got != 0 {
		t.Fatalf("missing procedure leaked volume gate: len=%d", got)
	}
	// Reaching this assertion proves the unavailable API did not terminate the
	// test process. Also prove another source collection remains usable.
	restore := findVolumeProcedure
	findVolumeProcedure = original
	t.Cleanup(func() { findVolumeProcedure = restore })
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{uptimeSeconds: ptrFloat64(9)}, nil
	}), 1)
	samples, collectErr := c.Collect(context.Background())
	if collectErr != nil || len(samples) != 1 || samples[0].Value != 9 {
		t.Fatalf("subsequent collection failed after volume API error: samples=%v err=%v", samples, collectErr)
	}
}

func TestWindowsImmediateRepeatedCollectionDoesNotReportStaleBusy(t *testing.T) {
	resetWindowsBackoff()
	defer resetWindowsBackoff()
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{uptimeSeconds: ptrFloat64(1)}, nil
	}), 1)
	for i := 0; i < 100; i++ {
		if samples, err := c.Collect(context.Background()); err != nil || len(samples) != 1 {
			t.Fatalf("collection %d failed after immediate prior completion: samples=%v err=%v", i, samples, err)
		}
	}
}

func ptrFloat64(v float64) *float64 { return &v }

func TestWindowsZeroSizeVolumeHasNoUtilization(t *testing.T) {
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{volumes: []volumeFacts{{mount: "empty", total: 0, available: 0}}}, nil
	}), 1)
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, sample := range samples {
		if sample.MetricKey == "system.filesystem.utilization" {
			t.Fatalf("unmeasurable utilization emitted: %+v", sample)
		}
	}
}

func TestWindowsSourceTimeoutIsBoundedAndDoesNotBlockOtherSources(t *testing.T) {
	resetWindowsBackoff()
	defer resetWindowsBackoff()
	old := windowsSourceTimeout
	windowsSourceTimeout = 20 * time.Millisecond
	defer func() { windowsSourceTimeout = old }()
	started, release, finished := make(chan struct{}), make(chan struct{}), make(chan struct{})
	releaseProvider := func() {
		select {
		case <-release:
		default:
			close(release)
		}
	}
	t.Cleanup(releaseProvider)
	blocked := newWindowsHostCollector("windows_os", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		close(started)
		<-release // deliberately ignores context like a stuck native API
		close(finished)
		return windowsSnapshot{}, nil
	}), 1)
	startedResult := make(chan error, 1)
	go func() { _, err := blocked.Collect(context.Background()); startedResult <- err }()
	waitWindowsTestSignal(t, started, "blocked provider start")
	if err := waitWindowsTestError(t, startedResult, "blocked source timeout"); err == nil || !strings.Contains(err.Error(), "WINDOWS_SOURCE_TIMEOUT") {
		t.Fatalf("blocked source error=%v", err)
	}
	fast := newWindowsHostCollector("windows_memory", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{memory: &memoryFacts{total: 100, available: 50}}, nil
	}), 1)
	samples, err := fast.Collect(context.Background())
	if err != nil || len(samples) == 0 {
		t.Fatalf("independent memory source stalled: samples=%v err=%v", samples, err)
	}
	releaseProvider()
	waitWindowsTestSignal(t, finished, "blocked provider completion")
	waitWindowsTestAdmissionDrain(t, "windows_os")
}

func TestWindowsGlobalOrphanBudgetBoundsHungProviders(t *testing.T) {
	resetWindowsBackoff()
	defer resetWindowsBackoff()
	old := windowsSourceTimeout
	windowsSourceTimeout = 15 * time.Millisecond
	defer func() { windowsSourceTimeout = old }()
	var releases []chan struct{}
	var started []chan struct{}
	var finished []chan struct{}
	var results []chan error
	released := make([]bool, 0, windowsMaxOrphanedSources)
	releaseAll := func() {
		for i, release := range releases {
			if !released[i] {
				close(release)
				released[i] = true
			}
		}
	}
	t.Cleanup(releaseAll)
	for _, source := range []string{"windows_os", "windows_cpu", "windows_network", "windows_volumes", "windows_memory"} {
		release, ready, done := make(chan struct{}), make(chan struct{}), make(chan struct{})
		releases = append(releases, release)
		released = append(released, false)
		started = append(started, ready)
		finished = append(finished, done)
		result := make(chan error, 1)
		results = append(results, result)
		c := newWindowsHostCollector(source, windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
			close(ready)
			<-release
			close(done)
			return windowsSnapshot{}, nil
		}), 1)
		go func() { _, err := c.Collect(context.Background()); result <- err }()
	}
	for _, ready := range started {
		waitWindowsTestSignal(t, ready, "hung provider start")
	}
	for _, result := range results {
		if err := waitWindowsTestError(t, result, "hung source timeout"); err == nil || !strings.Contains(err.Error(), "WINDOWS_SOURCE_TIMEOUT") {
			t.Fatalf("hung source did not time out: %v", err)
		}
	}
	blocked := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{memory: &memoryFacts{total: 100, available: 50}}, nil
	}), 1)
	if _, err := blocked.Collect(context.Background()); err == nil || !strings.Contains(err.Error(), "WINDOWS_GLOBAL_HUNG_CALL_BUDGET_EXHAUSTED") {
		t.Fatalf("global orphan budget did not fail closed: %v", err)
	}
	releaseAll()
	for _, done := range finished {
		waitWindowsTestSignal(t, done, "hung provider completion")
	}
	waitWindowsTestAdmissionDrain(t, "windows_os", "windows_cpu", "windows_network", "windows_volumes", "windows_memory")
}

func waitWindowsTestAdmissionDrain(t *testing.T, sources ...string) {
	t.Helper()
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	deadline := time.NewTimer(2 * time.Second)
	defer deadline.Stop()
	for {
		allReleased := len(windowsOrphanBudget) == 0
		for _, source := range sources {
			if len(windowsSourceGates[source]) != 0 {
				allReleased = false
			}
		}
		if allReleased {
			return
		}
		select {
		case <-ticker.C:
		case <-deadline.C:
			t.Fatalf("Windows admission did not drain: sources=%v budget=%d", sources, len(windowsOrphanBudget))
		}
	}
}

func waitWindowsTestSignal(t *testing.T, signal <-chan struct{}, what string) {
	t.Helper()
	timer := time.NewTimer(2 * time.Second)
	defer timer.Stop()
	select {
	case <-signal:
	case <-timer.C:
		t.Fatalf("timed out waiting for %s", what)
	}
}

func waitWindowsTestError(t *testing.T, result <-chan error, what string) error {
	t.Helper()
	timer := time.NewTimer(2 * time.Second)
	defer timer.Stop()
	select {
	case err := <-result:
		return err
	case <-timer.C:
		t.Fatalf("timed out waiting for %s", what)
		return nil
	}
}

func resetWindowsBackoff() {
	windowsBackoffMu.Lock()
	windowsBackoff = map[string]struct {
		until    time.Time
		failures uint8
	}{}
	windowsBackoffMu.Unlock()
}

func TestWindowsVolumeLimitReportsIncompleteCoverage(t *testing.T) {
	c := newWindowsHostCollector("windows_test", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{volumeTruncated: true, volumes: []volumeFacts{{mount: "C:\\", total: 100, available: 40}}}, nil
	}), 1)
	samples, err := c.Collect(context.Background())
	if err == nil || !strings.Contains(err.Error(), "WINDOWS_VOLUME_COVERAGE_TRUNCATED") {
		t.Fatalf("coverage cap hidden: samples=%v err=%v", samples, err)
	}
}

func TestWindowsCollectorHonorsCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	started := make(chan struct{})
	c := newWindowsHostCollector("windows_os", windowsProviderFunc(func(ctx context.Context, _ string, _ int) (windowsSnapshot, error) {
		close(started)
		<-ctx.Done()
		return windowsSnapshot{}, ctx.Err()
	}), 1)
	finished := make(chan error, 1)
	go func() { _, err := c.Collect(ctx); finished <- err }()
	<-started
	cancel()
	if err := <-finished; !errors.Is(err, context.Canceled) {
		t.Fatalf("error=%v want context canceled", err)
	}
	ctx2, cancel2 := context.WithDeadline(context.Background(), time.Now().Add(-time.Second))
	defer cancel2()
	if _, err := c.Collect(ctx2); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("error=%v want deadline", err)
	}
}

func TestWindowsCollectorDoesNotClaimWholeHostCPUAbove64Processors(t *testing.T) {
	up := float64(10)
	cpu := cpuTimes{idle: 20, total: 50}
	c := newWindowsHostCollector("windows_cpu", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
		return windowsSnapshot{uptimeSeconds: &up, logicalProcessors: 128, cpu: &cpu}, nil
	}), 2)
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range samples {
		if s.MetricKey == "system.cpu.utilization" {
			t.Fatal("group-local API was presented as whole-host CPU")
		}
	}
}

func encodeUTF16Fixed257(s string) [257]uint16 {
	var out [257]uint16
	encoded := utf16.Encode([]rune(s))
	copy(out[:len(out)-1], encoded)
	return out
}

type syntheticMIBTable4100 struct {
	entries uint32
	rows    [4100]mibIfRow2
}

type syntheticMIBTable320 struct {
	entries uint32
	rows    [320]mibIfRow2
}

func newSyntheticMIBIfTable2(rows []mibIfRow2, declaredEntries uint32) (*mibIfTable2, func()) {
	if len(rows) <= 320 {
		buf := &syntheticMIBTable320{entries: declaredEntries}
		copy(buf.rows[:], rows)
		return (*mibIfTable2)(unsafe.Pointer(buf)), func() { _ = buf }
	}
	buf := &syntheticMIBTable4100{entries: declaredEntries}
	copy(buf.rows[:], rows)
	return (*mibIfTable2)(unsafe.Pointer(buf)), func() { _ = buf }
}

func withSyntheticIfTable2(t *testing.T, table *mibIfTable2, getErr error) (*int, **mibIfTable2) {
	t.Helper()
	origGet := getWindowsIfTable2
	origFree := freeWindowsMibTable
	freeCalls := 0
	var freedPtr *mibIfTable2
	getWindowsIfTable2 = func() (*mibIfTable2, error) {
		return table, getErr
	}
	freeWindowsMibTable = func(ptr *mibIfTable2) {
		freeCalls++
		freedPtr = ptr
	}
	t.Cleanup(func() {
		getWindowsIfTable2 = origGet
		freeWindowsMibTable = origFree
	})
	return &freeCalls, &freedPtr
}

func TestWIN03B_MIBIfRow2AndFilterInterfaceABIStructure(t *testing.T) {
	if windows.IF_TYPE_SOFTWARE_LOOPBACK != 24 {
		t.Fatalf("IF_TYPE_SOFTWARE_LOOPBACK=%d want 24", windows.IF_TYPE_SOFTWARE_LOOPBACK)
	}
	if windows.IF_TYPE_ETHERNET_CSMACD != 6 {
		t.Fatalf("IF_TYPE_ETHERNET_CSMACD=%d want 6", windows.IF_TYPE_ETHERNET_CSMACD)
	}
	if unsafe.Sizeof(uintptr(0)) != 8 {
		t.Skip("layout assertion targets 64-bit Windows (amd64)")
	}
	if got := unsafe.Sizeof(mibIfRow2{}); got != 1352 {
		t.Fatalf("MIB_IF_ROW2 size=%d want 1352", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.luid); got != 0 {
		t.Fatalf("InterfaceLuid offset=%d want 0", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.index); got != 8 {
		t.Fatalf("InterfaceIndex offset=%d want 8", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.guid); got != 12 {
		t.Fatalf("InterfaceGuid offset=%d want 12", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.alias); got != 28 {
		t.Fatalf("Alias offset=%d want 28", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.description); got != 542 {
		t.Fatalf("Description offset=%d want 542", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.physicalAddressLength); got != 1056 {
		t.Fatalf("PhysicalAddressLength offset=%d want 1056", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.mtu); got != 1124 {
		t.Fatalf("Mtu offset=%d want 1124", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.ifType); got != 1128 {
		t.Fatalf("Type offset=%d want 1128", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.flags); got != 1152 {
		t.Fatalf("InterfaceAndOperStatusFlags offset=%d want 1152", got)
	}
	if got := unsafe.Sizeof(mibIfRow2{}.flags); got != 1 {
		t.Fatalf("InterfaceAndOperStatusFlags packed bitfield byte size=%d want 1", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.operStatus); got != 1156 {
		t.Fatalf("OperStatus offset=%d want 1156", got)
	}
	if got := unsafe.Offsetof(mibIfRow2{}.inOctets); got != 1208 {
		t.Fatalf("InOctets offset=%d want 1208", got)
	}
	if got := unsafe.Offsetof(mibIfTable2{}.rows); got != 8 {
		t.Fatalf("MIB_IF_TABLE2 Table offset=%d want 8", got)
	}
	if got := unsafe.Offsetof(syntheticMIBTable320{}.rows); got != unsafe.Offsetof(mibIfTable2{}.rows) {
		t.Fatalf("synthetic table rows offset mismatch: %d vs %d", got, unsafe.Offsetof(mibIfTable2{}.rows))
	}

	// Authoritative netioapi.h bitfield order (MSVC x64 LSB-first):
	// bit 0 HardwareInterface, bit 1 FilterInterface, bit 2 ConnectorPresent, ..., bit 7 EndPointInterface.
	for bit := 0; bit < 8; bit++ {
		flag := uint8(1 << bit)
		got := shouldCollectWindowsInterface(windows.IF_TYPE_ETHERNET_CSMACD, flag)
		want := bit != 1
		if got != want {
			t.Fatalf("bit %d (0x%02x) eligible=%v want %v", bit, flag, got, want)
		}
	}
}

func TestWIN03B_NativeClassificationLocalizationVendorAndAliasIndependence(t *testing.T) {
	physGUID := [16]byte{0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x01}
	vethGUID := [16]byte{0x21, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x02}
	bridgeGUID := [16]byte{0x31, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x03}
	vpnGUID := [16]byte{0x41, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x04}
	wifiGUID := [16]byte{0x51, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x05}
	localizedGUID := [16]byte{0x61, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x06}

	rows := []mibIfRow2{
		// Excluded purely via documented native fields: loopback (24) and FilterInterface (bit 1).
		{
			luid:        0x1001,
			alias:       encodeUTF16Fixed257("Loopback Pseudo-Interface 1"),
			description: encodeUTF16Fixed257("Software Loopback Interface 1"),
			ifType:      windows.IF_TYPE_SOFTWARE_LOOPBACK,
			inOctets:    100,
		},
		{
			luid:        0x1002,
			alias:       encodeUTF16Fixed257("Ethernet"), // harmless alias must not prevent native FilterInterface exclusion
			description: encodeUTF16Fixed257("Lokalisierter Paketfilter-Treiber-0000"),
			ifType:      windows.IF_TYPE_ETHERNET_CSMACD,
			flags:       0x04 | mibIfFlagFilterInterface,
			inOctets:    200,
		},
		{
			luid:        0x1003,
			description: encodeUTF16Fixed257("ThirdParty NDIS LightWeight Filter Module"),
			ifType:      windows.IF_TYPE_IEEE80211,
			flags:       mibIfFlagFilterInterface,
		},
		// Eligible adapters with FilterInterface=0, including former English marker substrings and localized/vendor descriptions.
		{
			luid:        0x2001,
			guid:        physGUID,
			alias:       encodeUTF16Fixed257("Ethernet-WFP-Alias-Rename"),
			description: encodeUTF16Fixed257("ACME WFP Native MAC Layer LightWeight Filter Emulation NIC"),
			ifType:      windows.IF_TYPE_ETHERNET_CSMACD,
			flags:       0x05, // HardwareInterface | ConnectorPresent
			inOctets:    4096,
			outOctets:   8192,
		},
		{
			luid:        0x2002,
			guid:        vethGUID,
			alias:       encodeUTF16Fixed257("vEthernet (Default Switch)"),
			description: encodeUTF16Fixed257("Hyper-V Virtual Ethernet Adapter"),
			ifType:      windows.IF_TYPE_ETHERNET_CSMACD,
			flags:       0x84, // ConnectorPresent | EndPointInterface (virtual adapter)
			inOctets:    1024,
			outOctets:   2048,
		},
		{
			luid:        0x2003,
			guid:        bridgeGUID,
			alias:       encodeUTF16Fixed257("br0"),
			description: encodeUTF16Fixed257("QoS Packet Scheduler Aware Multiplexor Bridge"),
			ifType:      windows.IF_TYPE_ETHERNET_CSMACD,
			flags:       0x04,
			inOctets:    512,
			outOctets:   256,
		},
		{
			luid:        0x2004,
			guid:        vpnGUID,
			alias:       encodeUTF16Fixed257("wg0"),
			description: encodeUTF16Fixed257("Custom VPN Npcap Packet Driver Interop Tunnel"),
			ifType:      windows.IF_TYPE_TUNNEL,
			flags:       0x84,
			inOctets:    128,
			outOctets:   64,
		},
		{
			luid:        0x2005,
			guid:        wifiGUID,
			alias:       encodeUTF16Fixed257("WLAN"),
			description: encodeUTF16Fixed257("Lokalisierter Native WiFi Filter Kompatibler Adapter"),
			ifType:      windows.IF_TYPE_IEEE80211,
			flags:       0x85,
			inOctets:    64,
			outOctets:   32,
		},
		{
			luid:        0x2006,
			guid:        localizedGUID,
			description: encodeUTF16Fixed257("Réseau Virtuel WiFi Filter Pont"),
			ifType:      windows.IF_TYPE_OTHER,
			flags:       0x00,
			inOctets:    32,
			outOctets:   16,
		},
		{
			luid:        0x2007,
			description: encodeUTF16Fixed257("Vendor WFP 802.3 MAC Layer LightWeight Filter Virtual Switch"),
			ifType:      windows.IF_TYPE_PPP,
			flags:       0x00,
			inOctets:    16,
			outOctets:   8,
		},
	}

	table, keep := newSyntheticMIBIfTable2(rows, uint32(len(rows)))
	defer keep()
	freeCalls, freedPtr := withSyntheticIfTable2(t, table, nil)

	got, truncated, err := readInterfaceTable()
	if err != nil {
		t.Fatalf("readInterfaceTable failed: %v", err)
	}
	if truncated {
		t.Fatalf("unexpected truncation for %d rows", len(rows))
	}
	if *freeCalls != 1 || *freedPtr != table {
		t.Fatalf("native table release mismatch: calls=%d ptr=%p want=%p", *freeCalls, *freedPtr, table)
	}

	want := map[string]string{
		"Ethernet-WFP-Alias-Rename":       "{44332211-6655-8877-99aa-bbccddeeff01}",
		"vEthernet (Default Switch)":      "{44332221-6655-8877-99aa-bbccddeeff02}",
		"br0":                             "{44332231-6655-8877-99aa-bbccddeeff03}",
		"wg0":                             "{44332241-6655-8877-99aa-bbccddeeff04}",
		"WLAN":                            "{44332251-6655-8877-99aa-bbccddeeff05}",
		"Réseau Virtuel WiFi Filter Pont": "{44332261-6655-8877-99aa-bbccddeeff06}",
		"Vendor WFP 802.3 MAC Layer LightWeight Filter Virtual Switch": "luid-0000000000002007",
	}
	if len(got) != len(want) {
		t.Fatalf("eligible count=%d want %d: %+v", len(got), len(want), got)
	}
	for _, iface := range got {
		wantID, ok := want[iface.name]
		if !ok || iface.id != wantID {
			t.Fatalf("unexpected interface result %+v (want %v)", iface, want)
		}
	}

	// Alias change with identical native classification must not alter eligibility or ID.
	if !shouldCollectWindowsInterface(windows.IF_TYPE_ETHERNET_CSMACD, 0x05) {
		t.Fatal("eligible Ethernet flagged false")
	}

	// Collect() emits exact preserved interface and device labels.
	resetWindowsBackoff()
	defer resetWindowsBackoff()
	c := newWindowsHostCollector("windows_network", nativeWindowsProvider{}, 2)
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatalf("Collect failed: %v", err)
	}
	var sawEthernetRX bool
	for _, s := range samples {
		if s.MetricKey == "system.network.rx.bytes" && s.Labels["interface"] == "Ethernet-WFP-Alias-Rename" {
			if s.Labels["device"] != "{44332211-6655-8877-99aa-bbccddeeff01}" {
				t.Fatalf("unexpected device label: %+v", s.Labels)
			}
			sawEthernetRX = true
		}
	}
	if !sawEthernetRX {
		t.Fatal("expected system.network.rx.bytes sample with preserved interface and device labels")
	}
}

func TestWIN03B_BoundedEnumerationAndTruthfulCoverage(t *testing.T) {
	t.Run("filter_heavy_above_256_raw_rows_completely_scanned_not_truncated", func(t *testing.T) {
		rows := make([]mibIfRow2, 300)
		for i := 0; i < 260; i++ {
			rows[i] = mibIfRow2{
				luid:   uint64(0x1000 + i),
				alias:  encodeUTF16Fixed257(fmt.Sprintf("Filter-%03d", i)),
				ifType: windows.IF_TYPE_ETHERNET_CSMACD,
				flags:  mibIfFlagFilterInterface,
			}
		}
		for i := 0; i < 40; i++ {
			rows[260+i] = mibIfRow2{
				luid:     uint64(0x2000 + i),
				alias:    encodeUTF16Fixed257(fmt.Sprintf("NIC-%02d", i)),
				ifType:   windows.IF_TYPE_ETHERNET_CSMACD,
				flags:    0x05,
				inOctets: uint64(100 + i),
			}
		}
		table, keep := newSyntheticMIBIfTable2(rows, uint32(len(rows)))
		defer keep()
		freeCalls, _ := withSyntheticIfTable2(t, table, nil)

		got, truncated, err := readInterfaceTable()
		if err != nil || truncated || len(got) != 40 || *freeCalls != 1 {
			t.Fatalf("got=%d truncated=%v err=%v freeCalls=%d", len(got), truncated, err, *freeCalls)
		}
	})

	t.Run("exact_256_unique_plus_excluded_duplicates_and_unusable_not_truncated", func(t *testing.T) {
		rows := make([]mibIfRow2, 0, 270)
		// Interleaved excluded loopback, filter, and blank-name rows must not consume budget.
		rows = append(rows,
			mibIfRow2{luid: 1, alias: encodeUTF16Fixed257("Loopback"), ifType: windows.IF_TYPE_SOFTWARE_LOOPBACK},
			mibIfRow2{luid: 2, alias: encodeUTF16Fixed257("Filter"), ifType: windows.IF_TYPE_ETHERNET_CSMACD, flags: mibIfFlagFilterInterface},
			mibIfRow2{luid: 3, ifType: windows.IF_TYPE_ETHERNET_CSMACD, flags: 0x05}, // blank name unusable
		)
		for i := 0; i < maxWindowsInterfaces; i++ {
			rows = append(rows, mibIfRow2{
				luid:     uint64(0x3000 + i),
				alias:    encodeUTF16Fixed257(fmt.Sprintf("Adapter-%03d", i)),
				ifType:   windows.IF_TYPE_ETHERNET_CSMACD,
				flags:    0x04,
				inOctets: uint64(i),
			})
		}
		// Trailing duplicate of an existing ID and another excluded filter after 256th eligible adapter.
		rows = append(rows,
			mibIfRow2{luid: 0x3000, alias: encodeUTF16Fixed257("Adapter-000-Renamed"), ifType: windows.IF_TYPE_ETHERNET_CSMACD, flags: 0x04, inOctets: 999},
			mibIfRow2{luid: 0x9999, alias: encodeUTF16Fixed257("Trailing-Filter"), ifType: windows.IF_TYPE_ETHERNET_CSMACD, flags: mibIfFlagFilterInterface},
			mibIfRow2{luid: 0x999a, ifType: windows.IF_TYPE_ETHERNET_CSMACD, flags: 0x04}, // blank trailing name
		)
		table, keep := newSyntheticMIBIfTable2(rows, uint32(len(rows)))
		defer keep()
		freeCalls, _ := withSyntheticIfTable2(t, table, nil)

		got, truncated, err := readInterfaceTable()
		if err != nil || truncated || len(got) != maxWindowsInterfaces || *freeCalls != 1 {
			t.Fatalf("boundary 256 mismatch: len=%d truncated=%v err=%v free=%d", len(got), truncated, err, *freeCalls)
		}
		if got[0].id != "luid-0000000000003000" || got[0].name != "Adapter-000-Renamed" || got[0].rxBytes != 999 {
			t.Fatalf("duplicate identity update failed at boundary: %+v", got[0])
		}
	})

	t.Run("257_unique_eligible_interfaces_reports_output_truncated", func(t *testing.T) {
		rows := make([]mibIfRow2, maxWindowsInterfaces+1)
		for i := range rows {
			rows[i] = mibIfRow2{
				luid:   uint64(0x4000 + i),
				alias:  encodeUTF16Fixed257(fmt.Sprintf("Adapter-%03d", i)),
				ifType: windows.IF_TYPE_ETHERNET_CSMACD,
				flags:  0x04,
			}
		}
		table, keep := newSyntheticMIBIfTable2(rows, uint32(len(rows)))
		defer keep()
		freeCalls, _ := withSyntheticIfTable2(t, table, nil)

		got, truncated, err := readInterfaceTable()
		if err != nil || !truncated || len(got) != maxWindowsInterfaces || *freeCalls != 1 {
			t.Fatalf("expected truncated=true at 257 unique rows: len=%d truncated=%v err=%v free=%d", len(got), truncated, err, *freeCalls)
		}
	})

	t.Run("raw_scan_ceiling_reached_with_zero_eligible_still_reports_incomplete_coverage", func(t *testing.T) {
		rows := make([]mibIfRow2, maxWindowsInterfaceScanRows+2)
		for i := range rows {
			rows[i] = mibIfRow2{
				luid:   uint64(0x5000 + i),
				alias:  encodeUTF16Fixed257(fmt.Sprintf("Excluded-%04d", i)),
				ifType: windows.IF_TYPE_SOFTWARE_LOOPBACK,
			}
		}
		// Declare entries > uint32(maxWindowsInterfaceScanRows) (also covers high bit uint32 safety).
		table, keep := newSyntheticMIBIfTable2(rows, uint32(maxWindowsInterfaceScanRows+2))
		defer keep()
		freeCalls, _ := withSyntheticIfTable2(t, table, nil)

		got, truncated, err := readInterfaceTable()
		if err != nil || !truncated || len(got) != 0 || *freeCalls != 1 {
			t.Fatalf("expected raw-scan truncation with 0 eligible rows: len=%d truncated=%v err=%v free=%d", len(got), truncated, err, *freeCalls)
		}

		resetWindowsBackoff()
		defer resetWindowsBackoff()
		c := newWindowsHostCollector("windows_network", nativeWindowsProvider{}, 2)
		samples, cerr := c.Collect(context.Background())
		if cerr == nil || !strings.Contains(cerr.Error(), "WINDOWS_INTERFACE_COVERAGE_TRUNCATED") {
			t.Fatalf("incomplete raw scan reported as complete empty evidence: samples=%v err=%v", samples, cerr)
		}
	})

	t.Run("high_uint32_entries_safely_clamped_without_negative_int_conversion", func(t *testing.T) {
		rows := make([]mibIfRow2, maxWindowsInterfaceScanRows+2)
		for i := range rows {
			rows[i] = mibIfRow2{
				luid:   uint64(0x6000 + i),
				alias:  encodeUTF16Fixed257("NIC"),
				ifType: windows.IF_TYPE_ETHERNET_CSMACD,
				flags:  mibIfFlagFilterInterface,
			}
		}
		rows[maxWindowsInterfaceScanRows-1] = mibIfRow2{
			luid:     0xdeadbeef,
			alias:    encodeUTF16Fixed257("LastScannedNIC"),
			ifType:   windows.IF_TYPE_ETHERNET_CSMACD,
			flags:    0x04,
			inOctets: 77,
		}
		table, keep := newSyntheticMIBIfTable2(rows, 0x80000001)
		defer keep()
		freeCalls, _ := withSyntheticIfTable2(t, table, nil)

		got, truncated, err := readInterfaceTable()
		if err != nil || !truncated || len(got) != 1 || got[0].name != "LastScannedNIC" || *freeCalls != 1 {
			t.Fatalf("high uint32 clamp failed: got=%+v truncated=%v err=%v free=%d", got, truncated, err, *freeCalls)
		}
	})

	t.Run("failure_and_empty_paths_release_only_allocated_tables", func(t *testing.T) {
		freeCalls, _ := withSyntheticIfTable2(t, nil, errors.New("GetIfTable2 failed"))
		if _, _, err := readInterfaceTable(); err == nil || *freeCalls != 0 {
			t.Fatalf("error path unexpected freeCalls=%d err=%v", *freeCalls, err)
		}
		freeCalls, _ = withSyntheticIfTable2(t, nil, nil)
		if _, _, err := readInterfaceTable(); err == nil || !strings.Contains(err.Error(), "empty interface table") || *freeCalls != 0 {
			t.Fatalf("nil table path unexpected freeCalls=%d err=%v", *freeCalls, err)
		}
		emptyTable, keep := newSyntheticMIBIfTable2(nil, 0)
		defer keep()
		freeCalls, freedPtr := withSyntheticIfTable2(t, emptyTable, nil)
		got, truncated, err := readInterfaceTable()
		if err != nil || truncated || len(got) != 0 || *freeCalls != 1 || *freedPtr != emptyTable {
			t.Fatalf("zero-entry table release failed: got=%v truncated=%v err=%v free=%d", got, truncated, err, *freeCalls)
		}
	})
}
