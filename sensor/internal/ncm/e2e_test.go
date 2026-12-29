package ncm

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
)

// mtlsCore is a stand-in for Core's two NCM routes. It requires a client certificate, as Core does.
func mtlsCore(t *testing.T, handler http.Handler) coreclient.Config {
	t.Helper()
	newKey := func() *ecdsa.PrivateKey {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return key
	}
	caKey := newKey()
	ca := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test-ca"}, IsCA: true,
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		KeyUsage: x509.KeyUsageCertSign, BasicConstraintsValid: true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, ca, ca, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	issue := func(serial int64, usage x509.ExtKeyUsage) (certPEM, keyPEM []byte) {
		key := newKey()
		leaf := &x509.Certificate{
			SerialNumber: big.NewInt(serial), Subject: pkix.Name{CommonName: "leaf"},
			NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
			ExtKeyUsage: []x509.ExtKeyUsage{usage}, IPAddresses: []net.IP{net.IPv4(127, 0, 0, 1)},
		}
		der, err := x509.CreateCertificate(rand.Reader, leaf, ca, &key.PublicKey, caKey)
		if err != nil {
			t.Fatal(err)
		}
		keyDER, err := x509.MarshalECPrivateKey(key)
		if err != nil {
			t.Fatal(err)
		}
		return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
			pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	}
	caPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
	pool := x509.NewCertPool()
	pool.AppendCertsFromPEM(caPEM)

	serverCert, serverKey := issue(2, x509.ExtKeyUsageServerAuth)
	pair, err := tls.X509KeyPair(serverCert, serverKey)
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewUnstartedServer(handler)
	server.TLS = &tls.Config{
		Certificates: []tls.Certificate{pair}, ClientCAs: pool, ClientAuth: tls.RequireAndVerifyClientCert,
		MinVersion: tls.VersionTLS12,
	}
	server.StartTLS()
	t.Cleanup(server.Close)

	dir := t.TempDir()
	write := func(name string, data []byte) string {
		path := filepath.Join(dir, name)
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		return path
	}
	clientCert, clientKey := issue(3, x509.ExtKeyUsageClientAuth)
	return coreclient.Config{
		BaseURL: server.URL, CAFile: write("ca.pem", caPEM),
		CertificateFile: write("client.pem", clientCert), PrivateKeyFile: write("client.key", clientKey),
		RequestTimeout: 5 * time.Second, MaxResponseBytes: 1 << 20,
	}
}

// From a queued task in Core to the configuration arriving back, over mTLS and SSH.
func TestJobRunsFromCoreThroughSSHAndBack(t *testing.T) {
	device := serve(t, &device{reply: reply{output: goodConfig}})

	var mu sync.Mutex
	claimed := false
	results := make(chan map[string]any, 4)
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/sensor/ncm/tasks", func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		if claimed {
			_ = json.NewEncoder(w).Encode(map[string]any{"has_task": false})
			return
		}
		claimed = true
		// Field names as written by Core's NcmSensorController.
		_ = json.NewEncoder(w).Encode(map[string]any{
			"has_task": true, "job_id": "job-e2e", "entity_id": "entity-e2e", "lease_generation": 1,
			"vendor": device.Vendor, "address": device.Address, "port": device.Port, "username": device.Username,
			"auth_kind": device.AuthKind, "secret_b64": base64.StdEncoding.EncodeToString(device.Secret),
			"host_key_policy": device.HostKeyPolicy, "host_key_sha256": device.HostKeySHA256,
		})
	})
	mux.HandleFunc("/api/v1/sensor/ncm/results", func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		results <- body
		_ = json.NewEncoder(w).Encode(map[string]any{"status": "ACCEPTED"})
	})

	client, err := coreclient.New(mtlsCore(t, mux))
	if err != nil {
		t.Fatal(err)
	}
	var logs bytes.Buffer
	service := NewService(client, 10*time.Millisecond, slog.New(slog.NewJSONHandler(&logs, nil)))
	service.Start(context.Background())
	defer service.Stop()

	var got map[string]any
	select {
	case got = <-results:
	case <-time.After(20 * time.Second):
		t.Fatal("no result reached Core")
	}
	service.Stop()

	content, err := base64.StdEncoding.DecodeString(got["content_b64"].(string))
	if err != nil || string(content) != goodConfig {
		t.Fatalf("content: %q %v", content, err)
	}
	allowed := map[string]bool{"job_id": true, "entity_id": true, "lease_generation": true, "status": true,
		"error_code": true, "host_key_sha256": true, "content_b64": true}
	for field := range got {
		if !allowed[field] {
			t.Fatalf("Core refuses unknown field %q", field)
		}
	}
	if got["status"] != statusSucceeded || got["job_id"] != "job-e2e" || got["host_key_sha256"] != device.HostKeySHA256 {
		t.Fatalf("unexpected result: %v", got["status"])
	}
	if strings.Contains(logs.String(), testPassword) || strings.Contains(logs.String(), "hostname edge") {
		t.Fatalf("secret or configuration in logs: %s", logs.String())
	}
	if len(results) != 0 {
		t.Fatal("more than one result was sent")
	}
}
