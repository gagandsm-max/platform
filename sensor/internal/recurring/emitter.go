package recurring

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	"strconv"
	"strings"
	"sync"
	"time"

	"platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
)

// JobSubmitter is the narrow scheduler surface used by the emitter.
type JobSubmitter interface {
	Submit(job scheduler.Job) (scheduler.Submission, error)
}

// CredentialResolver materializes governed credential profile secrets at submit time.
type CredentialResolver interface {
	Resolve(tenantID, profileRef string) (snmp.Credentials, error)
}

// AppliedStateProvider supplies the currently applied recurring state.
type AppliedStateProvider interface {
	Applied() AppliedState
}

// Emitter evaluates due work and submits ordinary scheduler jobs.
type Emitter struct {
	admission ExecutionAdmission
	provider  AppliedStateProvider
	engine    *DueEngine
	submitter JobSubmitter
	resolver  CredentialResolver
	metrics   *Metrics
	leaseTTL  time.Duration
	mu        sync.Mutex
}

// EmitterConfig configures the recurring emitter.
type EmitterConfig struct {
	Admission ExecutionAdmission
	LeaseTTL  time.Duration
	Metrics   *Metrics
}

// NewEmitter constructs an emitter. leaseTTL defaults to 30s when unset.
func NewEmitter(provider AppliedStateProvider, engine *DueEngine, submitter JobSubmitter, resolver CredentialResolver, cfg EmitterConfig) (*Emitter, error) {
	if provider == nil || engine == nil || submitter == nil {
		return nil, fmt.Errorf("%s: provider, engine, submitter and resolver are required", ErrCodeInvalidConfig)
	}
	if cfg.LeaseTTL <= 0 {
		cfg.LeaseTTL = 30 * time.Second
	}
	if cfg.Metrics == nil {
		cfg.Metrics = &Metrics{}
	}
	return &Emitter{
		admission: cfg.Admission,
		provider:  provider,
		engine:    engine,
		submitter: submitter,
		resolver:  resolver,
		metrics:   cfg.Metrics,
		leaseTTL:  cfg.LeaseTTL,
	}, nil
}

// Tick evaluates applied definitions and submits due SNMP work.
func (e *Emitter) Tick(ctx context.Context, now time.Time) error {
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	e.mu.Lock()
	defer e.mu.Unlock()

	applied := e.provider.Applied()
	e.metrics.SetAppliedGeneration(applied.Generation)
	e.metrics.SetActiveDefinitions(int64(len(applied.Definitions)))

	due := e.engine.Evaluate(now, applied.Definitions)
	e.metrics.AddDueWork(uint64(len(due)))

	var refused []error
	for _, work := range due {
		if err := ctx.Err(); err != nil {
			return errors.Join(append(refused, err)...)
		}
		if work.MissedSkipped > 0 {
			e.metrics.AddSkippedCoalesced(uint64(work.MissedSkipped))
		}
		if work.FreshnessDebt {
			e.metrics.AddOverdueFreshnessDebt(1)
		}
		var job scheduler.Job
		var err error
		if e.admission != nil {
			job, err = e.admission.Admit(ctx, work, applied, func(resolver CredentialResolver) (scheduler.Job, error) {
				return e.buildJobWithResolver(work, applied.Generation, now, resolver)
			})
		} else {
			job, err = e.buildJob(work, applied.Generation, now)
		}
		if err != nil {
			refused = append(refused, errors.New("SENSOR_RECURRING_PLAN_OR_CREDENTIAL_REFUSED"))
			continue
		}
		timeout := time.Duration(work.Definition.ExecutionTimeoutMs) * time.Millisecond
		until := now.Add(timeout)
		if until.Before(now.Add(e.leaseTTL)) {
			until = now.Add(e.leaseTTL)
		}
		if e.admission != nil {
			until = job.LeaseExpiresAt
		}
		err = e.engine.Admit(work.Definition.AssignmentID, uint64(applied.Generation), work.CurrentDue, now, until, func() error { _, err := e.submitter.Submit(job); return err })
		if err != nil {
			if e.admission != nil {
				e.admission.Refuse(ctx, job)
			}
			if scheduler.IsCode(err, scheduler.CodeQueueFull) || scheduler.IsCode(err, scheduler.CodeTrackingCapacity) {
				e.metrics.AddQueueAdmissionRejected(1)
			}
			continue
		}
		e.metrics.AddSubmitted(1)
	}
	return errors.Join(refused...)
}

