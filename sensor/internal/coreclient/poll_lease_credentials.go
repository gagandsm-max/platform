package coreclient

import (
	"context"
	"net/http"
	"time"
)

type PollLeaseCredential struct {
	GrantID              string                 `json:"grantId"`
	LeaseID              string                 `json:"leaseId"`
	OwnerID              string                 `json:"ownerId"`
	AssignmentGeneration int64                  `json:"assignmentGeneration"`
	PlanChecksum         string                 `json:"planChecksum"`
	Target               string                 `json:"target"`
	ExpiresAt            time.Time              `json:"expiresAt"`
	Material             SNMPCredentialMaterial `json:"material"`
}

func (PollLeaseCredential) String() string     { return "PollLeaseCredential[REDACTED]" }
func (p PollLeaseCredential) GoString() string { return p.String() }
func (c *Client) ResolvePollLeaseCredential(ctx context.Context, lease PollLease) (PollLeaseCredential, error) {
	if !pollGrantUUID.MatchString(lease.LeaseID) || !pollGrantUUID.MatchString(lease.GrantID) || !pollGrantUUID.MatchString(lease.OwnerID) || !pollGrantUUID.MatchString(lease.Token) {
		return PollLeaseCredential{}, newError(CodeInvalidConfig, "invalid lease proof", nil, false)
	}
	input := struct {
		GrantID string `json:"grantId"`
		OwnerID string `json:"ownerId"`
		Token   string `json:"token"`
	}{lease.GrantID, lease.OwnerID, lease.Token}
	status, body, err := c.exchangeJSON(ctx, http.MethodPost, "/api/v1/sensor/poll-leases/"+lease.LeaseID+":credentials", input, "", "")
	if err != nil {
		return PollLeaseCredential{}, err
	}
	if status < 200 || status >= 300 {
		return PollLeaseCredential{}, classifyStatus(status)
	}
	var out PollLeaseCredential
	if strictLeaseJSON(body, &out) != nil || out.LeaseID != lease.LeaseID || out.GrantID != lease.GrantID || out.OwnerID != lease.OwnerID || out.AssignmentGeneration != lease.AssignmentGeneration || out.PlanChecksum != lease.PlanChecksum || out.Target != lease.Target || out.ExpiresAt.After(lease.ExpiresAt) || !out.ExpiresAt.After(lease.ServerNow) {
		return PollLeaseCredential{}, newError(CodeProtocol, "invalid recurring credential response", nil, false)
	}
	return out, nil
}
