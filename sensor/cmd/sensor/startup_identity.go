package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/identity"
	"platform/sensor/internal/spool"
)

const sensorEnrollmentPath = "/api/v1/sensor/enrollment"

type startupIdentityOutcome struct {
	Enrolled bool
	// Managed is true when the identity comes from the enrollment store.
	Managed         bool
	ReusedPersisted bool
	SensorID        string
	CertExpiresAt   time.Time
}

// loadStartupConfig loads Sensor configuration and supports restarts after enrollment
// even if an operator removes the single-use bootstrap token from environment.
func loadStartupConfig() (*config.Config, error) {
	cfg, err := config.LoadConfig()
	if err == nil {
		return cfg, nil
	}
	if !strings.Contains(err.Error(), "SENSOR_CONFIG_IDENTITY_REQUIRED") {
		return nil, err
	}

	// Only fall back to persisted identity when no static/bootstrap identity was supplied.
	if strings.TrimSpace(os.Getenv("PLATFORM_SENSOR_ID")) != "" ||
		strings.TrimSpace(os.Getenv("PLATFORM_SENSOR_TLS_CERT_FILE")) != "" ||
		strings.TrimSpace(os.Getenv("PLATFORM_SENSOR_TLS_KEY_FILE")) != "" ||
		os.Getenv("PLATFORM_SENSOR_BOOTSTRAP_TOKEN") != "" {
		return nil, err
	}

	identityDir, dirErr := config.ResolveIdentityDir(os.Getenv("SENSOR_IDENTITY_DIR"), os.Getenv("PLATFORM_SENSOR_SPOOL_PATH"))
	if dirErr != nil {
		return nil, err
	}
	store, storeErr := identity.NewStore(identityDir)
	if storeErr != nil {
		return nil, fmt.Errorf("SENSOR_IDENTITY_LOAD_FAILED: %w", storeErr)
	}
	loaded, loadErr := store.Load()
	if loadErr != nil {
		if errors.Is(loadErr, os.ErrNotExist) {
			return nil, err
		}
		return nil, fmt.Errorf("SENSOR_IDENTITY_LOAD_FAILED: %w", loadErr)
	}
	if status := store.Status(loaded, 0); status.State == identity.CertificateExpired {
		return nil, fmt.Errorf("SENSOR_IDENTITY_EXPIRED: persisted Sensor certificate is expired")
	}
	certPath, keyPath, _, pathErr := store.Paths(loaded)
	if pathErr != nil {
		return nil, fmt.Errorf("SENSOR_IDENTITY_LOAD_FAILED: %w", pathErr)
	}

	values := make(map[string]string)
	for _, entry := range os.Environ() {
		key, value, ok := strings.Cut(entry, "=")
		if !ok || !strings.HasPrefix(key, "PLATFORM_SENSOR_") {
			continue
		}
		values[key] = value
	}
	values["PLATFORM_SENSOR_ID"] = loaded.SensorID
	values["PLATFORM_SENSOR_TLS_CERT_FILE"] = certPath
	values["PLATFORM_SENSOR_TLS_KEY_FILE"] = keyPath

	rt, rtErr := config.LoadMap(values)
	if rtErr != nil {
		return nil, rtErr
	}
	loadedCfg, cfgErr := config.LoadConfigWithRuntime(rt)
	if cfgErr != nil {
		return nil, cfgErr
	}
	loadedCfg.PersistedIdentity = true
	return loadedCfg, nil
}

