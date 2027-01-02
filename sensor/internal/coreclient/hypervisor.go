package coreclient

import (
	"context"
	"net/http"
)

const (
	hypervisorTasksPath   = "/api/v1/sensor/hypervisor/tasks"
	hypervisorResultsPath = "/api/v1/sensor/hypervisor/results"
)

// HypervisorTask carries a management credential. Never log or persist it.
type HypervisorTask struct {
	HasTask  bool   `json:"has_task"`
	LeaseID  string `json:"lease_id,omitempty"`
	EntityID string `json:"entity_id,omitempty"`
	Kind     string `json:"kind,omitempty"`
	Address  string `json:"address,omitempty"`
	Port     int    `json:"port,omitempty"`
	Username string `json:"username,omitempty"`
	Secret   []byte `json:"secret_b64,omitempty"`
	// AuthKind is PASSWORD or PRIVATE_KEY.
	AuthKind  string `json:"auth_kind,omitempty"`
	TLSSHA256 string `json:"tls_sha256,omitempty"`
}

// HypervisorObject is one host, virtual machine or datastore as read now.
type HypervisorObject struct {
	Kind          string   `json:"kind"`
	Ref           string   `json:"ref"`
	Name          string   `json:"name"`
	Host          string   `json:"host,omitempty"`
	State         string   `json:"state,omitempty"`
	CPUPercent    *float64 `json:"cpu_percent,omitempty"`
	MemoryPercent *float64 `json:"memory_percent,omitempty"`
	CapacityBytes *int64   `json:"capacity_bytes,omitempty"`
	UsedBytes     *int64   `json:"used_bytes,omitempty"`
}

type HypervisorResult struct {
	LeaseID   string             `json:"lease_id"`
	EntityID  string             `json:"entity_id"`
	ErrorCode string             `json:"error_code,omitempty"`
	TLSSHA256 string             `json:"tls_sha256,omitempty"`
	Objects   []HypervisorObject `json:"objects,omitempty"`
}

// FetchHypervisorTask claims one due source. Core binds the request to the mTLS certificate.
func (c *Client) FetchHypervisorTask(ctx context.Context) (HypervisorTask, error) {
	var out HypervisorTask
	if err := c.doJSON(ctx, http.MethodPost, hypervisorTasksPath, nil, "", "", &out); err != nil {
		return HypervisorTask{}, err
	}
	return out, nil
}

func (c *Client) SubmitHypervisorResult(ctx context.Context, result HypervisorResult) error {
	var out struct {
		Status string `json:"status"`
	}
	return c.doJSON(ctx, http.MethodPost, hypervisorResultsPath, result, "", "", &out)
}
