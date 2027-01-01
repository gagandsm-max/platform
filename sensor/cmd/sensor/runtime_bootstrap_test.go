package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/binary"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/gosnmp/gosnmp"
	"platform/sensor/internal/config"
	"platform/sensor/internal/coreclient"
	flowintegration "platform/sensor/internal/integration/flow"
	snmptrapintegration "platform/sensor/internal/integration/snmptrap"
	"platform/sensor/internal/observation"
	protocolflow "platform/sensor/internal/protocol/flow"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
	"platform/sensor/internal/uploader"
)

// Execute the actual production main, including Agent receiver/drain startup,
// in a subprocess so signal handling and bounded termination are exercised.
func TestProductionEntrypoint(t *testing.T) {
	if os.Getenv("BUILD020_STARTUP_CHILD") == "1" {
		main()
		os.Exit(0)
	}
	for _, role := range []string{"NETWORK", "INFRASTRUCTURE"} {
		t.Run(role, func(t *testing.T) {
			var discoveryRequests, controlRequests, uploadRequests atomic.Int64
			core := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/api/v1/sensor/discovery/tasks":
					discoveryRequests.Add(1)
				case "/api/v1/sensor/control/desired-state":
					controlRequests.Add(1)
				case "/api/v1/telemetry":
					uploadRequests.Add(1)
				}
				w.WriteHeader(http.StatusServiceUnavailable)
			}))
			defer core.Close()
			dir := t.TempDir()
			certPath, keyPath := filepath.Join(dir, "fixture.crt"), filepath.Join(dir, "fixture.key")
			key, err := x509.MarshalPKCS8PrivateKey(core.TLS.Certificates[0].PrivateKey)
			if err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(certPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: core.TLS.Certificates[0].Certificate[0]}), 0600); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(keyPath, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: key}), 0600); err != nil {
				t.Fatal(err)
			}
			address := func() string {
				ln, err := net.Listen("tcp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				addr := ln.Addr().String()
				ln.Close()
				return addr
			}
			healthAddr, agentAddr := address(), address()
			caps := "SNMP,ICMP"
			if role == "INFRASTRUCTURE" {
				caps = "INFRA,AGENT_INGRESS"
			}
			values := map[string]string{
				"BUILD020_STARTUP_CHILD": "1",
				"PLATFORM_SENSOR_ID":     "sensor-001", "PLATFORM_SENSOR_ROLE": role,
				"PLATFORM_SENSOR_ENABLED_CAPABILITIES": caps,
				"PLATFORM_SENSOR_CORE_ENDPOINT":        core.URL,
				"PLATFORM_SENSOR_SPOOL_PATH":           filepath.Join(dir, "telemetry"),
				"PLATFORM_SENSOR_HEALTH_ADDRESS":       healthAddr,
				"PLATFORM_SENSOR_TLS_CERT_FILE":        certPath, "PLATFORM_SENSOR_TLS_KEY_FILE": keyPath, "PLATFORM_SENSOR_CA_FILE": certPath,
				"PLATFORM_SENSOR_CONFIG_VERSION": "1", "PLATFORM_SENSOR_LOG_LEVEL": "INFO",
				"PLATFORM_SENSOR_STORAGE_WATERMARK_PERCENT": "80",
				"PLATFORM_SENSOR_SCHEDULER_MAX_WORKERS":     "8", "PLATFORM_SENSOR_SCHEDULER_MAX_QUEUE_DEPTH": "16",
				"PLATFORM_SENSOR_SCHEDULER_MAX_TRACKED_ASSIGNMENTS": "64", "PLATFORM_SENSOR_SCHEDULER_MAX_TRACKED_JOBS": "24",
				"PLATFORM_SENSOR_SCHEDULER_MAX_PAYLOAD_BYTES": "1048576", "PLATFORM_SENSOR_SCHEDULER_DEFAULT_EXECUTION_TIMEOUT": "10s",
				"PLATFORM_SENSOR_SCHEDULER_SHUTDOWN_GRACE": "1s", "PLATFORM_SENSOR_SCHEDULER_RETRY_MAX_ATTEMPTS": "3",
				"PLATFORM_SENSOR_SCHEDULER_RETRY_INITIAL_BACKOFF": "100ms", "PLATFORM_SENSOR_SCHEDULER_RETRY_MAX_BACKOFF": "2s", "PLATFORM_SENSOR_SCHEDULER_RETRY_JITTER": "0.2",
				"PLATFORM_SENSOR_SCHEDULER_POOLS_JSON":      `{"NETWORK_POLL":{"workers":4,"queueDepth":8},"STREAMING":{"workers":2,"queueDepth":4}}`,
				"PLATFORM_SENSOR_TRANSPORT_REQUEST_TIMEOUT": "1s", "PLATFORM_SENSOR_TRANSPORT_MAX_REQUEST_BYTES": "2097152",
				"PLATFORM_SENSOR_TRANSPORT_MAX_RESPONSE_BYTES": "2097152", "PLATFORM_SENSOR_UPLOAD_BATCH_RECORDS": "100", "PLATFORM_SENSOR_UPLOAD_BATCH_BYTES": "1048576",
				"SENSOR_POLL_INTERVAL_SECONDS": "1", "SENSOR_CONTROL_RECONCILE_INTERVAL_SECONDS": "5",
				"SENSOR_CAPABILITY_PACK_DIR":    filepath.Join(dir, "packs"),
				"SENSOR_AGENT_RECEIVER_ENABLED": "false",
			}
			if role == "INFRASTRUCTURE" {
				// Agent listener identity is separate from the Sensor→Core client.
				agentKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
				if err != nil {
					t.Fatal(err)
				}
				template := x509.Certificate{
					SerialNumber: big.NewInt(2), NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour),
					IPAddresses: []net.IP{net.ParseIP("127.0.0.1")},
					IsCA:        true, BasicConstraintsValid: true,
					KeyUsage:    x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
					ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
				}
				agentDER, err := x509.CreateCertificate(rand.Reader, &template, &template, &agentKey.PublicKey, agentKey)
				if err != nil {
					t.Fatal(err)
				}
				agentKeyDER, err := x509.MarshalPKCS8PrivateKey(agentKey)
				if err != nil {
					t.Fatal(err)
				}
				agentCertPath, agentKeyPath := filepath.Join(dir, "agent.crt"), filepath.Join(dir, "agent.key")
				if err := os.WriteFile(agentCertPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: agentDER}), 0600); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(agentKeyPath, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: agentKeyDER}), 0600); err != nil {
					t.Fatal(err)
				}
				values["SENSOR_AGENT_RECEIVER_ENABLED"] = "true"
				values["SENSOR_AGENT_RECEIVER_LISTEN_ADDR"] = agentAddr
				values["SENSOR_AGENT_SERVER_CERT_FILE"] = agentCertPath
				values["SENSOR_AGENT_SERVER_KEY_FILE"] = agentKeyPath
				values["SENSOR_AGENT_CLIENT_CA_FILE"] = agentCertPath
				values["SENSOR_AGENT_SPOOL_DIR"] = filepath.Join(dir, "agents")
				values["SENSOR_AGENT_DRAIN_REQUEST_TIMEOUT_SECONDS"] = "1"
				values["SENSOR_AGENT_RECEIVER_SHUTDOWN_GRACE_SECONDS"] = "1"
				values["SENSOR_AGENT_DRAIN_SHUTDOWN_GRACE_SECONDS"] = "1"
			}
			cmd := exec.Command(os.Args[0], "-test.run=^TestProductionEntrypoint$")
			for _, entry := range os.Environ() {
				name, _, _ := strings.Cut(entry, "=")
				if strings.HasPrefix(name, "PLATFORM_") || strings.HasPrefix(name, "SENSOR_") || name == "BUILD020_STARTUP_CHILD" {
					continue
				}
				cmd.Env = append(cmd.Env, entry)
			}
			for name, value := range values {
				cmd.Env = append(cmd.Env, name+"="+value)
			}
			logPath := filepath.Join(dir, "startup.log")
			logs, err := os.Create(logPath)
			if err != nil {
				t.Fatal(err)
			}
			defer logs.Close()
			cmd.Stdout, cmd.Stderr = logs, logs
			if err := cmd.Start(); err != nil {
				t.Fatal(err)
			}
			done := make(chan error, 1)
			go func() { done <- cmd.Wait() }()
			stopped := false
			t.Cleanup(func() {
				if !stopped {
					_ = cmd.Process.Signal(syscall.SIGTERM)
					select {
					case <-done:
					case <-time.After(10 * time.Second):
						t.Error("production child did not stop")
					}
				}
			})
			client := &http.Client{Timeout: 200 * time.Millisecond}
			deadline := time.Now().Add(30 * time.Second)
			live := false
			for time.Now().Before(deadline) {
				select {
				case err := <-done:
					stopped = true
					data, _ := os.ReadFile(logPath)
					t.Fatalf("production startup exited: %v\n%s", err, data)
				default:
				}
				resp, err := client.Get("http://" + healthAddr + "/livez")
				if err == nil {
					resp.Body.Close()
					live = resp.StatusCode == http.StatusOK
				}
				// Two production control reconciliations span the configured five-second
				// cadence, beyond the legacy emitter's one-second interval. Merely
				// observing liveness could pass before that emitter's first tick.
				if live && discoveryRequests.Load() >= 2 && controlRequests.Load() >= 2 {
					break
				}
				time.Sleep(20 * time.Millisecond)
			}
			if !live {
				t.Fatal("production health listener did not start within 30s")
			}
			if discoveryRequests.Load() < 2 || controlRequests.Load() < 2 {
				t.Fatalf("production cadence boundary not reached: discovery=%d control=%d upload=%d", discoveryRequests.Load(), controlRequests.Load(), uploadRequests.Load())
			}
			resp, err := client.Get("http://" + healthAddr + "/health")
			if err != nil {
				t.Fatal(err)
			}
			var evidence struct {
				ComponentState string            `json:"component_state"`
				Dependencies   map[string]string `json:"dependency_status"`
			}
			decodeErr := json.NewDecoder(resp.Body).Decode(&evidence)
			resp.Body.Close()
			if decodeErr != nil || evidence.Dependencies["control"] != "DEGRADED" || evidence.Dependencies["local_spool"] != "UP" || evidence.ComponentState == "DOWN" {
				t.Fatalf("collector/dependency health must not assert target failure: %+v, %v", evidence, decodeErr)
			}
			if role == "INFRASTRUCTURE" {
				conn, err := net.DialTimeout("tcp", agentAddr, time.Second)
				if err != nil {
					t.Fatalf("Agent receiver not listening: %v", err)
				}
				conn.Close()
			}
			if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
				t.Fatal(err)
			}
			select {
			case err := <-done:
				stopped = true
				if err != nil {
					t.Fatalf("production shutdown: %v", err)
				}
			case <-time.After(10 * time.Second):
				t.Fatal("unbounded production shutdown")
			}
			data, _ := os.ReadFile(logPath)
			text := string(data)
			if !strings.Contains(text, "Platform Sensor shutdown complete") || strings.Contains(text, "SENSOR_RUNTIME_START_FAILED") {
				t.Fatalf("startup/shutdown failure:\n%s", text)
			}
			if role == "NETWORK" && !strings.Contains(text, "SENSOR_RUNTIME_STARTED") {
				t.Fatal("NETWORK runtime not activated")
			}
			if role == "INFRASTRUCTURE" && (!strings.Contains(text, "SENSOR_RUNTIME_ROLE_NOT_INTEGRATED") || strings.Contains(text, "SENSOR_RUNTIME_STARTED")) {
				t.Fatal("incorrect INFRASTRUCTURE runtime claim")
			}
			disk, err := spool.Open(spool.Config{Dir: filepath.Join(dir, "telemetry"), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
			if err != nil {
				t.Fatal(err)
			}
			defer disk.Close()
			stats, err := disk.Stats()
			if err != nil || stats.RecordCount != 0 || stats.NextSequence != 1 || stats.AckedThrough != 0 || stats.QuarantinedRecords != 0 {
				t.Fatalf("unassigned production must not invent or discard durable records: %+v %v", stats, err)
			}
			if uploadRequests.Load() != 0 {
				t.Fatalf("unassigned production attempted fabricated uploads: %d", uploadRequests.Load())
			}
			if _, err := os.Stat(filepath.Join(dir, "telemetry", "outbound-window.json")); !os.IsNotExist(err) {
				t.Fatalf("unassigned production reserved an outbound window: %v", err)
			}
			t.Logf("production main %s (%s): live health, two control cadences, no unassigned telemetry, bounded SIGTERM exit 0; Agent receiver enabled=%t", role, caps, role == "INFRASTRUCTURE")
		})
	}
}

