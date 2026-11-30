package syntheticintegration

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"

	"platform/sensor/internal/observation"
	protocolsynthetic "platform/sensor/internal/protocol/synthetic"
	"platform/sensor/internal/scheduler"
)

const RecordType = "synthetic_observation_v1"

type DurableConfig struct {
	SensorID         string
	MaxEnvelopeBytes int
}

// DurableExecutor wraps the protocol synthetic executor and writes successful
// (and collection-failed) results onto the Sensor observation sink.
type DurableExecutor struct {
	base *protocolsynthetic.Executor
	sink observation.Sink
	cfg  DurableConfig
}

var _ scheduler.Executor = (*DurableExecutor)(nil)

func NewDurableExecutor(base *protocolsynthetic.Executor, sink observation.Sink, cfg DurableConfig) (*DurableExecutor, error) {
	if base == nil || sink == nil || strings.TrimSpace(cfg.SensorID) == "" || len(cfg.SensorID) > 256 || cfg.MaxEnvelopeBytes <= 0 || sink.MaxPayloadBytes() <= 0 {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_INVALID_CONFIG: executor, sink, sensor identity and positive envelope bound are required")
	}
	return &DurableExecutor{base: base, sink: sink, cfg: cfg}, nil
}

func (e *DurableExecutor) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	if e == nil || e.base == nil || e.sink == nil {
		return scheduler.ExecutionResult{}, scheduler.Permanent(fmt.Errorf("SYNTHETIC_INTEGRATION_INVALID_CONFIG: durable executor is not initialized"))
	}
	if ctx == nil {
		return scheduler.ExecutionResult{}, scheduler.Permanent(fmt.Errorf("SYNTHETIC_INTEGRATION_INVALID_CONTEXT"))
	}
	started := time.Now().UTC()
	result, sourceErr := e.base.Execute(ctx, job)
	completed := time.Now().UTC()
	status, quality := "COLLECTED", "GOOD"
	payload := result.Payload
	if sourceErr != nil {
		status, quality = "COLLECTION_FAILED", "UNKNOWN"
		if len(payload) == 0 {
			payload, _ = json.Marshal(map[string]any{
				"schemaVersion": 1,
				"error":         sourceErr.Error(),
				"startedAt":     started,
				"completedAt":   completed,
			})
		}
		if ctx.Err() != nil {
			return scheduler.ExecutionResult{}, sourceErr
		}
	}
	protocol := string(job.Kind)
	env := observation.Envelope{
		SchemaVersion: observation.SchemaVersion,
		BatchID:       fmt.Sprintf("syn-%d", completed.UnixNano()),
		RecordType:    RecordType,
		CollectedAt:   completed,
		SensorID:      e.cfg.SensorID,
		TenantID:      string(job.TenantID),
		EntityID:      string(job.EntityID),
		Job: observation.JobCorrelation{
			JobID: string(job.JobID), AssignmentKey: string(job.AssignmentKey),
			AssignmentVersion: job.AssignmentVersion, Attempt: job.Attempt,
		},
		Protocol: protocol, ProtocolVersion: "1", Operation: string(job.Kind),
		Status: status, Quality: quality, ProtocolSchemaVersion: 1, ProtocolPayload: payload,
	}
	limit := e.cfg.MaxEnvelopeBytes
	if e.sink.MaxPayloadBytes() < limit {
		limit = e.sink.MaxPayloadBytes()
	}
	if _, err := observation.EncodeBounded(ctx, env, limit); err != nil {
		if ctx.Err() != nil {
			return scheduler.ExecutionResult{}, ctx.Err()
		}
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}
	receipt, err := e.sink.Write(ctx, env)
	if err != nil {
		if ctx.Err() != nil {
			return scheduler.ExecutionResult{}, ctx.Err()
		}
		return scheduler.ExecutionResult{}, scheduler.Permanent(fmt.Errorf("SYNTHETIC_INTEGRATION_STORAGE_UNAVAILABLE: %w", err))
	}
	if sourceErr != nil {
		return scheduler.ExecutionResult{}, sourceErr
	}
	acked, _ := json.Marshal(receipt)
	return scheduler.ExecutionResult{Payload: acked}, nil
}
