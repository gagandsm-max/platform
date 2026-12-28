package coreclient

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"time"
)

const pollAssignmentsPath = "/api/v1/sensor/control/poll-assignments"

type PollAssignment struct {
	GrantID           string    `json:"grantId"`
	SensorID          string    `json:"sensorId"`
	EntityID          string    `json:"entityId"`
	EndpointID        string    `json:"endpointId"`
	Protocol          string    `json:"protocol"`
	AddressType       string    `json:"addressType"`
	Address           string    `json:"address"`
	Port              int       `json:"port"`
	AssignmentVersion uint64    `json:"assignmentVersion"`
	IntervalSeconds   int       `json:"intervalSeconds"`
	OIDs              []string  `json:"oids"`
	WindowStart       time.Time `json:"windowStart"`
	WindowEnd         time.Time `json:"windowEnd"`
}

type PollAssignments struct {
	SchemaVersion int              `json:"schemaVersion"`
	TenantID      string           `json:"tenantId"`
	SensorID      string           `json:"sensorId"`
	Assignments   []PollAssignment `json:"assignments"`
}

// FetchPollAssignments returns nil when Core has no polling assignments.
func (c *Client) FetchPollAssignments(ctx context.Context) (*PollAssignments, error) {
	status, body, err := c.exchangeRawJSON(ctx, http.MethodGet, pollAssignmentsPath, nil, "", "")
	if err != nil {
		return nil, err
	}
	if status == http.StatusNoContent {
		if len(bytes.TrimSpace(body)) != 0 {
			return nil, newError(CodeControlProtocol, "Core polling 204 response must have empty body", nil, false)
		}
		return nil, nil
	}
	if status != http.StatusOK {
		if status >= 200 && status < 300 {
			return nil, newError(CodeControlProtocol, "unexpected Core polling response status", nil, false)
		}
		return nil, classifyStatus(status)
	}
	var result PollAssignments
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&result); err != nil {
		return nil, newError(CodeControlProtocol, "Core polling response is invalid", nil, false)
	}
	var trailing any
	if err := dec.Decode(&trailing); err != io.EOF {
		return nil, newError(CodeControlProtocol, "Core polling response has trailing data", nil, false)
	}
	return &result, nil
}
