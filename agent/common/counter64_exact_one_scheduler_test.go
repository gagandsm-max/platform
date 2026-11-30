package common

import (
	"context"
	"encoding/json"
	"sync"
	"testing"
	"time"

	"platform/agent/common/client"
	"platform/agent/common/collector"
	"platform/agent/common/queue"
	"platform/agent/common/telemetry"
)

type exactOneCounterCollector struct {
	once sync.Once
}

func (c *exactOneCounterCollector) Name() string { return "counter64-exact-one-test" }

func (c *exactOneCounterCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var samples []telemetry.Sample
	c.once.Do(func() {
		one := uint64(1)
		samples = []telemetry.Sample{
			{MetricKey: "system.network.rx.bytes", Counter64: &one, Unit: "bytes"},
			{MetricKey: "system.cpu.utilization", Value: 0, Unit: "%"},
		}
	})
	return samples, nil
}

func TestAgentSchedulerPersistsExactOneWithOrdinaryScalar(t *testing.T) {
	cfg := testAgentConfig(t, freeLoopbackAddr(t))
	cfg.CollectionInterval = 20 * time.Millisecond
	cfg.CollectionTimeout = time.Second
	registry := singleCollectorRegistry(t, &exactOneCounterCollector{}, cfg.CollectionInterval, cfg.CollectionTimeout)
	svc, err := NewAgentService(cfg, testAgentIdent("agent-counter64-one"), client.NewUnavailableTransport("SENSOR_UNAVAILABLE_TEST"), nil, withCollectorRegistryForTest(registry))
	if err != nil {
		t.Fatalf("construct AgentService: %v", err)
	}
	if err := svc.Start(context.Background()); err != nil {
		t.Fatalf("start AgentService: %v", err)
	}
	stopped := false
	t.Cleanup(func() {
		if !stopped {
			_ = svc.Stop()
		}
	})

	deadline := time.NewTimer(3 * time.Second)
	ticker := time.NewTicker(5 * time.Millisecond)
	defer deadline.Stop()
	defer ticker.Stop()
	for svc.QueueStats().ActiveCount == 0 {
		select {
		case <-ticker.C:
		case <-deadline.C:
			t.Fatal("Agent scheduler did not durably admit Counter64 value 1 before deadline")
		}
	}
	if err := svc.Stop(); err != nil {
		t.Fatalf("stop AgentService: %v", err)
	}
	stopped = true

	reopened, err := queue.NewDurableQueue(cfg.QueueDir, cfg.MaxBufferRecords, cfg.MaxBufferBytes, cfg.MaxRecordBytes)
	if err != nil {
		t.Fatalf("reopen durable queue: %v", err)
	}
	records, err := reopened.ReadBatch(10, cfg.MaxBufferBytes)
	if err != nil {
		t.Fatalf("read reopened durable queue: %v", err)
	}
	if len(records) != 1 {
		t.Fatalf("reopened queue records=%d, want one mixed batch", len(records))
	}
	var batch struct {
		Observations []json.RawMessage `json:"observations"`
	}
	if err := json.Unmarshal(records[0].Payload, &batch); err != nil {
		t.Fatalf("decode durable collection batch: %v", err)
	}
	if len(batch.Observations) != 2 {
		t.Fatalf("reopened batch observations=%d, want Counter64 plus ordinary scalar", len(batch.Observations))
	}
	var counterCount, scalarCount int
	for _, raw := range batch.Observations {
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(raw, &fields); err != nil {
			t.Fatalf("decode durable observation: %v", err)
		}
		var metricKey string
		if err := json.Unmarshal(fields["metricKey"], &metricKey); err != nil {
			t.Fatalf("decode metricKey: %v", err)
		}
		switch metricKey {
		case "system.network.rx.bytes":
			counterCount++
			var kind, exact string
			if err := json.Unmarshal(fields["observationKind"], &kind); err != nil || kind != telemetry.ObservationKindCounter64 {
				t.Fatalf("Counter64 kind=%q err=%v body=%s", kind, err, raw)
			}
			if err := json.Unmarshal(fields["counterValue"], &exact); err != nil || exact != "1" {
				t.Fatalf("Counter64 value=%q err=%v body=%s", exact, err, raw)
			}
			if _, exists := fields["value"]; exists {
				t.Fatalf("Counter64 unexpectedly has numeric value: %s", raw)
			}
		case "system.cpu.utilization":
			scalarCount++
			if string(fields["value"]) != "0" {
				t.Fatalf("ordinary scalar zero changed: %s", raw)
			}
			if _, exists := fields["counterValue"]; exists {
				t.Fatalf("ordinary scalar unexpectedly has counterValue: %s", raw)
			}
			if _, exists := fields["observationKind"]; exists {
				t.Fatalf("ordinary scalar unexpectedly has observationKind: %s", raw)
			}
		default:
			t.Fatalf("unexpected observation after queue reopen: %s", raw)
		}
	}
	if counterCount != 1 || scalarCount != 1 {
		t.Fatalf("reopened mixed batch contains counters=%d scalars=%d, want 1 each", counterCount, scalarCount)
	}
}

var _ collector.HostCollector = (*exactOneCounterCollector)(nil)
