package flow

import (
	"fmt"
	"sync"
)

// SequenceState describes the outcome of evaluating a datagram's sequence.
type SequenceState string

const (
	SequenceStateInitial    SequenceState = "INITIAL"
	SequenceStateOK         SequenceState = "OK"
	SequenceStateGap        SequenceState = "SEQUENCE_GAP"
	SequenceStateDuplicate  SequenceState = "DUPLICATE_DATAGRAM"
	SequenceStateOutOfOrder SequenceState = "OUT_OF_ORDER"
	SequenceStateRestart    SequenceState = "EXPORTER_RESTART"
)

// SequenceOutcome records the result of evaluating an incoming datagram's sequence.
// Invariant: Sequence gaps or packet loss are telemetry quality evidence and MUST NEVER
// be treated as device down (Platform_10 §214, flow_telemetry SKILL).
type SequenceOutcome struct {
	State        SequenceState `json:"state"`
	ExpectedSeq  uint32        `json:"expectedSeq"`
	ReceivedSeq  uint32        `json:"receivedSeq"`
	MissingFlows uint32        `json:"missingFlows"`
	Message      string        `json:"message"`
}

// StreamSequenceTracker tracks sequence continuity and flow drops for a single exporter stream.
type StreamSequenceTracker struct {
	mu            sync.Mutex
	initialized   bool
	lastSeq       uint32
	lastCount     uint16
	lastUptime    uint32
	lastUnixSecs  uint32
	lastUnixNsecs uint32
	packetsSeen   uint64
	flowsSeen     uint64
	flowsLost     uint64
	restartsSeen  uint64
}

// NewStreamSequenceTracker initializes a tracker for a single flow stream.
func NewStreamSequenceTracker() *StreamSequenceTracker {
	return &StreamSequenceTracker{}
}

