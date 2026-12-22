package discovery

import (
	"context"
	"encoding/json"
	"platform/sensor/internal/scheduler"
	"testing"
	"time"
)

func TestExecutorRejectsContradictoryAssignmentBeforeProbe(t *testing.T) {
	for _, kind := range []string{"tenant", "fence", "request", "expired-lease"} {
		t.Run(kind, func(t *testing.T) {
			task := taskFor("request", []string{"ICMP"}, "192.0.2.3")
			payload, _ := json.Marshal(task)
			job := scheduler.Job{JobID: "request", TenantID: scheduler.TenantID(task.TenantID), AssignmentVersion: 1, Class: scheduler.ClassDiscovery, Payload: payload}
			switch kind {
			case "tenant":
				job.TenantID = "foreign"
			case "fence":
				job.AssignmentVersion = 2
			case "request":
				job.JobID = "other"
			case "expired-lease":
				job.LeaseExpiresAt = time.Now().Add(-time.Second)
			}
			exec := NewExecutor("sensor", 1, nil)
			exec.SetProbers(&mockICMPProber{probeFn: func(context.Context, string, time.Duration) (bool, int64, string, error) {
				t.Error("probe started for contradictory assignment")
				return false, 0, "", nil
			}}, nil)
			if _, err := exec.Execute(context.Background(), job); err == nil {
				t.Fatal("expected assignment refusal")
			}
		})
	}
}

func TestExecutorLeaseCancellationPropagatesToProbe(t *testing.T) {
	task := taskFor("request", []string{"ICMP"}, "192.0.2.3")
	payload, _ := json.Marshal(task)
	job := scheduler.Job{JobID: "request", TenantID: scheduler.TenantID(task.TenantID), AssignmentVersion: 1, Class: scheduler.ClassDiscovery, Payload: payload, LeaseExpiresAt: time.Now().Add(100 * time.Millisecond)}
	exec := NewExecutor("sensor", 1, nil)
	exec.SetProbers(&mockICMPProber{probeFn: func(ctx context.Context, _ string, _ time.Duration) (bool, int64, string, error) {
		if deadline, ok := ctx.Deadline(); !ok || !deadline.Equal(job.LeaseExpiresAt) {
			t.Error("assignment lease was not installed as deadline")
		}
		<-ctx.Done()
		return false, 0, "ICMP_CANCELLED", ctx.Err()
	}}, nil)
	result, err := exec.Execute(context.Background(), job)
	if err != nil {
		t.Fatal(err)
	}
	var decoded Result
	if err := json.Unmarshal(result.Payload, &decoded); err != nil {
		t.Fatal(err)
	}
	if decoded.Status != "FAILED" {
		t.Fatalf("expired in-flight work reported success: %+v", decoded)
	}
}