func TestProductionBootstrapRoleCompatibility(t *testing.T) {
	for _, role := range []sensorruntime.Role{sensorruntime.RoleNetwork, sensorruntime.RoleInfrastructure, sensorruntime.RoleStreamingEvent, sensorruntime.RoleSynthetic, sensorruntime.RoleCloudAPI, sensorruntime.RoleCombined} {
		t.Run(string(role), func(t *testing.T) {
			cfg := testRuntime()
			cfg.Role = role
			cfg.EnabledCapabilities = sensorruntime.CapabilitiesForRole(role)
			if role == sensorruntime.RoleNetwork {
				cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP}
			} else if role == sensorruntime.RoleInfrastructure {
				cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilityInfra, sensorruntime.CapabilityAgentIngress}
			} else if role == sensorruntime.RoleSynthetic {
				cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySynthetic}
			} else if role == sensorruntime.RoleStreamingEvent {
				cfg.EnabledCapabilities = []sensorruntime.Capability{
					sensorruntime.CapabilitySyslog, sensorruntime.CapabilityFlow, sensorruntime.CapabilitySNMPTrap,
				}
				cfg.SyslogUDPPort = 5514 // unprivileged lab listen; production default remains 514
				cfg.FlowUDPPort = 2055
				cfg.TrapUDPPort = 1162 // unprivileged lab listen; production default remains 162
			}
			disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
			if err != nil {
				t.Fatal(err)
			}
			defer disk.Close()
			sink, err := observation.NewDiskSink(disk, 1<<20)
			if err != nil {
				t.Fatal(err)
			}
			var logs bytes.Buffer
			var b *snmpBootstrap
			if role == sensorruntime.RoleStreamingEvent {
				b, err = startProductionBootstrapWithSpool(context.Background(), cfg, sink, disk, slog.New(slog.NewJSONHandler(&logs, nil)))
			} else {
				b, err = startProductionBootstrap(context.Background(), cfg, sink, slog.New(slog.NewJSONHandler(&logs, nil)))
			}
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				ctx, cancel := context.WithTimeout(context.Background(), time.Second)
				defer cancel()
				if err := b.shutdown(ctx); err != nil {
					t.Error(err)
				}
			})
			if role == sensorruntime.RoleNetwork {
				if b.Runtime == nil || b.Runtime.Snapshot().State != sensorruntime.StateReady || b.SNMP == nil || b.ICMP == nil || !b.registry.HasCapability(sensorruntime.CapabilitySNMP) || !b.registry.HasCapability(sensorruntime.CapabilityICMP) {
					t.Fatal("NETWORK did not activate both real components")
				}
				if b.Runtime.Snapshot().Scheduler.Submitted != b.Scheduler.Snapshot().Submitted {
					t.Fatal("scheduler mismatch")
				}
			} else if role == sensorruntime.RoleSynthetic {
				if b.Runtime == nil || b.Runtime.Snapshot().State != sensorruntime.StateReady || b.Synthetic == nil || !b.registry.HasCapability(sensorruntime.CapabilitySynthetic) {
					t.Fatal("SYNTHETIC did not activate DNS/HTTP synthetic executor")
				}
			} else if role == sensorruntime.RoleStreamingEvent {
				if b.Runtime == nil || b.Syslog == nil || b.Flow == nil || b.Trap == nil {
					t.Fatal("STREAMING_EVENT did not activate Syslog/Flow/Trap receivers")
				}
			} else {
				if b.Runtime != nil || b.SNMP != nil || b.ICMP != nil || b.Synthetic != nil {
					t.Fatal("unintegrated role activated runtime")
				}
				for _, cap := range cfg.EnabledCapabilities {
					if b.registry.HasCapability(cap) {
						t.Fatal("fake capability registration")
					}
				}
				if !strings.Contains(logs.String(), "SENSOR_RUNTIME_ROLE_NOT_INTEGRATED") || !strings.Contains(logs.String(), `"runtime_activated":false`) {
					t.Fatal("interim limitation not observable")
				}
			}
			if b.Scheduler.Snapshot().Submitted != 0 {
				t.Fatal("bootstrap admitted recurring work")
			}
			ctx, cancel := context.WithTimeout(context.Background(), time.Second)
			defer cancel()
			if err := b.shutdown(ctx); err != nil {
				t.Fatal(err)
			}
			if b.Scheduler.Snapshot().State != scheduler.StateStopped || b.Scheduler.Snapshot().ActiveWorkers != 0 {
				t.Fatal("scheduler leaked")
			}
		})
	}
}

