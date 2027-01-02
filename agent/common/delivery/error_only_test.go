package delivery

import (
	"context"
	"testing"
	"time"

	"platform/agent/common/queue"
)

func TestErrorOnlyPayloadShape(t *testing.T) {
	for payload, want := range map[string]bool{
		`{"observations":[],"errors":[{"collector":"cpu"}]}`:   true,
		`{"observations":[{}],"errors":[{"collector":"cpu"}]}`: false,
		`{"observations":[]}`:            false,
		`{"errors":[{"collector":"x"}]}`: false,
		`not json`:                       false,
	} {
		if got := errorOnly([]byte(payload)); got != want {
			t.Fatalf("errorOnly(%s) = %v, want %v", payload, got, want)
		}
	}
}

// An error-only record is sent to nobody: Core refuses it forever, which stalls the Sensor queue.
func TestErrorOnlyRecordsNeverReachTheTransport(t *testing.T) {
	q, err := queue.NewDurableQueue(t.TempDir(), 100, 1024*1024, 64*1024)
	if err != nil {
		t.Fatalf("queue: %v", err)
	}
	const errorOnlyPayload = `{"observations":[],"errors":[{"collector":"cpu"}]}`
	for _, payload := range []string{errorOnlyPayload, `{"observations":[{"value":1}]}`, errorOnlyPayload} {
		if _, err := q.Enqueue([]byte(payload)); err != nil {
			t.Fatalf("enqueue: %v", err)
		}
	}
	tr := &mockTransport{}
	w, err := NewWorker(q, tr, "agent-1", 10, 1024*1024, time.Millisecond, time.Millisecond, time.Second, nil)
	if err != nil {
		t.Fatalf("worker: %v", err)
	}
	// Head cleared, then the record with observations is sent alone; the mock acknowledges nothing useful.
	if delivered, err := w.DeliverOnce(context.Background()); err != nil || !delivered || q.Len() != 2 {
		t.Fatalf("head: delivered=%v err=%v len=%d", delivered, err, q.Len())
	}
	records, err := q.ReadBatch(10, 1024*1024)
	if err != nil || errorOnly(records[0].Payload) {
		t.Fatalf("unexpected head: %v", err)
	}
	_, _ = w.DeliverOnce(context.Background())
	for _, sent := range tr.batches {
		for _, record := range sent.Records {
			if errorOnly(record.Payload) {
				t.Fatal("error-only record reached the transport")
			}
		}
	}
	if len(tr.batches) != 1 || len(tr.batches[0].Records) != 1 {
		t.Fatalf("sent batches = %+v", len(tr.batches))
	}
}
