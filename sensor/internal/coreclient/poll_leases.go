package coreclient

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"time"
)

type PollLeaseClaim struct {
	AssignmentID         string    `json:"assignmentId"`
	AssignmentGeneration int64     `json:"assignmentGeneration"`
	PlanChecksum         string    `json:"planChecksum"`
	OwnerID              string    `json:"ownerId"`
	SlotDue              time.Time `json:"slotDue"`
}
type PollLeaseProof struct {
	OwnerID string `json:"ownerId"`
	Token   string `json:"token"`
}

func (PollLeaseProof) String() string     { return "PollLeaseProof[REDACTED]" }
func (p PollLeaseProof) GoString() string { return p.String() }

type PollLease struct {
	LeaseID              string    `json:"leaseId"`
	GrantID              string    `json:"grantId"`
	OwnerID              string    `json:"ownerId"`
	Token                string    `json:"token"`
	Fence                int64     `json:"fence"`
	SlotDue              time.Time `json:"slotDue"`
	ExpiresAt            time.Time `json:"expiresAt"`
	ServerNow            time.Time `json:"serverNow"`
	AssignmentID         string    `json:"assignmentId"`
	AssignmentGeneration int64     `json:"assignmentGeneration"`
	PlanChecksum         string    `json:"planChecksum"`
	TenantID             string    `json:"tenantId"`
	SensorID             string    `json:"sensorId"`
	EntityID             string    `json:"entityId"`
	Protocol             string    `json:"protocol"`
	Target               string    `json:"target"`
	Status               string    `json:"status"`
}

func (PollLease) String() string     { return "PollLease[REDACTED]" }
func (p PollLease) GoString() string { return p.String() }
func (c *Client) ClaimPollLease(ctx context.Context, input PollLeaseClaim) (PollLease, error) {
	return c.pollLease(ctx, "/api/v1/sensor/poll-leases:claim", input)
}
func (c *Client) RenewPollLease(ctx context.Context, id string, proof PollLeaseProof) (PollLease, error) {
	if !pollGrantUUID.MatchString(id) {
		return PollLease{}, newError(CodeInvalidConfig, "invalid lease selector", nil, false)
	}
	return c.pollLease(ctx, "/api/v1/sensor/poll-leases/"+id+":renew", proof)
}
func (c *Client) CancelPollLease(ctx context.Context, id string, proof PollLeaseProof) error {
	if !pollGrantUUID.MatchString(id) {
		return newError(CodeInvalidConfig, "invalid lease selector", nil, false)
	}
	status, body, err := c.exchangeJSON(ctx, http.MethodPost, "/api/v1/sensor/poll-leases/"+id+":cancel", proof, "", "")
	if err != nil {
		return err
	}
	if status < 200 || status >= 300 {
		return classifyStatus(status)
	}
	var receipt struct {
		LeaseID string `json:"leaseId"`
		Status  string `json:"status"`
		Fence   int64  `json:"fence"`
	}
	if strictLeaseJSON(body, &receipt) != nil || receipt.LeaseID != id || receipt.Status != "CANCELLED" || receipt.Fence < 1 || receipt.Fence > 9007199254740991 {
		return newError(CodeProtocol, "invalid lease relinquishment receipt", nil, false)
	}
	return nil
}
func (c *Client) pollLease(ctx context.Context, path string, input any) (PollLease, error) {
	status, body, err := c.exchangeJSON(ctx, http.MethodPost, path, input, "", "")
	if err != nil {
		return PollLease{}, err
	}
	if status < 200 || status >= 300 {
		return PollLease{}, classifyStatus(status)
	}
	var out PollLease
	if strictLeaseJSON(body, &out) != nil || !pollGrantUUID.MatchString(out.LeaseID) || !pollGrantUUID.MatchString(out.GrantID) || !pollGrantUUID.MatchString(out.OwnerID) || !pollGrantUUID.MatchString(out.Token) || !pollGrantUUID.MatchString(out.TenantID) || !pollGrantUUID.MatchString(out.EntityID) || out.Fence < 1 || out.Fence > 9007199254740991 || out.AssignmentGeneration < 1 || out.AssignmentGeneration > 9007199254740991 || !isLowerHex64(out.PlanChecksum) || out.AssignmentID == "" || out.SensorID == "" || out.Target == "" || (out.Protocol != "ICMP" && out.Protocol != "SNMP") || out.Status != "ACTIVE" || out.ServerNow.IsZero() || out.SlotDue.IsZero() || out.SlotDue.After(out.ServerNow) || !out.ExpiresAt.After(out.ServerNow) {
		return PollLease{}, newError(CodeProtocol, "invalid execution lease response", nil, false)
	}
	return out, nil
}
func strictLeaseJSON(body []byte, out any) error {
	d := json.NewDecoder(bytes.NewReader(body))
	d.DisallowUnknownFields()
	if d.Decode(out) != nil || d.Decode(new(any)) != io.EOF {
		return newError(CodeProtocol, "invalid execution authority response", nil, false)
	}
	return nil
}
