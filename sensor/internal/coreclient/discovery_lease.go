package coreclient

import (
	"context"
	"net/http"
	"time"
)

type DiscoveryLease struct {
	RequestID         string    `json:"request_id"`
	AssignmentVersion uint64    `json:"assignment_version"`
	LeaseExpiresAt    time.Time `json:"lease_expires_at"`
}

func (c *Client) RenewDiscoveryLease(ctx context.Context, request string, generation uint64) (DiscoveryLease, error) {
	var out DiscoveryLease
	if request == "" || generation == 0 || generation > 9007199254740991 {
		return out, newError(CodeInvalidConfig, "discovery lease identity is invalid", nil, false)
	}
	err := c.doJSON(ctx, http.MethodPost, "/api/v1/sensor/discovery/lease:renew", map[string]any{"request_id": request, "assignment_version": generation}, "", "", &out)
	return out, err
}
