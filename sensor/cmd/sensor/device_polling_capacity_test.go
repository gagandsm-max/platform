package main

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/scheduler"
)

type capacityExecutor struct {
	mu    sync.Mutex
	runs  map[scheduler.AssignmentKey]int
	block chan struct{}
}

func (e *capacityExecutor) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	if e.block != nil {
		select {
		case <-e.block:
		case <-ctx.Done():
		}
	}
	e.mu.Lock()
	e.runs[job.AssignmentKey]++
	e.mu.Unlock()
	return scheduler.ExecutionResult{}, nil
}

func (e *capacityExecutor) count() (keys, total int) {
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, n := range e.runs {
		total += n
	}
	return len(e.runs), total
}

// installedScheduler mirrors the network Sensor limits in deploy/install/compose.install.yaml.
// The unit test runner mounts only the Sensor module, so tests/install/test_install_one_node.sh pins them.
func installedScheduler() scheduler.Config {
	cfg := smallScheduler(192, 192, 1100)
	cfg.MaxWorkers, cfg.MaxQueueDepth, cfg.MaxTrackedJobs = 194, 196, 390
	cfg.Pools["STREAMING"] = scheduler.PoolConfig{Workers: 2, QueueDepth: 4}
	return cfg
}

func smallScheduler(workers, queue, tracked int) scheduler.Config {
	return scheduler.Config{MaxWorkers: workers, MaxQueueDepth: queue, MaxTrackedAssignments: tracked,
		MaxTrackedJobs: workers + queue, MaxPayloadBytes: 1 << 20, DefaultExecutionTimeout: 10 * time.Second,
		ShutdownGracePeriod: time.Second,
		Retry:               scheduler.RetryPolicy{MaxAttempts: 1, InitialBackoff: time.Millisecond, MaxBackoff: time.Millisecond},
		Pools: map[scheduler.ExecutionClass]scheduler.PoolConfig{
			scheduler.ClassNetworkPoll: {Workers: workers, QueueDepth: queue}}}
}

func fleet(devices int, now time.Time) *coreclient.PollAssignments {
	r := &coreclient.PollAssignments{SchemaVersion: 1, TenantID: "018f0e0a-0000-7000-8000-0000000000a1", SensorID: "s1"}
	for i := 0; i < devices; i++ {
		a := coreclient.PollAssignment{GrantID: fmt.Sprintf("018f0e0a-0000-7000-8000-%012x", 2*i), SensorID: "s1",
			EntityID: fmt.Sprintf("018f0e0a-0000-7000-9000-%012x", i), EndpointID: "018f0e0a-0000-7000-8000-0000000000f1",
			Protocol: "SNMP", AddressType: "IPV4", Address: "192.0.2.20", Port: 161, AssignmentVersion: uint64(2*i + 1),
			IntervalSeconds: 30, OIDs: labPollOIDs, WindowStart: now.Add(-time.Minute), WindowEnd: now.Add(time.Hour),
			SNMPCredentials: &coreclient.PollSNMPCredentials{Version: "v2c", Community: "test-only"}}
		r.Assignments = append(r.Assignments, a)
		a.GrantID = fmt.Sprintf("018f0e0a-0000-7000-8000-%012x", 2*i+1)
		a.AssignmentVersion++
		a.Protocol, a.Port, a.OIDs, a.SNMPCredentials = "ICMP", 0, nil, nil
		r.Assignments = append(r.Assignments, a)
	}
	return r
}

func capacityPoller(t *testing.T, cfg scheduler.Config, exec *capacityExecutor,
	fetch func() (*coreclient.PollAssignments, error)) (*devicePoller, *scheduler.Scheduler) {
	t.Helper()
	exec.runs = map[scheduler.AssignmentKey]int{}
	sched, err := scheduler.New(cfg, exec)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = sched.Shutdown(context.Background()) })
	return &devicePoller{sensorID: "s1", maxPayload: 1 << 20, maxTracked: cfg.MaxTrackedAssignments,
		fetch:  func(context.Context) (*coreclient.PollAssignments, error) { return fetch() },
		submit: sched, retire: sched, logger: discardTestLogger(),
		assignments: map[scheduler.AssignmentKey]*devicePollState{}}, sched
}

func drain(t *testing.T, sched *scheduler.Scheduler) {
	t.Helper()
	for deadline := time.Now().Add(10 * time.Second); sched.Snapshot().TrackedJobs > 0; time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("scheduler did not drain")
		}
	}
}

func TestDevicePollerRunsFiveHundredDevicesOnTheInstalledScheduler(t *testing.T) {
	cfg := installedScheduler()
	// Every device unreachable: three 2 s SNMP attempts with backoff and 3.2 s for ping, every 30 s.
	if workers := cfg.Pools[scheduler.ClassNetworkPoll].Workers; float64(workers*30) < 500*9.6 {
		t.Fatalf("%d workers cannot cover 500 unreachable devices", workers)
	}
	now := time.Now()
	resp := fleet(500, now)
	exec := &capacityExecutor{}
	p, sched := capacityPoller(t, cfg, exec, func() (*coreclient.PollAssignments, error) { return resp, nil })
	for s := 0; s <= 60; s++ {
		before := p.sequence
		p.tick(context.Background(), now.Add(time.Duration(s)*time.Second))
		if burst := p.sequence - before; burst > 40 {
			t.Fatalf("%d jobs submitted in one second", burst)
		}
		drain(t, sched)
	}
	if keys, total := exec.count(); keys != 1000 || total < 2000 || total > 2001 {
		t.Fatalf("ran %d assignments %d times, want 1000 and 2000", keys, total)
	}
	if _, err := filterDevicePollAssignments("s1", "", p.supportsProtocol, fleet(501, now), nil); err == nil {
		t.Fatal("more than 1000 assignments were accepted")
	}
}

