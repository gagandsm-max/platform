package discovery

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"net"
	"strings"
	"sync"
	"time"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

type CoreDiscoveryClient interface {
	FetchDiscoveryTask(ctx context.Context) (coreclient.DiscoveryTaskResponse, error)
	SubmitDiscoveryResults(ctx context.Context, results coreclient.DiscoveryResultSubmission, correlationID string) (coreclient.DiscoveryResultAck, error)
}

type lifecycleState int

const (
	lifecycleIdle lifecycleState = iota
	lifecycleRunning
	lifecycleStopped
)

type Service struct {
	results      *spool.DiskSpool
	pollMu       sync.Mutex
	sensorID     string
	client       CoreDiscoveryClient
	executor     *Executor
	pollInterval time.Duration
	logger       *slog.Logger
	stopCh       chan struct{}
	mu           sync.Mutex
	state        lifecycleState
	cancel       context.CancelFunc
	wg           sync.WaitGroup
}

func NewService(sensorID string, client CoreDiscoveryClient, executor *Executor, pollInterval time.Duration, logger *slog.Logger) *Service {
	if pollInterval <= 0 {
		pollInterval = 5 * time.Second
	}
	if logger == nil {
		logger = slog.Default()
	}
	return &Service{
		sensorID: sensorID, client: client, executor: executor, pollInterval: pollInterval,
		logger: logger, stopCh: make(chan struct{}),
	}
}

// Start launches the discovery poll worker at most once. Concurrent Start is safe; Start after
// Stop is a no-op under the single-start contract.
func (s *Service) Start(ctx context.Context) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.state != lifecycleIdle {
		return
	}
	ctx, s.cancel = context.WithCancel(ctx)
	s.state = lifecycleRunning
	s.logger.Info("Starting sensor discovery worker loop",
		"safe_context", map[string]any{"interval_ms": s.pollInterval.Milliseconds()})
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		ticker := time.NewTicker(s.pollInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				if err := s.PollOnce(ctx); err != nil {
					code := safeErrorCode(err)
					if strings.HasPrefix(code, "SPOOL_") || strings.HasPrefix(code, "DISCOVERY_ACK_") || strings.HasPrefix(code, "DISCOVERY_RESULT_") || strings.HasPrefix(code, "DISCOVERY_PENDING_") {
						s.logger.Warn("Discovery result custody requires attention", "error_code", code)
					} else {
						s.logger.Debug("Discovery poll completed with classified failure", "error_code", code)
					}
				}
			case <-s.stopCh:
				s.logger.Info("Sensor discovery worker loop exiting")
				return
			case <-ctx.Done():
				return
			}
		}
	}()
}