func (e *Emitter) buildJob(work DueWork, generation int64, now time.Time) (scheduler.Job, error) {
	return e.buildJobWithResolver(work, generation, now, e.resolver)
}
func (e *Emitter) buildJobWithResolver(work DueWork, generation int64, now time.Time, resolver CredentialResolver) (scheduler.Job, error) {
	def := work.Definition
	if def.Protocol == ProtocolICMP && def.ICMP != nil {
		if err := ValidateDefinition(def); err != nil {
			return scheduler.Job{}, err
		}
		payload, err := encodeICMPPlan(def)
		if err != nil {
			return scheduler.Job{}, err
		}
		return scheduler.Job{JobID: scheduler.JobID(def.AssignmentID + "@" + strconv.FormatInt(work.CurrentDue.UnixNano(), 10)), AssignmentKey: scheduler.AssignmentKey("recurring:" + def.AssignmentID), TenantID: scheduler.TenantID(def.TenantID), EntityID: scheduler.EntityID(def.EntityID), Kind: protocolicmp.JobKind, Class: scheduler.ClassNetworkPoll, AssignmentVersion: uint64(generation), LeaseExpiresAt: now.Add(e.leaseTTL), Timeout: time.Duration(def.ExecutionTimeoutMs) * time.Millisecond, Payload: payload}, nil
	}
	if def.Protocol != ProtocolSNMP || def.SNMP == nil {
		return scheduler.Job{}, fmt.Errorf("%s: only SNMP definitions are supported in Slice A", ErrCodeInvalidDesired)
	}
	if resolver == nil {
		return scheduler.Job{}, errors.New("SENSOR_RECURRING_CREDENTIAL_RESOLVER_UNAVAILABLE")
	}
	creds, err := resolver.Resolve(def.TenantID, def.CredentialProfileRef)
	if err != nil {
		return scheduler.Job{}, err
	}
	req, err := buildSNMPRequest(def, creds)
	if err != nil {
		return scheduler.Job{}, err
	}
	payload, err := snmp.EncodeSchedulerPayload(req)
	if err != nil {
		return scheduler.Job{}, err
	}

	class := scheduler.ExecutionClass(def.ExecutionClass)
	if class == "" {
		class = scheduler.ClassNetworkPoll
	}
	timeout := time.Duration(def.ExecutionTimeoutMs) * time.Millisecond
	jobID := def.AssignmentID + "@" + strconv.FormatInt(work.CurrentDue.UnixNano(), 10)
	return scheduler.Job{
		JobID:             scheduler.JobID(jobID),
		AssignmentKey:     scheduler.AssignmentKey("recurring:" + def.AssignmentID),
		TenantID:          scheduler.TenantID(def.TenantID),
		EntityID:          scheduler.EntityID(def.EntityID),
		Kind:              snmp.SchedulerJobKind,
		Class:             class,
		AssignmentVersion: uint64(generation),
		LeaseExpiresAt:    now.Add(e.leaseTTL),
		Timeout:           timeout,
		Payload:           payload,
	}, nil
}

func buildSNMPRequest(def RecurringDefinition, creds snmp.Credentials) (snmp.Request, error) {
	p := def.SNMP
	op := snmp.Operation(strings.ToUpper(p.Operation))
	req := snmp.Request{
		Target:           p.Target,
		Port:             p.Port,
		Version:          snmp.Version(p.Version),
		Credentials:      creds,
		OIDs:             append([]string(nil), p.OIDs...),
		Operation:        op,
		Timeout:          time.Duration(p.TimeoutMs) * time.Millisecond,
		ExecutionTimeout: time.Duration(def.ExecutionTimeoutMs) * time.Millisecond,
		Retry: snmp.RetryPolicy{
			MaxAttempts:    1,
			InitialBackoff: 0,
			MaxBackoff:     0,
			JitterFraction: 0,
		},
		Limits: snmp.Limits{
			MaxOIDs:            p.Limits.MaxOIDs,
			MaxWalkEntries:     p.Limits.MaxWalkEntries,
			MaxBulkRepetitions: p.Limits.MaxBulkRepetitions,
			MaxResults:         p.Limits.MaxResults,
			MaxResultBytes:     p.Limits.MaxResultBytes,
		},
		CorrelationID: def.AssignmentID,
	}
	return req, nil
}

func encodeICMPPlan(def RecurringDefinition) ([]byte, error) {
	p := def.ICMP
	return json.Marshal(struct {
		SchemaVersion          int    `json:"schemaVersion"`
		Target                 string `json:"target"`
		IPVersion              int    `json:"ipVersion"`
		Samples                int    `json:"samples"`
		TimeoutMillis          int64  `json:"timeoutMillis"`
		IntervalMillis         int64  `json:"intervalMillis"`
		PayloadBytes           int    `json:"payloadBytes"`
		ExecutionTimeoutMillis int64  `json:"executionTimeoutMillis"`
	}{1, p.Target, p.IPVersion, p.Samples, p.TimeoutMs, 0, 64, def.ExecutionTimeoutMs})
}
