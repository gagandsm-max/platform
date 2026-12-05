package common

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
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
		{name: "queue data without successful admission", active: 1},
		{name: "successful admission without retained queue data", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1}},
		{name: "durable fragment without admitted observations", admission: scheduler.AdmissionStatus{DurableFragments: 1}, active: 1},
		{name: "admitted observations without durable fragment", admission: scheduler.AdmissionStatus{DurableObservations: 1}, active: 1},
		{name: "retained uncertain custody", admission: scheduler.AdmissionStatus{UncertainObservations: 1, RecoveryRequired: true}, active: 1},
		{name: "recovery required despite durable count", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1, RecoveryRequired: true}, active: 1},
		{name: "uncertainty despite durable count", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1, UncertainErrors: 1}, active: 1},
		{name: "successful admission and retained queue data", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1}, active: 1, want: true},
		// Drop counters are cumulative and WriteBlocked can follow an earlier
		// successful admission. This oracle proves that admission and retention,
		// not whole-service readiness or absence of all historical loss.
		{name: "prior successful admission despite later drop and block", admission: scheduler.AdmissionStatus{DurableFragments: 1, DurableObservations: 1, DroppedObservations: 1, DroppedErrors: 1, WriteBlocked: true}, active: 1, want: true},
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
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.v", "-test.count=1", "-test.run=^TestAgentServiceLifecycleEarlyFailureCleanup$")
	cmd.Env = append(os.Environ(), markerEnv+"="+marker)
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	runErr := cmd.Run()
	receipt, readErr := os.ReadFile(marker)
	outcome := inspectEarlyFailureChildResult(ctx.Err(), runErr, cmd.ProcessState, stdout.String(), stderr.String(), string(receipt), readErr)
	accounting := formatEarlyFailureAccounting(outcome)
	if err := validateEarlyFailureCleanupOutcome(outcome, testing.CoverMode()); err != nil {
		t.Fatalf("parent_control=FAIL child_cleanup_oracle_rejected: %v; %s", err, accounting)
	}
	t.Logf("parent_control=PASS child_intentional_failure=VERIFIED %s", accounting)
}

const (
	earlyFailureChildTestName   = "TestAgentServiceLifecycleEarlyFailureCleanup"
	earlyFailureIntendedMessage = "intentional early assertion failure for cleanup control"
	earlyFailureExpectedReceipt = "state=STOPPED stop_error=false"
)

type earlyFailureChildResult struct {
	CtxErr     error
	RunErr     error
	HasProcess bool
	Exited     bool
	Signaled   bool
	ExitCode   int
	Stdout     string
	Stderr     string
	Receipt    string
	ReceiptErr error
}

func inspectEarlyFailureChildResult(
	ctxErr, runErr error,
	procState *os.ProcessState,
	stdout, stderr, receipt string,
	receiptErr error,
) earlyFailureChildResult {
	res := earlyFailureChildResult{
		CtxErr:     ctxErr,
		RunErr:     runErr,
		Stdout:     stdout,
		Stderr:     stderr,
		Receipt:    receipt,
		ReceiptErr: receiptErr,
	}
	state := procState
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) && exitErr.ProcessState != nil {
			state = exitErr.ProcessState
		}
	}
	if state != nil {
		res.HasProcess = true
		res.Exited = state.Exited()
		res.ExitCode = state.ExitCode()
		if ws, ok := state.Sys().(interface{ Signaled() bool }); ok {
			res.Signaled = ws.Signaled()
		}
	}
	return res
}

func formatEarlyFailureAccounting(res earlyFailureChildResult) string {
	return fmt.Sprintf(
		"child_test=%s ctx_err=%v run_err=%v has_process=%t exited=%t signaled=%t exit_code=%d receipt_err=%v receipt=%q raw_stdout=%q raw_stderr=%q",
		earlyFailureChildTestName,
		res.CtxErr,
		res.RunErr,
		res.HasProcess,
		res.Exited,
		res.Signaled,
		res.ExitCode,
		res.ReceiptErr,
		res.Receipt,
		res.Stdout,
		res.Stderr,
	)
}

