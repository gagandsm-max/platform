package counter

import (
	"testing"
	"time"
)

// Frozen POC workbook POC-SNM-14: all four invalid intervals yield no rate
// and an explicit reason; the 30-second control yields the hand-computed rate.
func TestPocSNM14TimeDeltaQualification(t *testing.T) {
	previous := Sample{Identity: Identity{TenantID: "synthetic-tenant", SourceEntity: "D01", MetricOID: "1.3.6.1.2.1.31.1.1.1.6.1", ContextID: DefaultContextID, Width: Width64}, Value: 1000, ObservedAt: time.Unix(1000, 0).UTC()}
	cases := []struct {
		name     string
		interval time.Duration
		value    uint64
		valid    bool
	}{
		{"zero", 0, 31000, false},
		{"negative", -time.Second, 31000, false},
		{"below_one_second", 999 * time.Millisecond, 31000, false},
		{"duplicate_timestamp", 0, 1000, false},
		{"normal_30_seconds", 30 * time.Second, 31000, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			current := previous
			current.Value = tc.value
			current.ObservedAt = previous.ObservedAt.Add(tc.interval)
			result := Derive(previous, current, ContinuityContinuous)
			if result.PreviousRaw != previous.Value || result.CurrentRaw != current.Value {
				t.Fatal("raw observations changed")
			}
			if tc.valid {
				if result.Quality != QualityValid || result.RatePerSecond == nil || *result.RatePerSecond != 1000 {
					t.Fatalf("30 s control: got %+v; expected rate 1000", result)
				}
				return
			}
			if result.RatePerSecond != nil {
				t.Fatalf("invalid interval %s produced rate %v", tc.interval, *result.RatePerSecond)
			}
			if result.Quality == QualityValid || result.Reason == "" {
				t.Fatalf("missing invalid-time qualification: %+v", result)
			}
		})
	}
}

func TestPocSNM14OneSecondBoundaryAllowsRate(t *testing.T) {
	previous := sample(baseIdentity(Width64), 1000, time.Unix(1000, 0).UTC())
	current := sample(previous.Identity, 2000, previous.ObservedAt.Add(time.Second))
	result := Derive(previous, current, ContinuityContinuous)
	if result.Quality != QualityValid || result.RatePerSecond == nil || *result.RatePerSecond != 1000 {
		t.Fatalf("one-second boundary must admit rate 1000: %+v", result)
	}
}
