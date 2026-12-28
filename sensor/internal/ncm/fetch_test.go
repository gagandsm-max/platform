package ncm

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/pem"
	"errors"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

const (
	testUser     = "netops"
	testPassword = "pw-MARKER-7"
	goodConfig   = "hostname edge\n!\nend\n"
)

type reply struct {
	output  string
	exit    int // negative: close the channel without an exit status
	hang    bool
	endless bool
}

type device struct {
	reply               reply
	keyboardOnly        bool
	clientKey           ssh.PublicKey
	mu                  sync.Mutex
	authAttempts        int
	commands            []string
	refusedRequestTypes []string
}

func signer(t *testing.T) (ssh.Signer, []byte) {
	t.Helper()
	_, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	s, err := ssh.NewSignerFromKey(private)
	if err != nil {
		t.Fatal(err)
	}
	block, err := ssh.MarshalPrivateKey(private, "")
	if err != nil {
		t.Fatal(err)
	}
	return s, pem.EncodeToMemory(block)
}

// serve starts an in-process SSH server on loopback and returns a ready request for it.
func serve(t *testing.T, d *device) Request {
	t.Helper()
	hostKey, _ := signer(t)
	config := &ssh.ServerConfig{}
	count := func() {
		d.mu.Lock()
		defer d.mu.Unlock()
		d.authAttempts++
	}
	if d.keyboardOnly {
		config.KeyboardInteractiveCallback = func(_ ssh.ConnMetadata, challenge ssh.KeyboardInteractiveChallenge) (*ssh.Permissions, error) {
			count()
			answers, err := challenge("", "", []string{"Password: "}, []bool{false})
			if err != nil || len(answers) != 1 || answers[0] != testPassword {
				return nil, errors.New("denied")
			}
			return nil, nil
		}
	} else {
		config.PasswordCallback = func(c ssh.ConnMetadata, password []byte) (*ssh.Permissions, error) {
			count()
			if c.User() != testUser || string(password) != testPassword {
				return nil, errors.New("denied")
			}
			return nil, nil
		}
		config.PublicKeyCallback = func(_ ssh.ConnMetadata, key ssh.PublicKey) (*ssh.Permissions, error) {
			count()
			if d.clientKey == nil || string(key.Marshal()) != string(d.clientKey.Marshal()) {
				return nil, errors.New("denied")
			}
			return nil, nil
		}
	}
	config.AddHostKey(hostKey)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go d.handle(conn, config)
		}
	}()
	host, portText, err := net.SplitHostPort(listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, _ := strconv.Atoi(portText)
	return Request{
		Address: host, Port: port, Vendor: "cisco_ios", Username: testUser, AuthKind: AuthPassword,
		Secret: []byte(testPassword), HostKeyPolicy: PolicyStrict,
		HostKeySHA256: ssh.FingerprintSHA256(hostKey.PublicKey()),
	}
}

func (d *device) handle(conn net.Conn, config *ssh.ServerConfig) {
	defer conn.Close()
	sshConn, channels, requests, err := ssh.NewServerConn(conn, config)
	if err != nil {
		return
	}
	defer sshConn.Close()
	go ssh.DiscardRequests(requests)
	for newChannel := range channels {
		channel, channelRequests, err := newChannel.Accept()
		if err != nil {
			return
		}
		for request := range channelRequests {
			if request.Type != "exec" {
				d.mu.Lock()
				d.refusedRequestTypes = append(d.refusedRequestTypes, request.Type)
				d.mu.Unlock()
				_ = request.Reply(false, nil)
				continue
			}
			var payload struct{ Command string }
			_ = ssh.Unmarshal(request.Payload, &payload)
			d.mu.Lock()
			d.commands = append(d.commands, payload.Command)
			d.mu.Unlock()
			_ = request.Reply(true, nil)
			switch {
			case d.reply.hang:
				// Stay silent until the client gives up and the connection goes away.
				for range channelRequests {
				}
			case d.reply.endless:
				chunk := []byte(strings.Repeat("x", 4096) + "\n")
				for {
					if _, err := channel.Write(chunk); err != nil {
						return
					}
				}
			default:
				_, _ = io.WriteString(channel, d.reply.output)
				if d.reply.exit >= 0 {
					_, _ = channel.SendRequest("exit-status", false, ssh.Marshal(struct{ Status uint32 }{uint32(d.reply.exit)}))
				}
			}
			_ = channel.Close()
		}
	}
}