func TestProductionBootstrapUnsupportedNetworkFailsClosed(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP, sensorruntime.CapabilitySSH}
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := startProductionBootstrap(context.Background(), cfg, sink, slog.Default())
	if b != nil || err == nil || !strings.Contains(err.Error(), "SENSOR_RUNTIME_CAPABILITY_UNIMPLEMENTED") || !strings.Contains(err.Error(), "SSH") {
		t.Fatalf("bootstrap=%v err=%v", b, err)
	}
	if len(cfg.EnabledCapabilities) != 3 {
		t.Fatal("capability silently filtered")
	}
}

func TestProductionBootstrapCancelledContextDoesNotActivateRuntime(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP}
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	b, err := startProductionBootstrap(ctx, cfg, sink, slog.Default())
	if b != nil {
		t.Fatalf("cancelled startup activated bootstrap: runtime=%v state=%v", b.Runtime != nil, func() string {
			if b.Runtime == nil {
				return ""
			}
			return string(b.Runtime.Snapshot().State)
		}())
	}
	if err == nil || (!errors.Is(err, context.Canceled) && !strings.Contains(err.Error(), "canceled") && !strings.Contains(err.Error(), "cancelled")) {
		t.Fatalf("err=%v", err)
	}
}

func TestProductionBootstrapDeadlineDuringStartTearsDown(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP}
	cfg.Scheduler.ShutdownGracePeriod = time.Second
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Nanosecond)
	defer cancel()
	time.Sleep(2 * time.Millisecond)
	b, err := startProductionBootstrap(ctx, cfg, sink, slog.Default())
	if b != nil {
		t.Fatal("deadline startup must not return activated bootstrap")
	}
	if err == nil {
		t.Fatal("expected deadline/cancel error")
	}
}

