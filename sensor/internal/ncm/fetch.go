package ncm

import (
	"context"
	"errors"
	"io"
	"net"
	"strconv"
	"strings"
	"time"

	"golang.org/x/crypto/ssh"
)

// Error codes. An error never carries device output, the address or credential material.
const (
	CodeInvalidRequest   = "NCM_INVALID_REQUEST"
	CodeUnsupported      = "NCM_UNSUPPORTED_VENDOR"
	CodeConnectFailed    = "NCM_CONNECT_FAILED"
	CodeHostKeyMismatch  = "NCM_HOST_KEY_MISMATCH"
	CodeAuthFailed       = "NCM_AUTH_FAILED"
	CodeCommandFailed    = "NCM_COMMAND_FAILED"
	CodeCommandRejected  = "NCM_COMMAND_REJECTED"
	CodeOutputTooLarge   = "NCM_OUTPUT_TOO_LARGE"
	CodeOutputIncomplete = "NCM_OUTPUT_INCOMPLETE"
	CodeOutputEmpty      = "NCM_OUTPUT_EMPTY"
	CodeTimeout          = "NCM_TIMEOUT"
)

const (
	PolicyStrict    = "STRICT"
	PolicyAcceptNew = "ACCEPT_NEW"

	AuthPassword   = "PASSWORD"
	AuthPrivateKey = "PRIVATE_KEY"

	defaultConnectTimeout = 10 * time.Second
	defaultJobTimeout     = 60 * time.Second
	defaultMaxBytes       = 4 << 20
)

// Error is a classified fetch failure.
type Error struct{ Code string }

func (e *Error) Error() string { return e.Code }

func fail(code string) error { return &Error{Code: code} }

// Request is one configuration fetch. Secret is owned by the caller.
type Request struct {
	Address       string
	Port          int
	Vendor        string
	Username      string
	AuthKind      string
	Secret        []byte
	HostKeyPolicy string
	HostKeySHA256 string
}

// Result carries the configuration and the fingerprint of the host key that was presented. The
// fingerprint is also set when the fetch fails after the key was seen.
type Result struct {
	Output        []byte
	HostKeySHA256 string
}

// Options bounds a fetch; zero values select the defaults.
type Options struct {
	ConnectTimeout time.Duration
	JobTimeout     time.Duration
	MaxBytes       int
}

// Fetch connects, verifies the host key before authenticating, runs the vendor command without a
// shell session or PTY, and returns its bounded output.
func Fetch(ctx context.Context, req Request, opts Options) (Result, error) {
	platform, ok := vendors[req.Vendor]
	if !ok {
		return Result{}, fail(CodeUnsupported)
	}
	return fetch(ctx, req, platform, opts)
}

// RunCommand is Fetch for another Sensor collector: the same connection, host key and size rules,
// with a command the caller builds. req.Vendor is ignored.
func RunCommand(ctx context.Context, req Request, command string, opts Options) (Result, error) {
	return fetch(ctx, req, vendor{command: command}, opts)
}

func fetch(ctx context.Context, req Request, platform vendor, opts Options) (Result, error) {
	var result Result
	if req.Address == "" || req.Port < 1 || req.Port > 65535 || req.Username == "" || len(req.Secret) == 0 {
		return result, fail(CodeInvalidRequest)
	}
	switch req.HostKeyPolicy {
	case PolicyStrict:
		if req.HostKeySHA256 == "" {
			return result, fail(CodeInvalidRequest)
		}
	case PolicyAcceptNew:
	default:
		return result, fail(CodeInvalidRequest)
	}
	auth, err := authMethods(req)
	if err != nil {
		return result, err
	}
	if opts.ConnectTimeout <= 0 {
		opts.ConnectTimeout = defaultConnectTimeout
	}
	if opts.JobTimeout <= 0 {
		opts.JobTimeout = defaultJobTimeout
	}
	if opts.MaxBytes <= 0 {
		opts.MaxBytes = defaultMaxBytes
	}

	ctx, cancel := context.WithTimeout(ctx, opts.JobTimeout)
	defer cancel()

	address := net.JoinHostPort(req.Address, strconv.Itoa(req.Port))
	dialer := net.Dialer{Timeout: opts.ConnectTimeout}
	conn, err := dialer.DialContext(ctx, "tcp", address)
	if err != nil {
		return result, classify(ctx, CodeConnectFailed)
	}
	// Closing the connection is what unblocks the SSH library when the context ends.
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(opts.ConnectTimeout)); err != nil {
		return result, fail(CodeConnectFailed)
	}

	mismatch := false
	config := &ssh.ClientConfig{
		User: req.Username,
		Auth: auth,
		HostKeyCallback: func(_ string, _ net.Addr, key ssh.PublicKey) error {
			result.HostKeySHA256 = ssh.FingerprintSHA256(key)
			// A recorded fingerprint binds under either policy.
			if req.HostKeySHA256 != "" && result.HostKeySHA256 != req.HostKeySHA256 {
				mismatch = true
				return errors.New("host key mismatch")
			}
			return nil
		},
	}
	sshConn, channels, requests, err := ssh.NewClientConn(conn, address, config)
	if err != nil {
		switch {
		case mismatch:
			return result, fail(CodeHostKeyMismatch)
		case strings.Contains(err.Error(), "unable to authenticate"):
			return result, classify(ctx, CodeAuthFailed)
		default:
			return result, classify(ctx, CodeConnectFailed)
		}
	}
	client := ssh.NewClient(sshConn, channels, requests)
	defer client.Close()
	// The handshake deadline is over; the context bounds the rest of the job.
	if err := conn.SetDeadline(time.Time{}); err != nil {
		return result, classify(ctx, CodeConnectFailed)
	}

	output, err := run(ctx, client, platform, opts.MaxBytes)
	if err != nil {
		return result, err
	}
	result.Output = output
	return result, nil
}