func code(err error) string {
	var classified *Error
	if errors.As(err, &classified) {
		return classified.Code
	}
	if err != nil {
		return "UNCLASSIFIED"
	}
	return ""
}

func TestFetchRunsOnlyTheVendorCommandWithoutShellOrPTY(t *testing.T) {
	for id, platform := range vendors {
		d := &device{reply: reply{output: goodConfig}}
		req := serve(t, d)
		req.Vendor = id
		result, err := Fetch(context.Background(), req, Options{})
		if err != nil {
			t.Fatalf("%s: %v", id, err)
		}
		if string(result.Output) != goodConfig || result.HostKeySHA256 != req.HostKeySHA256 {
			t.Fatalf("%s: unexpected result %q", id, result.Output)
		}
		d.mu.Lock()
		if len(d.commands) != 1 || d.commands[0] != platform.command || len(d.refusedRequestTypes) != 0 {
			t.Fatalf("%s: commands %q other requests %q", id, d.commands, d.refusedRequestTypes)
		}
		d.mu.Unlock()
	}
}

func TestHostKeyMismatchStopsBeforeAuthentication(t *testing.T) {
	for _, policy := range []string{PolicyStrict, PolicyAcceptNew} {
		d := &device{reply: reply{output: goodConfig}}
		req := serve(t, d)
		req.HostKeyPolicy = policy
		presented := req.HostKeySHA256
		req.HostKeySHA256 = "SHA256:" + strings.Repeat("A", 43)
		result, err := Fetch(context.Background(), req, Options{})
		if code(err) != CodeHostKeyMismatch || result.HostKeySHA256 != presented || result.Output != nil {
			t.Fatalf("%s: %v %q", policy, err, result.HostKeySHA256)
		}
		d.mu.Lock()
		if d.authAttempts != 0 {
			t.Fatalf("%s: the credential was offered to an unexpected host", policy)
		}
		d.mu.Unlock()
	}
}

func TestHostKeyPolicies(t *testing.T) {
	d := &device{reply: reply{output: goodConfig}}
	req := serve(t, d)
	presented := req.HostKeySHA256
	req.HostKeySHA256 = ""
	if _, err := Fetch(context.Background(), req, Options{}); code(err) != CodeInvalidRequest {
		t.Fatalf("STRICT without a fingerprint: %v", err)
	}
	req.HostKeyPolicy = PolicyAcceptNew
	result, err := Fetch(context.Background(), req, Options{})
	if err != nil || result.HostKeySHA256 != presented {
		t.Fatalf("ACCEPT_NEW: %v %q", err, result.HostKeySHA256)
	}
	req.HostKeyPolicy = "INSECURE"
	if _, err := Fetch(context.Background(), req, Options{}); code(err) != CodeInvalidRequest {
		t.Fatalf("unknown policy: %v", err)
	}
}

func TestAuthentication(t *testing.T) {
	req := serve(t, &device{reply: reply{output: goodConfig}, keyboardOnly: true})
	if _, err := Fetch(context.Background(), req, Options{}); err != nil {
		t.Fatalf("keyboard-interactive: %v", err)
	}
	req.Secret = []byte("wrong-MARKER")
	_, err := Fetch(context.Background(), req, Options{})
	if code(err) != CodeAuthFailed || strings.Contains(err.Error(), "MARKER") {
		t.Fatalf("wrong password: %v", err)
	}

	clientSigner, clientPEM := signer(t)
	keyed := serve(t, &device{reply: reply{output: goodConfig}, clientKey: clientSigner.PublicKey()})
	keyed.AuthKind, keyed.Secret = AuthPrivateKey, clientPEM
	if _, err := Fetch(context.Background(), keyed, Options{}); err != nil {
		t.Fatalf("private key: %v", err)
	}
	keyed.Secret = []byte("not a key")
	if _, err := Fetch(context.Background(), keyed, Options{}); code(err) != CodeInvalidRequest {
		t.Fatalf("bad key: %v", err)
	}
}

