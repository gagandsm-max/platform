package coreclient

import (
	"context"
	"net/http"
)

const (
	sshMonitorTasksPath   = "/api/v1/sensor/ssh-monitor/tasks"
	sshMonitorResultsPath = "/api/v1/sensor/ssh-monitor/results"
)

// SSHMonitorTask carries a server credential. Never log or persist it.
type SSHMonitorTask struct {
	HasTask       bool     `json:"has_task"`
	LeaseID       string   `json:"lease_id,omitempty"`
	EntityID      string   `json:"entity_id,omitempty"`
	Address       string   `json:"address,omitempty"`
	Port          int      `json:"port,omitempty"`
	Username      string   `json:"username,omitempty"`
	AuthKind      string   `json:"auth_kind,omitempty"`
	Secret        []byte   `json:"secret_b64,omitempty"`
	HostKeyPolicy string   `json:"host_key_policy,omitempty"`
	HostKeySHA256 string   `json:"host_key_sha256,omitempty"`
	Services      []string `json:"services,omitempty"`
}

// SSHMeasurement is one gauge (Value) or counter (Counter, an unsigned decimal).
type SSHMeasurement struct {
	Metric  string   `json:"metric"`
	Label   string   `json:"label,omitempty"`
	Value   *float64 `json:"value,omitempty"`
	Counter string   `json:"counter,omitempty"`
}

type SSHMonitorResult struct {
	LeaseID       string           `json:"lease_id"`
	EntityID      string           `json:"entity_id"`
	ErrorCode     string           `json:"error_code,omitempty"`
	HostKeySHA256 string           `json:"host_key_sha256,omitempty"`
	Measurements  []SSHMeasurement `json:"measurements,omitempty"`
}

// FetchSSHMonitorTask claims one due server. Core binds the request to the mTLS certificate.
func (c *Client) FetchSSHMonitorTask(ctx context.Context) (SSHMonitorTask, error) {
	var out SSHMonitorTask
	if err := c.doJSON(ctx, http.MethodPost, sshMonitorTasksPath, nil, "", "", &out); err != nil {
		return SSHMonitorTask{}, err
	}
	return out, nil
}

func (c *Client) SubmitSSHMonitorResult(ctx context.Context, result SSHMonitorResult) error {
	var out struct {
		Status string `json:"status"`
	}
	return c.doJSON(ctx, http.MethodPost, sshMonitorResultsPath, result, "", "", &out)
}