// ensureSensorStartupIdentity ensures operational mTLS identity exists before Core client init.
// When no static cert/key is configured: reuses a valid persisted identity if present, or
// generates a local key and enrolls once over verified HTTPS using the single-use authority.
func ensureSensorStartupIdentity(
	ctx context.Context,
	cfg *config.Config,
	logger *slog.Logger,
) (startupIdentityOutcome, error) {
	if cfg == nil {
		return startupIdentityOutcome{}, fmt.Errorf("SENSOR_CONFIG_INVALID: config is required")
	}
	rt := &cfg.Runtime
	if rt.SensorID != "" && rt.TLS.Certificate != "" && rt.TLS.PrivateKey != "" {
		if rt.BootstrapToken.Value() != "" {
			return startupIdentityOutcome{}, fmt.Errorf("SENSOR_CONFIG_IDENTITY_CONFLICT: bootstrap token and operational identity cannot coexist")
		}
		return startupIdentityOutcome{SensorID: rt.SensorID, Managed: cfg.PersistedIdentity}, nil
	}

	identityDir, err := config.ResolveIdentityDir(cfg.IdentityDir, rt.SpoolPath)
	if err != nil {
		return startupIdentityOutcome{}, err
	}
	store, err := identity.NewStore(identityDir)
	if err != nil {
		return startupIdentityOutcome{}, fmt.Errorf("SENSOR_IDENTITY_STORE_INVALID: %w", err)
	}

	var previousExpired *identity.Identity
	loaded, loadErr := store.Load()
	if loadErr == nil {
		if status := store.Status(loaded, 0); status.State == identity.CertificateExpired {
			if rt.BootstrapToken.Value() == "" {
				return startupIdentityOutcome{}, fmt.Errorf("SENSOR_IDENTITY_EXPIRED: persisted Sensor certificate is expired")
			}
			expiredCopy := loaded
			previousExpired = &expiredCopy
			if logger != nil {
				logger.Warn("Persisted Sensor certificate is expired; re-enrolling with bootstrap token",
					"sensor_id", loaded.SensorID,
					"safe_context", map[string]any{
						"cert_not_after": loaded.CertificateNotAfter.UTC().Format(time.RFC3339),
					})
			}
		} else {
			certPath, keyPath, _, pathErr := store.Paths(loaded)
			if pathErr != nil {
				return startupIdentityOutcome{}, fmt.Errorf("SENSOR_IDENTITY_LOAD_FAILED: %w", pathErr)
			}
			rt.SensorID = loaded.SensorID
			rt.TLS.Certificate = certPath
			rt.TLS.PrivateKey = keyPath
			rt.BootstrapToken = ""
			if logger != nil {
				logger.Info("Sensor reusing persisted enrollment identity",
					"sensor_id", loaded.SensorID,
					"safe_context", map[string]any{
						"cert_not_after": loaded.CertificateNotAfter.UTC().Format(time.RFC3339),
					})
			}
			return startupIdentityOutcome{
				ReusedPersisted: true,
				Managed:         true,
				SensorID:        loaded.SensorID,
				CertExpiresAt:   loaded.CertificateNotAfter,
			}, nil
		}
	} else if !errors.Is(loadErr, os.ErrNotExist) {
		return startupIdentityOutcome{}, fmt.Errorf("SENSOR_IDENTITY_LOAD_FAILED: %w", loadErr)
	}

	rawToken := []byte(rt.BootstrapToken.Value())
	rt.BootstrapToken = ""
	if len(rawToken) == 0 {
		return startupIdentityOutcome{}, fmt.Errorf("SENSOR_IDENTITY_TOKEN_REQUIRED: bootstrap token is required when no local identity exists")
	}
	token, tokErr := identity.NewBootstrapToken(rawToken)
	identity.ZeroBytes(rawToken)
	if tokErr != nil {
		return startupIdentityOutcome{}, tokErr
	}

	endpointURL := strings.TrimRight(rt.CoreEndpoint, "/") + sensorEnrollmentPath
	transport, err := identity.NewHTTPEnrollmentTransport(
		endpointURL,
		rt.TLS.CA,
		rt.Transport.RequestTimeout,
		rt.Transport.MaxResponseBytes,
	)
	if err != nil {
		return startupIdentityOutcome{}, err
	}

	if ctx == nil {
		ctx = context.Background()
	}
	enrollCtx, cancel := context.WithTimeout(ctx, rt.Transport.RequestTimeout)
	defer cancel()

	// Note who wrote any existing spool before a new identity can be stored.
	previousID := ""
	if previousExpired != nil {
		previousID = previousExpired.SensorID
	}
	for _, dir := range []string{rt.SpoolPath, cfg.AgentSpoolDir} {
		if !filepath.IsAbs(strings.TrimSpace(dir)) {
			continue
		}
		if err := spool.RecordOwnerIfUnset(dir, previousID); err != nil {
			return startupIdentityOutcome{}, fmt.Errorf("SENSOR_SPOOL_OWNER_FAILED: %w", err)
		}
	}

	enrolled, err := store.Enroll(enrollCtx, transport, token, identity.EnrollmentRequest{
		Role:   string(rt.Role),
		SiteID: rt.SiteID,
		PoolID: rt.PoolID,
	})
	if err != nil {
		return startupIdentityOutcome{}, fmt.Errorf("SENSOR_ENROLLMENT_STARTUP_FAILED: %w", err)
	}
	certPath, keyPath, _, pathErr := store.Paths(enrolled)
	if pathErr != nil {
		return startupIdentityOutcome{}, fmt.Errorf("SENSOR_IDENTITY_LOAD_FAILED: %w", pathErr)
	}
	if previousExpired != nil {
		removeSupersededIdentityFiles(identityDir, *previousExpired, enrolled)
	}

	rt.SensorID = enrolled.SensorID
	rt.TLS.Certificate = certPath
	rt.TLS.PrivateKey = keyPath
	rt.BootstrapToken = ""
	if logger != nil {
		logger.Info("Sensor enrolled with bootstrap authority",
			"sensor_id", enrolled.SensorID,
			"safe_context", map[string]any{
				"role":           string(rt.Role),
				"cert_not_after": enrolled.CertificateNotAfter.UTC().Format(time.RFC3339),
			})
	}
	return startupIdentityOutcome{
		Enrolled:      true,
		Managed:       true,
		SensorID:      enrolled.SensorID,
		CertExpiresAt: enrolled.CertificateNotAfter,
	}, nil
}