func validateEarlyFailureCleanupOutcome(res earlyFailureChildResult, coverMode string) error {
	if res.CtxErr != nil {
		return fmt.Errorf("expected-failing child exceeded bounded cleanup: %w", res.CtxErr)
	}
	if res.RunErr == nil {
		return errors.New("expected child assertion failure (exit 1), got success (exit 0)")
	}
	if !res.HasProcess {
		return fmt.Errorf("child failed to launch or complete process wait: %w", res.RunErr)
	}
	if res.Signaled || !res.Exited {
		return fmt.Errorf("child terminated abnormally (exited=%t signaled=%t exit_code=%d): %w", res.Exited, res.Signaled, res.ExitCode, res.RunErr)
	}
	if res.ExitCode != 1 {
		return fmt.Errorf("expected child assertion-failure exit status 1, got %d", res.ExitCode)
	}
	if err := checkUnexpectedChildDiagnostics("stdout", res.Stdout); err != nil {
		return err
	}
	if err := checkUnexpectedChildDiagnostics("stderr", res.Stderr); err != nil {
		return err
	}
	if err := validateEarlyFailureChildStdout(res.Stdout, coverMode); err != nil {
		return err
	}
	if res.ReceiptErr != nil {
		return fmt.Errorf("child did not complete cleanup receipt: %w", res.ReceiptErr)
	}
	if res.Receipt != earlyFailureExpectedReceipt {
		return fmt.Errorf("unexpected cleanup receipt %q, want %q", res.Receipt, earlyFailureExpectedReceipt)
	}
	return nil
}

func validateEarlyFailureChildStdout(rawStdout, coverMode string) error {
	norm := strings.ReplaceAll(rawStdout, "\r\n", "\n")
	if norm == "" {
		return errors.New("empty child stdout; missing test runner output")
	}
	lines := strings.Split(strings.TrimSuffix(norm, "\n"), "\n")
	wantLines := 4
	if coverMode != "" && len(lines) == 5 && isCoverageSummaryLine(lines[4]) {
		wantLines = 5
	}
	if len(lines) != wantLines {
		return fmt.Errorf("unexpected child stdout line count=%d want=%d (extra test, assertion, or cleanup output detected)", len(lines), wantLines)
	}
	if wantStart := "=== RUN   " + earlyFailureChildTestName; lines[0] != wantStart {
		return fmt.Errorf("unexpected child test start line %q, want %q", lines[0], wantStart)
	}
	if !isIntendedEarlyFailureAssertionLine(lines[1]) {
		return fmt.Errorf("unexpected child assertion line %q", lines[1])
	}
	if !isExactTestFailLine(lines[2], earlyFailureChildTestName) {
		return fmt.Errorf("unexpected child test outcome line %q", lines[2])
	}
	if lines[3] != "FAIL" {
		return fmt.Errorf("unexpected child summary line %q, want FAIL", lines[3])
	}
	return nil
}

func checkUnexpectedChildDiagnostics(streamName, raw string) error {
	norm := strings.ReplaceAll(raw, "\r\n", "\n")
	forbiddenMarkers := []string{
		"panic:",
		"fatal error:",
		"runtime error:",
		"WARNING: DATA RACE",
		"ThreadSanitizer",
		"SIGQUIT:",
		"SIGSEGV:",
		"SIGABRT:",
		"SIGILL:",
		"SIGBUS:",
		"SIGFPE:",
		" [running]:",
		" [syscall]:",
		"race detected during execution of test",
	}
	for _, marker := range forbiddenMarkers {
		if strings.Contains(norm, marker) {
			return fmt.Errorf("unexpected runtime/race/panic diagnostic %q in child %s", marker, streamName)
		}
	}
	if streamName == "stderr" {
		for _, line := range strings.Split(norm, "\n") {
			trimmed := strings.TrimSpace(line)
			if strings.HasPrefix(trimmed, "--- FAIL:") ||
				strings.HasPrefix(trimmed, "--- PASS:") ||
				strings.HasPrefix(trimmed, "--- SKIP:") ||
				strings.HasPrefix(trimmed, "=== RUN") ||
				strings.HasPrefix(trimmed, "testing:") ||
				trimmed == "FAIL" {
				return fmt.Errorf("unexpected test-protocol line %q in child stderr", trimmed)
			}
		}
	}
	return nil
}

