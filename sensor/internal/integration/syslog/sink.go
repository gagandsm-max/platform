package syslogintegration

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"platform/sensor/internal/integration/typedwire"
	"platform/sensor/internal/observation"
	protocolsyslog "platform/sensor/internal/protocol/syslog"
	"platform/sensor/internal/spool"
)

const RecordTypeSyslogEvent = "SYSLOG_EVENT"

type SpoolAppender interface {
	Append(spool.AppendRequest) (spool.Record, error)
}

type SinkConfig struct {
	SensorID         string
	MaxEventBytes    int
	MaxEnvelopeBytes int
	Bindings         *BindingRegistry
}

func (c SinkConfig) Validate() error {
	if strings.TrimSpace(c.SensorID) == "" || len(c.SensorID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "Syslog Sensor ID is required and must be within envelope bounds"}
	}
	if c.Bindings == nil {
		return &Error{Code: CodeInvalidConfig, Message: "Syslog source binding registry is required"}
	}
	if c.MaxEventBytes <= 0 || c.MaxEnvelopeBytes <= 0 || c.MaxEnvelopeBytes <= c.MaxEventBytes {
		return &Error{Code: CodeInvalidConfig, Message: "Syslog event and envelope bounds are invalid"}
	}
	return nil
}

type SinkSnapshot struct {
	Degraded      bool
	LastErrorCode ErrorCode
	Quarantined   uint64
	Accepted      uint64
}

type DurableSink struct {
	cfg         SinkConfig
	parser      protocolsyslog.ParserConfig
	spool       SpoolAppender
	mu          sync.RWMutex
	degraded    bool
	lastErr     ErrorCode
	quarantined atomic.Uint64
	accepted    atomic.Uint64
}

func NewDurableSink(cfg SinkConfig, parser protocolsyslog.ParserConfig, durable SpoolAppender) (*DurableSink, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if err := parser.Validate(); err != nil {
		return nil, err
	}
	if durable == nil {
		return nil, &Error{Code: CodeInvalidConfig, Message: "durable Syslog spool is required"}
	}
	return &DurableSink{cfg: cfg, parser: parser, spool: durable}, nil
}