func removeSupersededIdentityFiles(identityDir string, oldID, newID identity.Identity) {
	keep := map[string]struct{}{
		newID.CertificateFile: {},
		newID.PrivateKeyFile:  {},
		newID.CAFile:          {},
	}
	for _, candidate := range []string{oldID.CertificateFile, oldID.PrivateKeyFile, oldID.CAFile} {
		trimmed := filepath.Base(strings.TrimSpace(candidate))
		if trimmed == "" || trimmed == "." || trimmed == ".." {
			continue
		}
		if _, isKept := keep[trimmed]; isKept {
			continue
		}
		_ = os.Remove(filepath.Join(identityDir, trimmed))
	}
}

func safeStartupErrorFields(err error) (errorCode string, reasonClass string) {
	if err == nil {
		return "", ""
	}
	msg := err.Error()
	code := "SENSOR_STARTUP_IDENTITY_FAILED"
	if prefix, _, ok := strings.Cut(msg, ":"); ok {
		trimmed := strings.TrimSpace(prefix)
		if strings.HasPrefix(trimmed, "SENSOR_") {
			code = trimmed
		}
	}
	switch {
	case strings.Contains(msg, "SENSOR_ENROLLMENT_REJECTED"):
		return "SENSOR_ENROLLMENT_REJECTED", "enrollment_rejected"
	case strings.Contains(msg, "SENSOR_ENROLLMENT_RESPONSE_TOO_LARGE"):
		return "SENSOR_ENROLLMENT_RESPONSE_TOO_LARGE", "enrollment_response_too_large"
	case strings.Contains(msg, "SENSOR_ENROLLMENT_"):
		return "SENSOR_ENROLLMENT_FAILED", "enrollment_request_failed"
	case strings.Contains(msg, "SENSOR_SPOOL_OWNER_FAILED"):
		return "SENSOR_SPOOL_OWNER_FAILED", "spool_owner_failed"
	case strings.Contains(msg, "SENSOR_IDENTITY_EXPIRED"):
		return "SENSOR_IDENTITY_EXPIRED", "certificate_expired"
	case strings.Contains(msg, "SENSOR_IDENTITY_LOAD_FAILED") || strings.Contains(msg, "SENSOR_IDENTITY_"):
		return code, "persisted_identity_invalid"
	default:
		return code, "startup_identity_failed"
	}
}
