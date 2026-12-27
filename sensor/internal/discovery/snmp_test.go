package discovery

import (
	"context"
	"errors"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"testing"
	"time"
)

type resolverFunc func(context.Context, CredentialScope) (ResolvedSNMPCredential, error)

func (f resolverFunc) ResolveSNMP(ctx context.Context, s CredentialScope) (ResolvedSNMPCredential, error) {
	return f(ctx, s)
}

type collectorFunc func(context.Context, protocolsnmp.Request) (protocolsnmp.CollectionResult, error)

func (f collectorFunc) Collect(ctx context.Context, r protocolsnmp.Request) (protocolsnmp.CollectionResult, error) {
	return f(ctx, r)
}

func TestCredentialSNMPIdentityBoundedAndScoped(t *testing.T) {
	task := Task{TenantID: "tenant", RequestID: "request", AssignmentVersion: 4, CredentialProfileRef: "opaque", CorrelationID: "correlation"}
	resolver := resolverFunc(func(_ context.Context, scope CredentialScope) (ResolvedSNMPCredential, error) {
		if scope.TenantID != task.TenantID || scope.SensorID != "sensor" || scope.RequestID != task.RequestID || scope.AssignmentVersion != 4 || scope.ProfileRef != "opaque" || scope.Target != "192.0.2.3" {
			t.Fatalf("incorrect scope: %+v", scope)
		}
		return ResolvedSNMPCredential{Scope: scope, ExpiresAt: time.Now().Add(time.Minute), Version: protocolsnmp.Version2c, Credentials: protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: protocolsnmp.Secret("fixture-only")}}}, nil
	})
	executor := NewExecutor("sensor", 1, nil)
	executor.SetCredentialResolver(resolver)
	executor.credentialSNMP.collector = collectorFunc(func(ctx context.Context, r protocolsnmp.Request) (protocolsnmp.CollectionResult, error) {
		if r.Target != "192.0.2.3" || r.Port != 1161 || r.Operation != protocolsnmp.OperationGet || len(r.OIDs) != 3 || r.Retry.MaxAttempts != 1 || r.Limits.MaxResults != 3 {
			t.Fatalf("unbounded or incorrect request: %v", r)
		}
		if _, ok := ctx.Deadline(); !ok {
			t.Fatal("missing credential deadline")
		}
		descr, oid, name := "switch", "1.3.6.1.4.1.9", "switch-1"
		return protocolsnmp.CollectionResult{Observations: []protocolsnmp.Observation{
			{OID: OIDSysDescr, Status: protocolsnmp.ObservationValue, Quality: protocolsnmp.QualityGood, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueOctets, Bytes: []byte(descr)}},
			{OID: OIDSysObjectID, Status: protocolsnmp.ObservationValue, Quality: protocolsnmp.QualityGood, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueOID, Text: &oid}},
			{OID: OIDSysName, Status: protocolsnmp.ObservationValue, Quality: protocolsnmp.QualityGood, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueOctets, Bytes: []byte(name)}},
		}}, nil
	})
	task.Targets = []Target{{Address: "192.0.2.3"}}
	task.RequestedMethods = []string{"SNMP"}
	task.SNMPPort = 1161
	result := executor.Run(context.Background(), task)
	if len(result.Evidence) != 1 || result.Evidence[0].Status != "SUCCESS" || result.Evidence[0].Attributes["sys_name"] != "switch-1" {
		t.Fatalf("unexpected result: %+v", result)
	}
}

func TestCredentialSNMPRefusesUnauthorizedExpiredOrProhibited(t *testing.T) {
	for _, test := range []string{"mismatched-tenant", "mismatched-sensor", "mismatched-fence", "expired", "denied", "missing-ref", "prohibited", "cancelled"} {
		t.Run(test, func(t *testing.T) {
			task := Task{TenantID: "tenant", RequestID: "request", AssignmentVersion: 1, CredentialProfileRef: "opaque"}
			target := "192.0.2.3"
			if test == "prohibited" {
				target = "127.0.0.1"
			}
			if test == "missing-ref" {
				task.CredentialProfileRef = ""
			}
			resolverCalls := 0
			resolver := resolverFunc(func(_ context.Context, scope CredentialScope) (ResolvedSNMPCredential, error) {
				resolverCalls++
				if test == "denied" {
					return ResolvedSNMPCredential{}, errors.New("fixture-secret-should-not-escape")
				}
				credential := ResolvedSNMPCredential{Scope: scope, ExpiresAt: time.Now().Add(time.Minute)}
				switch test {
				case "mismatched-tenant":
					credential.Scope.TenantID = "other"
				case "mismatched-sensor":
					credential.Scope.SensorID = "other"
				case "mismatched-fence":
					credential.Scope.AssignmentVersion++
				case "expired":
					credential.ExpiresAt = time.Now().Add(-time.Second)
				}
				return credential, nil
			})
			prober := credentialSNMPProber{resolver: resolver, collector: collectorFunc(func(context.Context, protocolsnmp.Request) (protocolsnmp.CollectionResult, error) {
				t.Fatal("unauthorized collector invocation")
				return protocolsnmp.CollectionResult{}, nil
			})}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			if test == "cancelled" {
				cancel()
			}
			attrs, code, err := prober.probe(ctx, task, "sensor", target, 161, time.Second)
			if err == nil || len(attrs) != 0 || code == "" {
				t.Fatal("expected explicit refusal")
			}
			if (test == "prohibited" || test == "missing-ref" || test == "cancelled") && resolverCalls != 0 {
				t.Fatal("secret provider consulted for invalid target/scope")
			}
		})
	}
}
