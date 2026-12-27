package main

import (
	"bytes"
	"context"
	"log/slog"
	"strings"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/recurring"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

type blockedRecurringCore struct {
	entered chan struct{}
	once    sync.Once
}

func (c *blockedRecurringCore) FetchRecurringScheduleDesiredState(ctx context.Context) (coreclient.RecurringScheduleDesiredState, error) {
	c.once.Do(func() { close(c.entered) })
	<-ctx.Done()
	return coreclient.RecurringScheduleDesiredState{}, ctx.Err()
}
func (c *blockedRecurringCore) AckRecurringScheduleAppliedState(context.Context, int64, string) (coreclient.AppliedStateAck, error) {
	return coreclient.AppliedStateAck{}, nil
}

func TestProductionRecurringWithoutExecutionAdmissionRemainsBlocked(t *testing.T) {
	bootstrap, _, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP)
	cfg := testRuntime()
	cfg.SpoolPath = t.TempDir()
	var logs bytes.Buffer
	logger := slog.New(slog.NewTextHandler(&logs, nil))
	client := &blockedRecurringCore{entered: make(chan struct{})}
	runtime, err := startRecurringRuntime(context.Background(), cfg, time.Hour, bootstrap, client, logger)
	if err != nil || runtime == nil {
		t.Fatalf("blocking recurring admission must preserve Sensor startup: runtime=%v err=%v", runtime, err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	defer func() {
		if err := runtime.Shutdown(ctx); err != nil {
			t.Error(err)
		}
	}()
	select {
	case <-client.entered:
	case <-ctx.Done():
		t.Fatal("desired-state reconciliation did not continue")
	}
	_, err = bootstrap.RecurringGate.Execute(context.Background(), scheduler.Job{AssignmentKey: "recurring:fixture"})
	if err == nil || !strings.Contains(err.Error(), "SENSOR_RECURRING_AUTHORITY_UNAVAILABLE") {
		t.Fatalf("unproved execution admission configured gate: %v", err)
	}
	if !strings.Contains(logs.String(), "admission_status=BLOCKED") || !strings.Contains(logs.String(), "SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE") {
		t.Fatalf("missing visible blocked disposition: %s", logs.String())
	}
	if !bootstrap.registry.HasCapability(sensorruntime.CapabilitySNMP) {
		t.Fatal("recurring refusal disabled unrelated protocol registration")
	}
}

// The actual existing production transport implements the strict lease surface.
var _ recurring.LeaseClient = (*coreclient.Client)(nil)
