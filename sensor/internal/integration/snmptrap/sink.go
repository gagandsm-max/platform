package snmptrap

import (
	"context"
	"encoding/json"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"platform/sensor/internal/spool"
)

type SpoolAppender interface {
	Append(spool.AppendRequest) (spool.Record, error)
}

type SinkConfig struct {
	SensorID         string
	MaxEnvelopeBytes int
	Bindings         *BindingRegistry
}

func (c SinkConfig) Validate() error {
	if strings.TrimSpace(c.SensorID) == "" || len(c.SensorID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "trap Sensor ID is required"}
	}
	if c.Bindings == nil {
		return &Error{Code: CodeInvalidConfig, Message: "trap binding registry is required"}
	}
	if c.MaxEnvelopeBytes <= 0 {
		return &Error{Code: CodeInvalidConfig, Message: "trap envelope bound must be positive"}
	}
	return nil
}

type DurableSink struct {
	cfg         SinkConfig
	spool       SpoolAppender
	mu          sync.Mutex
	degraded    bool
	lastErr     ErrorCode
	quarantined atomic.Uint64
	accepted    atomic.Uint64
}

type SinkSnapshot struct {
	Degraded      bool
	LastErrorCode ErrorCode
	Quarantined   uint64
	Accepted      uint64
}

func NewDurableSink(cfg SinkConfig, durable SpoolAppender) (*DurableSink, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if durable == nil {
		return nil, &Error{Code: CodeInvalidConfig, Message: "durable trap spool is required"}
	}
	return &DurableSink{cfg: cfg, spool: durable}, nil
}

func (s *DurableSink) Snapshot() SinkSnapshot {
	if s == nil {
		return SinkSnapshot{Degraded: true, LastErrorCode: CodeStorageUnavailable}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return SinkSnapshot{
		Degraded: s.degraded, LastErrorCode: s.lastErr,
		Quarantined: s.quarantined.Load(), Accepted: s.accepted.Load(),
	}
}

type AcceptedTrap struct {
	Lookup    BindingLookup
	Version   string
	Community string
	Variables []TrapVarBind
	RawBytes  int
	ReceivedAt time.Time
}

type TrapVarBind struct {
	OID   string `json:"oid"`
	Type  string `json:"type"`
	Value string `json:"value"`
}

func (s *DurableSink) Accept(ctx context.Context, trap AcceptedTrap) error {
	if s == nil {
		return &Error{Code: CodeStorageUnavailable, Message: "durable trap sink is not initialized"}
	}
	if err := contextError(ctx); err != nil {
		return err
	}
	resolution, err := s.cfg.Bindings.Resolve(trap.Lookup)
	if err != nil {
		return s.quarantine(ctx, trap, err)
	}
	if trap.ReceivedAt.IsZero() {
		trap.ReceivedAt = time.Now().UTC()
	}
	env := map[string]any{
		"schemaVersion":    1,
		"sensorId":         s.cfg.SensorID,
		"tenantId":         resolution.TenantID,
		"notifierEntityId": resolution.NotifierEntityID,
		"snmpVersion":      trap.Version,
		"community":        "", // never persist community secrets in durable evidence
		"varBindCount":     len(trap.Variables),
		"varBinds":         trap.Variables,
		"rawBytes":         trap.RawBytes,
		"sourceAddr":       trap.Lookup.SourceAddr.String(),
		"sourcePort":       trap.Lookup.SourcePort,
		"collectorAddr":    trap.Lookup.CollectorAddr.String(),
		"collectorPort":    trap.Lookup.CollectorPort,
		"receivedAt":       trap.ReceivedAt.UTC().Format(time.RFC3339Nano),
	}
	_ = trap.Community // intentional: accepted for parse/auth decisions only
	encoded, err := json.Marshal(env)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "trap envelope could not be encoded", Cause: err}
	}
	if len(encoded) > s.cfg.MaxEnvelopeBytes {
		return &Error{Code: CodeResourceLimit, Message: "encoded trap envelope exceeds configured bound"}
	}
	_, err = s.spool.Append(spool.AppendRequest{
		Class: spool.ClassEvent, Type: RecordTypeV2cTrap, Payload: encoded, CreatedAt: trap.ReceivedAt,
	})
	if err != nil {
		mapped := mapSpoolError(err)
		s.setFailure(CodeOf(mapped))
		return mapped
	}
	s.accepted.Add(1)
	s.clearFailure()
	return nil
}

func (s *DurableSink) quarantine(ctx context.Context, trap AcceptedTrap, resolveErr error) error {
	if err := contextError(ctx); err != nil {
		return err
	}
	code := CodeOf(resolveErr)
	qType := RecordTypeQuarantineUnbound
	if code == CodeSourceAmbiguous {
		qType = RecordTypeQuarantineAmbiguous
	} else if code == "" {
		code = CodeSourceUnbound
	}
	receivedAt := trap.ReceivedAt
	if receivedAt.IsZero() {
		receivedAt = time.Now().UTC()
	}
	env := map[string]any{
		"schemaVersion":  1,
		"disposition":    "QUARANTINE",
		"reasonCode":     string(code),
		"sensorId":       s.cfg.SensorID,
		"snmpVersion":    trap.Version,
		"varBindCount":   len(trap.Variables),
		"rawBytes":       trap.RawBytes,
		"sourceAddr":     trap.Lookup.SourceAddr.String(),
		"sourcePort":     trap.Lookup.SourcePort,
		"collectorAddr":  trap.Lookup.CollectorAddr.String(),
		"collectorPort":  trap.Lookup.CollectorPort,
		"receivedAt":     receivedAt.UTC().Format(time.RFC3339Nano),
	}
	encoded, err := json.Marshal(env)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "trap quarantine envelope could not be encoded", Cause: err}
	}
	if len(encoded) > s.cfg.MaxEnvelopeBytes {
		return &Error{Code: CodeResourceLimit, Message: "encoded trap quarantine envelope exceeds configured bound"}
	}
	_, err = s.spool.Append(spool.AppendRequest{
		Class: spool.ClassOperational, Type: qType, Payload: encoded, CreatedAt: receivedAt,
	})
	if err != nil {
		mapped := mapSpoolError(err)
		s.setFailure(CodeOf(mapped))
		return mapped
	}
	s.quarantined.Add(1)
	s.clearFailure()
	return nil
}

func mapSpoolError(err error) error {
	switch spool.CodeOf(err) {
	case spool.CodeProtection:
		return &Error{Code: CodeStorageProtection, Message: "trap spool rejected at storage-protection boundary", Cause: err}
	case spool.CodeCorruption, spool.CodeSequence, spool.CodeUnsafePath:
		return &Error{Code: CodeStorageCorruption, Message: "trap spool integrity is degraded", Cause: err}
	case spool.CodeInvalidRecord:
		return &Error{Code: CodeResourceLimit, Message: "trap record exceeds spool payload bounds", Cause: err}
	default:
		return &Error{Code: CodeStorageUnavailable, Message: "trap spool append failed", Cause: err}
	}
}

func contextError(ctx context.Context) error {
	if ctx == nil || ctx.Err() == nil {
		return nil
	}
	return &Error{Code: CodeCancelled, Message: "trap sink cancelled", Cause: ctx.Err()}
}

func (s *DurableSink) setFailure(code ErrorCode) {
	s.mu.Lock()
	s.degraded = true
	s.lastErr = code
	s.mu.Unlock()
}

func (s *DurableSink) clearFailure() {
	s.mu.Lock()
	s.degraded = false
	s.lastErr = ""
	s.mu.Unlock()
}
