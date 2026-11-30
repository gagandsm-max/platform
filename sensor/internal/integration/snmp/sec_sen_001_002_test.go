package snmpintegration

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/protocol/snmp/counter"
	"platform/sensor/internal/scheduler"
)

// SEC-SEN-001: overlapping entity IDs across tenants must not share reboot /
// counter state (zero cross-scope contamination).
func TestSEC_SEN_001_CrossTenantEntityIsolation(t *testing.T) {
	ct := newCounterTracker(100)
	oid := ".1.3.6.1.2.1.1.3.0" // sysUpTime
	ctrOID := ".1.3.6.1.2.1.31.1.1.1.6.1"
	entity := "shared-entity-id"
	now := time.Unix(1_700_000_000, 0).UTC()

	mk := func(sysUp, ctr uint64, at time.Time) []observationWire {
		sys := sysUp
		c64 := fmt.Sprintf("%d", ctr)
		return []observationWire{
			{OID: oid, CollectedAt: at, Value: valueWire{Unsigned: &sys}, BERType: 66, BERTypeName: "TimeTicks"},
			{OID: ctrOID, CollectedAt: at, Value: valueWire{Counter64: &c64}, BERTypeName: "Counter64"},
		}
	}

	// Tenant A establishes baseline.
	ct.ProcessObservations("tenant-a", entity, mk(1000, 100, now))
	// Tenant B same entity ID — independent baseline (must not inherit A).
	ct.ProcessObservations("tenant-b", entity, mk(1000, 100, now))

	// Tenant A reboot: sysUpTime drops → ContinuityResetOrReboot for A only.
	ct.ProcessObservations("tenant-a", entity, mk(50, 200, now.Add(time.Minute)))
	// Tenant B continuous growth — must still derive a delta, not a reset
	// contaminated by A's reboot.
	ct.ProcessObservations("tenant-b", entity, mk(2000, 150, now.Add(time.Minute)))

	stats := ct.Stats()
	if stats.ResetsObserved < 1 {
		t.Fatalf("expected tenant-A reboot reset accounting, stats=%+v", stats)
	}
	if stats.DeltasDerived < 1 {
		t.Fatalf("expected tenant-B delta derivation after independent growth, stats=%+v", stats)
	}

	// Concurrent overlapping entity IDs must not panic or cross-contaminate.
	var wg sync.WaitGroup
	for i := 0; i < 32; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			tenant := fmt.Sprintf("tenant-%d", i%2)
			ct.ProcessObservations(tenant, entity, mk(uint64(3000+i), uint64(1000+i), now.Add(time.Duration(i)*time.Second)))
		}(i)
	}
	wg.Wait()
}

func TestSEC_SEN_001_IdentityRequiresTenant(t *testing.T) {
	id := counter.Identity{
		MetricOID:    ".1.3.6.1.2.1.31.1.1.1.6.1",
		SourceEntity: "entity-1",
		ContextID:    counter.DefaultContextID,
		Width:        counter.Width64,
	}
	if counter.IdentityComplete(id) {
		t.Fatal("Identity without TenantID must be incomplete (SEC-SEN-001)")
	}
	id.TenantID = "tenant-1"
	if !counter.IdentityComplete(id) {
		t.Fatal("Identity with TenantID must be complete")
	}
	other := id
	other.TenantID = "tenant-2"
	if counter.CompatibleIdentity(id, other) {
		t.Fatal("cross-tenant identities must not be compatible")
	}
}