func bootstrapFixture(t *testing.T, caps ...sensorruntime.Capability) (*snmpBootstrap, *spool.DiskSpool, string) {
	t.Helper()
	cfg := testRuntime()
	cfg.EnabledCapabilities = caps
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := newSNMPBootstrap(cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	if b.SNMP != nil {
		// Local UDP SNMP fixture binds 127.0.0.1; production bootstrap keeps loopback denied.
		b.SNMP.SetAllowLoopbackTargets(true)
	}
	t.Cleanup(func() {
		if err := b.Runtime.Shutdown(context.Background()); err != nil {
			t.Error(err)
		}
	})
	return b, disk, dir
}

func TestSNMPBootstrapStartOwnershipAndShutdown(t *testing.T) {
	b, _, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP)
	if !b.registry.HasCapability(sensorruntime.CapabilitySNMP) || b.registry.HasCapability(sensorruntime.CapabilityICMP) {
		t.Fatal("incorrect real executor registry")
	}
	if err := b.Runtime.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	snap := b.Runtime.Snapshot()
	if snap.State != sensorruntime.StateReady || len(snap.Components) != 1 || snap.Components[0].Name != "snmp" || snap.Components[0].State != sensorruntime.ComponentReady {
		t.Fatalf("runtime=%+v", snap)
	}
	if snap.AppliedConfigVersion != 0 || snap.DesiredConfigVersion != 1 {
		t.Fatal("bootstrap falsely applied control configuration")
	}
	if err := b.Runtime.Drain(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := b.Runtime.Submit(bootstrapJob(nil)); err == nil {
		t.Fatal("draining accepted work")
	}
	for i := 0; i < 2; i++ {
		if err := b.Runtime.Shutdown(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	if b.Scheduler.Snapshot().State != scheduler.StateStopped || b.Runtime.Snapshot().Scheduler.State != scheduler.StateStopped {
		t.Fatal("runtime did not stop the shared production scheduler")
	}
}

func TestSNMPBootstrapDefaultAndICMPOnlyCapabilities(t *testing.T) {
	// bootstrapFixture uses testRuntime's NETWORK configuration with explicit
	// capabilities. This covers bootstrap compatibility, not repository-root
	// Compose configuration parity, which requires a separate deployment gate.
	for _, caps := range [][]sensorruntime.Capability{{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP}, {sensorruntime.CapabilityICMP}} {
		b, _, _ := bootstrapFixture(t, caps...)
		if err := b.Runtime.Start(context.Background()); err != nil {
			t.Fatal(err)
		}
		snap := b.Runtime.Snapshot()
		if snap.State != sensorruntime.StateReady || len(snap.EnabledCapabilities) != len(caps) || b.ICMP == nil || !b.registry.HasCapability(sensorruntime.CapabilityICMP) {
			t.Fatalf("runtime=%+v", snap)
		}
		if b.Scheduler.Snapshot().Submitted != 0 {
			t.Fatal("bootstrap admitted recurring work")
		}

	}
}

func bootstrapJob(payload []byte) scheduler.Job {
	return scheduler.Job{JobID: "snmp-bootstrap-job", AssignmentKey: "snmp-bootstrap-assignment", TenantID: "tenant-bootstrap", EntityID: "entity-bootstrap", Kind: protocolsnmp.SchedulerJobKind, Class: scheduler.ClassNetworkPoll, AssignmentVersion: 1, LeaseExpiresAt: time.Now().Add(30 * time.Second), Timeout: time.Second, Payload: payload}
}

func waitBootstrapJob(t *testing.T, b *snmpBootstrap, failed bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		snap := b.Runtime.Snapshot().Scheduler
		if snap.TrackedJobs == 0 && ((failed && snap.Failed == 1) || (!failed && snap.Completed == 1)) {
			actual := b.Scheduler.Snapshot()
			if actual.Submitted != 1 || actual.Completed != snap.Completed || actual.Failed != snap.Failed {
				t.Fatal("runtime uses a different scheduler")
			}
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("job did not finish: %+v", b.Scheduler.Snapshot())
}

// A loopback UDP peer exchanges real BER packets with the production GoSNMP
// client. Only the managed device is a fixture; the entire Sensor path is real.
func localBootstrapSNMP(t *testing.T, typ gosnmp.Asn1BER, value any) (int, <-chan struct{}) {
	t.Helper()
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1")})
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	received := make(chan struct{}, 1)
	go func() {
		defer close(done)
		buf := make([]byte, 4096)
		for {
			n, peer, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			req, err := (&gosnmp.GoSNMP{}).UnmarshalTrap(buf[:n], false)
			if err != nil {
				continue
			}
			if req.PDUType != gosnmp.GetRequest || req.Community != "fixture-only" || len(req.Variables) != 1 || req.Variables[0].Name != ".1.3.6.1.2.1.1.3.0" {
				continue
			}
			response := &gosnmp.SnmpPacket{Version: gosnmp.Version2c, Community: req.Community, PDUType: gosnmp.GetResponse, RequestID: req.RequestID, Variables: []gosnmp.SnmpPDU{{Name: req.Variables[0].Name, Type: typ, Value: value}}}
			wire, err := response.MarshalMsg()
			if err != nil {
				continue
			}
			if _, err := conn.WriteToUDP(wire, peer); err == nil {
				select {
				case received <- struct{}{}:
				default:
				}
			}
		}
	}()
	t.Cleanup(func() { _ = conn.Close(); <-done })
	return conn.LocalAddr().(*net.UDPAddr).Port, received
}

type bootstrapUploadFunc func(context.Context, coreclient.Batch) (coreclient.UploadAck, error)

func (f bootstrapUploadFunc) Upload(ctx context.Context, batch coreclient.Batch) (coreclient.UploadAck, error) {
	return f(ctx, batch)
}

// The only input is the real UDP observation emitted by the production sink.
// A fixture transport checks the uploader boundary; it does not certify Core E2E.
func verifyBootstrapUploadCustody(t *testing.T, disk *spool.DiskSpool, dir string, original spool.Record) {
	t.Helper()
	var frozenRequest, frozenWindow []byte
	stream := disk.StreamID()
	for phase, name := range []string{"permanent_rejection", "stale_ack", "wrong_identity", "exact_ack"} {
		calls := 0
		transport := bootstrapUploadFunc(func(_ context.Context, batch coreclient.Batch) (coreclient.UploadAck, error) {
			calls++
			if batch.SensorID != "sensor-001" || batch.BootEpoch != stream || batch.FirstSequence != 1 || batch.LastSequence != 1 || len(batch.Records) != 1 || batch.CorrelationID != "upload-"+batch.BatchID {
				t.Fatalf("%s: wrong upload identity/window: %+v", name, batch)
			}
			var record spool.Record
			if err := json.Unmarshal(batch.Records[0], &record); err != nil || record.Sequence != original.Sequence || record.Checksum != original.Checksum || !bytes.Equal(record.Payload, original.Payload) {
				t.Fatalf("%s: protocol provenance changed at uploader: %+v %v", name, record, err)
			}
			encoded, err := json.Marshal(batch)
			if err != nil {
				t.Fatal(err)
			}
			if phase == 0 {
				frozenRequest = encoded
			} else if !bytes.Equal(encoded, frozenRequest) {
				t.Fatalf("%s: rejected/reopened upload window changed", name)
			}
			if phase == 0 {
				return coreclient.UploadAck{}, &coreclient.Error{Code: coreclient.CodeAuthorization, Message: "fixture permanent rejection"}
			}
			through := uint64(1)
			identity := "sensor-001"
			if phase == 1 {
				through = 0
			}
			if phase == 2 {
				identity = "another-sensor"
			}
			return coreclient.UploadAck{Status: "ACCEPTED", SensorIdentity: identity, AcceptedThroughSequence: &through}, nil
		})
		up, err := uploader.New(uploaderConfigFromRuntime(testRuntime(), stream), disk, transport)
		if err != nil {
			t.Fatal(err)
		}
		ok, err := up.RunOnce(context.Background())
		if calls != 1 || (phase < 3 && (ok || err == nil)) || (phase == 3 && (!ok || err != nil)) {
			t.Fatalf("%s: upload=%t err=%v calls=%d", name, ok, err, calls)
		}
		stats, statsErr := disk.Stats()
		if statsErr != nil || stats.NextSequence != 2 || stats.QuarantinedRecords != 0 || (phase < 3 && (stats.AckedThrough != 0 || stats.RecordCount != 1)) || (phase == 3 && (stats.AckedThrough != 1 || stats.RecordCount != 0)) {
			t.Fatalf("%s: incorrect durable custody: %+v %v", name, stats, statsErr)
		}
		window, windowErr := os.ReadFile(filepath.Join(dir, "outbound-window.json"))
		if phase < 3 {
			if windowErr != nil {
				t.Fatal(windowErr)
			}
			if phase == 0 {
				frozenWindow = window
			} else if !bytes.Equal(window, frozenWindow) {
				t.Fatalf("%s: frozen sidecar changed without valid ACK", name)
			}
		} else if !os.IsNotExist(windowErr) {
			t.Fatalf("exact ACK did not clear outbound sidecar: %v", windowErr)
		}
		if phase == 0 {
			if err := disk.Close(); err != nil {
				t.Fatal(err)
			}
			disk, err = spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
			if err != nil {
				t.Fatal(err)
			}
			defer disk.Close()
			if disk.StreamID() != stream {
				t.Fatal("rejection/reopen replaced stream identity")
			}
		}
	}
}

func TestSNMPBootstrapRealUDPToDurableSpool(t *testing.T) {
	for _, tc := range []struct {
		name            string
		typ             gosnmp.Asn1BER
		value           any
		status, quality string
	}{{"value", gosnmp.TimeTicks, uint32(1234567), "COLLECTED", "GOOD"}, {"no_such_object", gosnmp.NoSuchObject, nil, "COLLECTED_WITH_EXCEPTIONS", "UNKNOWN"}} {
		t.Run(tc.name, func(t *testing.T) {
			b, disk, dir := bootstrapFixture(t, sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP)
			port, received := localBootstrapSNMP(t, tc.typ, tc.value)
			req := protocolsnmp.Request{Target: "127.0.0.1", Port: port, Version: protocolsnmp.Version2c, Operation: protocolsnmp.OperationGet, OIDs: []string{".1.3.6.1.2.1.1.3.0"}, Credentials: protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: protocolsnmp.Secret("fixture-only")}}, Timeout: 200 * time.Millisecond, ExecutionTimeout: time.Second, Retry: protocolsnmp.RetryPolicy{MaxAttempts: 1}, Limits: protocolsnmp.Limits{MaxOIDs: 1, MaxWalkEntries: 1, MaxBulkRepetitions: 1, MaxResults: 1, MaxResultBytes: 1 << 20}}
			payload, err := protocolsnmp.EncodeSchedulerPayload(req)
			if err != nil {
				t.Fatal(err)
			}
			if err := b.Runtime.Start(context.Background()); err != nil {
				t.Fatal(err)
			}
			if sub, err := b.Runtime.Submit(bootstrapJob(payload)); err != nil || sub.Status != scheduler.SubmissionAccepted {
				t.Fatalf("submit=%+v %v", sub, err)
			}
			waitBootstrapJob(t, b, false)
			select {
			case <-received:
			default:
				t.Fatal("no actual UDP request/response")
			}
			if snap := b.SNMP.Snapshot(); snap.Executions != 1 || snap.Successful != 1 || snap.Failed != 0 {
				t.Fatalf("SNMP=%+v", snap)
			}
			if err := b.Runtime.Shutdown(context.Background()); err != nil {
				t.Fatal(err)
			}
			// Close/reopen proves a durable record, beyond an in-memory sink receipt.

			if err := disk.Close(); err != nil {
				t.Fatal(err)
			}
			reopened, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
			if err != nil {
				t.Fatal(err)
			}
			defer reopened.Close()
			batch, err := reopened.ReadBatch(10, 1<<20)
			if err != nil {
				t.Fatal(err)
			}
			if len(batch.Records) != 1 {
				t.Fatalf("records=%d", len(batch.Records))
			}
			rec := batch.Records[0]
			var env observation.Envelope
			if err := json.Unmarshal(rec.Payload, &env); err != nil {
				t.Fatal(err)
			}
			if rec.Sequence != 1 || env.Protocol != "SNMP" || env.SensorID != "sensor-001" || env.TenantID != "tenant-bootstrap" || env.EntityID != "entity-bootstrap" || env.Job.JobID != "snmp-bootstrap-job" || env.Job.AssignmentKey != "snmp-bootstrap-assignment" || env.Job.AssignmentVersion != 1 || env.Status != tc.status || env.Quality != tc.quality {
				t.Fatalf("envelope=%+v", env)
			}
			if strings.Contains(string(rec.Payload), "fixture-only") || strings.Contains(string(rec.Payload), "DOWN") {
				t.Fatal("secret or false device-down in durable evidence")
			}
			if tc.name == "value" && !strings.Contains(string(env.ProtocolPayload), "1234567") {
				t.Fatal("actual polled value missing")
			}
			verifyBootstrapUploadCustody(t, reopened, dir, rec)
		})
	}
}

func TestSNMPBootstrapUnknownJobRejected(t *testing.T) {
	b, _, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP)
	if err := b.Runtime.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	job := bootstrapJob([]byte(`{}`))
	job.Kind = "UNKNOWN_KIND_NO_ROUTE"
	if _, err := b.Runtime.Submit(job); err != nil {
		t.Fatal(err)
	}
	waitBootstrapJob(t, b, true)
	if b.Scheduler.Snapshot().Retries != 0 || b.SNMP.Snapshot().Executions != 0 {
		t.Fatal("unknown route executed or retried")
	}
}

func TestSNMPBootstrapRejectsJobsWithoutAuthority(t *testing.T) {
	for _, tc := range []struct {
		name   string
		remove func(*scheduler.Job)
	}{
		{"tenant", func(j *scheduler.Job) { j.TenantID = "" }},
		{"assignment", func(j *scheduler.Job) { j.AssignmentKey = "" }},
		{"job", func(j *scheduler.Job) { j.JobID = "" }},
		{"lease", func(j *scheduler.Job) { j.LeaseExpiresAt = time.Time{} }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, disk, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP)
			if err := b.Runtime.Start(context.Background()); err != nil {
				t.Fatal(err)
			}
			job := bootstrapJob([]byte(`{}`))
			tc.remove(&job)
			if _, err := b.Runtime.Submit(job); err == nil {
				t.Fatal("missing job authority was admitted")
			}
			if err := b.Runtime.Shutdown(context.Background()); err != nil {
				t.Fatal(err)
			}
			stats, err := disk.Stats()
			// Submitted counts admission attempts, including rejected jobs.
			scheduled := b.Scheduler.Snapshot()
			if err != nil || stats.RecordCount != 0 || stats.NextSequence != 1 || stats.AckedThrough != 0 || scheduled.Submitted != 1 || scheduled.Accepted != 0 || scheduled.Completed != 0 || scheduled.TrackedJobs != 0 || b.SNMP.Snapshot().Executions != 0 {
				t.Fatalf("rejected authority executed or fabricated data: spool=%+v err=%v scheduler=%+v SNMP=%+v", stats, err, b.Scheduler.Snapshot(), b.SNMP.Snapshot())
			}
		})
	}
}

