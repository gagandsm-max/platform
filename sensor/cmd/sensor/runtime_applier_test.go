package main

import (
	"context"
	"io"
	"log/slog"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/control"
	"platform/sensor/internal/coreclient"
	sensorruntime "platform/sensor/internal/runtime"
)

func applierBaseline() config.RuntimeConfig {
	return config.RuntimeConfig{
		SensorID: "sensor-001", Role: sensorruntime.RoleNetwork, SiteID: "site-a", PoolID: "pool-a",
		CoreEndpoint: "https://core.example.test", SpoolPath: "/var/lib/platform/sensor/spool",
		HealthAddress: ":8088",
		TLS: config.TLSFiles{
			Certificate: "/var/lib/platform/sensor/identity/sensor.crt",
			PrivateKey:  "/var/lib/platform/sensor/identity/sensor.key",
			CA:          "/var/lib/platform/sensor/identity/ca.crt",
		},
		ConfigurationVersion: 1, LogLevel: "INFO",
		EnabledCapabilities:     []sensorruntime.Capability{sensorruntime.CapabilitySNMP},
		StorageWatermarkPercent: config.StorageProtectionWatermarkPercent,
		Scheduler: config.SchedulerConfig{
			MaxWorkers: 4, MaxQueueDepth: 16, MaxTrackedAssignments: 32, MaxTrackedJobs: 64,
			MaxPayloadBytes: 1_048_576, DefaultExecutionTimeout: 5 * time.Second,
			ShutdownGracePeriod: 10 * time.Second, RetryMaxAttempts: 3,
			RetryInitialBackoff: 100 * time.Millisecond, RetryMaxBackoff: time.Second,
			RetryJitterFraction: 0.05,
			Pools: map[string]config.PoolConfig{
				"NETWORK_POLL": {Workers: 2, QueueDepth: 8},
			},
		},
		Transport: config.TransportConfig{
			RequestTimeout: 15 * time.Second, MaxRequestBytes: 1_048_576, MaxResponseBytes: 1_048_576,
			UploadBatchRecords: 100, UploadBatchBytes: 524_288,
		},
	}
}

func TestRuntimeApplierExactMatchNoMutation(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	before := state.Snapshot()
	if err := state.Apply(context.Background(), 1, "c", before); err != nil {
		t.Fatal(err)
	}
	if state.Snapshot().LogLevel != before.LogLevel || lv.Level() != slog.LevelInfo {
		t.Fatal("unexpected mutation")
	}
}

func TestRuntimeApplierLogLevelOnly(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	candidate := state.Snapshot()
	candidate.LogLevel = "DEBUG"
	if err := state.Apply(context.Background(), 1, "c", candidate); err != nil {
		t.Fatal(err)
	}
	if state.Snapshot().LogLevel != "DEBUG" || lv.Level() != slog.LevelDebug {
		t.Fatalf("log level not applied")
	}
}

func TestRuntimeApplierSchedulerRestartRequired(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	candidate := state.Snapshot()
	candidate.Scheduler.MaxWorkers = 8
	err := state.Apply(context.Background(), 1, "c", candidate)
	if control.CodeOf(err) != control.CodeRestartRequired {
		t.Fatalf("err=%v", err)
	}
	if state.Snapshot().Scheduler.MaxWorkers != 4 || lv.Level() != slog.LevelInfo {
		t.Fatal("mutation on restart-required")
	}
}

func TestRuntimeApplierTransportRestartRequired(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	candidate := state.Snapshot()
	candidate.Transport.RequestTimeout = 30 * time.Second
	if control.CodeOf(state.Apply(context.Background(), 1, "c", candidate)) != control.CodeRestartRequired {
		t.Fatal("expected restart required")
	}
}

func TestRuntimeApplierLogLevelPlusSchedulerAtomic(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	candidate := state.Snapshot()
	candidate.LogLevel = "DEBUG"
	candidate.Scheduler.MaxWorkers = 8
	if control.CodeOf(state.Apply(context.Background(), 1, "c", candidate)) != control.CodeRestartRequired {
		t.Fatal("expected restart required")
	}
	if lv.Level() != slog.LevelInfo || state.Snapshot().LogLevel != "INFO" {
		t.Fatal("partial logLevel mutation")
	}
}

