//go:build windows

package main

import (
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/windows/svc"
)

// Public-safe bounded advisory SCM backpressure & defensive-edge fixture for
// PR #324 / BUILD-013 against unmodified windowsSCMHandler.Execute.
//
// Scope boundaries:
//   - Exercises the actual windowsSCMHandler.Execute <-> scmAdapter.runSCMSession path.
//   - Distinguishes ordinary external blocking while the SCM status channel receiver is
//     stalled from an internal deadlock cycle that persists AFTER the receiver resumes.
//   - Treats closed request channel (r) separately as a defensive API edge: upstream
//     golang.org/x/sys/windows/svc.Run creates cmdsToHandler without closing it under
//     normal Windows service dispatch.

func assertOrderedSCMLifecycleStates(t *testing.T, states []svc.State, wantRunning bool) {
	t.Helper()
	if len(states) == 0 {
		t.Fatal("expected at least StartPending state, got none")
	}
	if states[0] != svc.StartPending {
		t.Fatalf("first SCM state=%v want %v (all=%v)", states[0], svc.StartPending, states)
	}
	sawRunning := false
	sawStopPending := false
	for i, st := range states {
		if st == svc.Stopped {
			t.Fatalf("windowsSCMHandler forwarded terminal STOPPED at index %d (all=%v)", i, states)
		}
		if st == svc.Running {
			if sawStopPending {
				t.Fatalf("unexpected RUNNING state after STOP_PENDING at index %d (all=%v)", i, states)
			}
			sawRunning = true
		}
		if st == svc.StopPending {
			sawStopPending = true
		}
	}
	if wantRunning && (!sawRunning || !sawStopPending) {
		t.Fatalf("incomplete lifecycle ordering: sawRunning=%v sawStopPending=%v states=%v",
			sawRunning, sawStopPending, states)
	}
}

func TestPR324Advisory_OrdinaryExternalStatusStallBlocksThenRecoversAfterResume(t *testing.T) {
	life := &fakeLifecycle{}
	handler := &windowsSCMHandler{adapter: newSCMAdapter(life, testLogger())}
	r := make(chan svc.ChangeRequest, 2)
	changes := make(chan svc.Status) // unbuffered: models synchronous Win32 SetServiceStatus receiver

	type execResult struct {
		specific bool
		code     uint32
	}
	done := make(chan execResult, 1)
	go func() {
		ss, ec := handler.Execute(nil, r, changes)
		done <- execResult{specific: ss, code: ec}
	}()

	// Phase 1: Observe StartPending, then deliberately stall the external receiver
	// so Execute blocks on `changes <- Running` (ordinary external backpressure).
	var states []svc.State
	select {
	case st := <-changes:
		if st.State == svc.Stopped {
			t.Fatal("unexpected terminal STOPPED on initial status")
		}
		states = append(states, st.State)
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for initial StartPending status")
	}

	// Verify session has not returned while external status receiver is stalled
	// and StartPending -> Running cannot complete through Execute until resume.
	stallWindow := time.NewTimer(60 * time.Millisecond)
	defer stallWindow.Stop()
	select {
	case got := <-done:
		t.Fatalf("handler exited prematurely while external status receiver stalled: %+v", got)
	case <-stallWindow.C:
	}

	// Phase 2: Enqueue Stop and resume external status receiver consumption.
	select {
	case r <- svc.ChangeRequest{Cmd: svc.Stop}:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out sending Stop after stall")
	}

	deadline := time.NewTimer(3 * time.Second)
	defer deadline.Stop()
	for {
		select {
		case st := <-changes:
			states = append(states, st.State)
		case got := <-done:
			for {
				select {
				case st := <-changes:
					states = append(states, st.State)
				default:
					if got.specific || got.code != 0 {
						t.Fatalf("unexpected non-zero exit after resume: %+v", got)
					}
					if life.startCalls.Load() != 1 || life.stopCalls.Load() != 1 {
						t.Fatalf("unexpected call counts start=%d stop=%d",
							life.startCalls.Load(), life.stopCalls.Load())
					}
					assertOrderedSCMLifecycleStates(t, states, true)
					return
				}
			}
		case <-deadline.C:
			t.Fatalf("ordinary external stall did not recover after receiver resumed; states=%v", states)
		}
	}
}