func TestSNMPBootstrapRejectsMissingSink(t *testing.T) {
	if _, err := newSNMPBootstrap(testRuntime(), nil, nil, slog.Default()); err == nil {
		t.Fatal("missing sink accepted")
	}
	if _, err := newProductionScheduler(testRuntime(), nil, slog.Default()); err == nil {
		t.Fatal("missing registry accepted")
	}
}

func TestFlowBootstrapRequiresDurableSpool(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilityFlow}
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := newSNMPBootstrap(cfg, sink, nil, slog.Default()); err == nil || !strings.Contains(err.Error(), "FLOW_INTEGRATION_INVALID_CONFIG") {
		t.Fatalf("missing spool accepted: %v", err)
	}
}

func TestFlowAndSyslogBootstrapRegister(t *testing.T) {
	b, _, _ := bootstrapFixture(t, sensorruntime.CapabilityFlow, sensorruntime.CapabilitySyslog)
	if b.Flow == nil || b.Syslog == nil {
		t.Fatal("FLOW/SYSLOG components not registered")
	}
}

func TestProductionBootstrapFlowReceivesV5(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilityFlow}
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := startProductionBootstrapWithSpool(context.Background(), cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = b.shutdown(ctx)
	})
	if b.Flow == nil {
		t.Fatal("FLOW component missing")
	}
	conn, err := net.DialUDP("udp", nil, &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 2055})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	wire := make([]byte, protocolflow.NetFlowV5HeaderBytes+protocolflow.NetFlowV5RecordBytes)
	binary.BigEndian.PutUint16(wire[0:2], 5)
	binary.BigEndian.PutUint16(wire[2:4], 1)
	binary.BigEndian.PutUint32(wire[4:8], 42)
	binary.BigEndian.PutUint32(wire[8:12], 1763640000)
	binary.BigEndian.PutUint32(wire[16:20], 1)
	wire[protocolflow.NetFlowV5HeaderBytes] = 10
	wire[protocolflow.NetFlowV5HeaderBytes+1] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+2] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+3] = 1
	wire[protocolflow.NetFlowV5HeaderBytes+4] = 10
	wire[protocolflow.NetFlowV5HeaderBytes+5] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+6] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+7] = 2
	binary.BigEndian.PutUint32(wire[protocolflow.NetFlowV5HeaderBytes+16:protocolflow.NetFlowV5HeaderBytes+20], 10)
	binary.BigEndian.PutUint32(wire[protocolflow.NetFlowV5HeaderBytes+20:protocolflow.NetFlowV5HeaderBytes+24], 1500)
	wire[protocolflow.NetFlowV5HeaderBytes+38] = 6
	if _, err := conn.Write(wire); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if b.Flow.Snapshot().Receiver.SinkSuccess == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := b.Flow.Snapshot().Receiver; snap.ParsedV5 != 1 || snap.SinkSuccess != 1 {
		t.Fatalf("receiver=%+v", snap)
	}
	sinkSnap := b.Flow.Snapshot().Sink
	if sinkSnap.UnboundDropped != 1 || sinkSnap.UnboundReason != flowintegration.CodeExporterUnbound || sinkSnap.Degraded {
		t.Fatalf("unbound production bootstrap must count and drop, sink=%+v", sinkSnap)
	}
	stats, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if stats.RecordCount != 0 || stats.NextSequence != 1 {
		t.Fatalf("unbound production bootstrap wrote spool: %+v", stats)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 0 {
		t.Fatalf("unbound production bootstrap must not spool, spool=%+v", batch.Records)
	}
}

