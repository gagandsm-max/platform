package coreclient

import (
	"context"
	"net/http"
)

const (
	ncmTasksPath   = "/api/v1/sensor/ncm/tasks"
	ncmResultsPath = "/api/v1/sensor/ncm/results"
)

// NCMTaskResponse carries a device credential. Never log or persist it.
type NCMTaskResponse struct {
	HasTask         bool   `json:"has_task"`
	JobID           string `json:"job_id,omitempty"`
	EntityID        string `json:"entity_id,omitempty"`
	LeaseGeneration int64  `json:"lease_generation,omitempty"`
	Vendor          string `json:"vendor,omitempty"`
	Address         string `json:"address,omitempty"`
	Port            int    `json:"port,omitempty"`
	Username        string `json:"username,omitempty"`
	AuthKind        string `json:"auth_kind,omitempty"`
	Secret          []byte `json:"secret_b64,omitempty"`
	HostKeyPolicy   string `json:"host_key_policy,omitempty"`
	HostKeySHA256   string `json:"host_key_sha256,omitempty"`
}

// NCMResultSubmission carries a device configuration, which contains secrets. Never log it.
type NCMResultSubmission struct {
	JobID           string `json:"job_id"`
	EntityID        string `json:"entity_id"`
	LeaseGeneration int64  `json:"lease_generation"`
	Status          string `json:"status"`
	ErrorCode       string `json:"error_code,omitempty"`
	HostKeySHA256   string `json:"host_key_sha256,omitempty"`
	Content         []byte `json:"content_b64,omitempty"`
}

type NCMResultAck struct {
	Status string `json:"status"`
}

// FetchNCMTask claims one backup task. Core binds the request to the mTLS certificate.
func (c *Client) FetchNCMTask(ctx context.Context) (NCMTaskResponse, error) {
	var out NCMTaskResponse
	if err := c.doJSON(ctx, http.MethodPost, ncmTasksPath, nil, "", "", &out); err != nil {
		return NCMTaskResponse{}, err
	}
	return out, nil
}

func (c *Client) SubmitNCMResult(ctx context.Context, result NCMResultSubmission) (NCMResultAck, error) {
	var out NCMResultAck
	if err := c.doJSON(ctx, http.MethodPost, ncmResultsPath, result, "", "", &out); err != nil {
		return NCMResultAck{}, err
	}
	return out, nil
}
