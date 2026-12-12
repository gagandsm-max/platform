package discovery

import (
	"context"
	"platform/sensor/internal/coreclient"
	"testing"
	"time"
)

type leaseMock struct {
	mockCoreDiscoveryClient
	response coreclient.DiscoveryLease
	calls    chan struct{}
}

func (m *leaseMock) RenewDiscoveryLease(ctx context.Context, id string, g uint64) (coreclient.DiscoveryLease, error) {
	select {
	case m.calls <- struct{}{}:
	default:
	}
	return m.response, nil
}
func TestDiscoveryLeaseMissingOrExpiredDenied(t *testing.T) {
	for _, expiry := range []time.Time{{}, time.Now().Add(-time.Second)} {
		_, _, err := guardDiscoveryLease(context.Background(), coreclient.DiscoveryTaskResponse{LeaseExpiresAt: expiry}, &mockCoreDiscoveryClient{})
		if err == nil {
			t.Fatal("expired authority accepted")
		}
	}
}
func TestDiscoveryLeaseWithoutRenewalCancelsAtDeadline(t *testing.T) {
	ctx, done, err := guardDiscoveryLease(context.Background(), coreclient.DiscoveryTaskResponse{LeaseExpiresAt: time.Now().Add(50 * time.Millisecond)}, &mockCoreDiscoveryClient{})
	if err != nil {
		t.Fatal(err)
	}
	defer done()
	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("lease did not cancel")
	}
}
func TestDiscoveryLeaseContradictoryRenewalCancels(t *testing.T) {
	m := &leaseMock{calls: make(chan struct{}, 1), response: coreclient.DiscoveryLease{RequestID: "foreign", AssignmentVersion: 2, LeaseExpiresAt: time.Now().Add(time.Hour)}}
	ctx, done, err := guardDiscoveryLease(context.Background(), coreclient.DiscoveryTaskResponse{RequestID: "request", AssignmentVersion: 1, LeaseExpiresAt: time.Now().Add(90 * time.Millisecond)}, m)
	if err != nil {
		t.Fatal(err)
	}
	defer done()
	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("contradictory renewal retained authority")
	}
}
func TestDiscoveryLeasePositiveRenewalExtendsOnlyCurrentIdentity(t *testing.T) {
	initial := time.Now().Add(150 * time.Millisecond)
	m := &leaseMock{calls: make(chan struct{}, 1), response: coreclient.DiscoveryLease{RequestID: "request", AssignmentVersion: 1, LeaseExpiresAt: initial.Add(time.Second)}}
	ctx, done, err := guardDiscoveryLease(context.Background(), coreclient.DiscoveryTaskResponse{RequestID: "request", AssignmentVersion: 1, LeaseExpiresAt: initial}, m)
	if err != nil {
		t.Fatal(err)
	}
	defer done()
	select {
	case <-m.calls:
	case <-time.After(time.Second):
		t.Fatal("no renewal")
	}
	select {
	case <-ctx.Done():
		t.Fatal("valid lease cancelled")
	case <-time.After(time.Until(initial) + 20*time.Millisecond):
	}
}