// Observe evaluates the header of an incoming NetFlow v5 datagram against previous stream state.
// In NetFlow v5, the header sequence number is the cumulative count of all flows exported.
// Therefore: ExpectedSeq = lastSeq + uint32(lastCount).
func (t *StreamSequenceTracker) Observe(hdr HeaderV5) SequenceOutcome {
	t.mu.Lock()
	defer t.mu.Unlock()

	if !t.initialized {
		t.initialized = true
		t.lastSeq = hdr.FlowSequence
		t.lastCount = hdr.Count
		t.lastUptime = hdr.SysUptime
		t.lastUnixSecs = hdr.UnixSecs
		t.lastUnixNsecs = hdr.UnixNsecs
		t.packetsSeen = 1
		t.flowsSeen = uint64(hdr.Count)
		return SequenceOutcome{
			State:       SequenceStateInitial,
			ReceivedSeq: hdr.FlowSequence,
			ExpectedSeq: hdr.FlowSequence,
			Message:     "initial stream datagram established",
		}
	}

	expectedSeq := t.lastSeq + uint32(t.lastCount)
	receivedSeq := hdr.FlowSequence

	// Check for potential exporter reboot / restart:
	// A reboot is characterized by device uptime dropping (SysUptime < lastUptime) and sequence resetting (receivedSeq < lastSeq).
	// Invariant: A delayed old datagram (or duplicate) also has SysUptime < lastUptime and receivedSeq < lastSeq.
	// Tracker MUST NOT mistake a delayed old packet for a confirmed reboot.
	// A confirmed reboot requires monotonically newer export clock/epoch evidence (UnixSecs/UnixNsecs).
	// If export clock evidence is ambiguous (missing, equal, or older), tracker fails closed, preserves high-water
	// state, and classifies the datagram as out-of-order/uncertain without asserting device DOWN.
	if hdr.SysUptime < t.lastUptime && receivedSeq < t.lastSeq {
		hasMonotonicEpoch := (hdr.UnixSecs > 0 && t.lastUnixSecs > 0) &&
			(hdr.UnixSecs > t.lastUnixSecs || (hdr.UnixSecs == t.lastUnixSecs && hdr.UnixNsecs > t.lastUnixNsecs))

		if hasMonotonicEpoch {
			oldUptime := t.lastUptime
			t.restartsSeen++
			t.lastSeq = hdr.FlowSequence
			t.lastCount = hdr.Count
			t.lastUptime = hdr.SysUptime
			t.lastUnixSecs = hdr.UnixSecs
			t.lastUnixNsecs = hdr.UnixNsecs
			t.packetsSeen++
			t.flowsSeen += uint64(hdr.Count)
			return SequenceOutcome{
				State:       SequenceStateRestart,
				ReceivedSeq: receivedSeq,
				ExpectedSeq: expectedSeq,
				Message:     fmt.Sprintf("exporter restarted: uptime reset from %d ms to %d ms", oldUptime, hdr.SysUptime),
			}
		}

		// Ambiguous or older epoch: do NOT reset state; classify as out-of-order and preserve high-water state
		return SequenceOutcome{
			State:       SequenceStateOutOfOrder,
			ReceivedSeq: receivedSeq,
			ExpectedSeq: expectedSeq,
			Message:     "out-of-order datagram or unconfirmed restart: export clock does not establish newer epoch; preserving high-water state",
		}
	}

	// Modular uint32 sequence difference to account for 32-bit integer rollover
	diff := receivedSeq - expectedSeq

	if diff == 0 {
		// Contiguous sequence
		t.lastSeq = hdr.FlowSequence
		t.lastCount = hdr.Count
		t.lastUptime = hdr.SysUptime
		if hdr.UnixSecs > t.lastUnixSecs || (hdr.UnixSecs == t.lastUnixSecs && hdr.UnixNsecs > t.lastUnixNsecs) {
			t.lastUnixSecs = hdr.UnixSecs
			t.lastUnixNsecs = hdr.UnixNsecs
		} else if t.lastUnixSecs == 0 && hdr.UnixSecs > 0 {
			t.lastUnixSecs = hdr.UnixSecs
			t.lastUnixNsecs = hdr.UnixNsecs
		}
		t.packetsSeen++
		t.flowsSeen += uint64(hdr.Count)
		return SequenceOutcome{
			State:       SequenceStateOK,
			ReceivedSeq: receivedSeq,
			ExpectedSeq: expectedSeq,
			Message:     "sequence contiguous",
		}
	}

	if diff < 0x80000000 {
		// Forward gap (missing flows)
		missing := diff
		t.flowsLost += uint64(missing)
		t.lastSeq = hdr.FlowSequence
		t.lastCount = hdr.Count
		t.lastUptime = hdr.SysUptime
		if hdr.UnixSecs > t.lastUnixSecs || (hdr.UnixSecs == t.lastUnixSecs && hdr.UnixNsecs > t.lastUnixNsecs) {
			t.lastUnixSecs = hdr.UnixSecs
			t.lastUnixNsecs = hdr.UnixNsecs
		} else if t.lastUnixSecs == 0 && hdr.UnixSecs > 0 {
			t.lastUnixSecs = hdr.UnixSecs
			t.lastUnixNsecs = hdr.UnixNsecs
		}
		t.packetsSeen++
		t.flowsSeen += uint64(hdr.Count)
		return SequenceOutcome{
			State:        SequenceStateGap,
			ReceivedSeq:  receivedSeq,
			ExpectedSeq:  expectedSeq,
			MissingFlows: missing,
			Message:      fmt.Sprintf("sequence gap detected: %d missing flows in transit", missing),
		}
	}

	// Negative difference (receivedSeq < expectedSeq)
	if receivedSeq == t.lastSeq {
		return SequenceOutcome{
			State:       SequenceStateDuplicate,
			ReceivedSeq: receivedSeq,
			ExpectedSeq: expectedSeq,
			Message:     "duplicate datagram sequence received",
		}
	}

	// Out-of-order or late arrival
	return SequenceOutcome{
		State:       SequenceStateOutOfOrder,
		ReceivedSeq: receivedSeq,
		ExpectedSeq: expectedSeq,
		Message:     "out-of-order or late datagram sequence",
	}
}

// Stats returns a snapshot of stream metrics.
type StreamStats struct {
	PacketsSeen  uint64 `json:"packetsSeen"`
	FlowsSeen    uint64 `json:"flowsSeen"`
	FlowsLost    uint64 `json:"flowsLost"`
	RestartsSeen uint64 `json:"restartsSeen"`
}

// Stats returns cumulative stream metrics.
func (t *StreamSequenceTracker) Stats() StreamStats {
	t.mu.Lock()
	defer t.mu.Unlock()
	return StreamStats{
		PacketsSeen:  t.packetsSeen,
		FlowsSeen:    t.flowsSeen,
		FlowsLost:    t.flowsLost,
		RestartsSeen: t.restartsSeen,
	}
}
