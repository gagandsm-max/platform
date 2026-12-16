package main

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"platform/sensor/internal/coreclient"
	"strings"
	"testing"
	"time"
)

type fakeHeartbeatSender struct {
	request  *coreclient.HeartbeatRequest
	response coreclient.HeartbeatResponse
	err      error
	deadline time.Time
}

func (f *fakeHeartbeatSender) SendHeartbeat(ctx context.Context, request coreclient.HeartbeatRequest) (coreclient.HeartbeatResponse, error) {
	f.request = &request
	f.deadline, _ = ctx.Deadline()
	return f.response, f.err
}

func TestControlHeartbeatCarriesNoOperationalHealthOrPollingAuthority(t *testing.T) {
	client := &fakeHeartbeatSender{response: coreclient.HeartbeatResponse{Status: "ACCEPTED", Authenticated: true, SensorIdentity: "sensor-1"}}
	var output bytes.Buffer
	start := time.Now()
	heartbeatIteration("sensor-1", "NETWORK", client, slog.New(slog.NewJSONHandler(&output, nil)))(context.Background())
	if client.request == nil || client.request.SensorID != "sensor-1" || client.request.State != "UNKNOWN" || client.request.Role != "NETWORK" {
		t.Fatalf("wrong control heartbeat: %+v", client.request)
	}
	if client.request.AssignmentVersion != 0 || client.request.PolicyVersionWatermark != 0 || len(client.request.Capabilities) != 0 {
		t.Fatal("control heartbeat minted applied/capability authority")
	}
	if client.deadline.Before(start) || client.deadline.After(start.Add(6*time.Second)) {
		t.Fatal("heartbeat deadline is not bounded")
	}
	if output.Len() != 0 {
		t.Fatal("valid acknowledgement was reported as incomplete")
	}
}

func TestControlHeartbeatRejectsUnboundOrUnauthenticatedAcknowledgements(t *testing.T) {
	for _, response := range []coreclient.HeartbeatResponse{{Status: "ACCEPTED", SensorIdentity: "sensor-1"}, {Status: "ERROR", Authenticated: true, SensorIdentity: "sensor-1"}, {Status: "ACCEPTED", Authenticated: true, SensorIdentity: "other"}} {
		client := &fakeHeartbeatSender{response: response}
		var output bytes.Buffer
		heartbeatIteration("sensor-1", "NETWORK", client, slog.New(slog.NewJSONHandler(&output, nil)))(context.Background())
		if !strings.Contains(output.String(), "SENSOR_HEARTBEAT_INCOMPLETE") {
			t.Fatal("bad acknowledgement was not exposed")
		}
	}
}

func TestControlHeartbeatCancellationAndErrorDoNotLeakOrCreateTelemetry(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	client := &fakeHeartbeatSender{}
	var output bytes.Buffer
	hook := heartbeatIteration("sensor-1", "NETWORK", client, slog.New(slog.NewJSONHandler(&output, nil)))
	hook(ctx)
	if client.request != nil {
		t.Fatal("cancelled iteration made a network request")
	}
	client.err = errors.New("synthetic-private-error-must-not-be-logged")
	hook(context.Background())
	if !strings.Contains(output.String(), "SENSOR_HEARTBEAT_INCOMPLETE") || strings.Contains(output.String(), "synthetic-private-error") {
		t.Fatal("error log exposed transport details or hid failure")
	}
}
