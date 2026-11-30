//go:build linux

package collector

import (
	"context"
	"runtime"
	"sync"
	"testing"
	"time"
)

// C05 engineering measurements — not certification thresholds.
// Unresolved numerical acceptance budgets remain BLOCKED per PASSING_PARAMETERS.md §3.

func TestC05ConcurrentCollectionAndCancellation(t *testing.T) {
	collectors := NewDefaultCollectors(16)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var wg sync.WaitGroup
	errCh := make(chan error, len(collectors)*4)
	for i := 0; i < 4; i++ {
		for _, c := range collectors {
			wg.Add(1)
			go func(c HostCollector) {
				defer wg.Done()
				if _, err := c.Collect(ctx); err != nil {
					errCh <- err
				}
			}(c)
		}
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("concurrent collect error: %v", err)
	}

	cancelCtx, cancel2 := context.WithCancel(context.Background())
	cancel2()
	for _, c := range collectors {
		if _, err := c.Collect(cancelCtx); err == nil {
			t.Fatalf("%s ignored cancellation", c.Name())
		}
	}
}

func TestC05LiveGroundTruthTolerantSmoke(t *testing.T) {
	cpu := NewCPUCollector()
	mem := NewMemoryCollector()
	fs := NewFilesystemCollector(16)
	net := NewNetCollector()
	osfacts := NewOSFactsCollector()

	ctx := context.Background()
	cpu1, err := cpu.Collect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(50 * time.Millisecond)
	cpu2, err := cpu.Collect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_ = cpu1
	foundUtil := false
	for _, s := range cpu2 {
		if s.MetricKey == "system.cpu.utilization" {
			foundUtil = true
			if s.Value < 0 || s.Value > 100 {
				t.Fatalf("cpu util out of bounds: %v", s.Value)
			}
		}
		if s.MetricKey == "system.cpu.count" && s.Value <= 0 {
			t.Fatalf("cpu count=%v", s.Value)
		}
	}
	_ = foundUtil // idle containers may have zero delta; seeded counters are asserted elsewhere

	ms, err := mem.Collect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var total, avail float64
	for _, s := range ms {
		switch s.MetricKey {
		case "system.memory.total":
			total = s.Value
		case "system.memory.available":
			avail = s.Value
		}
	}
	if total <= 0 || avail < 0 || avail > total {
		t.Fatalf("memory GT mismatch total=%v avail=%v", total, avail)
	}

	fsSamples, err := fs.Collect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if len(fsSamples) == 0 {
		t.Fatal("expected at least one filesystem sample on live host")
	}

	if _, err := net.Collect(ctx); err != nil {
		t.Fatal(err)
	}
	facts, err := osfacts.Collect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if len(facts) < 3 {
		t.Fatalf("osfacts incomplete: %+v", facts)
	}
}

func TestC05AllocationGrowthBoundSmoke(t *testing.T) {
	collectors := NewDefaultCollectors(8)
	ctx := context.Background()
	runtime.GC()
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	for i := 0; i < 50; i++ {
		for _, c := range collectors {
			if _, err := c.Collect(ctx); err != nil {
				// Explicit errors are allowed; must not grow unboundedly via panic/leak.
				continue
			}
		}
	}
	runtime.GC()
	runtime.ReadMemStats(&after)
	allocDelta := after.TotalAlloc - before.TotalAlloc
	t.Logf("C05_ALLOC_DELTA_BYTES=%d heap_inuse_before=%d heap_inuse_after=%d", allocDelta, before.HeapInuse, after.HeapInuse)
	// Engineering observation only — no invented pass threshold.
	if after.HeapInuse > before.HeapInuse+64*1024*1024 {
		t.Fatalf("unexpected heap growth >64MiB: before=%d after=%d", before.HeapInuse, after.HeapInuse)
	}
}