func TestDevicePollerRetriesJobsTheSchedulerRefused(t *testing.T) {
	now := time.Now()
	resp := fleet(5, now)
	exec := &capacityExecutor{block: make(chan struct{})}
	p, sched := capacityPoller(t, smallScheduler(1, 1, 64), exec, func() (*coreclient.PollAssignments, error) { return resp, nil })
	p.tick(context.Background(), now)
	close(exec.block)
	for s := 1; s < 25; s++ {
		drain(t, sched)
		p.tick(context.Background(), now.Add(time.Duration(s)*time.Second))
	}
	drain(t, sched)
	if keys, total := exec.count(); keys != 10 || total != 10 {
		t.Fatalf("ran %d assignments %d times within one interval, want 10", keys, total)
	}
}

func TestDevicePollerSurvivesAFullTrackingTable(t *testing.T) {
	now := time.Now()
	resp := fleet(5, now)
	exec := &capacityExecutor{}
	p, sched := capacityPoller(t, smallScheduler(2, 16, 4), exec, func() (*coreclient.PollAssignments, error) { return resp, nil })
	p.tick(context.Background(), now)
	drain(t, sched)
	if keys, _ := exec.count(); keys != 4 || len(p.assignments) != 4 {
		t.Fatalf("ran %d of %d assignments, want 4", keys, len(p.assignments))
	}

	// Even without the cap, removing refused assignments must not clear the others.
	p.clear()
	p.maxTracked = 0
	p.tick(context.Background(), now.Add(10*time.Second))
	drain(t, sched)
	p.tick(context.Background(), now.Add(11*time.Second))
	resp = &coreclient.PollAssignments{SchemaVersion: 1, TenantID: resp.TenantID, SensorID: "s1",
		Assignments: resp.Assignments[:1]}
	kept := resp.Assignments[0]
	for key := range p.assignments {
		if err := p.remove(key); err != nil {
			t.Fatalf("remove %s: %v", key, err)
		}
	}
	p.tick(context.Background(), now.Add(20*time.Second))
	if _, ok := p.assignments[devicePollKey(kept)]; !ok {
		t.Fatal("remaining assignment was dropped")
	}
}

func TestDevicePollerKeepsPollingThroughAShortCoreOutage(t *testing.T) {
	now := time.Now()
	resp := fleet(1, now)
	var fetchErr error
	rt := &fakeDevicePollRuntime{}
	p := &devicePoller{sensorID: "s1", maxPayload: 1 << 20, submit: rt, retire: rt, logger: discardTestLogger(),
		fetch:       func(context.Context) (*coreclient.PollAssignments, error) { return resp, fetchErr },
		assignments: map[scheduler.AssignmentKey]*devicePollState{}}
	p.tick(context.Background(), now)
	fetchErr = &coreclient.Error{Code: coreclient.CodeDeadlineExceeded}
	p.tick(context.Background(), now.Add(time.Minute))
	if len(p.assignments) != 2 || len(rt.jobs) != 4 {
		t.Fatalf("outage stopped polling: %d assignments, %d jobs", len(p.assignments), len(rt.jobs))
	}
	p.tick(context.Background(), now.Add(devicePollGrace))
	if len(p.assignments) != 0 {
		t.Fatal("polling continued past the grace period")
	}
	fetchErr = nil
	p.tick(context.Background(), now.Add(20*time.Minute))
	fetchErr = &coreclient.Error{Code: coreclient.CodeAuthorization}
	p.tick(context.Background(), now.Add(21*time.Minute))
	if len(p.assignments) != 0 {
		t.Fatal("polling continued after Core refused the Sensor")
	}
}

func TestDevicePollerSlowDNSDoesNotDelayOtherDevices(t *testing.T) {
	now := time.Now()
	resp := fleet(2, now)
	resp.Assignments[1].AddressType, resp.Assignments[1].Address = "FQDN", "slow.example.test"
	resp.Assignments[3].AddressType, resp.Assignments[3].Address = "FQDN", "bad.example.test"
	release := make(chan struct{})
	rt := &fakeDevicePollRuntime{}
	p := &devicePoller{sensorID: "s1", maxPayload: 1 << 20, submit: rt, retire: rt, logger: discardTestLogger(),
		fetch: func(context.Context) (*coreclient.PollAssignments, error) { return resp, nil },
		resolve: func(_ context.Context, a coreclient.PollAssignment) (string, int, error) {
			<-release
			if a.Address == "bad.example.test" {
				return "", 0, errors.New("no such host")
			}
			return "192.0.2.30", 4, nil
		},
		assignments: map[scheduler.AssignmentKey]*devicePollState{}}
	p.tick(context.Background(), now)
	if len(rt.jobs) != 2 {
		t.Fatalf("%d jobs while DNS was pending, want 2", len(rt.jobs))
	}
	close(release)
	p.resolveGroup.Wait()
	p.tick(context.Background(), now.Add(time.Second))
	if len(rt.jobs) != 3 || p.resolving != 0 {
		t.Fatalf("%d jobs after DNS, %d resolving; want 3 and 0", len(rt.jobs), p.resolving)
	}
}
