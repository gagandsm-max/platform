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

// SchedulerObservation is actual bounded scheduler state. Core owns all calibrated
// cost coefficients and capacity. Neither occupancy units nor hardware capacity travel here.
type SchedulerObservation struct {
    State string `json:"state"`
    ActiveWorkers int `json:"activeWorkers"`
    QueueDepth int `json:"queueDepth"`
    TrackedAssignments int `json:"trackedAssignments"`
    TrackedJobs int `json:"trackedJobs"`
    ConfiguredWorkers int `json:"configuredWorkers"`
    QueueCapacity int `json:"queueCapacity"`
}
type SchedulerCapacityObservation struct {
    Kind string `json:"kind"`
    ModelVersion string `json:"modelVersion"`
    RecurringGeneration int64 `json:"recurringGeneration"`
    RecurringChecksum string `json:"recurringChecksum"`
    ControlGeneration uint64 `json:"controlGeneration"`
    ControlChecksum string `json:"controlChecksum"`
    Scheduler SchedulerObservation `json:"scheduler"`
    ObservedAt time.Time `json:"observedAt"`
    ValidUntil time.Time `json:"validUntil"`
}
func(c *Client) RecordSchedulerObservation(ctx context.Context,observation SchedulerCapacityObservation) error {
    s:=observation.Scheduler
    if observation.Kind!="SENSOR_CAPACITY" || !physicalResourceID.MatchString(observation.ModelVersion) ||
        observation.RecurringGeneration<0 || uint64(observation.RecurringGeneration)>MaxSafeSequence ||
        (observation.RecurringGeneration==0 && observation.RecurringChecksum!="") ||
        (observation.RecurringGeneration>0 && !lowerHex64RE.MatchString(observation.RecurringChecksum)) ||
        observation.ControlGeneration==0 || observation.ControlGeneration>MaxSafeSequence || !lowerHex64RE.MatchString(observation.ControlChecksum) ||
        s.State!="RUNNING" || s.ConfiguredWorkers<1 || s.ConfiguredWorkers>65536 || s.QueueCapacity<1 || s.QueueCapacity>1000000 ||
        s.ActiveWorkers<0 || s.ActiveWorkers>s.ConfiguredWorkers || s.QueueDepth<0 || s.QueueDepth>s.QueueCapacity ||
        s.TrackedAssignments<0 || s.TrackedAssignments>1000000 || s.TrackedJobs<0 || s.TrackedJobs>1000000 ||
        s.TrackedJobs<s.ActiveWorkers+s.QueueDepth || observation.ObservedAt.IsZero() ||
        !observation.ValidUntil.After(observation.ObservedAt) || observation.ValidUntil.Sub(observation.ObservedAt)>time.Minute {
        return newError(CodeInvalidConfig,"bounded scheduler measurement and exact applied fences required",nil,false)
    }
    status,body,err:=c.exchangeJSON(ctx,http.MethodPost,resourceObservationPath,observation,"","")
    if err!=nil{return err}
    if status!=http.StatusNoContent {
        if status<200 || status>=300{return classifyStatus(status)}
        return newError(CodeProtocol,"scheduler observation response must be 204",nil,false)
    }
    if len(bytes.TrimSpace(body))!=0{return newError(CodeProtocol,"scheduler observation 204 must have no body",nil,false)}
    return nil
}
