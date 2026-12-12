package coreclient

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"time"
)

// SNMPCredentialMaterial exists only in the authenticated in-memory resolution response.
type SNMPCredentialMaterial struct {
	Version            string `json:"version"`
	Community          string `json:"community"`
	Username           string `json:"username"`
	SecurityLevel      string `json:"securityLevel"`
	AuthProtocol       string `json:"authProtocol"`
	AuthSecret         string `json:"authSecret"`
	PrivacyProtocol    string `json:"privacyProtocol"`
	PrivacySecret      string `json:"privacySecret"`
	ContextName        string `json:"contextName"`
	LegacyAcknowledged bool   `json:"legacyAcknowledged"`
}

func (SNMPCredentialMaterial) String() string     { return "SNMPCredentialMaterial[REDACTED]" }
func (m SNMPCredentialMaterial) GoString() string { return m.String() }

type DiscoveryCredential struct {
	TenantID          string                 `json:"tenantId"`
	SensorID          string                 `json:"sensorId"`
	RequestID         string                 `json:"requestId"`
	AssignmentVersion uint64                 `json:"assignmentVersion"`
	ProfileRef        string                 `json:"profileRef"`
	Target            string                 `json:"target"`
	ExpiresAt         time.Time              `json:"expiresAt"`
	Material          SNMPCredentialMaterial `json:"material"`
}

func (DiscoveryCredential) String() string     { return "DiscoveryCredential[REDACTED]" }
func (m DiscoveryCredential) GoString() string { return m.String() }
func (c *Client) ResolveDiscoveryCredential(ctx context.Context, requestID string, version uint64, target string) (DiscoveryCredential, error) {
	if !pollGrantUUID.MatchString(requestID) || version == 0 || version > 9007199254740991 || target == "" || len(target) > 512 {
		return DiscoveryCredential{}, newError(CodeInvalidConfig, "invalid discovery credential selector", nil, false)
	}
	payload := struct {
		RequestID         string `json:"requestId"`
		AssignmentVersion uint64 `json:"assignmentVersion"`
		Target            string `json:"target"`
	}{requestID, version, target}
	status, body, err := c.exchangeJSON(ctx, http.MethodPost, "/api/v1/sensor/credentials/discovery:resolve", payload, "", "")
	if err != nil {
		return DiscoveryCredential{}, err
	}
	if status < 200 || status >= 300 {
		return DiscoveryCredential{}, classifyStatus(status)
	}
	// No additive fallback or nested decoder error: response bytes may contain reusable secrets.
	var out DiscoveryCredential
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&out) != nil || decoder.Decode(new(any)) != io.EOF {
		return DiscoveryCredential{}, newError(CodeProtocol, "invalid credential resolution response", nil, false)
	}
	return out, nil
}