func (s *DurableSink) Snapshot() SinkSnapshot {
	if s == nil {
		return SinkSnapshot{Degraded: true, LastErrorCode: CodeStorageUnavailable}
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	return SinkSnapshot{
		Degraded: s.degraded, LastErrorCode: s.lastErr,
		Quarantined: s.quarantined.Load(), Accepted: s.accepted.Load(),
	}
}

func (s *DurableSink) Accept(ctx context.Context, event protocolsyslog.Event) error {
	if s == nil {
		return &Error{Code: CodeStorageUnavailable, Message: "durable Syslog sink is not initialized"}
	}
	if err := contextError(ctx); err != nil {
		return err
	}
	lookup := lookupFromSourceAddress(s.cfg.SensorID, event.Source.Address)
	resolution, err := s.cfg.Bindings.Resolve(lookup)
	if err != nil {
		return s.quarantine(ctx, event, lookup, err)
	}
	eventPayload, err := protocolsyslog.EncodeEvent(event, s.cfg.MaxEventBytes, s.parser)
	if err != nil {
		if protocolsyslog.CodeOf(err) == protocolsyslog.CodeResourceLimit {
			return &Error{Code: CodeResourceLimit, Message: "normalized Syslog event exceeds configured durable bound", Cause: err}
		}
		return &Error{Code: CodeInternal, Message: "normalized Syslog event could not be encoded", Cause: err}
	}
	env := observation.EventEnvelope{
		SchemaVersion: observation.EventEnvelopeSchemaVersion,
		ReceivedAt:    event.ReceivedAt,
		EventTime:     event.EventTime,
		Source: observation.EventSource{
			SensorID: s.cfg.SensorID, TenantID: resolution.TenantID, EntityID: resolution.SourceEntityID,
			Transport: string(event.Source.Transport), SourceAddress: event.Source.Address,
		},
		Protocol: "SYSLOG", Format: string(event.Format), Quality: string(event.Quality), StatusCode: string(event.StatusCode),
		PayloadSchemaVersion: event.SchemaVersion, Payload: eventPayload,
	}
	encoded, err := observation.EncodeEventEnvelope(env, s.cfg.MaxEnvelopeBytes, s.cfg.MaxEventBytes)
	if err != nil {
		var envelopeErr *observation.EventEnvelopeError
		if errors.As(err, &envelopeErr) && envelopeErr.Code == observation.EventEnvelopeResourceLimit {
			return &Error{Code: CodeResourceLimit, Message: "encoded Syslog event envelope exceeds configured bound", Cause: err}
		}
		return &Error{Code: CodeInternal, Message: "Syslog event envelope could not be encoded", Cause: err}
	}
	if err := contextError(ctx); err != nil {
		return err
	}
	wireSize, wireErr := typedwire.MaximumRecordSize(spool.AppendRequest{Class: spool.ClassSyslog, Type: RecordTypeSyslogEvent, Payload: encoded, CreatedAt: event.ReceivedAt})
	if wireErr != nil || wireSize > typedwire.MaxRecordBytes {
		s.setFailure(CodeResourceLimit)
		return &Error{Code: CodeResourceLimit, Message: "typed Syslog record exceeds Core serialized wire bound", Cause: wireErr}
	}
	_, err = s.spool.Append(spool.AppendRequest{Class: spool.ClassSyslog, Type: RecordTypeSyslogEvent, Payload: encoded, CreatedAt: event.ReceivedAt})
	if err != nil {
		mapped := mapSpoolError(err)
		s.setFailure(CodeOf(mapped))
		return mapped
	}
	s.accepted.Add(1)
	s.clearFailure()
	return nil
}

func (s *DurableSink) quarantine(ctx context.Context, event protocolsyslog.Event, lookup BindingLookup, resolveErr error) error {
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
	createdAt := event.ReceivedAt
	if createdAt.IsZero() {
		createdAt = time.Now().UTC()
	}
	env := map[string]any{
		"schemaVersion": 1,
		"disposition":   "QUARANTINE",
		"reasonCode":    string(code),
		"sensorId":      s.cfg.SensorID,
		"sourceAddr":    lookup.SourceAddr.String(),
		"sourcePort":    lookup.SourcePort,
		"sourceAddress": event.Source.Address,
		"transport":     string(event.Source.Transport),
		"receivedAt":    createdAt.UTC().Format(time.RFC3339Nano),
	}
	encoded, err := json.Marshal(env)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "Syslog quarantine envelope could not be encoded", Cause: err}
	}
	if len(encoded) > s.cfg.MaxEnvelopeBytes {
		return &Error{Code: CodeResourceLimit, Message: "encoded Syslog quarantine envelope exceeds configured bound"}
	}
	_, err = s.spool.Append(spool.AppendRequest{
		Class: spool.ClassOperational, Type: qType, Payload: encoded, CreatedAt: createdAt,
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
		return &Error{Code: CodeStorageProtection, Message: "Syslog durable spool rejected the event at the storage-protection boundary", Cause: err}
	case spool.CodeCorruption, spool.CodeSequence, spool.CodeUnsafePath:
		return &Error{Code: CodeStorageCorruption, Message: "Syslog durable spool integrity is degraded", Cause: err}
	case spool.CodeInvalidRecord:
		return &Error{Code: CodeResourceLimit, Message: "Syslog durable record exceeds spool payload bounds", Cause: err}
	case spool.CodeClosed, spool.CodeIO, spool.CodeInvalidConfig, spool.CodeUnsafeLegacyAPI:
		return &Error{Code: CodeStorageUnavailable, Message: "Syslog durable spool is unavailable", Cause: err}
	default:
		return &Error{Code: CodeStorageUnavailable, Message: "Syslog durable spool append failed", Cause: err}
	}
}

func contextError(ctx context.Context) error {
	if ctx == nil {
		return nil
	}
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return &Error{Code: CodeDeadlineExceeded, Message: "Syslog durable sink deadline exceeded", Cause: ctx.Err()}
	}
	if errors.Is(ctx.Err(), context.Canceled) {
		return &Error{Code: CodeCancelled, Message: "Syslog durable sink cancelled", Cause: ctx.Err()}
	}
	return nil
}

func (s *DurableSink) setFailure(code ErrorCode) {
	s.mu.Lock()
	s.degraded = true
	s.lastErr = code
	s.mu.Unlock()
}
func (s *DurableSink) clearFailure() { s.mu.Lock(); s.degraded = false; s.mu.Unlock() }
