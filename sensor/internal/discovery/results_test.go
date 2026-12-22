package discovery

import (
	"context"
	"encoding/json"
	"fmt"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
	"time"
)

func resultStore(t *testing.T, dir string) *spool.DiskSpool {
	t.Helper()
	s, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: maxDiscoveryResultBytes})
	if err != nil {
		t.Fatal(err)
	}
	return s
}
func resultAck(sub coreclient.DiscoveryResultSubmission, status string) coreclient.DiscoveryResultAck {
	return coreclient.DiscoveryResultAck{Status: status, RequestID: sub.RequestID, SensorIdentity: "sensor", AssignmentVersion: sub.AssignmentVersion, ReceiptID: "018f0e0a-0000-7000-8000-000000000001", ResultSHA256: strings.Repeat("a", 64)}
}
func TestDiscoveryResultSurvivesRestartAndDequeuesOnlyDurableReceipt(t *testing.T) {
	dir := t.TempDir()
	store := resultStore(t, dir)
	sub := coreclient.DiscoveryResultSubmission{RequestID: "request", AssignmentVersion: 7, Status: "COMPLETED", Evidence: []coreclient.DiscoveryEvidencePayload{{Attributes: map[string]any{"numeric_identity": json.Number("9007199254740993")}}}}
	client := &mockCoreDiscoveryClient{submitResultsFn: func(context.Context, coreclient.DiscoveryResultSubmission, string) (coreclient.DiscoveryResultAck, error) {
		return coreclient.DiscoveryResultAck{}, fmt.Errorf("temporary outage")
	}}
	first, err := NewDurableService("sensor", client, NewExecutor("sensor", 1, nil), time.Second, nil, store)
	if err != nil {
		t.Fatal(err)
	}
	if err = first.retainResult(sub, "correlation"); err != nil {
		t.Fatal(err)
	}
	if first.deliverPending(context.Background()) == nil {
		t.Fatal("outage was not observed")
	}
	if err = store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened := resultStore(t, dir)
	defer reopened.Close()
	delivered := 0
	client.submitResultsFn = func(_ context.Context, received coreclient.DiscoveryResultSubmission, corr string) (coreclient.DiscoveryResultAck, error) {
		if received.RequestID != sub.RequestID || received.AssignmentVersion != 7 || corr != "correlation" {
			t.Fatal("durable result changed")
		}
		if fmt.Sprint(received.Evidence[0].Attributes["numeric_identity"]) != "9007199254740993" {
			t.Fatal("durable replay changed numeric evidence")
		}
		delivered++
		return resultAck(received, "ALREADY_ACCEPTED"), nil
	}
	second, err := NewDurableService("sensor", client, NewExecutor("sensor", 1, nil), time.Second, nil, reopened)
	if err != nil {
		t.Fatal(err)
	}
	if err = second.PollOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	if delivered != 1 {
		t.Fatal("pending result not replayed")
	}
	batch, err := reopened.ReadBatch(1, maxDiscoveryResultBytes)
	if err != nil || len(batch.Records) != 0 {
		t.Fatal("durably acknowledged result remained pending")
	}
}
func TestDiscoveryStaleEvidenceReceiptReleasesRetainedResult(t *testing.T) {
	store := resultStore(t, t.TempDir())
	defer store.Close()
	client := &mockCoreDiscoveryClient{submitResultsFn: func(_ context.Context, sub coreclient.DiscoveryResultSubmission, _ string) (coreclient.DiscoveryResultAck, error) {
		return resultAck(sub, "STALE_EVIDENCE_RECORDED"), nil
	}}
	service, _ := NewDurableService("sensor", client, NewExecutor("sensor", 1, nil), time.Second, nil, store)
	if err := service.retainResult(coreclient.DiscoveryResultSubmission{RequestID: "request", AssignmentVersion: 1, Status: "FAILED"}, "correlation"); err != nil {
		t.Fatal(err)
	}
	if err := service.deliverPending(context.Background()); err != nil {
		t.Fatal(err)
	}
	batch, _ := store.ReadBatch(1, maxDiscoveryResultBytes)
	if len(batch.Records) != 0 {
		t.Fatal("stale durable evidence not released")
	}
}
func TestDiscoveryContradictoryOrMissingReceiptPreservesSpool(t *testing.T) {
	for _, kind := range []string{"sensor", "generation", "receipt", "status"} {
		t.Run(kind, func(t *testing.T) {
			store := resultStore(t, t.TempDir())
			defer store.Close()
			client := &mockCoreDiscoveryClient{submitResultsFn: func(_ context.Context, sub coreclient.DiscoveryResultSubmission, _ string) (coreclient.DiscoveryResultAck, error) {
				ack := resultAck(sub, "ACCEPTED")
				switch kind {
				case "sensor":
					ack.SensorIdentity = "foreign"
				case "generation":
					ack.AssignmentVersion++
				case "receipt":
					ack.ReceiptID = ""
				case "status":
					ack.Status = "REJECTED"
				}
				return ack, nil
			}}
			service, _ := NewDurableService("sensor", client, NewExecutor("sensor", 1, nil), time.Second, nil, store)
			if err := service.retainResult(coreclient.DiscoveryResultSubmission{RequestID: "request", AssignmentVersion: 1, Status: "COMPLETED"}, ""); err != nil {
				t.Fatal(err)
			}
			if service.deliverPending(context.Background()) == nil {
				t.Fatal("contradictory receipt accepted")
			}
			batch, _ := store.ReadBatch(1, maxDiscoveryResultBytes)
			if len(batch.Records) != 1 {
				t.Fatal("unacknowledged evidence was deleted")
			}
		})
	}
}
