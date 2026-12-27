package discovery

import (
	"context"
	"errors"
	"strings"
	"time"
	"unicode/utf8"

	protocolsnmp "platform/sensor/internal/protocol/snmp"
)

// CredentialScope binds an opaque reference to one Core-assigned discovery operation.
// Implementations must authorize this complete scope before exposing short-lived secrets.
type CredentialScope struct {
	TenantID          string
	SensorID          string
	RequestID         string
	AssignmentVersion uint64
	ProfileRef        string
	Target            string
}

type ResolvedSNMPCredential struct {
	Scope       CredentialScope
	ExpiresAt   time.Time
	Version     protocolsnmp.Version
	Credentials protocolsnmp.Credentials
}

type SNMPCredentialResolver interface {
	ResolveSNMP(context.Context, CredentialScope) (ResolvedSNMPCredential, error)
}

type identityCollector interface {
	Collect(context.Context, protocolsnmp.Request) (protocolsnmp.CollectionResult, error)
}

type credentialSNMPProber struct {
	resolver  SNMPCredentialResolver
	collector identityCollector
}

// SetCredentialResolver configures the authorized secret provider. No secrets are
// added to Task, scheduler payloads, result evidence, logs or fallback defaults.
func (e *Executor) SetCredentialResolver(resolver SNMPCredentialResolver) {
	if resolver == nil {
		e.credentialSNMP = nil
		return
	}
	e.credentialSNMP = &credentialSNMPProber{resolver: resolver, collector: protocolsnmp.NewCollector(nil)}
}

func (p *credentialSNMPProber) probe(ctx context.Context, task Task, sensorID, target string, port int, timeout time.Duration) (map[string]any, string, error) {
	scope := CredentialScope{TenantID: task.TenantID, SensorID: sensorID, RequestID: task.RequestID, AssignmentVersion: task.AssignmentVersion, ProfileRef: task.CredentialProfileRef, Target: target}
	if scope.TenantID == "" || scope.SensorID == "" || scope.RequestID == "" || scope.AssignmentVersion == 0 || scope.ProfileRef == "" {
		return nil, "SNMP_CREDENTIAL_SCOPE_INVALID", errors.New("credential scope is incomplete")
	}
	if err := ctx.Err(); err != nil {
		return nil, "SNMP_CANCELLED", err
	}
	ip, code, err := resolveSafeTarget(ctx, target)
	if err != nil {
		return nil, code, err
	}
	credential, err := p.resolver.ResolveSNMP(ctx, scope)
	if err != nil {
		return nil, "SNMP_CREDENTIAL_UNAVAILABLE", errors.New("credential resolution refused")
	}
	if credential.Scope != scope || !credential.ExpiresAt.After(time.Now()) {
		return nil, "SNMP_CREDENTIAL_SCOPE_INVALID", errors.New("credential scope or lifetime is invalid")
	}
	// The credential validity bounds the entire network operation, including retries.
	operationCtx, cancel := context.WithDeadline(ctx, credential.ExpiresAt)
	defer cancel()
	request := protocolsnmp.Request{
		Target: ip.String(), Port: port, Version: credential.Version, Credentials: credential.Credentials,
		OIDs: []string{OIDSysDescr, OIDSysObjectID, OIDSysName}, Operation: protocolsnmp.OperationGet,
		Timeout: timeout, ExecutionTimeout: timeout, Retry: protocolsnmp.RetryPolicy{MaxAttempts: 1},
		Limits:        protocolsnmp.Limits{MaxOIDs: 3, MaxWalkEntries: 3, MaxBulkRepetitions: 1, MaxResults: 3, MaxResultBytes: 16 * 1024},
		CorrelationID: task.CorrelationID,
	}
	// Validate even when using the fixture collector seam.
	if err := protocolsnmp.ValidateRequest(request); err != nil {
		return nil, "SNMP_CREDENTIAL_INVALID", errors.New("resolved SNMP configuration is invalid")
	}
	result, err := p.collector.Collect(operationCtx, request)
	if err != nil {
		code := string(protocolsnmp.ErrorCodeOf(err))
		if code == "" {
			code = "SNMP_COLLECTION_FAILED"
		}
		return nil, code, errors.New("SNMP identity collection failed")
	}
	attrs := map[string]any{}
	for _, observation := range result.Observations {
		if observation.Status != protocolsnmp.ObservationValue || observation.Quality != protocolsnmp.QualityGood {
			continue
		}
		var text string
		switch observation.Value.Kind {
		case protocolsnmp.ValueOctets:
			text = string(observation.Value.Bytes)
		case protocolsnmp.ValueOID:
			if observation.Value.Text != nil {
				text = *observation.Value.Text
			}
		default:
			continue
		}
		if len(text) == 0 || len(text) > 4096 || !utf8.ValidString(text) {
			continue
		}
		switch strings.TrimPrefix(observation.OID, ".") {
		case OIDSysDescr:
			attrs["sys_descr"] = text
		case OIDSysObjectID:
			attrs["sys_object_id"] = text
		case OIDSysName:
			attrs["sys_name"] = text
		}
	}
	if len(attrs) == 0 {
		return nil, "SNMP_NO_IDENTITY", errors.New("no usable identity values")
	}
	return attrs, "SNMP_GET_RESPONSE", nil
}
