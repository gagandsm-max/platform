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

// startRecurringRuntime uses Core-issued durable exclusive execution leases.
// A metadata-only/legacy client remains BLOCKED; other Sensor paths stay available.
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
	ctx, cancel := context.WithCancel(ctx)
	runtime := &recurringRuntime{syncer: syncer, cancel: cancel, done: make(chan struct{})}
	leaseClient, supported := client.(recurring.LeaseClient)
	if !supported {
		logger.Warn("Recurring execution blocked; desired-state synchronization remains active", "admission_status", "BLOCKED", "error_code", "SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE")
		syncer.Start(ctx)
		close(runtime.done)
		return runtime, nil
	}
	admission, err := recurring.NewCoreLeaseAdmission(leaseClient, cfg.SensorID)
	if err != nil {
		cancel()
		return nil, err
	}
	emitter, err := recurring.NewEmitter(syncer, engine, bootstrap.Scheduler, nil, recurring.EmitterConfig{Admission: admission})
	if err != nil {
		cancel()
		return nil, err
	}
	bootstrap.RecurringGate.ConfigureLeaseAuthority(admission)
	bootstrap.RecurringGate.Configure(syncer, engine)
	logger.Info("Recurring execution requires Core-issued exclusive leases", "admission_status", "CORE_LEASE_REQUIRED", "error_code", "SENSOR_POLL_LEASE_CONTROL_ACTIVE")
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
					logger.Debug("Recurring execution admission refused", "error_code", "SENSOR_RECURRING_ADMISSION_REFUSED")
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