func TestRuntimeApplierFlowBindingsDeepCopyAndRestartRequired(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	initialPort := uint16(2055)
	initial := applierBaseline()
	initial.FlowBindings = []config.FlowBindingConfig{{
		ExporterAddr:     "198.51.100.10",
		CollectorPort:    &initialPort,
		TenantID:         "t1",
		ExporterEntityID: "e1",
	}}
	state := newRuntimeConfigState(initial, lv)
	initial.FlowBindings[0].TenantID = "mutated-initial"
	*initial.FlowBindings[0].CollectorPort = 9999

	snap := state.Snapshot()
	if snap.FlowBindings[0].TenantID != "t1" || *snap.FlowBindings[0].CollectorPort != 2055 {
		t.Fatalf("initial mutation leaked into runtimeConfigState: %+v", snap.FlowBindings)
	}
	snap.FlowBindings[0].TenantID = "mutated-snap"
	*snap.FlowBindings[0].CollectorPort = 8888
	if got := state.Snapshot().FlowBindings[0]; got.TenantID != "t1" || *got.CollectorPort != 2055 {
		t.Fatalf("Snapshot mutation leaked into runtimeConfigState: %+v", got)
	}

	candidate := state.Snapshot()
	candidate.FlowBindings[0].ExporterEntityID = "e2"
	if err := state.Apply(context.Background(), 2, "c", candidate); control.CodeOf(err) != control.CodeRestartRequired {
		t.Fatalf("expected restart required on flow_bindings change, got %v", err)
	}

	emptyState := newRuntimeConfigState(applierBaseline(), lv)
	emptySliceCandidate := applierBaseline()
	emptySliceCandidate.FlowBindings = []config.FlowBindingConfig{}
	if err := emptyState.Apply(context.Background(), 2, "c", emptySliceCandidate); err != nil {
		t.Fatalf("empty FlowBindings slice should equal nil, got %v", err)
	}
}

func TestRuntimeApplierLogLevelPlusTransportAtomic(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	candidate := state.Snapshot()
	candidate.LogLevel = "WARN"
	candidate.Transport.MaxRequestBytes = 2_000_000
	if control.CodeOf(state.Apply(context.Background(), 1, "c", candidate)) != control.CodeRestartRequired {
		t.Fatal("expected restart required")
	}
	if lv.Level() != slog.LevelInfo || state.Snapshot().LogLevel != "INFO" {
		t.Fatal("partial logLevel mutation")
	}
}

func TestRuntimeApplierFailedReloadableLeavesCurrent(t *testing.T) {
	state := newRuntimeConfigState(applierBaseline(), nil)
	candidate := state.Snapshot()
	candidate.LogLevel = "DEBUG"
	if control.CodeOf(state.Apply(context.Background(), 1, "c", candidate)) != control.CodeApplyFailed {
		t.Fatal("expected apply failed")
	}
	if state.Snapshot().LogLevel != "INFO" {
		t.Fatal("current mutated after failed apply")
	}
}

func TestRuntimeApplierConcurrentSnapshotApply(t *testing.T) {
	lv := new(slog.LevelVar)
	_ = config.ApplyLogLevel(lv, "INFO")
	state := newRuntimeConfigState(applierBaseline(), lv)
	var wg sync.WaitGroup
	for i := 0; i < 32; i++ {
		wg.Add(2)
		go func() {
			defer wg.Done()
			_ = state.Snapshot()
		}()
		go func() {
			defer wg.Done()
			c := state.Snapshot()
			c.LogLevel = "DEBUG"
			_ = state.Apply(context.Background(), 1, "c", c)
		}()
	}
	wg.Wait()
}

func TestRuntimeConfigStateDeepCopiesMutableMembers(t *testing.T) {
	t.Parallel()
	initial := applierBaseline()
	state := newRuntimeConfigState(initial, nil)

	initial.Scheduler.Pools["NETWORK_POLL"] = config.PoolConfig{Workers: 99, QueueDepth: 99}
	initial.EnabledCapabilities[0] = sensorruntime.CapabilityICMP
	snapAfterMutateInitial := state.Snapshot()
	if snapAfterMutateInitial.Scheduler.Pools["NETWORK_POLL"].Workers != 2 {
		t.Fatalf("mutating initial after construct altered internal pools: %+v",
			snapAfterMutateInitial.Scheduler.Pools)
	}
	if snapAfterMutateInitial.EnabledCapabilities[0] != sensorruntime.CapabilitySNMP {
		t.Fatalf("mutating initial after construct altered capabilities: %v",
			snapAfterMutateInitial.EnabledCapabilities)
	}

	snap := state.Snapshot()
	snap.Scheduler.Pools["NETWORK_POLL"] = config.PoolConfig{Workers: 77, QueueDepth: 77}
	snap.EnabledCapabilities[0] = sensorruntime.CapabilitySyslog
	snap2 := state.Snapshot()
	if snap2.Scheduler.Pools["NETWORK_POLL"].Workers != 2 {
		t.Fatalf("mutating Snapshot pools altered internal state: %+v", snap2.Scheduler.Pools)
	}
	if snap2.EnabledCapabilities[0] != sensorruntime.CapabilitySNMP {
		t.Fatalf("mutating Snapshot capabilities altered internal state: %v", snap2.EnabledCapabilities)
	}
}

