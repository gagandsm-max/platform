package coreclient

import (
	"context"
	"net/http"
)

const flowExportersPath = "/api/v1/sensor/flow/exporters"

// FlowExporter is a device whose flow exports this Sensor may accept.
type FlowExporter struct {
	EntityID string `json:"entity_id"`
	Address  string `json:"address"`
}

type FlowExporters struct {
	TenantID  string         `json:"tenant_id"`
	Exporters []FlowExporter `json:"exporters"`
}

// FetchFlowExporters returns the exporter list. Core binds the request to the mTLS certificate.
func (c *Client) FetchFlowExporters(ctx context.Context) (FlowExporters, error) {
	var out FlowExporters
	if err := c.doJSON(ctx, http.MethodPost, flowExportersPath, nil, "", "", &out); err != nil {
		return FlowExporters{}, err
	}
	return out, nil
}
