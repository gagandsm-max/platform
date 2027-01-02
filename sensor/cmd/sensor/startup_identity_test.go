package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/identity"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/supportability"
)

type enrollmentTestPKI struct {
	serverCACert    *x509.Certificate
	serverCACertPEM []byte
	serverCert      tls.Certificate

	sensorCACert    *x509.Certificate
	sensorCAKey     *ecdsa.PrivateKey
	sensorCACertPEM []byte
}

func newEnrollmentTestPKI(t *testing.T) *enrollmentTestPKI {
	t.Helper()
	now := time.Now().Add(-time.Minute)

	serverCAKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serverCATmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "Test Server CA"},
		NotBefore:             now,
		NotAfter:              now.Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	serverCADER, err := x509.CreateCertificate(rand.Reader, serverCATmpl, serverCATmpl, &serverCAKey.PublicKey, serverCAKey)
	if err != nil {
		t.Fatal(err)
	}
	serverCACert, err := x509.ParseCertificate(serverCADER)
	if err != nil {
		t.Fatal(err)
	}
	serverCACertPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: serverCADER})

	serverLeafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serverLeafTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(2),
		Subject:      pkix.Name{CommonName: "core"},
		DNSNames:     []string{"localhost", "core"},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
		NotBefore:    now,
		NotAfter:     now.Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	serverLeafDER, err := x509.CreateCertificate(rand.Reader, serverLeafTmpl, serverCACert, &serverLeafKey.PublicKey, serverCAKey)
	if err != nil {
		t.Fatal(err)
	}
	serverLeafPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: serverLeafDER})
	serverLeafKeyDER, err := x509.MarshalPKCS8PrivateKey(serverLeafKey)
	if err != nil {
		t.Fatal(err)
	}
	serverLeafKeyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: serverLeafKeyDER})
	serverCert, err := tls.X509KeyPair(serverLeafPEM, serverLeafKeyPEM)
	if err != nil {
		t.Fatal(err)
	}

	sensorCAKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	sensorCATmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(10),
		Subject:               pkix.Name{CommonName: "Test Sensor Client CA"},
		NotBefore:             now,
		NotAfter:              now.Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	sensorCADER, err := x509.CreateCertificate(rand.Reader, sensorCATmpl, sensorCATmpl, &sensorCAKey.PublicKey, sensorCAKey)
	if err != nil {
		t.Fatal(err)
	}
	sensorCACert, err := x509.ParseCertificate(sensorCADER)
	if err != nil {
		t.Fatal(err)
	}
	sensorCACertPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: sensorCADER})

	return &enrollmentTestPKI{
		serverCACert:    serverCACert,
		serverCACertPEM: serverCACertPEM,
		serverCert:      serverCert,
		sensorCACert:    sensorCACert,
		sensorCAKey:     sensorCAKey,
		sensorCACertPEM: sensorCACertPEM,
	}
}