func isASCIIDigits(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func isIntendedEarlyFailureAssertionLine(line string) bool {
	const prefix = "    agent_test.go:"
	const suffix = ": " + earlyFailureIntendedMessage
	if !strings.HasPrefix(line, prefix) || !strings.HasSuffix(line, suffix) {
		return false
	}
	if len(line) <= len(prefix)+len(suffix) {
		return false
	}
	return isASCIIDigits(line[len(prefix) : len(line)-len(suffix)])
}

func isExactTestFailLine(line, testName string) bool {
	prefix := "--- FAIL: " + testName + " ("
	const suffix = "s)"
	if !strings.HasPrefix(line, prefix) || !strings.HasSuffix(line, suffix) {
		return false
	}
	if len(line) <= len(prefix)+len(suffix) {
		return false
	}
	dur := line[len(prefix) : len(line)-len(suffix)]
	parts := strings.Split(dur, ".")
	return len(parts) == 2 && isASCIIDigits(parts[0]) && isASCIIDigits(parts[1])
}

func isCoverageSummaryLine(line string) bool {
	if line == "coverage: [no statements]" {
		return true
	}
	// -coverpkg appends the selected package patterns to the same summary.
	// Accept that suffix without admitting arbitrary diagnostics or test output.
	if summary, packages, selected := strings.Cut(line, " in "); selected {
		for _, pkg := range strings.Split(packages, ", ") {
			if pkg == "" {
				return false
			}
			for _, ch := range pkg {
				if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' ||
					ch >= '0' && ch <= '9' || strings.ContainsRune("/._-", ch)) {
					return false
				}
			}
		}
		line = summary
	}
	const prefix = "coverage: "
	const suffix = "% of statements"
	if !strings.HasPrefix(line, prefix) || !strings.HasSuffix(line, suffix) || len(line) <= len(prefix)+len(suffix) {
		return false
	}
	num := line[len(prefix) : len(line)-len(suffix)]
	parts := strings.Split(num, ".")
	if len(parts) == 1 {
		return isASCIIDigits(parts[0])
	}
	return len(parts) == 2 && isASCIIDigits(parts[0]) && isASCIIDigits(parts[1])
}

func TestEarlyFailureCleanupCoverageOutputControls(t *testing.T) {
	base := "=== RUN   " + earlyFailureChildTestName + "\n" +
		"    agent_test.go:199: " + earlyFailureIntendedMessage + "\n" +
		"--- FAIL: " + earlyFailureChildTestName + " (0.01s)\nFAIL\n"
	tests := []struct {
		name, suffix, mode string
		want               bool
	}{
		{"ordinary without coverage", "", "", true},
		{"coverage without child summary", "", "atomic", true},
		{"ordinary coverage summary", "coverage: 12.3% of statements\n", "atomic", true},
		{"no statements", "coverage: [no statements]\n", "atomic", true},
		{"selected package", "coverage: 12.3% of statements in ./common\n", "atomic", true},
		{"selected package list", "coverage: 12.3% of statements in platform/agent/common, platform/agent/common/queue\n", "atomic", true},
		{"coverage disabled", "coverage: 12.3% of statements\n", "", false},
		{"missing selected package", "coverage: 12.3% of statements in \n", "atomic", false},
		{"empty package after comma", "coverage: 12.3% of statements in ./common, \n", "atomic", false},
		{"unrelated suffix", "coverage: 12.3% of statements unexpected\n", "atomic", false},
		{"malformed percentage", "coverage: NaN% of statements\n", "atomic", false},
		{"extra summary", "coverage: 12.3% of statements\ncoverage: 12.3% of statements\n", "atomic", false},
		{"extra assertion", "coverage: 12.3% of statements\n    helper_test.go:42: extra failure\n", "atomic", false},
		{"test protocol in package suffix", "coverage: 12.3% of statements in ./common --- FAIL: TestOther\n", "atomic", false},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if err := validateEarlyFailureChildStdout(base+tt.suffix, tt.mode); (err == nil) != tt.want {
				t.Fatalf("coverage transcript accepted=%t want=%t: %v", err == nil, tt.want, err)
			}
		})
	}
}

func legacyCleanupOracleAcceptsForTest(res earlyFailureChildResult) bool {
	if res.CtxErr != nil || res.RunErr == nil {
		return false
	}
	if !strings.Contains(res.Stdout+res.Stderr, earlyFailureIntendedMessage) {
		return false
	}
	if res.ReceiptErr != nil {
		return false
	}
	return res.Receipt == earlyFailureExpectedReceipt
}

