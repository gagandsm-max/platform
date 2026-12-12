package recurring_test

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"testing"
	"time"

	icmpintegration "platform/sensor/internal/integration/icmp"
	"platform/sensor/internal/observation"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	"platform/sensor/internal/recurring"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

func icmpDef() recurring.RecurringDefinition {
	d := validDef("icmp-a")
	d.Protocol = recurring.ProtocolICMP
	d.SNMP = nil
	d.CredentialProfileRef = ""
	d.ICMP = &recurring.ICMPParams{Target: "192.0.2.10", IPVersion: 4, Samples: 1, TimeoutMs: 500}
	d.ExecutionTimeoutMs = 2000
	return d
}
func schedulerConfig() scheduler.Config {
	return scheduler.Config{MaxWorkers: 1, MaxQueueDepth: 8, MaxTrackedAssignments: 32, MaxTrackedJobs: 32, MaxPayloadBytes: 1 << 20, DefaultExecutionTimeout: time.Second, ShutdownGracePeriod: time.Second, Retry: scheduler.RetryPolicy{MaxAttempts: 1, InitialBackoff: time.Millisecond, MaxBackoff: time.Millisecond}, Pools: map[scheduler.ExecutionClass]scheduler.PoolConfig{scheduler.ClassNetworkPoll: {Workers: 1, QueueDepth: 8}}}
}