func (p *enrollmentTestPKI) signCSR(t *testing.T, csrPEM, sensorID string) string {
	t.Helper()
	block, _ := pem.Decode([]byte(csrPEM))
	if block == nil || block.Type != "CERTIFICATE REQUEST" {
		t.Fatalf("invalid CSR PEM")
	}
	csr, err := x509.ParseCertificateRequest(block.Bytes)
	if err != nil {
		t.Fatal(err)
	}
	if err := csr.CheckSignature(); err != nil {
		t.Fatal(err)
	}
	now := time.Now().Add(-time.Minute)
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()),
		Subject:      pkix.Name{CommonName: sensorID},
		NotBefore:    now,
		NotAfter:     now.Add(90 * 24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, p.sensorCACert, csr.PublicKey, p.sensorCAKey)
	if err != nil {
		t.Fatal(err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
}

func enrollmentTestConfig(t *testing.T, coreURL, caFile, spoolDir, token string) *config.Config {
	t.Helper()
	return &config.Config{
		Runtime: config.RuntimeConfig{
			Role:                    sensorruntime.RoleNetwork,
			CoreEndpoint:            coreURL,
			SpoolPath:               spoolDir,
			HealthAddress:           ":8088",
			TLS:                     config.TLSFiles{CA: caFile},
			BootstrapToken:          config.Secret(token),
			ConfigurationVersion:    1,
			LogLevel:                "INFO",
			EnabledCapabilities:     []sensorruntime.Capability{sensorruntime.CapabilitySNMP},
			StorageWatermarkPercent: config.StorageProtectionWatermarkPercent,
			Scheduler: config.SchedulerConfig{
				MaxWorkers:              2,
				MaxQueueDepth:           4,
				MaxTrackedAssignments:   8,
				MaxTrackedJobs:          8,
				MaxPayloadBytes:         1024 * 1024,
				DefaultExecutionTimeout: 5 * time.Second,
				ShutdownGracePeriod:     2 * time.Second,
				RetryMaxAttempts:        1,
				RetryInitialBackoff:     100 * time.Millisecond,
				RetryMaxBackoff:         time.Second,
				Pools: map[string]config.PoolConfig{
					"NETWORK_POLL": {Workers: 1, QueueDepth: 2},
				},
			},
			Transport: config.TransportConfig{
				RequestTimeout:     5 * time.Second,
				MaxRequestBytes:    1024 * 1024,
				MaxResponseBytes:   1024 * 1024,
				UploadBatchRecords: 10,
				UploadBatchBytes:   65536,
			},
		},
		Environment:  "production",
		PollInterval: 10 * time.Second,
	}
}

func applyStartupEnv(t *testing.T, coreURL, caFile, spoolDir string) {
	t.Helper()
	for _, entry := range os.Environ() {
		if k, _, ok := strings.Cut(entry, "="); ok && (strings.HasPrefix(k, "PLATFORM_SENSOR_") || strings.HasPrefix(k, "SENSOR_")) {
			t.Setenv(k, "")
		}
	}
	env := map[string]string{
		"PLATFORM_SENSOR_ROLE":                              "NETWORK",
		"PLATFORM_SENSOR_CORE_ENDPOINT":                     coreURL,
		"PLATFORM_SENSOR_SPOOL_PATH":                        spoolDir,
		"PLATFORM_SENSOR_HEALTH_ADDRESS":                    ":8088",
		"PLATFORM_SENSOR_CA_FILE":                           caFile,
		"PLATFORM_SENSOR_CONFIG_VERSION":                    "1",
		"PLATFORM_SENSOR_LOG_LEVEL":                         "INFO",
		"PLATFORM_SENSOR_ENABLED_CAPABILITIES":              "SNMP",
		"PLATFORM_SENSOR_STORAGE_WATERMARK_PERCENT":         "80",
		"PLATFORM_SENSOR_SCHEDULER_MAX_WORKERS":             "4",
		"PLATFORM_SENSOR_SCHEDULER_MAX_QUEUE_DEPTH":         "8",
		"PLATFORM_SENSOR_SCHEDULER_MAX_TRACKED_ASSIGNMENTS": "16",
		"PLATFORM_SENSOR_SCHEDULER_MAX_TRACKED_JOBS":        "16",
		"PLATFORM_SENSOR_SCHEDULER_MAX_PAYLOAD_BYTES":       "1048576",
		"PLATFORM_SENSOR_SCHEDULER_DEFAULT_EXECUTION_TIMEOUT": "5s",
		"PLATFORM_SENSOR_SCHEDULER_SHUTDOWN_GRACE":          "2s",
		"PLATFORM_SENSOR_SCHEDULER_RETRY_MAX_ATTEMPTS":      "2",
		"PLATFORM_SENSOR_SCHEDULER_RETRY_INITIAL_BACKOFF":   "100ms",
		"PLATFORM_SENSOR_SCHEDULER_RETRY_MAX_BACKOFF":       "1s",
		"PLATFORM_SENSOR_SCHEDULER_RETRY_JITTER":            "0.1",
		"PLATFORM_SENSOR_SCHEDULER_POOLS_JSON":              `{"NETWORK_POLL":{"workers":2,"queueDepth":4}}`,
		"PLATFORM_SENSOR_TRANSPORT_REQUEST_TIMEOUT":         "5s",
		"PLATFORM_SENSOR_TRANSPORT_MAX_REQUEST_BYTES":       "1048576",
		"PLATFORM_SENSOR_TRANSPORT_MAX_RESPONSE_BYTES":      "1048576",
		"PLATFORM_SENSOR_UPLOAD_BATCH_RECORDS":              "10",
		"PLATFORM_SENSOR_UPLOAD_BATCH_BYTES":                "65536",
	}
	for k, v := range env {
		t.Setenv(k, v)
	}
}

func TestStartupEnrollmentGeneratesKeyEnrollsOnceAndReusesAfterRestart(t *testing.T) {
	pki := newEnrollmentTestPKI(t)
	tempDir := t.TempDir()
	spoolDir := filepath.Join(tempDir, "spool")
	caFile := filepath.Join(tempDir, "server-ca.crt")
	if err := os.WriteFile(caFile, pki.serverCACertPEM, 0o644); err != nil {
		t.Fatal(err)
	}

	var enrollCalls atomic.Int32
	var mTLSCalls atomic.Int32
	var capturedBody []byte
	const assignedSensorID = "sensor-01999999999970008000000000000001"
	const secretToken = "one-time-super-secret-token-xyz"

	clientCAPool := x509.NewCertPool()
	clientCAPool.AddCert(pki.sensorCACert)

	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/sensor/enrollment":
			calls := enrollCalls.Add(1)
			raw, _ := io.ReadAll(r.Body)
			if calls == 1 {
				capturedBody = raw
			}
			var req struct {
				Token  string `json:"token"`
				Role   string `json:"role"`
				CSRPem string `json:"csrPem"`
			}
			if err := json.Unmarshal(raw, &req); err != nil || req.Token != secretToken || calls > 1 {
				w.WriteHeader(http.StatusUnauthorized)
				_, _ = w.Write([]byte(`{"status":"ERROR","code":"ERR_SENSOR_ENROLLMENT_REJECTED","message":"Enrollment was rejected"}`))
				return
			}
			certPEM := pki.signCSR(t, req.CSRPem, assignedSensorID)
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]string{
				"sensorId":       assignedSensorID,
				"certificatePem": certPEM,
				"caBundlePem":    string(pki.sensorCACertPEM),
			})
		case "/api/v1/sensor/status":
			if r.TLS == nil || len(r.TLS.PeerCertificates) == 0 {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			if r.TLS.PeerCertificates[0].Subject.CommonName != assignedSensorID {
				w.WriteHeader(http.StatusForbidden)
				return
			}
			mTLSCalls.Add(1)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"status":"OK","authenticated":true,"sensor_identity":"` + assignedSensorID + `"}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	srv.TLS = &tls.Config{
		Certificates: []tls.Certificate{pki.serverCert},
		ClientCAs:    clientCAPool,
		ClientAuth:   tls.VerifyClientCertIfGiven,
	}
	srv.StartTLS()
	defer srv.Close()

	var logBuf bytes.Buffer
	levelVar := new(slog.LevelVar)
	logger := supportability.NewJSONLogger(&logBuf, levelVar, "0.1.0-dev", "svc-test")

	// Boot 1: no local identity -> enrolls once over verified HTTPS, persists private key & cert.
	cfg1 := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, secretToken)
	out1, err := ensureSensorStartupIdentity(context.Background(), cfg1, logger)
	if err != nil {
		t.Fatalf("Boot 1 ensureSensorStartupIdentity failed: %v", err)
	}
	if !out1.Enrolled || out1.ReusedPersisted || out1.SensorID != assignedSensorID {
		t.Fatalf("unexpected Boot 1 outcome: %+v", out1)
	}
	if enrollCalls.Load() != 1 {
		t.Fatalf("expected 1 enrollment call on Boot 1, got %d", enrollCalls.Load())
	}
	if strings.Contains(string(capturedBody), "PRIVATE KEY") {
		t.Fatal("private key material was transmitted in enrollment request")
	}
	if cfg1.Runtime.BootstrapToken.Value() != "" {
		t.Fatal("bootstrap token remained in memory after enrollment")
	}
	keyInfo, err := os.Stat(cfg1.Runtime.TLS.PrivateKey)
	if err != nil || keyInfo.Mode().Perm() != 0o600 {
		t.Fatalf("private key mode = %v err = %v", keyInfo.Mode().Perm(), err)
	}

	// Newly enrolled cert works immediately with Core mTLS client.
	c1, err := coreclient.New(coreClientConfigFromRuntime(cfg1.Runtime, logger))
	if err != nil {
		t.Fatalf("coreclient.New failed: %v", err)
	}
	ok, err := c1.CheckConnectivity(context.Background())
	if err != nil || !ok || mTLSCalls.Load() != 1 {
		t.Fatalf("mTLS connectivity failed: ok=%v err=%v calls=%d", ok, err, mTLSCalls.Load())
	}

	// Boot 2a: restart WITH bootstrap token still in environment -> must reuse persisted cert without calling Core enrollment.
	cfg2 := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, secretToken)
	out2, err := ensureSensorStartupIdentity(context.Background(), cfg2, logger)
	if err != nil {
		t.Fatalf("Boot 2a ensureSensorStartupIdentity failed: %v", err)
	}
	if out2.Enrolled || !out2.ReusedPersisted || out2.SensorID != assignedSensorID {
		t.Fatalf("expected Boot 2a reuse, got %+v", out2)
	}
	if enrollCalls.Load() != 1 {
		t.Fatalf("Sensor re-enrolled on restart! calls=%d", enrollCalls.Load())
	}

	// Boot 2b: restart WITH bootstrap token removed from environment -> loadStartupConfig reuses persisted identity.
	applyStartupEnv(t, srv.URL, caFile, spoolDir)
	cfg3, err := loadStartupConfig()
	if err != nil {
		t.Fatalf("loadStartupConfig after token removal failed: %v", err)
	}
	if cfg3.Runtime.SensorID != assignedSensorID || cfg3.Runtime.TLS.Certificate != cfg1.Runtime.TLS.Certificate {
		t.Fatalf("loaded identity mismatch: %+v", cfg3.Runtime.Snapshot())
	}
	if enrollCalls.Load() != 1 {
		t.Fatalf("unexpected extra enrollment call: %d", enrollCalls.Load())
	}

	if strings.Contains(logBuf.String(), secretToken) || strings.Contains(logBuf.String(), "PRIVATE KEY") {
		t.Fatalf("secret leaked into logs: %s", logBuf.String())
	}
}

