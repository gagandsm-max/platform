package recurring

import (
	"bytes"
	"context"
	"errors"
	"platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
	"strings"
	"sync"
	"time"
)

// ExecutionGate binds recurring admission to the current durable Core state,
// then delegates to the existing runtime registry and durable protocol executor.
// It owns no workers, process custody, runtime locks or network transports.
type ExecutionGate struct {
	base     scheduler.Executor
	mu       sync.RWMutex
	provider AppliedStateProvider
	engine   *DueEngine
}

func NewExecutionGate(base scheduler.Executor) *ExecutionGate { return &ExecutionGate{base: base} }
func (g *ExecutionGate) Configure(provider AppliedStateProvider, engine *DueEngine) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.provider = provider
	g.engine = engine
}
func (g *ExecutionGate) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	if g == nil || g.base == nil {
		return scheduler.ExecutionResult{}, scheduler.Permanent(errors.New("SENSOR_RECURRING_EXECUTOR_UNAVAILABLE"))
	}
	if !strings.HasPrefix(string(job.AssignmentKey), "recurring:") {
		return g.base.Execute(ctx, job)
	}
	g.mu.RLock()
	provider, engine := g.provider, g.engine
	g.mu.RUnlock()
	if provider == nil || engine == nil {
		return scheduler.ExecutionResult{}, scheduler.Permanent(errors.New("SENSOR_RECURRING_AUTHORITY_UNAVAILABLE"))
	}
	applied := provider.Applied()
	valid := applied.CoreAuthorityEstablished && applied.Generation > 0 && uint64(applied.Generation) == job.AssignmentVersion
	found := false
	for _, d := range applied.Definitions {
		if string(job.AssignmentKey) == "recurring:"+d.AssignmentID && string(job.TenantID) == d.TenantID && string(job.EntityID) == d.EntityID && string(job.Kind) == d.Protocol && job.Class == scheduler.ClassNetworkPoll {
			if err := ValidateDefinition(d); err != nil {
				break
			}
			var expected []byte
			var err error
			switch d.Protocol {
			case ProtocolICMP:
				expected, err = encodeICMPPlan(d)
			case ProtocolSNMP:
				request, decodeErr := snmp.DecodeSchedulerPayload(job.Payload, MaxDesiredBytes)
				if decodeErr != nil {
					break
				}
				request, err = buildSNMPRequest(d, request.Credentials)
				if err == nil {
					expected, err = snmp.EncodeSchedulerPayload(request)
				}
			}
			found = err == nil && len(expected) > 0 && bytes.Equal(job.Payload, expected) && job.Timeout == time.Duration(d.ExecutionTimeoutMs)*time.Millisecond
			break
		}
	}
	if !valid || !found {
		return scheduler.ExecutionResult{}, scheduler.Permanent(errors.New("SENSOR_RECURRING_ASSIGNMENT_STALE"))
	}
	result, err := g.base.Execute(ctx, job)
	engine.MarkFinishedGeneration(strings.TrimPrefix(string(job.AssignmentKey), "recurring:"), job.AssignmentVersion, time.Now().UTC(), err == nil)
	return result, err
}