func TestProductionBootstrapFlowReceivesV5WhenBound(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilityFlow}
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := startProductionBootstrapWithSpool(context.Background(), cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = b.shutdown(ctx)
	})
	if b.Flow == nil || b.Flow.Bindings() == nil {
		t.Fatal("FLOW component/bindings missing")
	}
	if err := b.Flow.Bindings().Add(flowintegration.ExporterBinding{
		ExporterAddr:     netip.MustParseAddr("127.0.0.1"),
		SensorID:         cfg.SensorID,
		TenantID:         "tenant-bound-1",
		ExporterEntityID: "entity-bound-1",
	}); err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 2055})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	wire := make([]byte, protocolflow.NetFlowV5HeaderBytes+protocolflow.NetFlowV5RecordBytes)
	binary.BigEndian.PutUint16(wire[0:2], 5)
	binary.BigEndian.PutUint16(wire[2:4], 1)
	binary.BigEndian.PutUint32(wire[4:8], 42)
	binary.BigEndian.PutUint32(wire[8:12], 1763640000)
	binary.BigEndian.PutUint32(wire[16:20], 1)
	wire[protocolflow.NetFlowV5HeaderBytes] = 10
	wire[protocolflow.NetFlowV5HeaderBytes+1] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+2] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+3] = 1
	wire[protocolflow.NetFlowV5HeaderBytes+4] = 10
	wire[protocolflow.NetFlowV5HeaderBytes+5] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+6] = 0
	wire[protocolflow.NetFlowV5HeaderBytes+7] = 2
	binary.BigEndian.PutUint32(wire[protocolflow.NetFlowV5HeaderBytes+16:protocolflow.NetFlowV5HeaderBytes+20], 10)
	binary.BigEndian.PutUint32(wire[protocolflow.NetFlowV5HeaderBytes+20:protocolflow.NetFlowV5HeaderBytes+24], 1500)
	wire[protocolflow.NetFlowV5HeaderBytes+38] = 6
	if _, err := conn.Write(wire); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if b.Flow.Snapshot().Receiver.SinkSuccess == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := b.Flow.Snapshot().Receiver; snap.ParsedV5 != 1 || snap.SinkSuccess != 1 {
		t.Fatalf("receiver=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassFlow || batch.Records[0].Type != flowintegration.RecordTypeNetFlowV5Packet {
		t.Fatalf("bound ClassFlow expected, spool=%+v", batch.Records)
	}
}

