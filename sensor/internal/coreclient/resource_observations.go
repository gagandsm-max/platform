package coreclient

import (
    "bytes"
    "context"
    "net/http"
    "regexp"
    "time"
)

const resourceObservationPath = "/api/v1/sensor/provisioning/resource-observations"
var physicalResourceID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:/-]{0,255}$`)

// StorageObservation contains measured physical filesystem bytes only. Sensor/tenant
// identity is resolved from the existing authenticated TLS client certificate by Core.
// It is neither an execution grant nor proof of sufficient provisioning capacity.
type StorageObservation struct {
    Kind string `json:"kind"`
    ResourceID string `json:"resourceId"`
    TotalBytes int64 `json:"totalBytes"`
    UsedBytes int64 `json:"usedBytes"`
    ObservedAt time.Time `json:"observedAt"`
    ValidUntil time.Time `json:"validUntil"`
}

func (c *Client) RecordStorageObservation(ctx context.Context, observation StorageObservation) error {
    if observation.Kind != "SENSOR_STORAGE" || !physicalResourceID.MatchString(observation.ResourceID) ||
        observation.TotalBytes <= 0 || observation.UsedBytes < 0 || observation.UsedBytes > observation.TotalBytes ||
        observation.ObservedAt.IsZero() || !observation.ValidUntil.After(observation.ObservedAt) ||
        observation.ValidUntil.Sub(observation.ObservedAt) > time.Minute {
        return newError(CodeInvalidConfig, "measured storage observation is invalid", nil, false)
    }
    status, body, err := c.exchangeJSON(ctx, http.MethodPost, resourceObservationPath, observation, "", "")
    if err != nil { return err }
    if status != http.StatusNoContent {
        if status < 200 || status >= 300 { return classifyStatus(status) }
        return newError(CodeProtocol, "storage observation response must be 204", nil, false)
    }
    if len(bytes.TrimSpace(body)) != 0 { return newError(CodeProtocol, "storage observation 204 must have no body", nil, false) }
    return nil
}
