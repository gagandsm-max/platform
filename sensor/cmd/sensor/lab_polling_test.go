package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/coreclient"
	protocolicmp "platform/sensor/internal/protocol/icmp"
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
		capabilities: []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP},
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
		if req.Port != 1161 || req.Target != "2001:db8::aa" || req.Operation != protocolsnmp.OperationGet ||
			len(req.OIDs) != len(labInterfaceOIDs) ||
			string(job.TenantID) != f.response.TenantID || job.Class != scheduler.ClassNetworkPoll {
			t.Fatalf("unexpected polling job: port=%d op=%s oids=%v", req.Port, req.Operation, req.OIDs)
		}
		if strings.Join(req.OIDs, ",") != strings.Join(labInterfaceOIDs, ",") {
			t.Fatalf("interface GET OIDs mismatch: %v", req.OIDs)
		}
		if strings.Join(req.HostResourceOIDs, ",") != strings.Join(labHostResourceOIDs, ",") {
			t.Fatalf("HOST-RESOURCES walk roots missing from lab poll: %v", req.HostResourceOIDs)
		}
		for _, oid := range labHostResourceOIDs {
			if strings.HasSuffix(oid, ".1") {
				t.Fatalf("HOST-RESOURCES root must not be fixed to .1: %s", oid)
			}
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

func TestLabPollingSchedulesAndRetiresICMPAssignments(t *testing.T) {
	f := newLabPollFixture(t)
	f.poller.credentialFile = ""
	f.poller.capabilities = []sensorruntime.Capability{sensorruntime.CapabilityICMP}
	f.response = &coreclient.PollAssignments{
		SchemaVersion: 1,
		TenantID:      "018f0e0a-0000-7000-8000-000000000001",
		SensorID:      "sensor-net-01",
		Assignments: []coreclient.PollAssignment{
			{
				GrantID: "018f0e0a-0000-7000-8000-000000000111", SensorID: "sensor-net-01",
				EntityID:   "018f0e0a-0000-7000-8000-000000000211",
				EndpointID: "018f0e0a-0000-7000-8000-000000000311",
				Protocol:   "ICMP", AddressType: "IPV4", Address: "198.51.100.10", Port: 0,
				AssignmentVersion: 1, IntervalSeconds: 30,
				WindowStart: f.now.Add(-time.Minute), WindowEnd: f.now.Add(time.Hour),
			},
			{
				GrantID: "018f0e0a-0000-7000-8000-000000000112", SensorID: "sensor-net-01",
				EntityID:   "018f0e0a-0000-7000-8000-000000000212",
				EndpointID: "018f0e0a-0000-7000-8000-000000000312",
				Protocol:   "ICMP", AddressType: "IPV6", Address: "2001:db8::ab", Port: 0,
				AssignmentVersion: 2, IntervalSeconds: 30,
				WindowStart: f.now.Add(-time.Minute), WindowEnd: f.now.Add(time.Hour),
			},
		},
	}

	f.tick(0)
	jobs := []scheduler.Job{f.receive(t), f.receive(t)}
	seen := map[string]labICMPPayload{}
	for _, job := range jobs {
		if job.Kind != protocolicmp.JobKind || job.Class != scheduler.ClassNetworkPoll {
			t.Fatalf("unexpected ICMP job metadata: kind=%s class=%s", job.Kind, job.Class)
		}
		var payload labICMPPayload
		if err := json.Unmarshal(job.Payload, &payload); err != nil {
			t.Fatal(err)
		}
		seen[string(job.EntityID)] = payload
	}
	v4 := seen["018f0e0a-0000-7000-8000-000000000211"]
	if v4.SchemaVersion != 1 || v4.Target != "198.51.100.10" || v4.IPVersion != 4 || v4.Samples != labICMPSamples || v4.TimeoutMillis <= 0 {
		t.Fatalf("unexpected IPv4 ICMP payload: %+v", v4)
	}
	v6 := seen["018f0e0a-0000-7000-8000-000000000212"]
	if v6.SchemaVersion != 1 || v6.Target != "2001:db8::ab" || v6.IPVersion != 6 || v6.Samples != labICMPSamples || v6.TimeoutMillis <= 0 {
		t.Fatalf("unexpected IPv6 ICMP payload: %+v", v6)
	}

	f.tick(labPollInterval)
	_ = f.receive(t)
	_ = f.receive(t)

	f.response = nil
	f.tick(labPollInterval + labPollRefresh)
	if len(f.poller.assignments) != 0 || f.sched.Snapshot().TrackedAssignments != 0 {
		t.Fatalf("ICMP assignments not retired cleanly: assignments=%d tracked=%d",
			len(f.poller.assignments), f.sched.Snapshot().TrackedAssignments)
	}
}

func TestLabPollingICMPRejectsInvalidConfigurations(t *testing.T) {
	cfg := &config.Config{Environment: "poc-lab"}
	cfg.Runtime.Role = sensorruntime.RoleNetwork
	cfg.Runtime.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilityICMP}
	env := map[string]string{
		"PLATFORM_LAB_POLLING_ENABLED": "true",
		"PLATFORM_ENV":                 "poc-lab",
	}
	get := func(k string) string { return env[k] }
	if file, enabled, err := labPollingFile(cfg, get); err != nil || !enabled || file != "" {
		t.Fatalf("ICMP-only config failed: file=%q enabled=%v err=%v", file, enabled, err)
	}
	cfg.Runtime.EnabledCapabilities = nil
	if _, _, err := labPollingFile(cfg, get); err == nil {
		t.Fatal("expected error when neither SNMP nor ICMP capability is enabled")
	}

	base := func() *coreclient.PollAssignments {
		return &coreclient.PollAssignments{
			SchemaVersion: 1,
			TenantID:      "018f0e0a-0000-7000-8000-000000000001",
			SensorID:      "sensor-net-01",
			Assignments: []coreclient.PollAssignment{{
				GrantID: "018f0e0a-0000-7000-8000-000000000199", SensorID: "sensor-net-01",
				EntityID:   "018f0e0a-0000-7000-8000-000000000299",
				EndpointID: "018f0e0a-0000-7000-8000-000000000399",
				Protocol:   "ICMP", AddressType: "IPV4", Address: "198.51.100.20", Port: 0,
				AssignmentVersion: 1, IntervalSeconds: 30,
				WindowStart: time.Now().Add(-time.Minute), WindowEnd: time.Now().Add(time.Hour),
			}},
		}
	}

	// ICMP assignment rejected when ICMP capability is absent on the poller.
	snmpOnly := newLabPollFixture(t)
	snmpOnly.poller.capabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP}
	snmpOnly.response = base()
	snmpOnly.tick(0)
	snmpOnly.none(t)
	if len(snmpOnly.poller.assignments) != 0 {
		t.Fatal("SNMP-only poller accepted ICMP assignment")
	}

	invalidCases := []struct {
		name   string
		mutate func(*coreclient.PollAssignment)
	}{
		{"fqdn address", func(a *coreclient.PollAssignment) { a.AddressType = "FQDN"; a.Address = "ping.poc.invalid" }},
		{"non-zero port", func(a *coreclient.PollAssignment) { a.Port = 161 }},
		{"non-empty oids", func(a *coreclient.PollAssignment) { a.OIDs = []string{".1.3.6.1.2.1.1.1.0"} }},
		{"ipv4_ipv6_mismatch", func(a *coreclient.PollAssignment) { a.AddressType = "IPV4"; a.Address = "2001:db8::1" }},
		{"invalid_ip", func(a *coreclient.PollAssignment) { a.Address = "not-an-ip" }},
		{"multicast_prohibited", func(a *coreclient.PollAssignment) { a.Address = "224.0.0.1" }},
		{"link_local_prohibited", func(a *coreclient.PollAssignment) { a.Address = "169.254.1.1" }},
		{"unspecified_prohibited", func(a *coreclient.PollAssignment) { a.Address = "0.0.0.0" }},
		{"loopback_prohibited", func(a *coreclient.PollAssignment) { a.Address = "127.0.0.1" }},
		{"bad_interval", func(a *coreclient.PollAssignment) { a.IntervalSeconds = 15 }},
		{"zero_version", func(a *coreclient.PollAssignment) { a.AssignmentVersion = 0 }},
		{"bad_window", func(a *coreclient.PollAssignment) { a.WindowEnd = a.WindowStart }},
	}
	for _, tc := range invalidCases {
		t.Run(tc.name, func(t *testing.T) {
			f := newLabPollFixture(t)
			resp := base()
			tc.mutate(&resp.Assignments[0])
			f.response = resp
			f.tick(0)
			f.none(t)
			if len(f.poller.assignments) != 0 {
				t.Fatalf("%s unexpectedly admitted assignment", tc.name)
			}
		})
	}
}

