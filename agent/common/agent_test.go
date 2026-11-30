package common

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"math/big"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"platform/agent/common/client"
	"platform/agent/common/collector"
	"platform/agent/common/config"
	"platform/agent/common/identity"
	"platform/agent/common/scheduler"
)

func TestAgentServiceLifecycle(t *testing.T) {
	tempDir := t.TempDir()

	cfg := &config.Config{
		TenantID:           "tenant-test",
		SensorURL:          "https://sensor.platform.local:8443",
		CoreURL:            "https://core.platform.local:8443",
		StateDir:           tempDir,
		QueueDir:           filepath.Join(tempDir, "queue"),
		HealthAddress:      "127.0.0.1:0",
		CollectionInterval: 50 * time.Millisecond,
		CollectionTimeout:  500 * time.Millisecond,
		DeliveryTimeout:    500 * time.Millisecond,
		RetryBase:          10 * time.Millisecond,
		RetryMax:           50 * time.Millisecond,
		MaxBufferRecords:   100,
		MaxBufferBytes:     1024 * 1024,
		MaxRecordBytes:     64 * 1024,
		MaxBatchRecords:    10,
		MaxBatchBytes:      1024 * 1024,
		MaxFilesystems:     8,
	}

	ident := &identity.AgentIdentity{
		AgentID:  "agent-test-svc",
		TenantID: "tenant-test",
		HostID:   "host-test-svc",
		Hostname: "node-test",
		OS:       "linux",
		Arch:     "amd64",
	}

	stub := client.NewUnavailableTransport("SENSOR_UNAVAILABLE_TEST")
	svc, err := NewAgentService(cfg, ident, stub, nil, withCollectorRegistryForTest(singleCollectorRegistry(t, &integrityLifecycleCollector{}, cfg.CollectionInterval, cfg.CollectionTimeout)))
	if err != nil {
		t.Fatalf("failed to construct AgentService: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	if err := svc.Start(ctx); err != nil {
		t.Fatalf("failed to start AgentService: %v", err)
	}
	t.Cleanup(func() {
		cancel()
		if err := svc.Stop(); err != nil {
			t.Errorf("cleanup failed to stop AgentService: %v", err)
		}
	})

	qStats := svc.QueueStats()
	// One scheduler cadence may elapse before collection starts, the collector
	// may use its full configured timeout, and durable admission may wait for
	// the next flush cadence. Observe the durable queue itself within that
	// configuration-derived bound; collector invocation alone is insufficient.
	queueAdmissionBound := 2*cfg.CollectionInterval + cfg.CollectionTimeout
	if !waitForDurableQueueRecord(func() scheduler.AdmissionStatus { return svc.SchedulerStatus().Admission }, func() int { return svc.QueueStats().ActiveCount }, queueAdmissionBound) {
		qStats = svc.QueueStats()
		t.Fatalf("timed out waiting for successful durable scheduler admission and retained queue data; active records=%d admission=%+v", qStats.ActiveCount, svc.SchedulerStatus().Admission)
	}
	qStats = svc.QueueStats()
	if qStats.ActiveCount < 1 {
		t.Fatalf("expected at least 1 record buffered in queue, got %d", qStats.ActiveCount)
	}

	dStats := svc.DeliveryStats()
	if dStats.ReceiverAvailable {
		t.Fatal("expected injected unavailable transport to remain unavailable")
	}

	// Service owns runtime cancellation; caller cancel is not required for Stop.
	cancel()
	if err := svc.Stop(); err != nil {
		t.Fatalf("failed to stop AgentService: %v", err)
	}
	if got := svc.LifecycleState(); got != LifecycleStopped {
		t.Fatalf("expected STOPPED after clean Stop, got %s", got)
	}
	if qStats := svc.QueueStats(); qStats.ActiveCount < 1 {
		t.Fatal("shutdown must retain unacknowledged queue records")
	}
}

func waitForDurableQueueRecord(admission func() scheduler.AdmissionStatus, activeCount func() int, bound time.Duration) bool {
	observed := func() bool { return hasDurableQueueAdmission(admission(), activeCount()) }
	if observed() {
		return true
	}
	timer := time.NewTimer(bound)
	defer timer.Stop()
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ticker.C:
			if observed() {
				return true
			}
		case <-timer.C:
			return observed()
		}
	}
}

func hasDurableQueueAdmission(admission scheduler.AdmissionStatus, activeCount int) bool {
	return activeCount > 0 &&
		admission.DurableFragments > 0 && admission.DurableObservations > 0 &&
		admission.UncertainObservations == 0 && admission.UncertainErrors == 0 &&
		!admission.RecoveryRequired
}

func TestWaitForActiveQueueRecordRejectsMissingAdmission(t *testing.T) {
	if waitForDurableQueueRecord(func() scheduler.AdmissionStatus { return scheduler.AdmissionStatus{} }, func() int { return 0 }, 0) {
		t.Fatal("wait reported durable admission when the queue remained empty")
	}
}

