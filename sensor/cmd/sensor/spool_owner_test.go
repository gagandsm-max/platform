package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/identity"
	"platform/sensor/internal/spool"
	"platform/sensor/internal/supportability"
	"platform/sensor/internal/uploader"
)

type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

// Every queued record type, with the place each producer writes its Sensor ID.
var ownedRecordShapes = []struct {
	class  spool.RecordClass
	kind   string
	format string
}{
	{spool.ClassMetric, "icmp_observation_v1", `{"sensorId":"%s","note":"payload-marker"}`},
	{spool.ClassMetric, "SNMP_OBSERVATION_BATCH", `{"sensorId":"%s"}`},
	{spool.ClassMetric, "synthetic_observation_v1", `{"sensorId":"%s"}`},
	{spool.ClassFlow, "NETFLOW_V5_PACKET", `{"sensorId":"%s"}`},
	{spool.ClassEvent, "SNMP_V2C_TRAP", `{"sensorId":"%s"}`},
	{spool.ClassSyslog, "SYSLOG_EVENT", `{"source":{"sensorId":"%s"}}`},
	{spool.ClassOperational, "SYSLOG_QUARANTINE_UNBOUND", `{"sensorId":"%s"}`},
	{spool.ClassMetric, "no_embedded_id", `{"tenantId":"t","x":"%s"}`},
}

func openOwnedSpool(t *testing.T, dir string, kind spool.SpoolKind, logger *slog.Logger) *spool.DiskSpool {
	t.Helper()
	s, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 65536, Kind: kind, Logger: logger})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s
}

