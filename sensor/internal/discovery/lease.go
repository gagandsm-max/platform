package discovery

import (
	"context"
	"fmt"
	"platform/sensor/internal/coreclient"
	"time"
)

type discoveryLeaseClient interface {
	RenewDiscoveryLease(context.Context, string, uint64) (coreclient.DiscoveryLease, error)
}

// The context is cancelled at the last Core-authorized deadline. A renewal never
// creates offline authority: identity/fence/expiry are checked before extending.
func guardDiscoveryLease(parent context.Context, task coreclient.DiscoveryTaskResponse, client CoreDiscoveryClient) (context.Context, func(), error) {
	if !task.LeaseExpiresAt.After(time.Now()) {
		return nil, nil, fmt.Errorf("DISCOVERY_ASSIGNMENT_EXPIRED")
	}
	ctx, cancel := context.WithCancel(parent)
	done := make(chan struct{})
	go func() {
		defer close(done)
		expiry := task.LeaseExpiresAt
		finalLease := false
		for {
			remaining := time.Until(expiry)
			if remaining <= 0 {
				cancel()
				return
			}
			renewer, canRenew := client.(discoveryLeaseClient)
			delay := remaining
			if canRenew && !finalLease {
				delay = remaining / 3
				if delay > time.Minute {
					delay = time.Minute
				}
			}
			timer := time.NewTimer(delay)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
			if !canRenew || finalLease {
				cancel()
				return
			}
			renewalCtx, stop := context.WithDeadline(ctx, expiry)
			lease, err := renewer.RenewDiscoveryLease(renewalCtx, task.RequestID, task.AssignmentVersion)
			stop()
			if err != nil || lease.RequestID != task.RequestID || lease.AssignmentVersion != task.AssignmentVersion || !lease.LeaseExpiresAt.After(time.Now()) || lease.LeaseExpiresAt.Before(expiry) {
				cancel()
				return
			}
			finalLease = lease.LeaseExpiresAt.Equal(expiry)
			expiry = lease.LeaseExpiresAt
		}
	}()
	return ctx, func() { cancel(); <-done }, nil
}
