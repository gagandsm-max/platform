package sshmon

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"errors"
	"net"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"

	"platform/sensor/internal/coreclient"
)

const sample = `@@stat
cpu  100 0 100 700 100 0 0 0 0 0
cpu  160 0 140 780 120 0 0 0 0 0
@@mem
MemTotal:       1000 kB
MemFree:         100 kB
MemAvailable:    250 kB
@@df
Filesystem     1024-blocks  Used Available Capacity Mounted on
/dev/sda1             1000   600       200      75% /
/dev/loop3             100   100         0     100% /snap/core/1
tmpfs                  100     1        99       1% /run
/dev/sdb1             1000   100       900      10% /srv/my data
@@net
Inter-|   Receive                                                |  Transmit
 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
    lo: 5 1 0 0 0 0 0 0 5 1 0 0 0 0 0 0
  eth0: 18446744073709551615 1 0 0 0 0 0 0 42 1 0 0 0 0 0 0
@@svc
ssh active
nginx inactive
` + "absent.service \n" + // an unknown unit: systemctl prints nothing after the name
	"@@end\n"

func TestParseReadsEverySection(t *testing.T) {
	got, err := parse(sample)
	if err != nil {
		t.Fatal(err)
	}
	values := map[string]string{}
	for _, m := range got {
		if m.Value != nil {
			values[m.Metric+"|"+m.Label] = strconv.FormatFloat(*m.Value, 'f', 1, 64)
		} else {
			values[m.Metric+"|"+m.Label] = m.Counter
		}
	}
	for key, want := range map[string]string{
		"system.cpu.utilization|":                    "50.0",
		"system.memory.utilization|":                 "75.0",
		"system.filesystem.utilization|/":            "75.0",
		"system.filesystem.utilization|/srv/my data": "10.0",
		"system.network.rx.bytes|eth0":               "18446744073709551615",
		"system.network.tx.bytes|eth0":               "42",
		"system.service.state|ssh":                   "1.0",
		"system.service.state|nginx":                 "0.0",
		"system.service.state|absent.service":        "0.0",
	} {
		if values[key] != want {
			t.Errorf("%s = %q, want %q", key, values[key], want)
		}
	}
	if len(values) != 9 {
		t.Errorf("unexpected measurements: %v", values)
	}
}

func TestParseRejectsCutOutput(t *testing.T) {
	if _, err := parse(strings.TrimSuffix(sample, "@@end\n")); err == nil {
		t.Fatal("output without the end marker was accepted")
	}
}

func TestCommandRefusesShellText(t *testing.T) {
	for _, name := range []string{"a'; rm -rf /; '", "a b", "$(id)", "-x", ""} {
		if _, err := command([]string{name}); err == nil {
			t.Errorf("service name %q was accepted", name)
		}
	}
}

type fakeCore struct {
	task   coreclient.SSHMonitorTask
	result coreclient.SSHMonitorResult
}

func (f *fakeCore) FetchSSHMonitorTask(context.Context) (coreclient.SSHMonitorTask, error) {
	return f.task, nil
}

func (f *fakeCore) SubmitSSHMonitorResult(_ context.Context, r coreclient.SSHMonitorResult) error {
	f.result = r
	return nil
}

// shellServer is an in-process SSH server that runs each command in a real shell on this machine.
func shellServer(t *testing.T) (port int, fingerprint string) {
	t.Helper()
	_, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	hostKey, err := ssh.NewSignerFromKey(private)
	if err != nil {
		t.Fatal(err)
	}
	config := &ssh.ServerConfig{PasswordCallback: func(_ ssh.ConnMetadata, password []byte) (*ssh.Permissions, error) {
		if string(password) != "pw-test" {
			return nil, errors.New("denied")
		}
		return nil, nil
	}}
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
			go func() {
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
						var payload struct{ Command string }
						if request.Type != "exec" || ssh.Unmarshal(request.Payload, &payload) != nil {
							_ = request.Reply(false, nil)
							continue
						}
						_ = request.Reply(true, nil)
						out, _ := exec.Command("sh", "-c", payload.Command).Output()
						_, _ = channel.Write(out)
						_, _ = channel.SendRequest("exit-status", false, ssh.Marshal(struct{ Status uint32 }{0}))
						_ = channel.Close()
					}
				}
			}()
		}
	}()
	_, portText, _ := net.SplitHostPort(listener.Addr().String())
	port, _ = strconv.Atoi(portText)
	return port, ssh.FingerprintSHA256(hostKey.PublicKey())
}

func TestPollOnceReadsAServerOverSSHAndChecksItsHostKey(t *testing.T) {
	port, fingerprint := shellServer(t)
	task := coreclient.SSHMonitorTask{HasTask: true, LeaseID: "lease", EntityID: "entity",
		Address: "127.0.0.1", Port: port, Username: "monitor", AuthKind: "PASSWORD",
		HostKeyPolicy: "STRICT", HostKeySHA256: fingerprint, Services: []string{"no-such-unit"}}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	core := &fakeCore{task: task}
	core.task.Secret = []byte("pw-test")
	if busy, err := NewService(core, time.Second, nil).PollOnce(ctx); !busy || err != nil {
		t.Fatalf("PollOnce = %v, %v", busy, err)
	}
	if core.result.ErrorCode != "" || core.result.HostKeySHA256 != fingerprint {
		t.Fatalf("result = %+v", core.result)
	}
	seen := map[string]bool{}
	for _, m := range core.result.Measurements {
		seen[m.Metric] = true
	}
	for _, metric := range []string{"system.cpu.utilization", "system.memory.utilization", "system.service.state"} {
		if !seen[metric] {
			t.Errorf("%s missing from a real shell", metric)
		}
	}

	// Without a recorded key only the key is read: no credential is needed or offered.
	core = &fakeCore{task: task}
	core.task.HostKeyPolicy, core.task.HostKeySHA256 = "ACCEPT_NEW", ""
	if _, err := NewService(core, time.Second, nil).PollOnce(ctx); err != nil {
		t.Fatal(err)
	}
	if core.result.ErrorCode != "" || core.result.HostKeySHA256 != fingerprint || len(core.result.Measurements) != 0 {
		t.Fatalf("probe result = %+v", core.result)
	}

	core = &fakeCore{task: task}
	core.task.Secret = []byte("pw-test")
	core.task.HostKeySHA256 = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
	if _, err := NewService(core, time.Second, nil).PollOnce(ctx); err != nil {
		t.Fatal(err)
	}
	if core.result.ErrorCode != "SSHMON_HOST_KEY_MISMATCH" || len(core.result.Measurements) != 0 {
		t.Fatalf("result = %+v", core.result)
	}
}
