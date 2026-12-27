package discovery

import (
	"context"
	"platform/sensor/internal/coreclient"
	"testing"
	"time"
)

func TestDiscoveryRefusesActualTaskWithoutDurableResultStore(t *testing.T) {
	submitted := 0
	client := &mockCoreDiscoveryClient{fetchTaskFn: func(context.Context) (coreclient.DiscoveryTaskResponse, error) {
		return coreclient.DiscoveryTaskResponse{HasTask: true, RequestID: "request", TenantID: "tenant", AssignmentVersion: 1, Targets: []string{"192.0.2.1"}, RequestedMethods: []string{"ICMP"}, TimeoutMS: 1000}, nil
	}, submitResultsFn: func(_ context.Context, sub coreclient.DiscoveryResultSubmission, _ string) (coreclient.DiscoveryResultAck, error) {
		submitted++
		return coreclient.DiscoveryResultAck{Status: "ACCEPTED", RequestID: sub.RequestID, SensorIdentity: "sensor"}, nil
	}}
	executor := NewExecutor("sensor", 1, nil)
	executor.SetProbers(&mockICMPProber{}, nil)
	service := NewService("sensor", client, executor, time.Second, nil)
	if err := service.PollOnce(context.Background()); err == nil {
		t.Fatal("RAM-only discovery executed and emitted a result without durable custody")
	}
	if submitted != 0 {
		t.Fatal("result escaped without durable storage")
	}
}