// ProbeHostKey reads a server's host key fingerprint and disconnects before any authentication, so a
// server that is not yet trusted receives no credential.
func ProbeHostKey(ctx context.Context, host string, port int, opts Options) (string, error) {
	if host == "" || port < 1 || port > 65535 {
		return "", fail(CodeInvalidRequest)
	}
	if opts.ConnectTimeout <= 0 {
		opts.ConnectTimeout = defaultConnectTimeout
	}
	ctx, cancel := context.WithTimeout(ctx, opts.ConnectTimeout)
	defer cancel()
	address := net.JoinHostPort(host, strconv.Itoa(port))
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", address)
	if err != nil {
		return "", classify(ctx, CodeConnectFailed)
	}
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	defer conn.Close()

	fingerprint := ""
	sshConn, _, _, err := ssh.NewClientConn(conn, address, &ssh.ClientConfig{
		User: "probe",
		HostKeyCallback: func(_ string, _ net.Addr, key ssh.PublicKey) error {
			fingerprint = ssh.FingerprintSHA256(key)
			return errors.New("host key read")
		},
	})
	if err == nil {
		_ = sshConn.Close()
	}
	if fingerprint == "" {
		return "", classify(ctx, CodeConnectFailed)
	}
	return fingerprint, nil
}

func run(ctx context.Context, client *ssh.Client, platform vendor, maxBytes int) ([]byte, error) {
	session, err := client.NewSession()
	if err != nil {
		return nil, classify(ctx, CodeCommandFailed)
	}
	defer session.Close()
	stdout, err := session.StdoutPipe()
	if err != nil {
		return nil, classify(ctx, CodeCommandFailed)
	}
	session.Stderr = io.Discard
	if err := session.Start(platform.command); err != nil {
		return nil, classify(ctx, CodeCommandFailed)
	}
	output, err := io.ReadAll(io.LimitReader(stdout, int64(maxBytes)+1))
	if err != nil {
		return nil, classify(ctx, CodeCommandFailed)
	}
	if len(output) > maxBytes {
		// Returning closes the connection; the rest of the output is never read.
		return nil, fail(CodeOutputTooLarge)
	}
	waitErr := session.Wait()
	if ctx.Err() != nil {
		return nil, fail(CodeTimeout)
	}
	text := string(output)
	if strings.TrimSpace(text) == "" {
		return nil, fail(CodeOutputEmpty)
	}
	if platform.refused(text) {
		return nil, fail(CodeCommandRejected)
	}
	if waitErr != nil {
		var missing *ssh.ExitMissingError
		if !errors.As(waitErr, &missing) {
			return nil, fail(CodeCommandFailed)
		}
		// Some devices close without an exit status. Accept only output that visibly ended.
		if !platform.complete(text) {
			return nil, fail(CodeOutputIncomplete)
		}
	}
	return output, nil
}

func authMethods(req Request) ([]ssh.AuthMethod, error) {
	switch req.AuthKind {
	case AuthPassword:
		password := string(req.Secret)
		// Many network devices offer only keyboard-interactive: answer a single hidden prompt.
		interactive := func(_, _ string, questions []string, echos []bool) ([]string, error) {
			if len(questions) == 0 {
				return nil, nil
			}
			if len(questions) != 1 || echos[0] {
				return nil, errors.New("unexpected authentication prompt")
			}
			return []string{password}, nil
		}
		return []ssh.AuthMethod{ssh.Password(password), ssh.KeyboardInteractive(interactive)}, nil
	case AuthPrivateKey:
		signer, err := ssh.ParsePrivateKey(req.Secret)
		if err != nil {
			return nil, fail(CodeInvalidRequest)
		}
		return []ssh.AuthMethod{ssh.PublicKeys(signer)}, nil
	default:
		return nil, fail(CodeInvalidRequest)
	}
}

func classify(ctx context.Context, code string) error {
	if ctx.Err() != nil {
		return fail(CodeTimeout)
	}
	return fail(code)
}