func TestOutputRules(t *testing.T) {
	cases := []struct {
		name, vendor string
		reply        reply
		want         string
	}{
		{"non-zero exit", "cisco_ios", reply{output: goodConfig, exit: 1}, CodeCommandFailed},
		{"refused with success status", "cisco_ios", reply{output: "% Authorization failed.\n"}, CodeCommandRejected},
		{"refused junos", "juniper_junos", reply{output: "error: permission denied\n"}, CodeCommandRejected},
		{"empty", "linux", reply{output: " \n"}, CodeOutputEmpty},
		{"no exit status but ended", "cisco_ios", reply{output: goodConfig, exit: -1}, ""},
		{"no exit status, cut off", "cisco_ios", reply{output: "hostname edge\n", exit: -1}, CodeOutputIncomplete},
		{"no exit status, no marker", "linux", reply{output: goodConfig, exit: -1}, CodeOutputIncomplete},
	}
	for _, c := range cases {
		req := serve(t, &device{reply: c.reply})
		req.Vendor = c.vendor
		result, err := Fetch(context.Background(), req, Options{})
		if code(err) != c.want || (c.want != "" && result.Output != nil) {
			t.Errorf("%s: got %v, want %q", c.name, err, c.want)
		}
	}
}

func TestSizeAndTimeLimits(t *testing.T) {
	endless := serve(t, &device{reply: reply{endless: true}})
	if _, err := Fetch(context.Background(), endless, Options{MaxBytes: 64 << 10}); code(err) != CodeOutputTooLarge {
		t.Fatalf("endless output: %v", err)
	}
	exact := serve(t, &device{reply: reply{output: goodConfig}})
	if _, err := Fetch(context.Background(), exact, Options{MaxBytes: len(goodConfig)}); err != nil {
		t.Fatalf("output at the limit: %v", err)
	}
	hanging := serve(t, &device{reply: reply{hang: true}})
	started := time.Now()
	if _, err := Fetch(context.Background(), hanging, Options{JobTimeout: 500 * time.Millisecond}); code(err) != CodeTimeout {
		t.Fatalf("hanging command: %v", err)
	}
	if time.Since(started) > 5*time.Second {
		t.Fatal("job timeout was not enforced")
	}
}

func TestSilentPeerIsBoundedByTheConnectTimeout(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	accepted := make(chan net.Conn, 1)
	go func() {
		if conn, err := listener.Accept(); err == nil {
			accepted <- conn
		}
	}()
	defer func() {
		select {
		case conn := <-accepted:
			_ = conn.Close()
		default:
		}
	}()
	req := Request{Address: "127.0.0.1", Port: listener.Addr().(*net.TCPAddr).Port, Vendor: "linux",
		Username: testUser, AuthKind: AuthPassword, Secret: []byte(testPassword), HostKeyPolicy: PolicyAcceptNew}
	started := time.Now()
	_, err = Fetch(context.Background(), req, Options{ConnectTimeout: 500 * time.Millisecond})
	if code(err) != CodeConnectFailed || time.Since(started) > 5*time.Second {
		t.Fatalf("silent peer: %v after %s", err, time.Since(started))
	}
}

func TestRequestValidation(t *testing.T) {
	base := Request{Address: "127.0.0.1", Port: 22, Vendor: "linux", Username: "u", AuthKind: AuthPassword,
		Secret: []byte("s"), HostKeyPolicy: PolicyAcceptNew}
	for name, mutate := range map[string]func(*Request){
		"address": func(r *Request) { r.Address = "" },
		"port":    func(r *Request) { r.Port = 0 },
		"user":    func(r *Request) { r.Username = "" },
		"secret":  func(r *Request) { r.Secret = nil },
		"auth":    func(r *Request) { r.AuthKind = "NONE" },
	} {
		req := base
		mutate(&req)
		if _, err := Fetch(context.Background(), req, Options{}); code(err) != CodeInvalidRequest {
			t.Errorf("%s: %v", name, err)
		}
	}
	base.Vendor = "show version"
	if _, err := Fetch(context.Background(), base, Options{}); code(err) != CodeUnsupported {
		t.Errorf("vendor: %v", err)
	}
}
