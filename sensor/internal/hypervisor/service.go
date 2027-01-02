// Package hypervisor reads virtualization platforms without an agent: hosts, virtual machines and
// datastores. Core decides what to read and with which credential.
package hypervisor

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"errors"
	"log/slog"
	"net"
	"strconv"
	"sync"
	"time"

	"platform/sensor/internal/coreclient"
)

// CoreClient is the part of the Core client this service needs.
type CoreClient interface {
	FetchHypervisorTask(ctx context.Context) (coreclient.HypervisorTask, error)
	SubmitHypervisorResult(ctx context.Context, result coreclient.HypervisorResult) error
}

// platformKind is how one kind of platform is reached. probe reads the server's certificate or host
// key fingerprint and sends nothing; read talks only to the server that has the recorded fingerprint.
type platformKind struct {
	probe func(ctx context.Context, address string, port int) (string, error)
	read  func(ctx context.Context, task coreclient.HypervisorTask) ([]coreclient.HypervisorObject, error)
}

const (
	// One management server covers many hosts, so few sources are read at a time.
	workers        = 2
	submitAttempts = 3
	collectTimeout = 60 * time.Second
	maxObjects     = 5000
)

// Error codes reported to Core.
const (
	codeConnect     = "HYPER_CONNECT_FAILED"
	codeTLSMismatch = "HYPER_TLS_MISMATCH"
	codeAuth        = "HYPER_AUTH_FAILED"
	codeCollect     = "HYPER_COLLECT_FAILED"
	codeUnsupported = "HYPER_KIND_UNSUPPORTED"
	codeTooLarge    = "HYPER_TOO_MANY_OBJECTS"
)

var (
	errTLSMismatch = errors.New("certificate does not match the recorded fingerprint")
	// ErrAuth is returned by a reader when the platform refuses the credential.
	ErrAuth = errors.New("credential refused")
)

var platforms = map[string]platformKind{
	"VMWARE":  {probeCertificate, collectVMware},
	"PROXMOX": {probeCertificate, collectProxmox},
	"KVM":     {probeHostKey, collectKVM},
}

// Service pulls due sources from Core and reads them.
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

// Stop cancels reads in progress and waits for the workers.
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
			s.logger.Debug("Hypervisor poll failed", "error_code", "HYPER_POLL_FAILED")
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

// PollOnce claims at most one source, reads it and reports the outcome.
func (s *Service) PollOnce(ctx context.Context) (busy bool, err error) {
	task, err := s.client.FetchHypervisorTask(ctx)
	if err != nil || !task.HasTask {
		return false, err
	}
	defer clear(task.Secret)
	if task.LeaseID == "" || task.EntityID == "" {
		return true, errors.New("HYPER_TASK_CONTRACT_INVALID")
	}
	result := coreclient.HypervisorResult{LeaseID: task.LeaseID, EntityID: task.EntityID}
	result.Objects, result.TLSSHA256, result.ErrorCode = collect(ctx, task)
	if result.ErrorCode != "" {
		s.logger.Info("Reading a hypervisor failed",
			"safe_context", map[string]any{"entity_id": task.EntityID, "error_code": result.ErrorCode})
	}
	for attempt := 1; ; attempt++ {
		err = s.client.SubmitHypervisorResult(ctx, result)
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

func collect(ctx context.Context, task coreclient.HypervisorTask) ([]coreclient.HypervisorObject, string, string) {
	kind, ok := platforms[task.Kind]
	if !ok {
		return nil, "", codeUnsupported
	}
	ctx, cancel := context.WithTimeout(ctx, collectTimeout)
	defer cancel()
	// No recorded fingerprint yet: read it and stop. Core records it and the next run logs in.
	if task.TLSSHA256 == "" {
		fingerprint, err := kind.probe(ctx, task.Address, task.Port)
		if err != nil {
			return nil, "", codeConnect
		}
		return nil, fingerprint, ""
	}
	objects, err := kind.read(ctx, task)
	switch {
	case errors.Is(err, errTLSMismatch):
		return nil, "", codeTLSMismatch
	case errors.Is(err, ErrAuth):
		return nil, "", codeAuth
	case err != nil:
		var netErr net.Error
		if errors.As(err, &netErr) {
			return nil, "", codeConnect
		}
		return nil, "", codeCollect
	case len(objects) > maxObjects:
		return nil, "", codeTooLarge
	}
	return objects, task.TLSSHA256, ""
}

func fingerprintOf(certificate []byte) string {
	sum := sha256.Sum256(certificate)
	return "SHA256:" + base64.RawStdEncoding.EncodeToString(sum[:])
}

// pinnedTLS trusts exactly the recorded certificate. Management servers usually present a certificate
// no public authority signed, so the recorded fingerprint replaces chain and name checks.
func pinnedTLS(fingerprint string) *tls.Config {
	return &tls.Config{
		MinVersion:         tls.VersionTLS12,
		InsecureSkipVerify: true, // replaced by VerifyConnection
		VerifyConnection: func(state tls.ConnectionState) error {
			if len(state.PeerCertificates) == 0 || fingerprintOf(state.PeerCertificates[0].Raw) != fingerprint {
				return errTLSMismatch
			}
			return nil
		},
	}
}

// probeCertificate reads the certificate fingerprint and disconnects. Nothing is sent.
func probeCertificate(ctx context.Context, address string, port int) (string, error) {
	dialer := &tls.Dialer{Config: &tls.Config{MinVersion: tls.VersionTLS12, InsecureSkipVerify: true}}
	conn, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(address, strconv.Itoa(port)))
	if err != nil {
		return "", err
	}
	defer conn.Close()
	certificates := conn.(*tls.Conn).ConnectionState().PeerCertificates
	if len(certificates) == 0 {
		return "", errors.New("no certificate")
	}
	return fingerprintOf(certificates[0].Raw), nil
}