func TestProductionBootstrapTrapReceivesV2cWhenBound(t *testing.T) {
	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMPTrap}
	cfg.TrapUDPPort = 1162 // unprivileged lab port
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := startProductionBootstrapWithSpool(context.Background(), cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = b.shutdown(ctx)
	})
	if b.Trap == nil || b.Trap.Bindings() == nil {
		t.Fatal("TRAP component/bindings missing")
	}
	if err := b.Trap.Bindings().Add(snmptrapintegration.SourceBinding{
		SourceAddr:       netip.MustParseAddr("127.0.0.1"),
		SensorID:         cfg.SensorID,
		TenantID:         "tenant-trap-bound",
		NotifierEntityID: "entity-trap-bound",
	}); err != nil {
		t.Fatal(err)
	}
	client := &gosnmp.GoSNMP{
		Target: "127.0.0.1", Port: 1162, Version: gosnmp.Version2c, Community: "public",
		Timeout: time.Second, Retries: 1,
	}
	if err := client.Connect(); err != nil {
		t.Fatal(err)
	}
	defer client.Conn.Close()
	_, err = client.SendTrap(gosnmp.SnmpTrap{
		Variables: []gosnmp.SnmpPDU{
			{Name: ".1.3.6.1.2.1.1.3.0", Type: gosnmp.TimeTicks, Value: uint32(9)},
			{Name: ".1.3.6.1.6.3.1.1.4.1.0", Type: gosnmp.ObjectIdentifier, Value: ".1.3.6.1.6.3.1.1.5.1"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if b.Trap.Snapshot().Receiver.Accepted == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := b.Trap.Snapshot().Receiver; snap.Accepted != 1 {
		t.Fatalf("receiver=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassEvent || batch.Records[0].Type != snmptrapintegration.RecordTypeV2cTrap {
		t.Fatalf("bound ClassEvent trap expected, spool=%+v", batch.Records)
	}
}

// Startup failure injection is a lifecycle test only; no fake SSH executor is
// registered in production or represented as a successful poll.
type failingBootstrapComponent struct{}

func (failingBootstrapComponent) Name() string { return "startup-failure-fixture" }
func (failingBootstrapComponent) Capability() sensorruntime.Capability {
	return sensorruntime.CapabilitySSH
}
func (failingBootstrapComponent) Start(context.Context) error {
	return fmt.Errorf("injected startup failure")
}
func (failingBootstrapComponent) Ready(context.Context) error    { return nil }
func (failingBootstrapComponent) Drain(context.Context) error    { return nil }
func (failingBootstrapComponent) Shutdown(context.Context) error { return nil }
func TestSNMPBootstrapComponentStartupFailure(t *testing.T) {
	b, _, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP, sensorruntime.CapabilitySSH)
	if err := b.Runtime.RegisterComponent(failingBootstrapComponent{}); err != nil {
		t.Fatal(err)
	}
	err := b.Runtime.Start(context.Background())
	if err == nil || !strings.Contains(err.Error(), "SENSOR_RUNTIME_COMPONENT_START_FAILED") || b.Runtime.Snapshot().State != sensorruntime.StateFailed {
		t.Fatalf("start=%v", err)
	}
	if err := b.Runtime.Shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
	if b.Scheduler.Snapshot().State != scheduler.StateStopped {
		t.Fatal("startup failure leaked scheduler")
	}
}

func TestSNMPBootstrapActivePollShutdown(t *testing.T) {
	b, disk, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP)
	peer, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1")})
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	// The peer receives the actual SNMP request but sends no reply.
	req := protocolsnmp.Request{Target: "127.0.0.1", Port: peer.LocalAddr().(*net.UDPAddr).Port, Version: protocolsnmp.Version2c, Operation: protocolsnmp.OperationGet, OIDs: []string{".1.3.6.1.2.1.1.3.0"}, Credentials: protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: protocolsnmp.Secret("fixture-only")}}, Timeout: 2 * time.Second, ExecutionTimeout: 3 * time.Second, Retry: protocolsnmp.RetryPolicy{MaxAttempts: 1}, Limits: protocolsnmp.Limits{MaxOIDs: 1, MaxWalkEntries: 1, MaxBulkRepetitions: 1, MaxResults: 1, MaxResultBytes: 1 << 20}}
	payload, err := protocolsnmp.EncodeSchedulerPayload(req)
	if err != nil {
		t.Fatal(err)
	}
	if err := b.Runtime.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	job := bootstrapJob(payload)
	job.Timeout = 3 * time.Second
	if _, err := b.Runtime.Submit(job); err != nil {
		t.Fatal(err)
	}
	if err := peer.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, _, err := peer.ReadFromUDP(make([]byte, 4096)); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := b.Runtime.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
	snap := b.Scheduler.Snapshot()
	if snap.State != scheduler.StateStopped || snap.ActiveWorkers != 0 || snap.Completed != 0 {
		t.Fatalf("shutdown=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 0 || b.SNMP.Snapshot().Successful != 0 {
		t.Fatal("cancelled poll fabricated success or device-down evidence")
	}
}

func TestSNMPBootstrapFlowBindingsAttributeAndQuarantineFailClosed(t *testing.T) {
	probeConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	port := probeConn.LocalAddr().(*net.UDPAddr).Port
	_ = probeConn.Close()

	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityFlow}
	cfg.FlowUDPPort = port
	cfg.FlowBindings = []config.FlowBindingConfig{{
		ExporterAddr:     "127.0.0.1",
		IngressContext:   "flow-udp",
		TenantID:         "018f0e0a-0000-7000-8000-000000000001",
		ExporterEntityID: "018f0e0a-0000-7000-8000-0000000000e1",
	}}
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := newSNMPBootstrap(cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := b.Runtime.Shutdown(context.Background()); err != nil {
			t.Error(err)
		}
	})
	if err := b.Runtime.Start(context.Background()); err != nil {
		t.Fatal(err)
	}

	// Send one NetFlow v5 packet matching the bound 127.0.0.1 exporter.
	v5 := make([]byte, protocolflow.NetFlowV5HeaderBytes+protocolflow.NetFlowV5RecordBytes)
	binary.BigEndian.PutUint16(v5[0:2], 5)
	binary.BigEndian.PutUint16(v5[2:4], 1)
	binary.BigEndian.PutUint32(v5[4:8], 1000)
	binary.BigEndian.PutUint32(v5[8:12], 1766832000)
	copy(v5[24:28], net.ParseIP("198.51.100.10").To4())
	copy(v5[28:32], net.ParseIP("203.0.113.20").To4())
	binary.BigEndian.PutUint32(v5[40:44], 10)
	binary.BigEndian.PutUint32(v5[44:48], 15000)
	binary.BigEndian.PutUint16(v5[56:58], 12345)
	binary.BigEndian.PutUint16(v5[58:60], 443)
	v5[62] = 6

	conn, err := net.DialUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0}, &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: port})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := conn.Write(v5); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if b.Flow.Snapshot().Receiver.SinkSuccess == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := b.Flow.Snapshot().Receiver; snap.ParsedV5 != 1 || snap.SinkSuccess != 1 {
		t.Fatalf("flow receiver=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassFlow || batch.Records[0].Type != flowintegration.RecordTypeNetFlowV5Packet {
		t.Fatalf("expected bound ClassFlow record, got %+v", batch.Records)
	}
	var env map[string]any
	if err := json.Unmarshal(batch.Records[0].Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env["tenantId"] != "018f0e0a-0000-7000-8000-000000000001" || env["exporterEntityId"] != "018f0e0a-0000-7000-8000-0000000000e1" {
		t.Fatalf("unexpected bound scope=%+v", env)
	}

	// buildFlowBindingRegistry must reject IPv6 and concrete collectorAddr even when invoked directly.
	badV6 := testRuntime()
	badV6.FlowBindings = []config.FlowBindingConfig{{
		ExporterAddr:     "2001:db8::1",
		TenantID:         "t1",
		ExporterEntityID: "e1",
	}}
	if _, err := buildFlowBindingRegistry(badV6); err == nil {
		t.Fatal("expected buildFlowBindingRegistry to reject IPv6 exporterAddr")
	}
	badCollector := testRuntime()
	badCollector.FlowBindings = []config.FlowBindingConfig{{
		ExporterAddr:     "127.0.0.1",
		CollectorAddr:    "127.0.0.1",
		TenantID:         "t1",
		ExporterEntityID: "e1",
	}}
	if _, err := buildFlowBindingRegistry(badCollector); err == nil {
		t.Fatal("expected buildFlowBindingRegistry to reject concrete collectorAddr while bound 0.0.0.0")
	}
	conflicting := testRuntime()
	conflicting.FlowBindings = []config.FlowBindingConfig{
		{ExporterAddr: "127.0.0.1", TenantID: "t1", ExporterEntityID: "e1"},
		{ExporterAddr: "127.0.0.1", TenantID: "t2", ExporterEntityID: "e2"},
	}
	if _, err := buildFlowBindingRegistry(conflicting); err == nil {
		t.Fatal("expected buildFlowBindingRegistry to reject conflicting bindings for the same exporter address")
	}
}

func TestSNMPBootstrapFlowBindingUnspecifiedCollectorAddrAcceptsPacket(t *testing.T) {
	probeConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	port := probeConn.LocalAddr().(*net.UDPAddr).Port
	_ = probeConn.Close()

	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityFlow}
	cfg.FlowUDPPort = port
	cfg.FlowBindings = []config.FlowBindingConfig{{
		ExporterAddr:     "127.0.0.1",
		CollectorAddr:    "0.0.0.0",
		IngressContext:   "flow-udp",
		TenantID:         "018f0e0a-0000-7000-8000-000000000001",
		ExporterEntityID: "018f0e0a-0000-7000-8000-0000000000e1",
	}}
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	b, err := newSNMPBootstrap(cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := b.Runtime.Shutdown(context.Background()); err != nil {
			t.Error(err)
		}
	})
	if err := b.Runtime.Start(context.Background()); err != nil {
		t.Fatal(err)
	}

	registry, err := buildFlowBindingRegistry(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := registry.Resolve(flowintegration.BindingLookup{
		ExporterAddr:  netip.MustParseAddr("127.0.0.1"),
		ExporterPort:  40000,
		CollectorAddr: netip.MustParseAddr("::"),
		CollectorPort: uint16(port),
		SensorID:       cfg.SensorID,
		IngressContext: "flow-udp",
	}); err != nil {
		t.Fatalf("collectorAddr 0.0.0.0 did not match the dual-stack local address: %v", err)
	}

	v5 := make([]byte, protocolflow.NetFlowV5HeaderBytes+protocolflow.NetFlowV5RecordBytes)
	binary.BigEndian.PutUint16(v5[0:2], 5)
	binary.BigEndian.PutUint16(v5[2:4], 1)
	binary.BigEndian.PutUint32(v5[4:8], 1000)
	binary.BigEndian.PutUint32(v5[8:12], 1766832000)
	copy(v5[24:28], net.ParseIP("198.51.100.10").To4())
	copy(v5[28:32], net.ParseIP("203.0.113.20").To4())
	binary.BigEndian.PutUint32(v5[40:44], 10)
	binary.BigEndian.PutUint32(v5[44:48], 15000)
	binary.BigEndian.PutUint16(v5[56:58], 12345)
	binary.BigEndian.PutUint16(v5[58:60], 443)
	v5[62] = 6

	conn, err := net.DialUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0}, &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: port})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := conn.Write(v5); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if b.Flow.Snapshot().Receiver.SinkSuccess == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := b.Flow.Snapshot().Receiver; snap.ParsedV5 != 1 || snap.SinkSuccess != 1 {
		t.Fatalf("flow receiver=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassFlow || batch.Records[0].Type != flowintegration.RecordTypeNetFlowV5Packet {
		t.Fatalf("expected bound ClassFlow record for collectorAddr 0.0.0.0, got %+v", batch.Records)
	}
}

func TestFlowBootstrapCapsFlowEnvelopeBelowCoreRecordLimit(t *testing.T) {
	probe, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := probe.LocalAddr().(*net.UDPAddr).Port
	_ = probe.Close()

	cfg := testRuntime()
	cfg.EnabledCapabilities = []sensorruntime.Capability{sensorruntime.CapabilityFlow}
	cfg.FlowUDPPort = port
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	sink, err := observation.NewDiskSink(disk, cfg.Scheduler.MaxPayloadBytes)
	if err != nil {
		t.Fatal(err)
	}
	b, err := startProductionBootstrapWithSpool(context.Background(), cfg, sink, disk, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = b.shutdown(ctx)
	})
	if b.Flow == nil {
		t.Fatal("FLOW component missing")
	}
	maxBase64 := ((flowintegration.MaxCoreSafeEnvelopeBytes + 2) / 3) * 4
	if maxBase64+256 > 512*1024 {
		t.Fatalf("MaxCoreSafeEnvelopeBytes (%d) base64 wire size exceeds 512 KiB Core record cap", flowintegration.MaxCoreSafeEnvelopeBytes)
	}
}