// SEC-SEN-002: host:port, hostname/loopback and link-local forms must fail closed;
// RFC1918 customer targets remain permitted.
func TestSEC_SEN_002_TargetValidation(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sink)

	prohibited := []string{
		"127.0.0.1",
		"127.0.0.1:161",
		"localhost",
		"localhost:161",
		"::1",
		"[::1]:161",
		"169.254.169.254",
		"169.254.169.254:80",
		"0.0.0.0",
		"fe80::1",
		"[fe80::1]:161",
		// Alternate loopback / unspecified representations accepted by net.ParseIP.
		"0:0:0:0:0:0:0:1",
		"[0:0:0:0:0:0:0:1]:161",
		"::",
		"[::]:161",
	}
	for _, target := range prohibited {
		t.Run("prohibited-"+target, func(t *testing.T) {
			job := jobWithPayload(fmt.Sprintf(`{"target":%q}`, target))
			_, err := e.Execute(context.Background(), job)
			if err == nil {
				t.Fatalf("expected security violation for %q", target)
			}
			if CodeOf(err) != CodeSecurityViolation {
				t.Fatalf("target %q: want CodeSecurityViolation got %s (%v)", target, CodeOf(err), err)
			}
		})
	}

	permitted := []string{
		"192.168.1.1",
		"192.168.1.1:161",
		"10.0.0.1:1161",
		"172.16.0.1",
		"2001:db8::1",
		"[2001:db8::1]:161",
	}
	for _, target := range permitted {
		t.Run("permitted-"+target, func(t *testing.T) {
			job := jobWithPayload(fmt.Sprintf(`{"target":%q}`, target))
			if _, err := e.Execute(context.Background(), job); err != nil {
				t.Fatalf("permitted target %q rejected: %v", target, err)
			}
		})
	}

	// Explicit authorization still must not open link-local/metadata.
	auth := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sink)
	auth.cfg.AllowLoopbackTargets = true
	if _, err := auth.Execute(context.Background(), jobWithPayload(`{"target":"127.0.0.1:161"}`)); err != nil {
		t.Fatalf("explicitly authorized loopback rejected: %v", err)
	}
	if _, err := auth.Execute(context.Background(), jobWithPayload(`{"target":"169.254.169.254"}`)); err == nil {
		t.Fatal("link-local/metadata must remain prohibited even with AllowLoopbackTargets")
	}
}

// SEC-SEN-002 residual: hostname authorization must pin the dial target to an
// explicitly permitted resolved IP before invoking the protocol executor.
func TestSEC_SEN_002_HostnameDestinationPinnedBeforeDial(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	base := &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}
	exec := newTestExecutor(t, base, sink)
	exec.hostLookup = func(ctx context.Context, host string) ([]net.IP, error) {
		if host != "device.example.test" {
			t.Fatalf("unexpected lookup host %q", host)
		}
		return []net.IP{
			net.ParseIP("169.254.169.254"), // prohibited — must not be selected
			net.ParseIP("192.0.2.10"),
			net.ParseIP("192.0.2.20"),
		}, nil
	}

	job := jobWithPayload(`{"target":"device.example.test:161","community":"public"}`)
	if _, err := exec.Execute(context.Background(), job); err != nil {
		t.Fatalf("authorized hostname rejected: %v", err)
	}
	if base.calls != 1 {
		t.Fatalf("base calls=%d want 1", base.calls)
	}
	got := base.lastPayload()
	var wire struct {
		Target string `json:"target"`
	}
	if err := json.Unmarshal([]byte(got), &wire); err != nil {
		t.Fatal(err)
	}
	// Lexicographically first permitted among 192.0.2.10 / 192.0.2.20 is 192.0.2.10.
	if wire.Target != "192.0.2.10:161" {
		t.Fatalf("pinned target=%q want 192.0.2.10:161 (payload=%s)", wire.Target, got)
	}
	if strings.Contains(got, "device.example.test") {
		t.Fatalf("hostname must not reach base executor: %s", got)
	}
}

func TestSEC_SEN_002_DNSFailureAndWhollyProhibitedPreventExecution(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}

	t.Run("dns_failure", func(t *testing.T) {
		base := &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}
		exec := newTestExecutor(t, base, sink)
		exec.hostLookup = func(context.Context, string) ([]net.IP, error) {
			return nil, fmt.Errorf("fixture dns failure")
		}
		_, err := exec.Execute(context.Background(), jobWithPayload(`{"target":"missing.example.test"}`))
		if CodeOf(err) != CodeSecurityViolation || base.calls != 0 {
			t.Fatalf("dns failure: err=%v code=%s calls=%d", err, CodeOf(err), base.calls)
		}
	})

	t.Run("empty_resolution", func(t *testing.T) {
		base := &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}
		exec := newTestExecutor(t, base, sink)
		exec.hostLookup = func(context.Context, string) ([]net.IP, error) { return nil, nil }
		_, err := exec.Execute(context.Background(), jobWithPayload(`{"target":"empty.example.test"}`))
		if CodeOf(err) != CodeSecurityViolation || base.calls != 0 {
			t.Fatalf("empty resolution: err=%v code=%s calls=%d", err, CodeOf(err), base.calls)
		}
	})

	t.Run("wholly_prohibited", func(t *testing.T) {
		base := &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}
		exec := newTestExecutor(t, base, sink)
		exec.hostLookup = func(context.Context, string) ([]net.IP, error) {
			return []net.IP{net.ParseIP("127.0.0.1"), net.ParseIP("169.254.1.1")}, nil
		}
		_, err := exec.Execute(context.Background(), jobWithPayload(`{"target":"evil.example.test:161"}`))
		if CodeOf(err) != CodeSecurityViolation || base.calls != 0 {
			t.Fatalf("prohibited resolution: err=%v code=%s calls=%d", err, CodeOf(err), base.calls)
		}
	})
}

