package discovery

import (
	"context"
	"platform/sensor/internal/coreclient"
	"testing"
	"time"
)

type credentialClient struct {
	response coreclient.DiscoveryCredential
	calls    int
}

func (c *credentialClient) ResolveDiscoveryCredential(ctx context.Context, request string, version uint64, target string) (coreclient.DiscoveryCredential, error) {
	c.calls++
	return c.response, nil
}
func TestCoreCredentialResolverExactScopeAndExpiry(t *testing.T) {
	scope := CredentialScope{TenantID: "tenant", SensorID: "sensor", RequestID: "request", AssignmentVersion: 3, ProfileRef: "profile", Target: "192.0.2.1"}
	good := coreclient.DiscoveryCredential{TenantID: scope.TenantID, SensorID: scope.SensorID, RequestID: scope.RequestID, AssignmentVersion: 3, ProfileRef: scope.ProfileRef, Target: scope.Target, ExpiresAt: time.Now().Add(time.Minute), Material: coreclient.SNMPCredentialMaterial{Version: "2c", Community: "synthetic-only", LegacyAcknowledged: true}}
	for _, field := range []string{"valid", "tenant", "sensor", "request", "version", "profile", "target", "expiry", "legacy"} {
		t.Run(field, func(t *testing.T) {
			c := &credentialClient{response: good}
			switch field {
			case "tenant":
				c.response.TenantID = "foreign"
			case "sensor":
				c.response.SensorID = "foreign"
			case "request":
				c.response.RequestID = "foreign"
			case "version":
				c.response.AssignmentVersion++
			case "profile":
				c.response.ProfileRef = "foreign"
			case "target":
				c.response.Target = "192.0.2.2"
			case "expiry":
				c.response.ExpiresAt = time.Now().Add(-time.Second)
			case "legacy":
				c.response.Material.LegacyAcknowledged = false
			}
			out, err := NewCoreCredentialResolver(c).ResolveSNMP(context.Background(), scope)
			if field == "valid" {
				if err != nil || out.Scope != scope || out.Credentials.Community == nil {
					t.Fatalf("valid scope refused: %v", err)
				}
			} else if err == nil {
				t.Fatal("invalid scope accepted")
			}
		})
	}
}