func TestAgentServiceLifecycleEarlyFailureCleanupOracleControls(t *testing.T) {
	validStdout := "=== RUN   TestAgentServiceLifecycleEarlyFailureCleanup\n" +
		"    agent_test.go:199: intentional early assertion failure for cleanup control\n" +
		"--- FAIL: TestAgentServiceLifecycleEarlyFailureCleanup (0.01s)\n" +
		"FAIL\n"
	validStderr := "time=2026-12-01T00:00:00Z level=INFO msg=\"AmrudAi Agent service stopped\" event_code=AGENT_SERVICE_STOPPED\n"
	validBase := earlyFailureChildResult{
		RunErr:     errors.New("exit status 1"),
		HasProcess: true,
		Exited:     true,
		ExitCode:   1,
		Stdout:     validStdout,
		Stderr:     validStderr,
		Receipt:    earlyFailureExpectedReceipt,
	}

	launchCheck := inspectEarlyFailureChildResult(nil, exec.ErrNotFound, nil, "", "", "", os.ErrNotExist)
	if launchCheck.HasProcess {
		t.Fatalf("launch error unexpectedly reported process state: %+v", launchCheck)
	}
	if err := validateEarlyFailureCleanupOutcome(launchCheck, ""); err == nil {
		t.Fatal("launch error was not rejected by cleanup oracle")
	}

	cases := []struct {
		name        string
		mutate      func(earlyFailureChildResult) earlyFailureChildResult
		wantOldPass bool
		wantNewPass bool
	}{
		{
			name:        "valid_intentional_failure",
			mutate:      func(r earlyFailureChildResult) earlyFailureChildResult { return r },
			wantOldPass: true,
			wantNewPass: true,
		},
		{
			name: "unexpected_exit_status_2_with_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.RunErr = errors.New("exit status 2")
				r.ExitCode = 2
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "signal_termination_with_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.RunErr = errors.New("signal: segmentation fault")
				r.Exited = false
				r.Signaled = true
				r.ExitCode = -1
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "extra_cleanup_failure_alongside_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stdout = "=== RUN   TestAgentServiceLifecycleEarlyFailureCleanup\n" +
					"    agent_test.go:199: intentional early assertion failure for cleanup control\n" +
					"    agent_test.go:196: cleanup Stop failed: simulated stop error\n" +
					"--- FAIL: TestAgentServiceLifecycleEarlyFailureCleanup (0.01s)\n" +
					"FAIL\n"
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "extra_arbitrary_assertion_alongside_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stdout = "=== RUN   TestAgentServiceLifecycleEarlyFailureCleanup\n" +
					"    agent_test.go:199: intentional early assertion failure for cleanup control\n" +
					"    helper_test.go:42: secondary invariant mismatch\n" +
					"--- FAIL: TestAgentServiceLifecycleEarlyFailureCleanup (0.01s)\n" +
					"FAIL\n"
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "extra_failing_test_alongside_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stdout = validStdout +
					"=== RUN   TestUnexpectedSecondary\n" +
					"--- FAIL: TestUnexpectedSecondary (0.00s)\n"
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "panic_diagnostic_with_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stderr += "panic: unexpected nil pointer\ngoroutine 1 [running]:\n"
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "fatal_runtime_diagnostic_with_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stderr += "fatal error: runtime: out of memory\n"
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "race_diagnostic_with_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stderr += "WARNING: DATA RACE\nWrite at 0x00c00010 by goroutine 7:\n"
				return r
			},
			wantOldPass: true,
			wantNewPass: false,
		},
		{
			name: "timeout_exceeded_with_marker_and_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.CtxErr = context.DeadlineExceeded
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
		{
			name: "launch_failure_non_exit_error",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.RunErr = exec.ErrNotFound
				r.HasProcess = false
				r.Exited = false
				r.ExitCode = 0
				r.Stdout = ""
				r.Stderr = ""
				r.Receipt = ""
				r.ReceiptErr = os.ErrNotExist
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
		{
			name: "unexpected_success_exit_0",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.RunErr = nil
				r.ExitCode = 0
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
		{
			name: "missing_intended_failure_evidence",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Stdout = "=== RUN   TestAgentServiceLifecycleEarlyFailureCleanup\n" +
					"    agent_test.go:180: construct AgentService: unexpected error\n" +
					"--- FAIL: TestAgentServiceLifecycleEarlyFailureCleanup (0.01s)\n" +
					"FAIL\n"
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
		{
			name: "missing_cleanup_receipt",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Receipt = ""
				r.ReceiptErr = os.ErrNotExist
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
		{
			name: "incorrect_cleanup_receipt_state",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Receipt = "state=RUNNING stop_error=false"
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
		{
			name: "incorrect_cleanup_receipt_stop_error",
			mutate: func(r earlyFailureChildResult) earlyFailureChildResult {
				r.Receipt = "state=STOPPED stop_error=true"
				return r
			},
			wantOldPass: false,
			wantNewPass: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res := tc.mutate(validBase)
			oldAccept := legacyCleanupOracleAcceptsForTest(res)
			if oldAccept != tc.wantOldPass {
				t.Fatalf("legacyCleanupOracleAcceptsForTest=%t want %t", oldAccept, tc.wantOldPass)
			}
			newErr := validateEarlyFailureCleanupOutcome(res, "")
			newAccept := newErr == nil
			if newAccept != tc.wantNewPass {
				t.Fatalf("validateEarlyFailureCleanupOutcome accept=%t (err=%v) want %t", newAccept, newErr, tc.wantNewPass)
			}
			accounting := formatEarlyFailureAccounting(res)
			if !strings.Contains(accounting, "exit_code=") ||
				!strings.Contains(accounting, "raw_stdout=") ||
				!strings.Contains(accounting, "raw_stderr=") {
				t.Fatalf("accounting omitted required raw/exit fields: %s", accounting)
			}
		})
	}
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
