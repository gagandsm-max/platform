package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/coreclient"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

type labPollExecutor struct {
	jobs chan scheduler.Job
}

func (e labPollExecutor) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	e.jobs <- job
	return scheduler.ExecutionResult{}, nil
}

type labPollFixture struct {
	poller   *labPoller
	sched    *scheduler.Scheduler
	jobs     chan scheduler.Job
	response *coreclient.PollAssignments
	fetchErr error
	now      time.Time
}

func newLabPollFixture(t *testing.T) *labPollFixture {
	t.Helper()
	file := filepath.Join(t.TempDir(), "community")
	if err := os.WriteFile(file, []byte("test-community\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	jobs := make(chan scheduler.Job, 100)
	sched, err := scheduler.New(scheduler.Config{
		MaxWorkers: 1, MaxQueueDepth: 8, MaxTrackedAssignments: 4, MaxTrackedJobs: 24,
		MaxPayloadBytes: 65536, DefaultExecutionTimeout: 10 * time.Second,
		ShutdownGracePeriod: time.Second,
		Retry:               scheduler.RetryPolicy{MaxAttempts: 1, InitialBackoff: time.Millisecond, MaxBackoff: time.Millisecond},
		Pools: map[scheduler.ExecutionClass]scheduler.PoolConfig{
			scheduler.ClassNetworkPoll: {Workers: 1, QueueDepth: 8},
		},
	}, labPollExecutor{jobs: jobs})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = sched.Shutdown(context.Background()) })
	now := time.Now()
	f := &labPollFixture{sched: sched, jobs: jobs, now: now}
	f.response = &coreclient.PollAssignments{
		SchemaVersion: 1,
		TenantID:      "018f0e0a-0000-7000-8000-000000000001",
		SensorID:      "sensor-net-01",
		Assignments: []coreclient.PollAssignment{{
			GrantID: "018f0e0a-0000-7000-8000-000000000101", SensorID: "sensor-net-01",
			EntityID:   "018f0e0a-0000-7000-8000-000000000201",
			EndpointID: "018f0e0a-0000-7000-8000-000000000301",
			Protocol:   "SNMP", AddressType: "IPV6", Address: "2001:db8::aa", Port: 1161,
			AssignmentVersion: 1, IntervalSeconds: 30,
			OIDs:        append([]string(nil), labPollOIDs...),
			WindowStart: now.Add(-time.Minute), WindowEnd: now.Add(24 * time.Hour),
		}},
	}
	f.poller = &labPoller{
		sensorID: "sensor-net-01", credentialFile: file, maxPayload: 65536,
		fetch: func(context.Context) (*coreclient.PollAssignments, error) {
			return f.response, f.fetchErr
		},
		submit: sched, retire: sched,
		logger:      slog.New(slog.NewTextHandler(io.Discard, nil)),
		assignments: make(map[scheduler.AssignmentKey]*labPollState),
	}
	return f
}

func (f *labPollFixture) tick(offset time.Duration) {
	f.poller.tick(context.Background(), f.now.Add(offset))
}

func (f *labPollFixture) receive(t *testing.T) scheduler.Job {
	t.Helper()
	select {
	case job := <-f.jobs:
		// Wait until the scheduler has released the completed job.
		deadline := time.Now().Add(2 * time.Second)
		for f.sched.Snapshot().TrackedJobs != 0 && time.Now().Before(deadline) {
			time.Sleep(time.Millisecond)
		}
		return job
	case <-time.After(2 * time.Second):
		t.Fatal("expected a polling job")
		return scheduler.Job{}
	}
}

func (f *labPollFixture) none(t *testing.T) {
	t.Helper()
	select {
	case job := <-f.jobs:
		t.Fatalf("unexpected polling job %s", job.JobID)
	case <-time.After(20 * time.Millisecond):
	}
}

func TestLabPollingRepeatsAndRetiresAssignments(t *testing.T) {
	f := newLabPollFixture(t)
	seen := map[scheduler.JobID]bool{}
	for i := 0; i < 30; i++ {
		offset := time.Duration(i) * labPollInterval
		f.tick(offset)
		job := f.receive(t)
		if seen[job.JobID] {
			t.Fatal("duplicate job ID")
		}
		seen[job.JobID] = true
		req, err := protocolsnmp.DecodeSchedulerPayload(job.Payload, 65536)
		if err != nil {
			t.Fatal(err)
		}
		if req.Port != 1161 || req.Target != "2001:db8::aa" || len(req.OIDs) != 3 ||
			string(job.TenantID) != f.response.TenantID || job.Class != scheduler.ClassNetworkPoll {
			t.Fatalf("unexpected polling job: port=%d oids=%v", req.Port, req.OIDs)
		}
		if !job.LeaseExpiresAt.Before(f.now.Add(offset + labPollInterval)) {
			t.Fatal("job lease extends into the next poll")
		}
		f.tick(offset + 10*time.Second)
	}
	f.none(t)

	replacement := *f.response
	replacement.Assignments = append([]coreclient.PollAssignment(nil), f.response.Assignments...)
	replacement.Assignments[0].GrantID = "018f0e0a-0000-7000-8000-000000000102"
	replacement.Assignments[0].AssignmentVersion = 2
	replacement.Assignments[0].Port = 161
	f.response = &replacement
	offset := 30 * labPollInterval
	f.tick(offset)
	if job := f.receive(t); job.AssignmentVersion != 2 {
		t.Fatalf("replacement version = %d", job.AssignmentVersion)
	}

	// Repeated removal must release scheduler assignment slots.
	for i := 0; i < 8; i++ {
		saved := f.response
		f.response = nil
		offset += labPollRefresh
		f.tick(offset)
		if got := f.sched.Snapshot().TrackedAssignments; got != 0 {
			t.Fatalf("tracked assignments after removal = %d", got)
		}
		next := *saved
		next.Assignments = append([]coreclient.PollAssignment(nil), saved.Assignments...)
		next.Assignments[0].AssignmentVersion++
		next.Assignments[0].GrantID = fmt.Sprintf("018f0e0a-0000-7000-8000-%012d", 500+i)
		f.response = &next
		offset += labPollRefresh
		f.tick(offset)
		f.receive(t)
	}

	f.fetchErr = errors.New("core unavailable")
	offset += labPollRefresh
	f.tick(offset)
	if len(f.poller.assignments) != 0 || f.sched.Snapshot().TrackedAssignments != 0 {
		t.Fatal("refresh failure did not stop polling")
	}
}

