package discovery

import (
	"context"
	"errors"
	"platform/sensor/internal/coreclient"
	snmp "platform/sensor/internal/protocol/snmp"
	"time"
)

type discoveryCredentialClient interface {
	ResolveDiscoveryCredential(context.Context, string, uint64, string) (coreclient.DiscoveryCredential, error)
}
type coreCredentialResolver struct{ client discoveryCredentialClient }

func NewCoreCredentialResolver(client discoveryCredentialClient) SNMPCredentialResolver {
	return &coreCredentialResolver{client}
}
func (r *coreCredentialResolver) ResolveSNMP(ctx context.Context, scope CredentialScope) (ResolvedSNMPCredential, error) {
	denied := func() (ResolvedSNMPCredential, error) {
		return ResolvedSNMPCredential{}, errors.New("discovery credential resolution refused")
	}
	if r.client == nil || scope.TenantID == "" || scope.SensorID == "" || scope.RequestID == "" || scope.AssignmentVersion == 0 || scope.ProfileRef == "" || scope.Target == "" {
		return denied()
	}
	response, err := r.client.ResolveDiscoveryCredential(ctx, scope.RequestID, scope.AssignmentVersion, scope.Target)
	if err != nil {
		return denied()
	}
	actual := CredentialScope{TenantID: response.TenantID, SensorID: response.SensorID, RequestID: response.RequestID, AssignmentVersion: response.AssignmentVersion, ProfileRef: response.ProfileRef, Target: response.Target}
	if actual != scope || !response.ExpiresAt.After(time.Now()) {
		return denied()
	}
	m := response.Material
	var credentials snmp.Credentials
	if m.Version == "1" || m.Version == "2c" {
		if !m.LegacyAcknowledged || m.Community == "" {
			return denied()
		}
		credentials.Community = &snmp.CommunityCredentials{Community: snmp.Secret(m.Community)}
	} else if m.Version == "3" {
		if (!m.LegacyAcknowledged) && (m.SecurityLevel != "AUTH_PRIV" || m.AuthProtocol == "MD5" || m.AuthProtocol == "SHA1" || m.PrivacyProtocol == "DES") {
			return denied()
		}
		auth := snmp.AuthProtocol(m.AuthProtocol)
		if auth == "" {
			auth = snmp.AuthNone
		}
		privacy := snmp.PrivacyProtocol(m.PrivacyProtocol)
		if privacy == "" {
			privacy = snmp.PrivacyNone
		}
		credentials.V3 = &snmp.V3Credentials{Username: m.Username, SecurityLevel: snmp.SecurityLevel(m.SecurityLevel), AuthProtocol: auth, AuthSecret: snmp.Secret(m.AuthSecret), PrivacyProtocol: privacy, PrivacySecret: snmp.Secret(m.PrivacySecret), ContextName: m.ContextName}
	} else {
		return denied()
	}
	return ResolvedSNMPCredential{Scope: scope, ExpiresAt: response.ExpiresAt, Version: snmp.Version(m.Version), Credentials: credentials}, nil
}
