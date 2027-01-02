// Package enroll registers this host with Core using a one-time authority. The private key is
// generated here and never leaves the host.
package enroll

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"platform/agent/common/identity"
)

// Options says where to enroll and where to write the result.
type Options struct {
	CoreURL   string // https origin of Core's Sensor/Agent port
	CAFile    string // install CA certificate, obtained from the administrator
	Token     string
	HostName  string
	OSName    string
	OSVersion string
	CredDir   string // receives agent.key, agent.crt and ca.crt
	EnvFile   string
	StateDir  string
	// OwnerUID and OwnerGID own the credential files; -1 leaves the current owner.
	OwnerUID int
	OwnerGID int
}

// Result is what Core assigned.
type Result struct {
	AgentID   string `json:"agentId"`
	TenantID  string `json:"tenantId"`
	EntityID  string `json:"entityId"`
	SensorURL string `json:"sensorUrl"`

	CertificatePEM string `json:"certificatePem"`
}

const maxResponseBytes = 64 * 1024

// Run enrolls (or, with a renewal authority, replaces the certificate of) this host.
func Run(ctx context.Context, opts Options) (Result, error) {
	var result Result
	origin, err := url.Parse(strings.TrimSpace(opts.CoreURL))
	if err != nil || origin.Scheme != "https" || origin.Host == "" || origin.User != nil ||
		(origin.Path != "" && origin.Path != "/") || origin.RawQuery != "" {
		return result, errors.New("core URL must be an https origin such as https://host:9443")
	}
	if strings.TrimSpace(opts.Token) == "" {
		return result, errors.New("enrollment token is empty")
	}
	caPEM, err := os.ReadFile(opts.CAFile)
	if err != nil {
		return result, fmt.Errorf("read CA certificate: %w", err)
	}
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(caPEM) {
		return result, errors.New("CA file holds no certificate")
	}
	// Check the destinations before the single-use token is spent.
	for _, dir := range []string{opts.CredDir, filepath.Dir(opts.EnvFile)} {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return result, fmt.Errorf("create %s: %w", dir, err)
		}
		probe, err := os.CreateTemp(dir, ".enroll-*")
		if err != nil {
			return result, fmt.Errorf("cannot write to %s: %w", dir, err)
		}
		probe.Close()
		os.Remove(probe.Name())
	}

	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return result, err
	}
	csr, err := x509.CreateCertificateRequest(rand.Reader,
		&x509.CertificateRequest{SignatureAlgorithm: x509.ECDSAWithSHA256}, key)
	if err != nil {
		return result, err
	}
	body, err := json.Marshal(map[string]string{
		"token":     strings.TrimSpace(opts.Token),
		"csrPem":    string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE REQUEST", Bytes: csr})),
		"hostId":    identity.HostID(opts.StateDir),
		"hostName":  opts.HostName,
		"osName":    opts.OSName,
		"osVersion": opts.OSVersion,
	})
	if err != nil {
		return result, err
	}
	client := &http.Client{
		Timeout:       30 * time.Second,
		Transport:     &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost,
		"https://"+origin.Host+"/api/v1/agent/enrollment", bytes.NewReader(body))
	if err != nil {
		return result, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return result, fmt.Errorf("enrollment request: %w", err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
	if err != nil {
		return result, err
	}
	if resp.StatusCode != http.StatusOK {
		var refusal struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		}
		_ = json.Unmarshal(data, &refusal)
		return result, fmt.Errorf("enrollment refused (HTTP %d) %s %s", resp.StatusCode, refusal.Code, refusal.Message)
	}
	if err := json.Unmarshal(data, &result); err != nil {
		return result, errors.New("enrollment response is not valid JSON")
	}
	for _, value := range []string{result.AgentID, result.TenantID, result.SensorURL} {
		if value == "" || strings.ContainsAny(value, "\r\n\"'\\ ") {
			return result, errors.New("enrollment response holds an unusable value")
		}
	}

	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return result, err
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	if _, err := tls.X509KeyPair([]byte(result.CertificatePEM), keyPEM); err != nil {
		return result, errors.New("issued certificate does not match the generated key")
	}
	keyFile := filepath.Join(opts.CredDir, "agent.key")
	certFile := filepath.Join(opts.CredDir, "agent.crt")
	caFile := filepath.Join(opts.CredDir, "ca.crt")
	for _, f := range []struct {
		path string
		data []byte
		mode os.FileMode
	}{
		{keyFile, keyPEM, 0o600},
		{certFile, []byte(result.CertificatePEM), 0o644},
		{caFile, caPEM, 0o644},
	} {
		if err := replaceFile(f.path, f.data, f.mode, opts.OwnerUID, opts.OwnerGID); err != nil {
			return result, fmt.Errorf("write %s: %w", f.path, err)
		}
	}
	env, err := mergeEnv(opts.EnvFile, [][2]string{
		{"PLATFORM_AGENT_TENANT_ID", result.TenantID},
		{"PLATFORM_AGENT_ID", result.AgentID},
		{"PLATFORM_AGENT_SENSOR_URL", result.SensorURL},
		{"PLATFORM_AGENT_CA_FILE", caFile},
		{"PLATFORM_AGENT_CERT_FILE", certFile},
		{"PLATFORM_AGENT_KEY_FILE", keyFile},
		{"PLATFORM_AGENT_STATE_DIR", opts.StateDir},
	})
	if err != nil {
		return result, err
	}
	if err := replaceFile(opts.EnvFile, env, 0o600, -1, -1); err != nil {
		return result, fmt.Errorf("write %s: %w", opts.EnvFile, err)
	}
	return result, nil
}

// mergeEnv sets the given keys and keeps every other line the operator added.
func mergeEnv(path string, values [][2]string) ([]byte, error) {
	existing, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("read %s: %w", path, err)
	}
	set := make(map[string]bool, len(values))
	for _, v := range values {
		set[v[0]] = true
	}
	var out strings.Builder
	for _, line := range strings.Split(strings.TrimRight(string(existing), "\n"), "\n") {
		name, _, _ := strings.Cut(strings.TrimSpace(line), "=")
		if line == "" || set[name] {
			continue
		}
		out.WriteString(line + "\n")
	}
	for _, v := range values {
		out.WriteString(v[0] + "=" + v[1] + "\n")
	}
	return []byte(out.String()), nil
}

func replaceFile(path string, data []byte, mode os.FileMode, uid, gid int) error {
	tmp, err := os.CreateTemp(filepath.Dir(path), ".enroll-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(data)
	if err == nil {
		err = tmp.Chmod(mode)
	}
	if err == nil && uid >= 0 {
		err = tmp.Chown(uid, gid)
	}
	if err == nil {
		err = tmp.Sync()
	}
	if closeErr := tmp.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}
