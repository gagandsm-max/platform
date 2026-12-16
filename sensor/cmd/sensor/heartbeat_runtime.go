package main

import (
	"context"
	"log/slog"
	"platform/sensor/internal/coreclient"
	"time"
)

type heartbeatSender interface {
	SendHeartbeat(context.Context, coreclient.HeartbeatRequest) (coreclient.HeartbeatResponse, error)
}

// Reuse the existing reconcile cadence/lifecycle. No telemetry or poll grant is created.
func heartbeatIteration(sensorID, role string, client heartbeatSender, logger *slog.Logger) func(context.Context) {
	return func(parent context.Context) {
		if parent.Err() != nil {
			return
		}
		ctx, cancel := context.WithTimeout(parent, 5*time.Second)
		defer cancel()
		response, err := client.SendHeartbeat(ctx, coreclient.HeartbeatRequest{
			SensorID: sensorID, Role: role, Version: sensorVersion, State: "UNKNOWN",
		})
		if err != nil || !response.Authenticated || response.Status != "ACCEPTED" || response.SensorIdentity != sensorID {
			// Raw transport errors can contain endpoints; no credentials/body are logged.
			logger.Warn("Sensor liveness heartbeat incomplete", "event_code", "SENSOR_HEARTBEAT_INCOMPLETE")
		}
	}
}
