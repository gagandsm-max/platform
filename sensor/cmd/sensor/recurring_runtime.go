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

// startRecurringRuntime reuses the one production scheduler and its registered
// protocol executors. An absent governed SNMP secret resolver refuses SNMP work;
// ICMP needs no reusable credentials and uses the durable observation route.
func startRecurringRuntime(ctx context.Context, cfg config.RuntimeConfig, interval time.Duration, bootstrap *snmpBootstrap, client recurring.CoreClient, logger *slog.Logger) (*recurringRuntime, error) {
	if bootstrap == nil || bootstrap.Runtime == nil || bootstrap.RecurringGate == nil || (bootstrap.ICMP == nil && bootstrap.SNMP == nil) {
		return nil, nil
	}
	engine := recurring.NewDueEngine()
	syncer, err := recurring.New(recurring.SyncerConfig{Dir: filepath.Join(cfg.SpoolPath, "recurring"), PollInterval: interval, Logger: logger, Fencer: bootstrap.Scheduler}, client, engine)
	if err != nil {
		return nil, err
	}
	emitter, err := recurring.NewEmitter(syncer, engine, bootstrap.Scheduler, nil, recurring.EmitterConfig{})
	if err != nil {
		return nil, err
	}
	bootstrap.RecurringGate.Configure(syncer, engine)
	ctx, cancel := context.WithCancel(ctx)
	runtime := &recurringRuntime{syncer: syncer, cancel: cancel, done: make(chan struct{})}
	syncer.Start(ctx)
	go func() {
		defer close(runtime.done)
		ticker := time.NewTicker(250 * time.Millisecond)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case now := <-ticker.C:
				if err := emitter.Tick(ctx, now.UTC()); err != nil {
					logger.Debug("Recurring emission refused", "error_code", "SENSOR_RECURRING_ADMISSION_REFUSED")
				}
			}
		}
	}()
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
