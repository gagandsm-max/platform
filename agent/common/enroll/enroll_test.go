package enroll

import (
	"context"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// testCore signs whatever request it receives with a throwaway CA.
func testCore(t *testing.T, status int) (*httptest.Server, string) {
	t.Helper()
	var server *httptest.Server
	server = httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if status != http.StatusOK {
			w.WriteHeader(status)
			_, _ = w.Write([]byte(`{"code":"AGENT_ENROLLMENT_REJECTED","message":"Enrollment was rejected"}`))
			return
		}
		var body map[string]string
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil || r.URL.Path != "/api/v1/agent/enrollment" {
			t.Errorf("unexpected request %s %v", r.URL.Path, err)
		}
		block, _ := pem.Decode([]byte(body["csrPem"]))
		csr, err := x509.ParseCertificateRequest(block.Bytes)
		if err != nil || csr.CheckSignature() != nil || len(csr.Subject.Names) != 0 {
			t.Errorf("unacceptable request: %v", err)
		}
		template := &x509.Certificate{SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "agent-1"},
			NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour)}
		signerKey := server.TLS.Certificates[0].PrivateKey
		parent, _ := x509.ParseCertificate(server.TLS.Certificates[0].Certificate[0])
		der, err := x509.CreateCertificate(rand.Reader, template, parent, csr.PublicKey, signerKey)
		if err != nil {
			t.Error(err)
		}
		_ = json.NewEncoder(w).Encode(map[string]string{"agentId": "agent-1", "tenantId": "tenant-1",
			"sensorUrl":      "https://sensor.test:8443",
			"certificatePem": string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))})
	}))
	t.Cleanup(server.Close)
	ca := filepath.Join(t.TempDir(), "ca.crt")
	if err := os.WriteFile(ca, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE",
		Bytes: server.Certificate().Raw}), 0o644); err != nil {
		t.Fatal(err)
	}
	return server, ca
}

func options(t *testing.T, url, ca string) Options {
	dir := t.TempDir()
	return Options{CoreURL: url, CAFile: ca, Token: "one-time\n", HostName: "web-01",
		CredDir: filepath.Join(dir, "agent"), EnvFile: filepath.Join(dir, "agent.env"),
		StateDir: filepath.Join(dir, "state"), OwnerUID: -1, OwnerGID: -1}
}

func TestRunWritesPrivateCredentialsAndKeepsOperatorSettings(t *testing.T) {
	server, ca := testCore(t, http.StatusOK)
	opts := options(t, server.URL, ca)
	if err := os.WriteFile(opts.EnvFile, []byte("PLATFORM_LOG_LEVEL=DEBUG\nPLATFORM_AGENT_ID=\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ { // the second run is a renewal
		if _, err := Run(context.Background(), opts); err != nil {
			t.Fatal(err)
		}
	}
	for path, mode := range map[string]os.FileMode{
		filepath.Join(opts.CredDir, "agent.key"): 0o600, opts.EnvFile: 0o600} {
		info, err := os.Stat(path)
		if err != nil || info.Mode().Perm() != mode {
			t.Fatalf("%s: %v", path, err)
		}
	}
	env, _ := os.ReadFile(opts.EnvFile)
	for _, want := range []string{"PLATFORM_LOG_LEVEL=DEBUG\n", "PLATFORM_AGENT_ID=agent-1\n",
		"PLATFORM_AGENT_SENSOR_URL=https://sensor.test:8443\n"} {
		if strings.Count(string(env), want) != 1 {
			t.Fatalf("env is missing or repeats %q: %s", want, env)
		}
	}
}

func TestRunRefusalWritesNothing(t *testing.T) {
	server, ca := testCore(t, http.StatusForbidden)
	opts := options(t, server.URL, ca)
	_, err := Run(context.Background(), opts)
	if err == nil || !strings.Contains(err.Error(), "AGENT_ENROLLMENT_REJECTED") {
		t.Fatalf("unexpected: %v", err)
	}
	if _, err := os.Stat(opts.EnvFile); !os.IsNotExist(err) {
		t.Fatal("env written after refusal")
	}
}

func TestRunRefusesUnsafeInput(t *testing.T) {
	server, ca := testCore(t, http.StatusOK)
	for _, url := range []string{"http://host:9443", "https://user@host", "https://host/path"} {
		if _, err := Run(context.Background(), options(t, url, ca)); err == nil {
			t.Fatalf("%s accepted", url)
		}
	}
	bad := options(t, server.URL, ca)
	bad.Token = "  "
	if _, err := Run(context.Background(), bad); err == nil {
		t.Fatal("empty token accepted")
	}
}
