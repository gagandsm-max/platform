package main

import (
	"context"
	"log/slog"
	"path/filepath"
	"platform/sensor/internal/config"
	"platform/sensor/internal/recurring"
	"time"
)

type recurringRuntime struct {
	syncer *recurring.Syncer
	cancel context.CancelFunc
	done   chan struct{}
}

// startRecurringRuntime reconciles desired state without admitting recurring work.
// Desired-state binding is not poll-grant execution admission: the existing
// grant delivery/one-owner policy must authorize execution before the gate or
// emitter can be enabled. Other registered protocol paths remain available.
func startRecurringRuntime(ctx context.Context, cfg config.RuntimeConfig, interval time.Duration, bootstrap *snmpBootstrap, client recurring.CoreClient, logger *slog.Logger) (*recurringRuntime, error) {
	if bootstrap == nil || bootstrap.Runtime == nil || bootstrap.RecurringGate == nil || (bootstrap.ICMP == nil && bootstrap.SNMP == nil) {
		return nil, nil
	}
	engine := recurring.NewDueEngine()
	syncer, err := recurring.New(recurring.SyncerConfig{Dir: filepath.Join(cfg.SpoolPath, "recurring"), PollInterval: interval, Logger: logger, Fencer: bootstrap.Scheduler}, client, engine)
	if err != nil {
		return nil, err
	}
	if logger == nil {
		logger = slog.Default()
	}
	logger.Warn("Recurring execution blocked; desired-state synchronization remains active",
		"admission_status", "BLOCKED", "error_code", "SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE")
	// Leave RecurringGate unconfigured and do not create an emitter. In
	// particular, durable desired state and a metadata-only bound grant cannot
	// promote themselves into execution authority after restart/Core outage.
	ctx, cancel := context.WithCancel(ctx)
	runtime := &recurringRuntime{syncer: syncer, cancel: cancel, done: make(chan struct{})}
	syncer.Start(ctx)
	close(runtime.done) // No emission goroutine was admitted; Syncer owns its join.
	return runtime, nil
}
func (r *recurringRuntime) Shutdown(ctx context.Context) error {
	r.cancel()
	if err := r.syncer.Shutdown(ctx); err != nil {
		return err
	}
	select {
	case <-r.done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}
