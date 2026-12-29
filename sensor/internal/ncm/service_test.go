package ncm

import (
	"bytes"
	"context"
	"log/slog"
	"strings"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
)

type fakeCore struct {
	task      coreclient.NCMTaskResponse
	submitted []coreclient.NCMResultSubmission
	contents  []string
	fetched   int
}

func (f *fakeCore) FetchNCMTask(context.Context) (coreclient.NCMTaskResponse, error) {
	f.fetched++
	return f.task, nil
}

func (f *fakeCore) SubmitNCMResult(_ context.Context, r coreclient.NCMResultSubmission) (coreclient.NCMResultAck, error) {
	f.submitted = append(f.submitted, r)
	// Copy now: the service clears the buffer once the result has been sent.
	f.contents = append(f.contents, string(r.Content))
	return coreclient.NCMResultAck{Status: "ACCEPTED"}, nil
}

func taskFor(req Request) coreclient.NCMTaskResponse {
	return coreclient.NCMTaskResponse{
		HasTask: true, JobID: "job-1", EntityID: "entity-1", LeaseGeneration: 3, Vendor: req.Vendor,
		Address: req.Address, Port: req.Port, Username: req.Username, AuthKind: req.AuthKind,
		Secret: append([]byte(nil), req.Secret...), HostKeyPolicy: req.HostKeyPolicy, HostKeySHA256: req.HostKeySHA256,
	}
}

func TestPollOnceReportsTheConfigurationAndLogsNoSecret(t *testing.T) {
	req := serve(t, &device{reply: reply{output: goodConfig}})
	core := &fakeCore{task: taskFor(req)}
	var logs bytes.Buffer
	service := NewService(core, time.Second, slog.New(slog.NewJSONHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug})))

	if err := service.PollOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	if len(core.submitted) != 1 {
		t.Fatalf("submissions: %d", len(core.submitted))
	}
	got := core.submitted[0]
	if got.Status != statusSucceeded || got.ErrorCode != "" || core.contents[0] != goodConfig ||
		got.LeaseGeneration != 3 || got.HostKeySHA256 != req.HostKeySHA256 {
		t.Fatalf("unexpected submission: %+v", got)
	}
	for _, forbidden := range []string{testPassword, testUser, "hostname edge", req.Address} {
		if strings.Contains(logs.String(), forbidden) {
			t.Fatalf("log contains %q: %s", forbidden, logs.String())
		}
	}
	if !bytes.Equal(core.task.Secret, make([]byte, len(testPassword))) {
		t.Fatal("the secret was not cleared after the job")
	}
}

func TestPollOnceReportsAClassifiedFailureWithoutContent(t *testing.T) {
	req := serve(t, &device{reply: reply{output: goodConfig}})
	req.Secret = []byte("wrong")
	core := &fakeCore{task: taskFor(req)}
	if err := NewService(core, time.Second, nil).PollOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	got := core.submitted[0]
	if got.Status != statusFailed || got.ErrorCode != CodeAuthFailed || got.Content != nil {
		t.Fatalf("unexpected submission: %+v", got)
	}
}

func TestIdlePollDoesNothingAndStopEndsTheWorker(t *testing.T) {
	core := &fakeCore{}
	service := NewService(core, time.Millisecond, nil)
	service.Start(context.Background())
	time.Sleep(20 * time.Millisecond)
	service.Stop()
	service.Stop()
	service.Start(context.Background())
	after := core.fetched
	time.Sleep(10 * time.Millisecond)
	if after == 0 || core.fetched != after || len(core.submitted) != 0 {
		t.Fatalf("fetched %d then %d, submitted %d", after, core.fetched, len(core.submitted))
	}
}
