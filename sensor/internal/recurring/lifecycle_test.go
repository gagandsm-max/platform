package recurring_test

import (
	"context"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/recurring"
	"sync"
	"testing"
	"time"
)

type blockingCore struct {
	entered chan struct{}
	once    sync.Once
}

func (c *blockingCore) FetchRecurringScheduleDesiredState(ctx context.Context) (coreclient.RecurringScheduleDesiredState, error) {
	c.once.Do(func() { close(c.entered) })
	<-ctx.Done()
	return coreclient.RecurringScheduleDesiredState{}, ctx.Err()
}
func (c *blockingCore) AckRecurringScheduleAppliedState(context.Context, int64, string) (coreclient.AppliedStateAck, error) {
	return coreclient.AppliedStateAck{}, nil
}
func TestSyncerShutdownCancelsAndJoinsOwnedFetch(t *testing.T) {
	client := &blockingCore{entered: make(chan struct{})}
	s, err := recurring.New(recurring.SyncerConfig{Dir: t.TempDir()}, client, recurring.NewDueEngine())
	if err != nil {
		t.Fatal(err)
	}
	s.Start(context.Background())
	s.Start(context.Background())
	select {
	case <-client.entered:
	case <-time.After(time.Second):
		t.Fatal("fetch did not start")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := s.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
	if err := s.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
}
func TestSyncerStopBeforeStartIsTerminal(t *testing.T) {
	s, err := recurring.New(recurring.SyncerConfig{Dir: t.TempDir()}, &staticCore{}, recurring.NewDueEngine())
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := s.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
	s.Start(context.Background())
	if err := s.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
}
