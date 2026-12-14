//go:build windows

package collector

import (
	"context"
	"math"
	"testing"
)

// TestWIN02_WindowsCPUUtilizationScenarios verifies the cancellation-free
// Windows CPU utilization formula (100 * float64(dt-di) / float64(dt)) across
// zero utilization, full utilization, fractional utilization, large 64-bit
// deltas, counter reset, and invalid intervals while preserving existing
// validity guards.
func TestWIN02_WindowsCPUUtilizationScenarios(t *testing.T) {
	runPair := func(p1, p2 cpuTimes) (float64, bool) {
		poll := 0
		c := newWindowsHostCollector("windows_cpu", windowsProviderFunc(func(context.Context, string, int) (windowsSnapshot, error) {
			poll++
			cur := p1
			if poll == 2 {
				cur = p2
			}
			return windowsSnapshot{logicalProcessors: 8, cpu: &cur}, nil
		}), 4)
		if _, err := c.Collect(context.Background()); err != nil {
			t.Fatalf("first poll failed: %v", err)
		}
		samples, err := c.Collect(context.Background())
		if err != nil {
			t.Fatalf("second poll failed: %v", err)
		}
		for _, s := range samples {
			if s.MetricKey == "system.cpu.utilization" {
				if math.IsNaN(s.Value) || math.IsInf(s.Value, 0) || s.Value < 0 || s.Value > 100 {
					t.Fatalf("invalid CPU utilization sample %v", s.Value)
				}
				return s.Value, true
			}
		}
		return 0, false
	}

	// 1. Fractional utilization matching TestWindowsCollectorEmitsSupportedHostScalars (di=80, dt=100 -> exact 20)
	if v, ok := runPair(cpuTimes{idle: 80, total: 100}, cpuTimes{idle: 160, total: 200}); !ok || v != 20 {
		t.Fatalf("fractional exact=20 check failed: ok=%v got=%v", ok, v)
	}
	// 2. General fractional utilization (1/3 active = 33.33333333333333%)
	if v, ok := runPair(cpuTimes{idle: 100, total: 200}, cpuTimes{idle: 300, total: 500}); !ok || math.Abs(v-(100.0*100.0/300.0)) > 1e-12 {
		t.Fatalf("fractional 1/3 check failed: ok=%v got=%.17g", ok, v)
	}
	// 3. Zero utilization (di == dt)
	if v, ok := runPair(cpuTimes{idle: 100, total: 200}, cpuTimes{idle: 200, total: 300}); !ok || v != 0 {
		t.Fatalf("zero utilization failed: ok=%v got=%v", ok, v)
	}
	// 4. Full utilization (di == 0)
	if v, ok := runPair(cpuTimes{idle: 100, total: 200}, cpuTimes{idle: 100, total: 300}); !ok || v != 100 {
		t.Fatalf("full utilization failed: ok=%v got=%v", ok, v)
	}
	// 5. Large 64-bit counter values above 2^53-1 with small interval delta
	const base uint64 = (1 << 62)
	if v, ok := runPair(cpuTimes{idle: base, total: base * 2}, cpuTimes{idle: base + 2500, total: base*2 + 10000}); !ok || math.Abs(v-75) > 1e-9 {
		t.Fatalf("large delta failed: ok=%v got=%v", ok, v)
	}
	// 6. Counter reset (total shrinks or idle shrinks) -> must NOT emit utilization
	if v, ok := runPair(cpuTimes{idle: 100, total: 500}, cpuTimes{idle: 50, total: 400}); ok {
		t.Fatalf("counter reset (total shrink) emitted sample: %v", v)
	}
	if v, ok := runPair(cpuTimes{idle: 100, total: 500}, cpuTimes{idle: 90, total: 600}); ok {
		t.Fatalf("counter reset (idle shrink) emitted sample: %v", v)
	}
	// 7. Invalid intervals (dt == 0 or di > dt) -> must NOT emit utilization
	if v, ok := runPair(cpuTimes{idle: 100, total: 200}, cpuTimes{idle: 100, total: 200}); ok {
		t.Fatalf("dt==0 emitted sample: %v", v)
	}
	if v, ok := runPair(cpuTimes{idle: 100, total: 200}, cpuTimes{idle: 250, total: 300}); ok {
		t.Fatalf("di>dt emitted sample: %v", v)
	}
}
