package recurring_test

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"sync"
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

func TestCoreLeasedICMPUsesExistingSchedulerAndDurableObservationExecutor(t *testing.T) {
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
	control := &fakeLeaseCore{}
	admission, err := recurring.NewCoreLeaseAdmission(control, "sensor-1")
	if err != nil {
		t.Fatal(err)
	}
	gate.ConfigureLeaseAuthority(admission)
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
	exec, err := icmpintegration.NewExecutor(base, sink, icmpintegration.Config{SensorID: "sensor-1", MaxResultBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20, MaxSamples: 8})
	if err != nil {
		t.Fatal(err)
	}
	if err := registry.Register(sensorruntime.CapabilityICMP, protocolicmp.JobKind, scheduler.ClassNetworkPoll, exec); err != nil {
		t.Fatal(err)
	}
	if _, err := syncer.ApplyInMemory(desiredFrom(icmpDef())); err != nil {
		t.Fatal(err)
	}
	emitter, err := recurring.NewEmitter(syncer, engine, sched, nil, recurring.EmitterConfig{Admission: admission})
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

func TestLeaseExpiryCancelsAndJoinsProtocolBeforeRelinquishment(t *testing.T) {
	control := &fakeLeaseCore{cancelNotify: make(chan struct{})}
	admission, err := recurring.NewCoreLeaseAdmission(control, "sensor-1")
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
	entered := make(chan struct{})
	cancellation := make(chan struct{})
	join := make(chan struct{})
	var joinOnce sync.Once
	defer joinOnce.Do(func() { close(join) })
	executor := executorFunc(func(ctx context.Context, _ scheduler.Job) (scheduler.ExecutionResult, error) {
		close(entered)
		<-ctx.Done()
		close(cancellation)
		<-join
		return scheduler.ExecutionResult{}, ctx.Err()
	})
	if err := registry.Register(sensorruntime.CapabilityICMP, protocolicmp.JobKind, scheduler.ClassNetworkPoll, executor); err != nil {
		t.Fatal(err)
	}
	def := icmpDef()
	applied := &staticApplied{state: recurring.AppliedState{Generation: 2, Checksum: recurring.ComputeDesiredChecksum([]recurring.RecurringDefinition{def}), CoreAuthorityEstablished: true, Definitions: []recurring.RecurringDefinition{def}}}
	engine := recurring.NewDueEngine()
	gate.Configure(applied, engine)
	gate.ConfigureLeaseAuthority(admission)
	emitter, err := recurring.NewEmitter(applied, engine, sched, nil, recurring.EmitterConfig{Admission: admission})
	if err != nil {
		t.Fatal(err)
	}
	if err := emitter.Tick(context.Background(), time.Now()); err != nil {
		t.Fatal(err)
	}
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("leased protocol did not start")
	}
	select {
	case <-cancellation:
	case <-time.After(3 * time.Second):
		t.Fatal("Core lease expiry did not cancel protocol")
	}
	select {
	case <-control.cancelNotify:
		t.Fatal("Core relinquishment preceded physical executor completion")
	default:
	}
	joinOnce.Do(func() { close(join) })
	select {
	case <-control.cancelNotify:
	case <-time.After(time.Second):
		t.Fatal("physical completion did not report relinquishment")
	}
}