func TestRecurringICMPUsesExistingSchedulerAndDurableObservationExecutor(t *testing.T) {
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	disk, err := spool.NewDiskSpool(t.TempDir(), 80, logger)
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	registry := sensorruntime.NewExecutorRegistry()
	gate := recurring.NewExecutionGate(registry)
	sched, err := scheduler.New(schedulerConfig(), gate)
	if err != nil {
		t.Fatal(err)
	}
	defer sched.Shutdown(context.Background())
	engine := recurring.NewDueEngine()
	syncer, err := recurring.New(recurring.SyncerConfig{Dir: t.TempDir(), ExpectedTenant: "tenant-a", Fencer: sched}, &staticCore{}, engine)
	if err != nil {
		t.Fatal(err)
	}
	gate.Configure(syncer, engine)
	// The protocol source is synthetic: no socket or target probe is opened. The
	// production ICMP normalization, envelope and fsync-backed spool are real.
	base := executorFunc(func(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
		var p map[string]any
		if err := json.Unmarshal(job.Payload, &p); err != nil {
			return scheduler.ExecutionResult{}, err
		}
		if job.AssignmentVersion != 1 || p["target"] != "192.0.2.10" || p["schemaVersion"] != float64(1) {
			t.Errorf("incorrect admitted plan: %s", job.Payload)
		}
		now := time.Now().UTC()
		raw, err := json.Marshal(protocolicmp.Result{SchemaVersion: 1, Target: "192.0.2.10", IPVersion: 4, StartedAt: now, CompletedAt: now, Sent: 1, Received: 1, MinRTTMicros: 123, AvgRTTMicros: 123, MaxRTTMicros: 123, Samples: []protocolicmp.Sample{{Sequence: 1, Success: true, RTTMicros: 123}}})
		return scheduler.ExecutionResult{Payload: raw}, err
	})
	exec, err := icmpintegration.NewExecutor(base, sink, icmpintegration.Config{SensorID: "sensor-a", MaxResultBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20, MaxSamples: 8})
	if err != nil {
		t.Fatal(err)
	}
	if err := registry.Register(sensorruntime.CapabilityICMP, protocolicmp.JobKind, scheduler.ClassNetworkPoll, exec); err != nil {
		t.Fatal(err)
	}
	if _, err := syncer.ApplyInMemory(desiredFrom(icmpDef())); err != nil {
		t.Fatal(err)
	}
	emitter, err := recurring.NewEmitter(syncer, engine, sched, nil, recurring.EmitterConfig{})
	if err != nil {
		t.Fatal(err)
	}
	if err := emitter.Tick(context.Background(), time.Now().UTC()); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(time.Second)
	for sched.Snapshot().Completed != 1 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if sched.Snapshot().Completed != 1 {
		t.Fatalf("admitted work did not complete: %+v", sched.Snapshot())
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Type != icmpintegration.RecordType {
		t.Fatalf("durable record missing: %+v", batch)
	}
	var env observation.Envelope
	if err := json.Unmarshal(batch.Records[0].Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env.Protocol != "ICMP" || env.TenantID != "tenant-a" || env.EntityID != "entity-1" || env.Job.AssignmentVersion != 1 || env.Status != "COLLECTED" {
		t.Fatalf("incorrect durable contract: %+v", env)
	}
	if state, ok := engine.RuntimeSnapshot("icmp-a"); !ok || state.LastSuccessAt.IsZero() || !state.InFlightUntil.IsZero() {
		t.Fatalf("completion accounting missing: %+v", state)
	}
	// Revocation is a higher-generation empty desired state. The same old job
	// cannot regain authority even when an old submitter still holds its bytes.
	removed := recurring.DesiredState{Generation: 2, Definitions: []recurring.RecurringDefinition{}}
	if _, err := syncer.ApplyInMemory(removed); err != nil {
		t.Fatal(err)
	}
	if _, err := gate.Execute(context.Background(), scheduler.Job{Kind: protocolicmp.JobKind, Class: scheduler.ClassNetworkPoll, AssignmentKey: "recurring:icmp-a", AssignmentVersion: 1, TenantID: "tenant-a", EntityID: "entity-1"}); err == nil {
		t.Fatal("retired assignment retained execution authority")
	}
}

func TestICMPChecksumParityWithCore(t *testing.T) {
	d := icmpDef()
	d.AssignmentID = "assign-icmp"
	d.TenantID = "018f0e0a-0000-7000-8000-0000000000a1"
	d.EntityID = "018f0e0a-0000-7000-8000-0000000000e1"
	d.MonitorDefinitionID = "icmp-availability"
	d.FreshnessMs = 90000
	d.ExecutionTimeoutMs = 3000
	d.ICMP = &recurring.ICMPParams{Target: "127.0.0.1", IPVersion: 4, Samples: 2, TimeoutMs: 1000}
	// A checksum vector proves cross-language byte parity, not target admission.
	if got := recurring.ComputeDesiredChecksum([]recurring.RecurringDefinition{d}); got != "b92f4d2a3507b045e4e62efd7ca10d6e51ed7843ce31617c2853f8f439249239" {
		t.Fatalf("Core checksum mismatch: %s", got)
	}
}

func TestHigherGenerationCancelsAdmittedRecurringWork(t *testing.T) {
	registry := sensorruntime.NewExecutorRegistry()
	gate := recurring.NewExecutionGate(registry)
	sched, err := scheduler.New(schedulerConfig(), gate)
	if err != nil {
		t.Fatal(err)
	}
	defer sched.Shutdown(context.Background())
	engine := recurring.NewDueEngine()
	syncer, err := recurring.New(recurring.SyncerConfig{Dir: t.TempDir(), Fencer: sched}, &staticCore{}, engine)
	if err != nil {
		t.Fatal(err)
	}
	gate.Configure(syncer, engine)
	entered := make(chan struct{})
	base := executorFunc(func(ctx context.Context, _ scheduler.Job) (scheduler.ExecutionResult, error) {
		close(entered)
		<-ctx.Done()
		return scheduler.ExecutionResult{}, ctx.Err()
	})
	if err := registry.Register(sensorruntime.CapabilityICMP, protocolicmp.JobKind, scheduler.ClassNetworkPoll, base); err != nil {
		t.Fatal(err)
	}
	if _, err := syncer.ApplyInMemory(desiredFrom(icmpDef())); err != nil {
		t.Fatal(err)
	}
	emitter, err := recurring.NewEmitter(syncer, engine, sched, nil, recurring.EmitterConfig{})
	if err != nil {
		t.Fatal(err)
	}
	if err := emitter.Tick(context.Background(), time.Now().UTC()); err != nil {
		t.Fatal(err)
	}
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("admitted work did not start")
	}
	if _, err := syncer.ApplyInMemory(recurring.DesiredState{Generation: 2}); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(time.Second)
	for sched.Snapshot().Cancelled == 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if sched.Snapshot().Cancelled != 1 || sched.Snapshot().Completed != 0 {
		t.Fatalf("revoked operation was not cancelled: %+v", sched.Snapshot())
	}
}

func TestSNMPWithoutGovernedResolverCannotSubmit(t *testing.T) {
	desired := desiredFrom(validDef("snmp-a"))
	provider := &staticApplied{state: recurring.AppliedState{Generation: 1, Checksum: desired.Checksum, Definitions: desired.Definitions, CoreAuthorityEstablished: true}}
	submitter := &rejectingSubmitter{code: scheduler.CodeQueueFull}
	emitter, err := recurring.NewEmitter(provider, recurring.NewDueEngine(), submitter, nil, recurring.EmitterConfig{})
	if err != nil {
		t.Fatal(err)
	}
	if err := emitter.Tick(context.Background(), time.Now().UTC()); err == nil {
		t.Fatal("missing secret provider was silently reported as success")
	}
	if submitter.n.Load() != 0 {
		t.Fatal("SNMP job admitted without credential authority")
	}
}