func TestWaitForActiveQueueRecordDistinguishesUncertainAndSuccessfulAdmission(t *testing.T) {
	tests := []struct {
		name      string
		admission scheduler.AdmissionStatus
		active    int
		want      bool
	}{
		{name: "retained uncertain custody", admission: scheduler.AdmissionStatus{UncertainObservations: 1, RecoveryRequired: true}, active: 1},
		{name: "recovery required despite durable count", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1, RecoveryRequired: true}, active: 1},
		{name: "uncertainty despite durable count", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1, UncertainErrors: 1}, active: 1},
		{name: "successful admission and retained queue data", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1}, active: 1, want: true},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got := waitForDurableQueueRecord(func() scheduler.AdmissionStatus { return tt.admission }, func() int { return tt.active }, 0)
			if got != tt.want {
				t.Fatalf("durable admission predicate=%t, want %t", got, tt.want)
			}
		})
	}
}

func TestAgentServiceLifecycleEarlyFailureCleanup(t *testing.T) {
	const markerEnv = "PLATFORM_LIFECYCLE_CLEANUP_CHILD_MARKER"
	if marker := os.Getenv(markerEnv); marker != "" {
		tempDir := t.TempDir()
		cfg := &config.Config{
			TenantID: "tenant-test", SensorURL: "https://sensor.platform.local:8443", StateDir: tempDir,
			QueueDir: filepath.Join(tempDir, "queue"), HealthAddress: "127.0.0.1:0",
			CollectionInterval: time.Hour, CollectionTimeout: 500 * time.Millisecond,
			DeliveryTimeout: 500 * time.Millisecond, RetryBase: 10 * time.Millisecond,
			RetryMax: 50 * time.Millisecond, MaxBufferRecords: 100, MaxBufferBytes: 1024 * 1024,
			MaxRecordBytes: 64 * 1024, MaxBatchRecords: 10, MaxBatchBytes: 1024 * 1024, MaxFilesystems: 8,
		}
		ident := &identity.AgentIdentity{AgentID: "agent-cleanup-child", TenantID: "tenant-test", HostID: "host-cleanup-child", Hostname: "node-test", OS: "linux", Arch: "amd64"}
		svc, err := NewAgentService(cfg, ident, client.NewUnavailableTransport("SENSOR_UNAVAILABLE_TEST"), nil)
		if err != nil {
			t.Fatalf("construct AgentService: %v", err)
		}
		ctx, cancel := context.WithCancel(context.Background())
		if err := svc.Start(ctx); err != nil {
			cancel()
			t.Fatalf("start AgentService: %v", err)
		}
		t.Cleanup(func() {
			cancel()
			stopErr := svc.Stop()
			result := fmt.Sprintf("state=%s stop_error=%t", svc.LifecycleState(), stopErr != nil)
			if writeErr := os.WriteFile(marker, []byte(result), 0600); writeErr != nil {
				t.Errorf("write cleanup receipt: %v", writeErr)
			}
			if stopErr != nil {
				t.Errorf("cleanup Stop failed: %v", stopErr)
			}
		})
		t.Fatalf("intentional early assertion failure for cleanup control")
	}

	marker := filepath.Join(t.TempDir(), "cleanup-receipt.txt")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestAgentServiceLifecycleEarlyFailureCleanup$")
	cmd.Env = append(os.Environ(), markerEnv+"="+marker)
	output, err := cmd.CombinedOutput()
	if ctx.Err() != nil {
		t.Fatalf("expected-failing child exceeded bounded cleanup: %v; output=%s", ctx.Err(), output)
	}
	if err == nil {
		t.Fatalf("expected child assertion failure, got success; output=%s", output)
	}
	if !strings.Contains(string(output), "intentional early assertion failure for cleanup control") {
		t.Fatalf("child failed for an unexpected reason: %v; output=%s", err, output)
	}
	receipt, readErr := os.ReadFile(marker)
	if readErr != nil {
		t.Fatalf("child did not complete cleanup receipt: %v; child exit=%v; output=%s", readErr, err, output)
	}
	if got := string(receipt); got != "state=STOPPED stop_error=false" {
		t.Fatalf("early assertion cleanup did not finish Stop: %q", got)
	}
	t.Logf("expected child assertion exit=%v; cleanup receipt=%s", err, receipt)
}