// PollOnce is serialized by the service loop. Core atomically claims one assigned task and
// supplies the authoritative assignment fence; no local autonomous target discovery occurs.
func (s *Service) PollOnce(ctx context.Context) error {
	s.pollMu.Lock()
	defer s.pollMu.Unlock()
	if s.client == nil || s.executor == nil {
		return fmt.Errorf("DISCOVERY_RUNTIME_NOT_INITIALIZED")
	}
	if err := s.deliverPending(ctx); err != nil {
		return err
	}
	if s.results != nil {
		used, err := s.results.CheckStorageUsage()
		if err != nil {
			return err
		}
		if used >= 80 {
			return fmt.Errorf("DISCOVERY_RESULT_STORAGE_PROTECTION")
		}
	}
	taskResp, err := s.client.FetchDiscoveryTask(ctx)
	if err != nil {
		return err
	}
	if !taskResp.HasTask {
		return nil
	}
	if taskResp.RequestID == "" || taskResp.TenantID == "" || taskResp.AssignmentVersion == 0 || taskResp.AssignmentVersion > 9007199254740991 {
		return fmt.Errorf("DISCOVERY_TASK_CONTRACT_INVALID")
	}
	if s.results == nil {
		return fmt.Errorf("DISCOVERY_RESULT_STORE_UNAVAILABLE")
	}

	leaseCtx, releaseLease, err := guardDiscoveryLease(ctx, taskResp, s.client)
	if err != nil {
		return err
	}
	defer releaseLease()
	ctx = leaseCtx

	s.logger.Info("Received fenced discovery task from Core",
		"request_id", taskResp.RequestID,
		"tenant_id", taskResp.TenantID,
		"safe_context", map[string]any{
			"assignment_version": taskResp.AssignmentVersion,
			"target_count":       len(taskResp.Targets),
		})

	targets := make([]Target, len(taskResp.Targets))
	for i, address := range taskResp.Targets {
		targets[i] = Target{Address: address, Type: targetType(address)}
	}
	task := Task{
		TaskID: taskResp.RequestID, RequestID: taskResp.RequestID, TenantID: taskResp.TenantID,
		CorrelationID: taskResp.CorrelationID, AssignmentVersion: taskResp.AssignmentVersion,
		Targets: targets, RequestedMethods: taskResp.RequestedMethods,
		CredentialProfileRef: taskResp.CredentialProfileRef, SNMPPort: taskResp.SNMPPort,
		Timeout: time.Duration(taskResp.TimeoutMS) * time.Millisecond, MaxRetries: taskResp.MaxRetries,
	}
	payload, err := json.Marshal(task)
	if err != nil {
		return fmt.Errorf("DISCOVERY_TASK_ENCODE_FAILED")
	}
	execution, err := s.executor.Execute(ctx, scheduler.Job{
		JobID: scheduler.JobID(task.RequestID), AssignmentKey: scheduler.AssignmentKey("discovery:" + task.RequestID),
		TenantID: scheduler.TenantID(task.TenantID), Kind: JobKindDiscovery, Class: scheduler.ClassDiscovery,
		AssignmentVersion: task.AssignmentVersion, Timeout: task.Timeout, Payload: payload,
	})
	if err != nil {
		return err
	}
	var result Result
	if err := json.Unmarshal(execution.Payload, &result); err != nil {
		return fmt.Errorf("DISCOVERY_RESULT_DECODE_FAILED")
	}

	evidencePayloads := make([]coreclient.DiscoveryEvidencePayload, len(result.Evidence))
	for i, ev := range result.Evidence {
		evidencePayloads[i] = coreclient.DiscoveryEvidencePayload{
			Target: ev.TargetAddress, Protocol: ev.Protocol, Method: ev.Method, Status: ev.Status,
			ReachabilityKind: ev.ReachabilityKind, TechnicalCode: ev.TechnicalCode,
			Attributes: ev.Attributes, RawEvidence: ev.RawEvidence, DurationMS: ev.DurationMs,
		}
	}
	submission := coreclient.DiscoveryResultSubmission{
		RequestID: task.RequestID, AssignmentVersion: task.AssignmentVersion,
		Status: result.Status, FailureReason: result.FailureReason, Evidence: evidencePayloads,
	}
	if err := s.retainResult(submission, task.CorrelationID); err != nil {
		return err
	}
	if ctx.Err() != nil {
		return fmt.Errorf("DISCOVERY_ASSIGNMENT_EXPIRED")
	}
	return s.deliverPending(ctx)
}

func targetType(address string) string {
	if ip := net.ParseIP(address); ip != nil {
		if ip.To4() != nil {
			return "IPV4"
		}
		return "IPV6"
	}
	return "HOSTNAME"
}

func safeErrorCode(err error) string {
	if err == nil {
		return ""
	}
	if code := spool.CodeOf(err); code != "" {
		return string(code)
	}
	switch err.Error() {
	case "DISCOVERY_RESULT_STORAGE_PROTECTION", "DISCOVERY_ACK_IDENTITY_INVALID", "DISCOVERY_ACK_INVALID", "DISCOVERY_RESULT_STORE_UNAVAILABLE", "DISCOVERY_RESULT_STORE_IDENTITY_INVALID", "DISCOVERY_PENDING_RESULT_INVALID", "DISCOVERY_RESULT_BOUND_EXCEEDED", "DISCOVERY_ASSIGNMENT_EXPIRED":
		return err.Error()
	}
	if coreclient.IsCode(err, coreclient.CodeAuthentication) {
		return string(coreclient.CodeAuthentication)
	}
	if coreclient.IsCode(err, coreclient.CodeAuthorization) {
		return string(coreclient.CodeAuthorization)
	}
	if coreclient.IsCode(err, coreclient.CodeTimeout) {
		return string(coreclient.CodeTimeout)
	}
	if coreclient.IsTransient(err) {
		return "DISCOVERY_CORE_TEMPORARY"
	}
	return "DISCOVERY_OPERATION_FAILED"
}

// Stop is idempotent and synchronized with Start so Wait cannot race a late wg.Add.
// After Stop returns, no discovery worker remains. Stop-before-Start leaves the service
// permanently stopped under the single-start contract.
func (s *Service) Stop() {
	s.mu.Lock()
	switch s.state {
	case lifecycleStopped:
		s.mu.Unlock()
		s.wg.Wait()
		return
	case lifecycleIdle:
		s.state = lifecycleStopped
		s.mu.Unlock()
		return
	case lifecycleRunning:
		close(s.stopCh)
		if s.cancel != nil {
			s.cancel()
		}
		s.state = lifecycleStopped
		s.mu.Unlock()
		s.wg.Wait()
		return
	default:
		s.mu.Unlock()
		return
	}
}