func TestPR324Advisory_StallResumeControlBurstRecoversWithoutPersistentCycle(t *testing.T) {
	const interrogateBurst = 24 // exceeds requests(cap=4) + statuses(cap=16) combined
	life := &fakeLifecycle{}
	handler := &windowsSCMHandler{adapter: newSCMAdapter(life, testLogger())}
	r := make(chan svc.ChangeRequest, 32)
	changes := make(chan svc.Status)

	type execResult struct {
		specific bool
		code     uint32
	}
	done := make(chan execResult, 1)
	go func() {
		ss, ec := handler.Execute(nil, r, changes)
		done <- execResult{specific: ss, code: ec}
	}()

	// Preload burst exceeding requests(4) + statuses(16) before resuming receiver.
	senderDone := make(chan error, 1)
	go func() {
		sendDeadline := time.NewTimer(2 * time.Second)
		defer sendDeadline.Stop()
		for i := 0; i < interrogateBurst; i++ {
			select {
			case r <- svc.ChangeRequest{Cmd: svc.Interrogate}:
			case <-sendDeadline.C:
				senderDone <- errors.New("timed out queuing interrogate burst before resume recovery")
				return
			}
		}
		select {
		case r <- svc.ChangeRequest{Cmd: svc.Stop}:
			senderDone <- nil
		case <-sendDeadline.C:
			senderDone <- errors.New("timed out queuing final Stop after burst")
		}
	}()

	// Keep receiver deliberately paused briefly while burst begins, then resume unconditionally.
	time.Sleep(30 * time.Millisecond)

	var (
		mu     sync.Mutex
		states []svc.State
	)
	stopDrain := make(chan struct{})
	drainDone := make(chan struct{})
	go func() {
		defer close(drainDone)
		for {
			select {
			case st := <-changes:
				mu.Lock()
				states = append(states, st.State)
				mu.Unlock()
			case <-stopDrain:
				return
			}
		}
	}()

	deadline := time.NewTimer(3 * time.Second)
	defer deadline.Stop()

	var got execResult
	select {
	case got = <-done:
	case <-deadline.C:
		close(stopDrain)
		<-drainDone
		mu.Lock()
		snap := append([]svc.State(nil), states...)
		mu.Unlock()
		t.Fatalf("persistent cycle suspected: Execute did not return within deadline after receiver resumed (states=%d stopCalls=%d)",
			len(snap), life.stopCalls.Load())
	}

	if err := <-senderDone; err != nil {
		close(stopDrain)
		<-drainDone
		t.Fatalf("burst sender failed: %v", err)
	}

	// Drain any trailing buffered statuses before closing receiver.
	drainWait := time.NewTimer(50 * time.Millisecond)
	for draining := true; draining; {
		select {
		case st := <-changes:
			mu.Lock()
			states = append(states, st.State)
			mu.Unlock()
		case <-drainWait.C:
			draining = false
		}
	}
	drainWait.Stop()
	close(stopDrain)
	<-drainDone

	mu.Lock()
	snap := append([]svc.State(nil), states...)
	mu.Unlock()

	if got.specific || got.code != 0 {
		t.Fatalf("unexpected non-zero Execute result: %+v", got)
	}
	if life.startCalls.Load() != 1 || life.stopCalls.Load() != 1 {
		t.Fatalf("unexpected lifecycle counts: start=%d stop=%d",
			life.startCalls.Load(), life.stopCalls.Load())
	}
	assertOrderedSCMLifecycleStates(t, snap, true)
}

