package ncm

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"time"

	"platform/sensor/internal/coreclient"
)

// CoreClient is the part of the Core client the NCM worker needs.
type CoreClient interface {
	FetchNCMTask(ctx context.Context) (coreclient.NCMTaskResponse, error)
	SubmitNCMResult(ctx context.Context, result coreclient.NCMResultSubmission) (coreclient.NCMResultAck, error)
}

const (
	statusSucceeded = "SUCCEEDED"
	statusFailed    = "FAILED"
	submitAttempts  = 3
)

// Service pulls one backup task at a time from Core and runs it.
type Service struct {
	client       CoreClient
	pollInterval time.Duration
	retryDelay   time.Duration
	options      Options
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

// Start launches the worker at most once; Start after Stop does nothing.
func (s *Service) Start(ctx context.Context) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancel != nil || s.stopped {
		return
	}
	ctx, s.cancel = context.WithCancel(ctx)
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		ticker := time.NewTicker(s.pollInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				if err := s.PollOnce(ctx); err != nil {
					s.logger.Debug("NCM poll failed", "error_code", "NCM_POLL_FAILED")
				}
			}
		}
	}()
}

// Stop cancels any fetch in progress and waits for the worker.
func (s *Service) Stop() {
	s.mu.Lock()
	s.stopped = true
	if s.cancel != nil {
		s.cancel()
	}
	s.mu.Unlock()
	s.wg.Wait()
}

// PollOnce claims at most one task, fetches the configuration and reports the outcome.
func (s *Service) PollOnce(ctx context.Context) error {
	task, err := s.client.FetchNCMTask(ctx)
	if err != nil || !task.HasTask {
		return err
	}
	defer clear(task.Secret)
	if task.JobID == "" || task.EntityID == "" || task.LeaseGeneration <= 0 {
		return errors.New("NCM_TASK_CONTRACT_INVALID")
	}

	result, fetchErr := Fetch(ctx, Request{
		Address: task.Address, Port: task.Port, Vendor: task.Vendor, Username: task.Username,
		AuthKind: task.AuthKind, Secret: task.Secret, HostKeyPolicy: task.HostKeyPolicy,
		HostKeySHA256: task.HostKeySHA256,
	}, s.options)
	defer clear(result.Output)

	submission := coreclient.NCMResultSubmission{
		JobID: task.JobID, EntityID: task.EntityID, LeaseGeneration: task.LeaseGeneration,
		Status: statusSucceeded, HostKeySHA256: result.HostKeySHA256, Content: result.Output,
	}
	code := ""
	if fetchErr != nil {
		code = CodeConnectFailed
		var classified *Error
		if errors.As(fetchErr, &classified) {
			code = classified.Code
		}
		submission.Status, submission.ErrorCode, submission.Content = statusFailed, code, nil
	}
	s.logger.Info("NCM backup finished",
		"safe_context", map[string]any{"job_id": task.JobID, "status": submission.Status, "error_code": code})

	for attempt := 1; ; attempt++ {
		_, err = s.client.SubmitNCMResult(ctx, submission)
		if err == nil || attempt == submitAttempts || !coreclient.IsTransient(err) {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(s.retryDelay):
		}
	}
}