func TestLabPollingSkipsBadEntryWithoutStoppingValidPolling(t *testing.T) {
	f := newLabPollFixture(t)
	var logBuf bytes.Buffer
	f.poller.logger = slog.New(slog.NewTextHandler(&logBuf, nil))
	f.poller.capabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP}

	// Batch containing one valid SNMP entry and one ICMP entry unsupported by an SNMP-only poller.
	badUnsupported := coreclient.PollAssignment{
		GrantID: "018f0e0a-0000-7000-8000-000000000188", SensorID: "sensor-net-01",
		EntityID:   "018f0e0a-0000-7000-8000-000000000288",
		EndpointID: "018f0e0a-0000-7000-8000-000000000388",
		Protocol:   "ICMP", AddressType: "IPV4", Address: "198.51.100.30", Port: 0,
		AssignmentVersion: 1, IntervalSeconds: 30,
		WindowStart: f.now.Add(-time.Minute), WindowEnd: f.now.Add(time.Hour),
	}
	f.response.Assignments = append(f.response.Assignments, badUnsupported)
	f.tick(0)

	job := f.receive(t)
	if job.Kind != protocolsnmp.SchedulerJobKind || len(f.poller.assignments) != 1 {
		t.Fatalf("expected valid SNMP polling to continue; got kind=%s assignments=%d", job.Kind, len(f.poller.assignments))
	}
	f.none(t)
	if !strings.Contains(logBuf.String(), "SENSOR_LAB_POLL_ASSIGNMENT_SKIPPED") {
		t.Fatalf("expected skip warning in log, got %s", logBuf.String())
	}

	// Enable ICMP, admit both SNMP + ICMP, then replace ICMP with multicast (224.0.0.1): SNMP must keep running.
	logBuf.Reset()
	f.poller.capabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP}
	goodICMP := badUnsupported
	f.response.Assignments[1] = goodICMP
	f.tick(labPollRefresh)
	icmpFirst := f.receive(t)
	if icmpFirst.Kind != protocolicmp.JobKind || len(f.poller.assignments) != 2 {
		t.Fatalf("expected 2 active assignments and ICMP job; got kind=%s assignments=%d",
			icmpFirst.Kind, len(f.poller.assignments))
	}
	f.none(t)

	badICMP := goodICMP
	badICMP.Address = "224.0.0.1"
	f.response.Assignments[1] = badICMP
	f.tick(labPollInterval)
	snmpAfter := f.receive(t)
	if snmpAfter.Kind != protocolsnmp.SchedulerJobKind || len(f.poller.assignments) != 1 {
		t.Fatalf("expected SNMP polling to survive invalid ICMP entry; got assignments=%d", len(f.poller.assignments))
	}
	f.none(t)
	if !strings.Contains(logBuf.String(), "SENSOR_LAB_POLL_ASSIGNMENT_SKIPPED") {
		t.Fatalf("expected skip warning for 224.0.0.1, got %s", logBuf.String())
	}

	// Foreign identity in one assignment entry must still fail closed and clear all polling.
	foreign := goodICMP
	foreign.SensorID = "foreign-sensor"
	f.response.Assignments[1] = foreign
	f.tick(labPollInterval + labPollRefresh)
	f.none(t)
	if len(f.poller.assignments) != 0 || f.sched.Snapshot().TrackedAssignments != 0 {
		t.Fatalf("foreign identity entry did not fail closed: assignments=%d tracked=%d",
			len(f.poller.assignments), f.sched.Snapshot().TrackedAssignments)
	}
}