func appendOwned(t *testing.T, s *spool.DiskSpool, class spool.RecordClass, kind, payload string) spool.Record {
	t.Helper()
	r, err := s.Append(spool.AppendRequest{Class: class, Type: kind, Payload: []byte(payload)})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func expireStoredIdentity(t *testing.T, spoolDir string) {
	t.Helper()
	path := filepath.Join(spoolDir, "identity", "identity.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var doc identity.Identity
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	doc.CertificateNotAfter = time.Now().UTC().Add(-time.Hour)
	raw, _ = json.Marshal(doc)
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
}

// The fake Core applies the two rules that stall a re-enrolled Sensor: embedded
// Sensor IDs must match, and each (Sensor, stream) must start at sequence 1.
func TestExpiredIdentityRecoveryWithQueuedRecordsKeepsUploadsMoving(t *testing.T) {
	for _, crashBeforeBind := range []bool{false, true} {
		t.Run(fmt.Sprintf("crash_before_bind=%v", crashBeforeBind), func(t *testing.T) {
			pki := newEnrollmentTestPKI(t)
			dir := t.TempDir()
			spoolDir, agentDir := filepath.Join(dir, "spool"), filepath.Join(dir, "agent")
			caFile := filepath.Join(dir, "ca.crt")
			if err := os.WriteFile(caFile, pki.serverCACertPEM, 0o644); err != nil {
				t.Fatal(err)
			}
			const token = "token-owner-secret-444"
			var mu sync.Mutex
			enrolled, status, accepted := 0, 200, 0
			watermarks := map[string]uint64{}
			var rejected []string
			srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				defer mu.Unlock()
				w.Header().Set("Content-Type", "application/json")
				switch r.URL.Path {
				case sensorEnrollmentPath:
					var req struct {
						CSRPem string `json:"csrPem"`
					}
					_ = json.NewDecoder(r.Body).Decode(&req)
					enrolled++
					id := fmt.Sprintf("sensor-owner-%d", enrolled)
					_ = json.NewEncoder(w).Encode(map[string]string{"sensorId": id, "certificatePem": pki.signCSR(t, req.CSRPem, id), "caBundlePem": string(pki.sensorCACertPEM)})
				case "/api/v1/telemetry":
					var b coreclient.Batch
					_ = json.NewDecoder(r.Body).Decode(&b)
					reject := func(code int, name string) {
						rejected = append(rejected, name)
						w.WriteHeader(code)
						_, _ = fmt.Fprintf(w, `{"code":"%s","message":"core-message-marker"}`, name)
					}
					if status != 200 {
						reject(status, "ERR_TEST_REJECTED")
						return
					}
					caller := r.TLS.PeerCertificates[0].Subject.CommonName
					for _, raw := range b.Records {
						var rec spool.Record
						_ = json.Unmarshal(raw, &rec)
						var claim struct {
							SensorID string `json:"sensorId"`
						}
						_ = json.Unmarshal(rec.Payload, &claim)
						if claim.SensorID != caller {
							reject(403, "ERR_AUTH_IDENTITY_MISMATCH")
							return
						}
					}
					key := caller + "|" + b.BootEpoch
					if b.FirstSequence != watermarks[key]+1 {
						reject(409, "ERR_SEQUENCE_GAP")
						return
					}
					watermarks[key] = b.LastSequence
					accepted += len(b.Records)
					_ = json.NewEncoder(w).Encode(coreclient.UploadAck{Status: "ACCEPTED", SensorIdentity: caller, AcceptedThroughSequence: &b.LastSequence})
				default:
					http.NotFound(w, r)
				}
			}))
			pool := x509.NewCertPool()
			pool.AddCert(pki.sensorCACert)
			srv.TLS = &tls.Config{Certificates: []tls.Certificate{pki.serverCert}, ClientCAs: pool, ClientAuth: tls.VerifyClientCertIfGiven}
			srv.StartTLS()
			defer srv.Close()

			logs := &lockedBuffer{}
			logger := supportability.NewJSONLogger(logs, slog.LevelInfo, "test", supportability.NewServiceInstanceID())
			boot := func() (*config.Config, startupIdentityOutcome) {
				cfg := enrollmentTestConfig(t, srv.URL, caFile, spoolDir, token)
				cfg.AgentSpoolDir = agentDir
				out, err := ensureSensorStartupIdentity(context.Background(), cfg, logger)
				if err != nil || !out.Managed {
					t.Fatalf("startup: %+v %v", out, err)
				}
				return cfg, out
			}
			newUploader := func(cfg *config.Config, s *spool.DiskSpool) *uploader.Uploader {
				client, err := coreclient.New(coreClientConfigFromRuntime(cfg.Runtime, logger))
				if err != nil {
					t.Fatal(err)
				}
				uc := uploaderConfigFromRuntime(cfg.Runtime, s.StreamID())
				uc.Logger, uc.MaxAttempts = logger, 1
				up, err := uploader.New(uc, s, client)
				if err != nil {
					t.Fatal(err)
				}
				return up
			}
			icmp := func(id string) string { return fmt.Sprintf(`{"sensorId":"%s"}`, id) }

			cfg1, out1 := boot()
			s1 := openOwnedSpool(t, spoolDir, spool.KindTelemetry, logger)
			a1 := openOwnedSpool(t, agentDir, spool.KindAgentIngress, logger)
			for _, s := range []*spool.DiskSpool{s1, a1} {
				if err := bindSpoolOwner(s, out1); err != nil {
					t.Fatal(err)
				}
			}
			appendOwned(t, s1, spool.ClassMetric, "icmp_observation_v1", icmp(out1.SensorID))
			if ok, err := newUploader(cfg1, s1).RunOnce(context.Background()); !ok || err != nil {
				t.Fatalf("first upload: %v", err)
			}
			for _, shape := range ownedRecordShapes {
				appendOwned(t, s1, shape.class, shape.kind, fmt.Sprintf(shape.format, out1.SensorID))
			}
			mu.Lock()
			status = 503
			mu.Unlock()
			if _, err := newUploader(cfg1, s1).RunOnce(context.Background()); err == nil {
				t.Fatal("expected the batch to stay queued")
			}
			appendOwned(t, a1, spool.ClassOperational, "agent.delivery.batch", icmp(out1.SensorID))
			if err := os.MkdirAll(filepath.Join(agentDir, "stream-state"), 0o750); err != nil {
				t.Fatal(err)
			}
			oldStream := s1.StreamID()
			_ = s1.Close()
			_ = a1.Close()
			// A spool written before ownership was recorded must work too.
			for _, d := range []string{spoolDir, agentDir} {
				if err := os.Remove(filepath.Join(d, "spool-owner.json")); err != nil {
					t.Fatal(err)
				}
			}

			expireStoredIdentity(t, spoolDir)
			cfg2, out2 := boot()
			if crashBeforeBind {
				applyStartupEnv(t, srv.URL, caFile, spoolDir)
				var err error
				if cfg2, err = loadStartupConfig(); err != nil {
					t.Fatal(err)
				}
				if out2, err = ensureSensorStartupIdentity(context.Background(), cfg2, logger); err != nil || !out2.Managed {
					t.Fatalf("restart: %+v %v", out2, err)
				}
			}
			s2 := openOwnedSpool(t, spoolDir, spool.KindTelemetry, logger)
			a2 := openOwnedSpool(t, agentDir, spool.KindAgentIngress, logger)
			for _, s := range []*spool.DiskSpool{s2, a2} {
				if err := bindSpoolOwner(s, out2); err != nil {
					t.Fatal(err)
				}
				if st, _ := s.Stats(); st.RecordCount != 0 || st.NextSequence != 1 {
					t.Fatalf("old records remain: %+v", st)
				}
			}
			kept, _ := filepath.Glob(filepath.Join(spoolDir, "quarantine", "superseded-"+oldStream, "record-*.json"))
			if len(kept) != len(ownedRecordShapes) {
				t.Fatalf("quarantined %d records", len(kept))
			}
			if _, err := os.Stat(filepath.Join(agentDir, "stream-state")); !os.IsNotExist(err) {
				t.Fatal("agent stream state was not retired")
			}

			mu.Lock()
			status, rejected, accepted = 200, nil, 0
			mu.Unlock()
			for i := 0; i < 3; i++ {
				appendOwned(t, s2, spool.ClassMetric, "icmp_observation_v1", icmp(out2.SensorID))
			}
			if ok, err := newUploader(cfg2, s2).RunOnce(context.Background()); !ok || err != nil {
				t.Fatalf("upload after recovery: %v %v", err, rejected)
			}
			if accepted != 3 || len(rejected) != 0 {
				t.Fatalf("accepted=%d rejected=%v", accepted, rejected)
			}

			// A permanent rejection under the current identity is logged with codes only.
			mu.Lock()
			status = 403
			mu.Unlock()
			appendOwned(t, s2, spool.ClassMetric, "icmp_observation_v1", icmp(out2.SensorID))
			up := newUploader(cfg2, s2)
			if err := up.Start(context.Background()); err != nil {
				t.Fatal(err)
			}
			for i := 0; i < 100 && !strings.Contains(logs.String(), "ERR_TEST_REJECTED"); i++ {
				time.Sleep(50 * time.Millisecond)
			}
			_ = up.Shutdown(context.Background())

			out := logs.String()
			for _, want := range []string{"SPOOL_OWNER_SUPERSEDED", `"quarantined_records":8`, "quarantined_not_uploaded", "sensor-owner-1", "ERR_TEST_REJECTED", `"http_status":403`, "CORECLIENT_AUTHORIZATION"} {
				if !strings.Contains(out, want) {
					t.Errorf("log lacks %s: %s", want, out)
				}
			}
			for _, leak := range []string{token, "PRIVATE KEY", "payload-marker", "core-message-marker"} {
				if strings.Contains(out, leak) {
					t.Errorf("log leaked %s", leak)
				}
			}
		})
	}
}

func TestStaticIdentityLeavesSpoolUnbound(t *testing.T) {
	dir := t.TempDir()
	s := openOwnedSpool(t, dir, spool.KindTelemetry, nil)
	appendOwned(t, s, spool.ClassMetric, "icmp_observation_v1", `{"sensorId":"other"}`)
	if err := bindSpoolOwner(s, startupIdentityOutcome{SensorID: "static"}); err != nil {
		t.Fatal(err)
	}
	if st, _ := s.Stats(); st.RecordCount != 1 {
		t.Fatal("static identity spool changed")
	}
}