func TestPR324Advisory_PositiveControlUnstalledInterrogateBurstAndShutdown(t *testing.T) {
	life := &fakeLifecycle{}
	handler := &windowsSCMHandler{adapter: newSCMAdapter(life, testLogger())}
	r := make(chan svc.ChangeRequest, 8)
	changes := make(chan svc.Status, 16)

	type execResult struct {
		specific bool
		code     uint32
	}
	done := make(chan execResult, 1)
	go func() {
		ss, ec := handler.Execute(nil, r, changes)
		done <- execResult{specific: ss, code: ec}
	}()

	var states []svc.State
	waitRunning := time.NewTimer(2 * time.Second)
	defer waitRunning.Stop()
	for len(states) < 2 {
		select {
		case st := <-changes:
			states = append(states, st.State)
		case <-waitRunning.C:
			t.Fatalf("timed out waiting for StartPending+Running; saw=%v", states)
		}
	}

	var sentStop atomic.Bool
	go func() {
		for i := 0; i < 24; i++ {
			r <- svc.ChangeRequest{Cmd: svc.Interrogate}
		}
		sentStop.Store(true)
		r <- svc.ChangeRequest{Cmd: svc.Shutdown}
	}()

	deadline := time.NewTimer(3 * time.Second)
	defer deadline.Stop()
	for {
		select {
		case st := <-changes:
			states = append(states, st.State)
		case got := <-done:
			for {
				select {
				case st := <-changes:
					states = append(states, st.State)
				default:
					if got.specific || got.code != 0 {
						t.Fatalf("unexpected non-zero exit: %+v", got)
					}
					if !sentStop.Load() || life.stopCalls.Load() != 1 {
						t.Fatalf("shutdown invariant failed sentStop=%v stopCalls=%d",
							sentStop.Load(), life.stopCalls.Load())
					}
					assertOrderedSCMLifecycleStates(t, states, true)
					return
				}
			}
		case <-deadline.C:
			t.Fatalf("timed out during positive unstalled burst; states=%v", states)
		}
	}
}

// TestPR324Advisory_ClosedRequestChannelDefensiveEdge covers a caller closing `r`
// while a bounded StartPending session terminates cleanly via Start error.
// DEFENSIVE EDGE ONLY: upstream x/sys/windows/svc.Run does not close cmdsToHandler.
func TestPR324Advisory_ClosedRequestChannelDefensiveEdge(t *testing.T) {
	life := &fakeLifecycle{
		startDelay: 40 * time.Millisecond,
		startErr:   errors.New("bounded defensive startup error"),
	}
	handler := &windowsSCMHandler{adapter: newSCMAdapter(life, testLogger())}
	r := make(chan svc.ChangeRequest)
	changes := make(chan svc.Status, 16)

	type execResult struct {
		specific bool
		code     uint32
	}
	done := make(chan execResult, 1)
	go func() {
		ss, ec := handler.Execute(nil, r, changes)
		done <- execResult{specific: ss, code: ec}
	}()

	// Confirm StartPending is emitted, then close r (defensive caller edge).
	select {
	case st := <-changes:
		if st.State != svc.StartPending {
			t.Fatalf("initial state=%v want StartPending", st.State)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for StartPending")
	}
	close(r)

	deadline := time.NewTimer(2 * time.Second)
	defer deadline.Stop()
	select {
	case got := <-done:
		var extra []svc.State
		for {
			select {
			case st := <-changes:
				if st.State == svc.Stopped {
					t.Fatalf("unexpected terminal STOPPED on changes after closed-r exit")
				}
				extra = append(extra, st.State)
			default:
				if !got.specific || got.code != exitCodeStartFailed {
					t.Fatalf("unexpected exit for start error with closed r: %+v extra=%v", got, extra)
				}
				if life.startCalls.Load() != 1 || life.stopCalls.Load() != 0 {
					t.Fatalf("unexpected counts start=%d stop=%d",
						life.startCalls.Load(), life.stopCalls.Load())
				}
				return
			}
		}
	case <-deadline.C:
		t.Fatal("Execute did not exit cleanly within deadline after Start failure when r was closed")
	}
}