func TestSEC_SEN_001_SysUpTimesBoundedWithSeriesEviction(t *testing.T) {
	ct := newCounterTracker(3)
	now := time.Unix(1_700_000_000, 0).UTC()
	ctrOID := ".1.3.6.1.2.1.2.2.1.10.1"
	sysOID := ".1.3.6.1.2.1.1.3.0"

	for i := 0; i < 10; i++ {
		sys := uint64(1000 + i)
		ctr := uint64(10000 + i)
		c64 := fmt.Sprintf("%d", ctr)
		tenant := fmt.Sprintf("tenant-%d", i)
		entity := fmt.Sprintf("entity-%d", i)
		ct.ProcessObservations(tenant, entity, []observationWire{
			{OID: sysOID, CollectedAt: now.Add(time.Duration(i) * time.Second), Value: valueWire{Unsigned: &sys}, BERTypeName: "TimeTicks"},
			{OID: ctrOID, CollectedAt: now.Add(time.Duration(i) * time.Second), Value: valueWire{Counter64: &c64}, BERTypeName: "Counter64"},
		})
	}

	stats := ct.Stats()
	t.Logf("EVICTION_STATS=%+v", stats)
	if stats.TrackedSeries != 3 {
		t.Fatalf("TrackedSeries=%d want 3", stats.TrackedSeries)
	}
	if stats.LastAccessEntries != 3 {
		t.Fatalf("LastAccessEntries=%d want 3", stats.LastAccessEntries)
	}
	if stats.ContinuityScopes > 3 {
		t.Fatalf("ContinuityScopes=%d want <=3 (sysUpTimes must be bounded)", stats.ContinuityScopes)
	}
	if stats.Evictions < 7 {
		t.Fatalf("Evictions=%d want >=7", stats.Evictions)
	}

	// Surviving scopes: re-admit after eviction must not fabricate a continuous delta
	// from a lost baseline (ContinuityUnknown → no fabricated rate/delta continuity).
	before := ct.Stats()
	sys := uint64(5000)
	c64 := "99999"
	ct.ProcessObservations("tenant-new", "entity-new", []observationWire{
		{OID: sysOID, CollectedAt: now.Add(time.Hour), Value: valueWire{Unsigned: &sys}, BERTypeName: "TimeTicks"},
		{OID: ctrOID, CollectedAt: now.Add(time.Hour), Value: valueWire{Counter64: &c64}, BERTypeName: "Counter64"},
	})
	sys2 := uint64(5100)
	c642 := "100000"
	ct.ProcessObservations("tenant-new", "entity-new", []observationWire{
		{OID: sysOID, CollectedAt: now.Add(time.Hour + time.Minute), Value: valueWire{Unsigned: &sys2}, BERTypeName: "TimeTicks"},
		{OID: ctrOID, CollectedAt: now.Add(time.Hour + time.Minute), Value: valueWire{Counter64: &c642}, BERTypeName: "Counter64"},
	})
	after := ct.Stats()
	if after.DeltasDerived < before.DeltasDerived+1 {
		t.Fatalf("surviving/re-admitted series should derive delta once continuity is established in-tracker; before=%+v after=%+v", before, after)
	}
	if after.ContinuityScopes > 3 || after.TrackedSeries > 3 {
		t.Fatalf("bounds violated after re-admission: %+v", after)
	}
}
