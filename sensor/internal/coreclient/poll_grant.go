package coreclient

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"
)

// BoundPollGrant is a current Core eligibility snapshot, never an execution slot.
// Execution admission is deliberately unsupported until an exclusive owner and
// selected issuance/delivery policy are physically bound by Core.
type BoundPollGrant struct {
	GrantID                      string    `json:"grantId"`
	TenantID                     string    `json:"tenantId"`
	SensorID                     string    `json:"sensorId"`
	EntityID                     string    `json:"entityId"`
	EndpointID                   string    `json:"endpointId"`
	Protocol                     string    `json:"protocol"`
	GrantGeneration              int64     `json:"grantGeneration"`
	AssignmentID                 string    `json:"assignmentId"`
	AssignmentGeneration         int64     `json:"assignmentGeneration"`
	PlanChecksum                 string    `json:"planChecksum"`
	IncarnationID                string    `json:"incarnationId"`
	IncarnationGeneration        int64     `json:"incarnationGeneration"`
	Target                       string    `json:"target"`
	WindowStart                  time.Time `json:"windowStart"`
	WindowEnd                    time.Time `json:"windowEnd"`
	ExecutionAdmissionAuthorized *bool     `json:"executionAdmissionAuthorized"`
}

var pollGrantUUID = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// FetchBoundPollGrant reuses the configured mTLS client and bounded strict JSON decoder.
func (c *Client) FetchBoundPollGrant(ctx context.Context, grantID string) (BoundPollGrant, error) {
	if !pollGrantUUID.MatchString(grantID) {
		return BoundPollGrant{}, newError(CodeInvalidConfig, "invalid poll grant selector", nil, false)
	}
	status, body, err := c.exchangeJSON(ctx, http.MethodGet, "/api/v1/sensor/poll-grants/"+grantID, nil, "", "")
	if err != nil {
		return BoundPollGrant{}, err
	}
	if status < 200 || status >= 300 {
		return BoundPollGrant{}, classifyStatus(status)
	}
	var out BoundPollGrant
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&out) != nil || decoder.Decode(new(any)) != io.EOF {
		// Authority-bearing responses reject additive/trailing data; never expose
		// response bytes or nested decoder errors in diagnostics.
		return BoundPollGrant{}, newError(CodeProtocol, "invalid poll grant response", nil, false)
	}
	validGeneration := func(v int64) bool { return v > 0 && v <= 9007199254740991 }
	validUUIDs := pollGrantUUID.MatchString(out.GrantID) && pollGrantUUID.MatchString(out.TenantID) && pollGrantUUID.MatchString(out.EntityID) && pollGrantUUID.MatchString(out.EndpointID) && pollGrantUUID.MatchString(out.IncarnationID)
	if !validUUIDs || out.GrantID != grantID || out.SensorID == "" || len(out.SensorID) > 128 || out.AssignmentID == "" || len(out.AssignmentID) > 128 || !isLowerHex64(out.PlanChecksum) || !validGeneration(out.GrantGeneration) || !validGeneration(out.AssignmentGeneration) || !validGeneration(out.IncarnationGeneration) || (out.Protocol != "SNMP" && out.Protocol != "ICMP") || out.Target == "" || len(out.Target) > 255 || strings.TrimSpace(out.Target) != out.Target || out.WindowStart.IsZero() || out.WindowEnd.IsZero() || out.WindowEnd.Before(out.WindowStart) || out.ExecutionAdmissionAuthorized == nil || *out.ExecutionAdmissionAuthorized {
		return BoundPollGrant{}, newError(CodeProtocol, "invalid or unsupported poll grant execution authority", nil, false)
	}
	return out, nil
}
