package sshmon

import (
	"context"
	"errors"
	"log/slog"
	"strings"
	"sync"
	"time"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/ncm"
)

// CoreClient is the part of the Core client the monitor needs.
type CoreClient interface {
	FetchSSHMonitorTask(ctx context.Context) (coreclient.SSHMonitorTask, error)
	SubmitSSHMonitorResult(ctx context.Context, result coreclient.SSHMonitorResult) error
}

const (
	// workers bounds concurrent SSH sessions. A healthy server takes a little over a second, so this
	// covers several hundred servers on a 60 second interval.
	workers        = 16
	submitAttempts = 3
	maxOutput      = 1 << 20
)

// Service pulls due servers from Core and reads them.
type Service struct {
	client       CoreClient
	pollInterval time.Duration
	retryDelay   time.Duration
	logger       *slog.Logger

	mu      sync.Mutex
	cancel  context.CancelFunc
	stopped bool
	wg      sync.WaitGroup
}

func NewService(client CoreClient, pollInterval time.Duration, logger *slog.Logger) *Service {
	if pollInterval <= 0 {
		pollInterval = 5 * time.Second
	}
	if logger == nil {
		logger = slog.Default()
	}
	return &Service{client: client, pollInterval: pollInterval, retryDelay: time.Second, logger: logger}
}

// Start launches the workers at most once; Start after Stop does nothing.
func (s *Service) Start(ctx context.Context) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancel != nil || s.stopped {
		return
	}
	ctx, s.cancel = context.WithCancel(ctx)
	for range workers {
		s.wg.Add(1)
		go s.work(ctx)
	}
}

// Stop cancels sessions in progress and waits for the workers.
func (s *Service) Stop() {
	s.mu.Lock()
	s.stopped = true
	if s.cancel != nil {
		s.cancel()
	}
	s.mu.Unlock()
	s.wg.Wait()
}

func (s *Service) work(ctx context.Context) {
	defer s.wg.Done()
	for {
		busy, err := s.PollOnce(ctx)
		if err != nil {
			s.logger.Debug("SSH monitor poll failed", "error_code", "SSHMON_POLL_FAILED")
		}
		if busy && err == nil && ctx.Err() == nil {
			continue
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(s.pollInterval):
		}
	}
}

// PollOnce claims at most one server, reads it and reports the outcome. busy reports whether there
// was work.
func (s *Service) PollOnce(ctx context.Context) (busy bool, err error) {
	task, err := s.client.FetchSSHMonitorTask(ctx)
	if err != nil || !task.HasTask {
		return false, err
	}
	defer clear(task.Secret)
	if task.LeaseID == "" || task.EntityID == "" {
		return true, errors.New("SSHMON_TASK_CONTRACT_INVALID")
	}
	result := coreclient.SSHMonitorResult{LeaseID: task.LeaseID, EntityID: task.EntityID}
	result.Measurements, result.HostKeySHA256, result.ErrorCode = collect(ctx, task)
	if result.ErrorCode != "" {
		s.logger.Info("SSH monitoring of a server failed",
			"safe_context", map[string]any{"entity_id": task.EntityID, "error_code": result.ErrorCode})
	}
	for attempt := 1; ; attempt++ {
		err = s.client.SubmitSSHMonitorResult(ctx, result)
		if err == nil || attempt == submitAttempts || !coreclient.IsTransient(err) {
			return true, err
		}
		select {
		case <-ctx.Done():
			return true, ctx.Err()
		case <-time.After(s.retryDelay):
		}
	}
}

func collect(ctx context.Context, task coreclient.SSHMonitorTask) ([]coreclient.SSHMeasurement, string, string) {
	// No recorded key yet: read it and stop. Core records it and the next run logs in.
	if task.HostKeySHA256 == "" {
		fingerprint, err := ncm.ProbeHostKey(ctx, task.Address, task.Port, ncm.Options{})
		if err != nil {
			return nil, "", errorCode(err)
		}
		return nil, fingerprint, ""
	}
	script, err := command(task.Services)
	if err != nil {
		return nil, "", err.Error()
	}
	out, err := ncm.RunCommand(ctx, ncm.Request{
		Address: task.Address, Port: task.Port, Username: task.Username, AuthKind: task.AuthKind,
		Secret: task.Secret, HostKeyPolicy: task.HostKeyPolicy, HostKeySHA256: task.HostKeySHA256,
	}, script, ncm.Options{MaxBytes: maxOutput})
	defer clear(out.Output)
	if err != nil {
		return nil, out.HostKeySHA256, errorCode(err)
	}
	measurements, err := parse(string(out.Output))
	if err != nil {
		return nil, out.HostKeySHA256, err.Error()
	}
	return measurements, out.HostKeySHA256, ""
}

func errorCode(err error) string {
	code := ncm.CodeConnectFailed
	var classified *ncm.Error
	if errors.As(err, &classified) {
		code = classified.Code
	}
	return "SSHMON_" + strings.TrimPrefix(code, "NCM_")
}