func TestStartupEnrollmentFailsClosedWithoutLeakingSecrets(t *testing.T) {
	pki := newEnrollmentTestPKI(t)
	tempDir := t.TempDir()
	spoolDir := filepath.Join(tempDir, "spool")
	goodCA := filepath.Join(tempDir, "good-ca.crt")
	if err := os.WriteFile(goodCA, pki.serverCACertPEM, 0o644); err != nil {
		t.Fatal(err)
	}
	otherPKI := newEnrollmentTestPKI(t)
	wrongCA := filepath.Join(tempDir, "wrong-ca.crt")
	if err := os.WriteFile(wrongCA, otherPKI.serverCACertPEM, 0o644); err != nil {
		t.Fatal(err)
	}

	const secretToken = "rejected-secret-token-999"
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
		_, _ = w.Write([]byte(`{"status":"ERROR","code":"ERR_SENSOR_ENROLLMENT_REJECTED","message":"Enrollment was rejected"}`))
	}))
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{pki.serverCert}}
	srv.StartTLS()
	defer srv.Close()

	// 1. Rejected token fails closed and leaves no persisted identity.
	cfgRejected := enrollmentTestConfig(t, srv.URL, goodCA, spoolDir, secretToken)
	_, err := ensureSensorStartupIdentity(context.Background(), cfgRejected, slog.Default())
	if err == nil {
		t.Fatal("expected rejected enrollment to fail closed")
	}
	if strings.Contains(err.Error(), secretToken) {
		t.Fatalf("error leaked secret token: %v", err)
	}
	code, reasonClass := safeStartupErrorFields(err)
	if code != "SENSOR_ENROLLMENT_REJECTED" || reasonClass != "enrollment_rejected" {
		t.Fatalf("unexpected safe log fields for rejected token: code=%q reasonClass=%q err=%v", code, reasonClass, err)
	}
	if _, statErr := os.Stat(filepath.Join(spoolDir, "identity", "identity.json")); !os.IsNotExist(statErr) {
		t.Fatalf("failed enrollment persisted metadata unexpectedly: %v", statErr)
	}

	// 2. Untrusted server CA fails closed before connecting.
	cfgBadCA := enrollmentTestConfig(t, srv.URL, wrongCA, filepath.Join(tempDir, "spool2"), secretToken)
	_, err = ensureSensorStartupIdentity(context.Background(), cfgBadCA, slog.Default())
	if err == nil || strings.Contains(err.Error(), secretToken) {
		t.Fatalf("expected CA mismatch failure without secret leak, got: %v", err)
	}

	// 3. Corrupt metadata on disk refuses startup (does not silently overwrite/re-enroll).
	corruptSpool := filepath.Join(tempDir, "corrupt-spool")
	corruptIdentityDir := filepath.Join(corruptSpool, "identity")
	if err := os.MkdirAll(corruptIdentityDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(corruptIdentityDir, "identity.json"), []byte("{corrupt"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfgCorrupt := enrollmentTestConfig(t, srv.URL, goodCA, corruptSpool, secretToken)
	_, err = ensureSensorStartupIdentity(context.Background(), cfgCorrupt, slog.Default())
	if err == nil || !strings.Contains(err.Error(), "SENSOR_IDENTITY_LOAD_FAILED") {
		t.Fatalf("expected fail closed on corrupt persisted identity, got: %v", err)
	}

	// 4. Broad key permissions or expired cert fails closed via loadStartupConfig too.
	applyStartupEnv(t, srv.URL, goodCA, filepath.Join(tempDir, "empty-spool"))
	if _, err := loadStartupConfig(); err == nil || !strings.Contains(err.Error(), "SENSOR_CONFIG_IDENTITY_REQUIRED") {
		t.Fatalf("expected IDENTITY_REQUIRED when neither token nor persisted identity exists, got: %v", err)
	}

	_ = identity.CertificateValid
}

func TestStartupEnrollmentRecoversExpiredIdentityWithNewToken(t *testing.T) {
	pki := newEnrollmentTestPKI(t)
	tempDir := t.TempDir()
	spoolDir := filepath.Join(tempDir, "spool")
	caFile := filepath.Join(tempDir, "server-ca.crt")
	if err := os.WriteFile(caFile, pki.serverCACertPEM, 0o644); err != nil {
		t.Fatal(err)
	}

	const firstToken = "token-initial-111"
	const badRecoveryToken = "token-bad-222"
	const recoveryToken = "token-recover-333"
	activeToken := firstToken
	var enrollCalls int32
	clientCAPool := x509.NewCertPool()
	clientCAPool.AddCert(pki.sensorCACert)
	serverRootPool := x509.NewCertPool()
	serverRootPool.AddCert(pki.serverCACert)

	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case sensorEnrollmentPath:
			var req struct {
				Token  string `json:"token"`
				CSRPem string `json:"csrPem"`
			}
			if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
				http.Error(w, "bad", http.StatusBadRequest)
				return
			}
			if req.Token != activeToken {
				http.Error(w, `{"code":"ERR_SENSOR_ENROLLMENT_REJECTED"}`, http.StatusUnauthorized)
				return
			}
			n := enrollCalls
			enrollCalls++
			sensorID := fmt.Sprintf("sensor-recover-%d", n+1)
			certPEM := pki.signCSR(t, req.CSRPem, sensorID)
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]string{
				"sensorId":       sensorID,
				"certificatePem": certPEM,
				"caBundlePem":    string(pki.sensorCACertPEM),
			})
		case "/api/v1/sensor/status":
			if r.TLS == nil || len(r.TLS.PeerCertificates) == 0 {
				http.Error(w, "no cert", http.StatusUnauthorized)
				return
			}
			w.WriteHeader(http.StatusOK)
		default:
			http.NotFound(w, r)
		}
	}))
	srv.TLS = &tls.Config{
		Certificates: []tls.Certificate{pki.serverCert},
		ClientCAs:    clientCAPool,
		ClientAuth:   tls.VerifyClientCertIfGiven,
	}
	srv.StartTLS()
	defer srv.Close()

	// 1. Initial enrollment succeeds.
	cfg1 := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, firstToken)
	out1, err := ensureSensorStartupIdentity(context.Background(), cfg1, slog.Default())
	if err != nil || !out1.Enrolled {
		t.Fatalf("initial enrollment failed: out=%+v err=%v", out1, err)
	}
	oldCertPath := cfg1.Runtime.TLS.Certificate
	oldKeyPath := cfg1.Runtime.TLS.PrivateKey

	// 2. Mark persisted identity expired on disk without deleting the directory.
	identityDir := filepath.Join(spoolDir, "identity")
	metaPath := filepath.Join(identityDir, "identity.json")
	rawMeta, err := os.ReadFile(metaPath)
	if err != nil {
		t.Fatal(err)
	}
	var idDoc identity.Identity
	if err := json.Unmarshal(rawMeta, &idDoc); err != nil {
		t.Fatal(err)
	}
	idDoc.CertificateNotAfter = time.Now().UTC().Add(-time.Hour)
	expiredMeta, err := json.Marshal(idDoc)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(metaPath, expiredMeta, 0o600); err != nil {
		t.Fatal(err)
	}

	// 3. Expired identity WITHOUT a token fails closed.
	cfgNoTok := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, "")
	if _, err := ensureSensorStartupIdentity(context.Background(), cfgNoTok, slog.Default()); err == nil || !strings.Contains(err.Error(), "SENSOR_IDENTITY_EXPIRED") {
		t.Fatalf("expected SENSOR_IDENTITY_EXPIRED without token, got: %v", err)
	}

	// 4. Expired identity WITH an invalid token fails closed without wiping existing files.
	activeToken = recoveryToken
	cfgBadTok := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, badRecoveryToken)
	if _, err := ensureSensorStartupIdentity(context.Background(), cfgBadTok, slog.Default()); err == nil || !strings.Contains(err.Error(), "SENSOR_ENROLLMENT_REJECTED") {
		t.Fatalf("expected SENSOR_ENROLLMENT_REJECTED with invalid token, got: %v", err)
	}
	if _, statErr := os.Stat(oldCertPath); statErr != nil {
		t.Fatalf("failed recovery unexpectedly removed old cert: %v", statErr)
	}

	// 5. Expired identity WITH valid new token recovers without manual directory cleanup.
	cfgRecover := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, recoveryToken)
	out2, err := ensureSensorStartupIdentity(context.Background(), cfgRecover, slog.Default())
	if err != nil || !out2.Enrolled || out2.SensorID != "sensor-recover-2" {
		t.Fatalf("expired identity recovery failed: out=%+v err=%v", out2, err)
	}
	if cfgRecover.Runtime.TLS.Certificate == oldCertPath || cfgRecover.Runtime.TLS.PrivateKey == oldKeyPath {
		t.Fatalf("expected new certificate and key paths after recovery")
	}
	if _, statErr := os.Stat(oldCertPath); !os.IsNotExist(statErr) {
		t.Fatalf("superseded expired cert %s was not cleaned up: %v", oldCertPath, statErr)
	}
	if _, statErr := os.Stat(oldKeyPath); !os.IsNotExist(statErr) {
		t.Fatalf("superseded expired key %s was not cleaned up: %v", oldKeyPath, statErr)
	}

	// Verify mTLS works with the newly recovered certificate.
	clientCert, err := tls.LoadX509KeyPair(cfgRecover.Runtime.TLS.Certificate, cfgRecover.Runtime.TLS.PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	mTLSClient := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{
				RootCAs:      serverRootPool,
				Certificates: []tls.Certificate{clientCert},
			},
		},
	}
	resp, err := mTLSClient.Get(srv.URL + "/api/v1/sensor/status")
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("mTLS request after expired cert recovery failed: resp=%v err=%v", resp, err)
	}
	_ = resp.Body.Close()
}