type loopFakeClient struct {
	mu       sync.Mutex
	fetchErr error
	calls    int
}

func (f *loopFakeClient) FetchControlDesiredState(ctx context.Context) (*coreclient.ControlDesiredState, error) {
	f.mu.Lock()
	f.calls++
	err := f.fetchErr
	f.mu.Unlock()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}
	if err != nil {
		return nil, err
	}
	return nil, nil // NO_DESIRED
}

func (f *loopFakeClient) AckControlAppliedState(context.Context, coreclient.ControlAppliedAckRequest) (coreclient.ControlAppliedAckResponse, error) {
	return coreclient.ControlAppliedAckResponse{}, nil
}

func (f *loopFakeClient) callCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.calls
}

func TestControlReconcileLoopSerialCancellation(t *testing.T) {
	client := &loopFakeClient{}
	store, err := control.NewStore(filepath.Join(t.TempDir(), "applied.json"))
	if err != nil {
		t.Fatal(err)
	}
	var concurrent, maxConcurrent int32
	applier := control.FuncApplier(func(context.Context, uint64, string, config.RuntimeConfig) error {
		cur := atomic.AddInt32(&concurrent, 1)
		for {
			old := atomic.LoadInt32(&maxConcurrent)
			if cur <= old || atomic.CompareAndSwapInt32(&maxConcurrent, old, cur) {
				break
			}
		}
		time.Sleep(2 * time.Millisecond)
		atomic.AddInt32(&concurrent, -1)
		return nil
	})
	metrics := &control.Metrics{}
	status := control.NewStatusTracker(metrics)
	rec, err := control.NewReconciler(client, store, applierBaseline(), applier, slog.Default(), metrics)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go runControlReconcileLoop(ctx, rec, status, 20*time.Millisecond, slog.Default(), done)

	deadline := time.Now().Add(time.Second)
	for client.callCount() < 2 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if client.callCount() < 1 {
		t.Fatal("expected at least one reconcile")
	}
	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("loop did not exit")
	}
	if atomic.LoadInt32(&maxConcurrent) > 1 {
		t.Fatalf("overlapping RunOnce: max=%d", maxConcurrent)
	}
	final := client.callCount()
	time.Sleep(50 * time.Millisecond)
	if client.callCount() != final {
		t.Fatalf("calls after cancel: before=%d after=%d", final, client.callCount())
	}
}

func TestControlReconcileLoopCoreFailureWaitsInterval(t *testing.T) {
	client := &loopFakeClient{fetchErr: context.DeadlineExceeded}
	store, err := control.NewStore(filepath.Join(t.TempDir(), "applied.json"))
	if err != nil {
		t.Fatal(err)
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	metrics := &control.Metrics{}
	status := control.NewStatusTracker(metrics)
	rec, err := control.NewReconciler(client, store, applierBaseline(), control.FuncApplier(func(context.Context, uint64, string, config.RuntimeConfig) error {
		return nil
	}), logger, metrics)
	if err != nil {
		t.Fatal(err)
	}
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		done := make(chan struct{})
		go runControlReconcileLoop(ctx, rec, status, 80*time.Millisecond, logger, done)
		t.Cleanup(func() {
			cancel()
			synctest.Wait()
			select {
			case <-done:
			default:
				t.Error("loop did not exit after cancellation")
			}
		})

		synctest.Wait()
		if got := client.callCount(); got != 1 {
			t.Fatalf("expected exactly one immediate reconcile: got=%d", got)
		}
		time.Sleep(80*time.Millisecond - time.Nanosecond)
		synctest.Wait()
		if got := client.callCount(); got != 1 {
			t.Fatalf("reconciled before interval: want=1 got=%d", got)
		}
		time.Sleep(time.Nanosecond)
		synctest.Wait()
		if got := client.callCount(); got != 2 {
			t.Fatalf("expected exactly two reconciles at interval: got=%d", got)
		}

		cancel()
		synctest.Wait()
		select {
		case <-done:
		default:
			t.Fatal("loop did not exit after cancellation")
		}
		time.Sleep(80 * time.Millisecond)
		synctest.Wait()
		if got := client.callCount(); got != 2 {
			t.Fatalf("calls after cancel: want=2 got=%d", got)
		}
	})
}