func TestAgentServiceWiresHTTPSTransport(t *testing.T) {
	tempDir := t.TempDir()
	certPath, keyPath := generateServiceTestCert(t, tempDir)

	cfg := &config.Config{
		TenantID:           "tenant-test",
		SensorURL:          "https://sensor.platform.local:8443",
		CAFile:             certPath,
		CertFile:           certPath,
		KeyFile:            keyPath,
		StateDir:           tempDir,
		QueueDir:           filepath.Join(tempDir, "queue"),
		HealthAddress:      "127.0.0.1:0",
		CollectionInterval: time.Hour,
		CollectionTimeout:  500 * time.Millisecond,
		DeliveryTimeout:    500 * time.Millisecond,
		RetryBase:          10 * time.Millisecond,
		RetryMax:           50 * time.Millisecond,
		MaxBufferRecords:   100,
		MaxBufferBytes:     1024 * 1024,
		MaxRecordBytes:     64 * 1024,
		MaxBatchRecords:    10,
		MaxBatchBytes:      1024 * 1024,
		MaxFilesystems:     8,
	}
	ident := &identity.AgentIdentity{
		AgentID:  "agent-prod-wire",
		TenantID: "tenant-test",
		HostID:   "host-prod-wire",
		Hostname: "node-test",
		OS:       "linux",
		Arch:     "amd64",
	}

	svc, err := NewAgentService(cfg, ident, nil, nil)
	if err != nil {
		t.Fatalf("production NewAgentService should wire HTTPS transport: %v", err)
	}
	if !svc.DeliveryStats().ReceiverAvailable {
		t.Fatal("production transport must report receiver available (Sensor contract is wired)")
	}
	if _, ok := svc.transport.(*client.HTTPSTransport); !ok {
		t.Fatalf("expected *client.HTTPSTransport, got %T", svc.transport)
	}
}

func TestOptionalEBPFCapabilityDoesNotBlockSchedulerStartup(t *testing.T) {
	tempDir := t.TempDir()
	cfg := &config.Config{
		TenantID:           "tenant-test",
		SensorURL:          "https://sensor.platform.local:8443",
		StateDir:           tempDir,
		QueueDir:           filepath.Join(tempDir, "queue"),
		HealthAddress:      "127.0.0.1:0",
		CollectionInterval: time.Hour,
		CollectionTimeout:  500 * time.Millisecond,
		DeliveryTimeout:    500 * time.Millisecond,
		RetryBase:          10 * time.Millisecond,
		RetryMax:           50 * time.Millisecond,
		MaxBufferRecords:   100,
		MaxBufferBytes:     1024 * 1024,
		MaxRecordBytes:     64 * 1024,
		MaxBatchRecords:    10,
		MaxBatchBytes:      384 * 1024,
		MaxFilesystems:     8,
	}
	ident := &identity.AgentIdentity{AgentID: "agent-ebpf-optional", TenantID: "tenant-test", HostID: "host-ebpf-optional", OS: "linux", Arch: "amd64"}
	capability := collector.ProcessNetworkCapabilitySnapshot{
		State:       collector.ProcessNetworkCapabilityKernelIncompatible,
		ReasonCodes: []collector.ProcessNetworkCapabilityReason{collector.ReasonBTFMissing},
		ObservedAt:  time.Now().UTC(),
		ValidUntil:  time.Now().UTC().Add(time.Hour),
	}
	svc, err := NewAgentService(cfg, ident, client.NewUnavailableTransport("SENSOR_UNAVAILABLE_TEST"), nil, WithProcessNetworkCapability(capability))
	if err != nil {
		t.Fatal(err)
	}
	if err := svc.Start(context.Background()); err != nil {
		t.Fatalf("optional eBPF evidence blocked Agent start: %v", err)
	}
	defer func() { _ = svc.Stop() }()
	snapshot := svc.RuntimeSnapshot()
	if !snapshot.SchedulerRunning {
		t.Fatal("scheduler did not start while optional eBPF was incompatible")
	}
	if snapshot.ProcessNetworkCapability.State != collector.ProcessNetworkCapabilityKernelIncompatible {
		t.Fatalf("capability snapshot not preserved: %+v", snapshot.ProcessNetworkCapability)
	}
}

func generateServiceTestCert(t *testing.T, dir string) (string, string) {
	t.Helper()
	priv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	template := x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "agent.platform.local"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
	}
	derBytes, err := x509.CreateCertificate(rand.Reader, &template, &template, &priv.PublicKey, priv)
	if err != nil {
		t.Fatal(err)
	}
	certPath := filepath.Join(dir, "agent.crt")
	certFile, err := os.OpenFile(certPath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0644)
	if err != nil {
		t.Fatal(err)
	}
	_ = pem.Encode(certFile, &pem.Block{Type: "CERTIFICATE", Bytes: derBytes})
	_ = certFile.Close()
	keyPath := filepath.Join(dir, "agent.key")
	keyFile, err := os.OpenFile(keyPath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0600)
	if err != nil {
		t.Fatal(err)
	}
	_ = pem.Encode(keyFile, &pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(priv)})
	_ = keyFile.Close()
	return certPath, keyPath
}