func TestLabPollingStopsAtGrantExpiryAndRejectsForeignIdentity(t *testing.T) {
	f := newLabPollFixture(t)
	f.response.Assignments[0].WindowEnd = f.now.Add(5 * time.Second)
	f.tick(0)
	job := f.receive(t)
	if !job.LeaseExpiresAt.Equal(f.response.Assignments[0].WindowEnd) {
		t.Fatal("job lease exceeds grant")
	}
	f.tick(5 * time.Second)
	if len(f.poller.assignments) != 0 {
		t.Fatal("expired assignment remains")
	}
	f.tick(30 * time.Second)
	f.none(t)

	f.response.Assignments[0].WindowEnd = f.now.Add(time.Hour)
	f.response.SensorID = "another-sensor"
	f.tick(40 * time.Second)
	f.none(t)

	f.response.SensorID = "sensor-net-01"
	f.tick(50 * time.Second)
	f.receive(t)
	f.response.TenantID = "018f0e0a-0000-7000-8000-000000000002"
	f.tick(60 * time.Second)
	if len(f.poller.assignments) != 0 {
		t.Fatal("tenant mismatch did not stop polling")
	}
}

func TestLabPollingConfigurationIsDefaultOffAndLabOnly(t *testing.T) {
	f := newLabPollFixture(t)
	cfg := &config.Config{Environment: "poc-lab"}
	cfg.Runtime.Role = sensorruntime.RoleNetwork
	cfg.Runtime.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP}
	env := map[string]string{}
	get := func(k string) string { return env[k] }

	if _, enabled, err := labPollingFile(cfg, get); enabled || err != nil {
		t.Fatalf("default: enabled=%v err=%v", enabled, err)
	}
	env["PLATFORM_LAB_POLLING_ENABLED"] = "true"
	if _, _, err := labPollingFile(cfg, get); err == nil {
		t.Fatal("enabled outside lab")
	}
	env["PLATFORM_ENV"] = "production"
	cfg.Environment = "production"
	env["PLATFORM_LAB_SNMP_COMMUNITY_FILE"] = f.poller.credentialFile
	if _, _, err := labPollingFile(cfg, get); err == nil {
		t.Fatal("enabled in production")
	}
	env["PLATFORM_ENV"] = "poc-lab"
	cfg.Environment = "poc-lab"
	if file, enabled, err := labPollingFile(cfg, get); err != nil || !enabled || file != f.poller.credentialFile {
		t.Fatalf("lab: enabled=%v err=%v", enabled, err)
	}
	cfg.Runtime.Role = "INFRASTRUCTURE"
	if _, _, err := labPollingFile(cfg, get); err == nil {
		t.Fatal("enabled for infrastructure role")
	}
}

type labPollRejectedSubmitter struct {
	sched *scheduler.Scheduler
}

func (s labPollRejectedSubmitter) Submit(job scheduler.Job) (scheduler.Submission, error) {
	// An expired lease is rejected after the scheduler records the assignment.
	job.LeaseExpiresAt = time.Now().Add(-time.Second)
	result, err := s.sched.Submit(job)
	if err == nil {
		err = errors.New("expected submission rejection")
	}
	return result, err
}

func TestLabPollingRetiresRejectedSubmissions(t *testing.T) {
	f := newLabPollFixture(t)
	f.poller.submit = labPollRejectedSubmitter{sched: f.sched}
	saved := f.response
	for i := 0; i < 8; i++ {
		next := *saved
		next.Assignments = append([]coreclient.PollAssignment(nil), saved.Assignments...)
		next.Assignments[0].AssignmentVersion = uint64(i + 1)
		f.response = &next
		offset := time.Duration(i*2) * labPollInterval
		f.tick(offset)
		if got := f.sched.Snapshot().TrackedAssignments; got != 1 {
			t.Fatalf("tracked assignments after rejection = %d", got)
		}
		f.response = nil
		f.tick(offset + labPollInterval)
		if got := f.sched.Snapshot().TrackedAssignments; got != 0 {
			t.Fatalf("tracked assignments after removal = %d", got)
		}
	}
}

func TestLabPollingRejectsExposedCommunityFile(t *testing.T) {
	f := newLabPollFixture(t)
	file := f.poller.credentialFile
	for _, mode := range []os.FileMode{0o400, 0o600} {
		if err := os.Chmod(file, mode); err != nil {
			t.Fatal(err)
		}
		if _, err := readLabSNMPCommunity(file); err != nil {
			t.Fatalf("mode %o: %v", mode, err)
		}
	}
	for _, mode := range []os.FileMode{0o640, 0o604, 0o644, 0o620, 0o602} {
		if err := os.Chmod(file, mode); err != nil {
			t.Fatal(err)
		}
		if _, err := readLabSNMPCommunity(file); err == nil {
			t.Fatalf("mode %o was accepted", mode)
		}
	}
}
