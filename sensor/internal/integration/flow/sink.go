package flowintegration

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
)

const (
	RecordTypeNetFlowV5Packet = "NETFLOW_V5_PACKET"
	RecordTypeNetFlowV9Packet = "NETFLOW_V9_PACKET"
	RecordTypeIPFIXPacket     = "IPFIX_PACKET"
	RecordTypeSFlowV5Packet   = "SFLOW_V5_PACKET"

	// MaxCoreSafeEnvelopeBytes caps the encoded flow envelope so its base64-wrapped
	// JSON record stays strictly under Core's 512 KiB per-record limit (524288 bytes).
	MaxCoreSafeEnvelopeBytes = 384*1024 - 1024
)

type SpoolAppender interface {
	Append(spool.AppendRequest) (spool.Record, error)
}

type SinkConfig struct {
	SensorID         string
	IngressContext   string
	MaxPacketBytes   int
	MaxEnvelopeBytes int
	// Bindings is the sole tenant authority source. An empty registry drops
	// unbound exporters instead of inventing tenant scope from UDP peer fields.
	Bindings *BindingRegistry
}

func (c SinkConfig) Validate() error {
	if strings.TrimSpace(c.SensorID) == "" || len(c.SensorID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "Flow Sensor ID is required and must be within envelope bounds"}
	}
	if c.Bindings == nil {
		return &Error{Code: CodeInvalidConfig, Message: "Flow exporter binding registry is required"}
	}
	if c.MaxPacketBytes <= 0 || c.MaxEnvelopeBytes <= 0 {
		return &Error{Code: CodeInvalidConfig, Message: "Flow packet and envelope bounds must be explicitly positive"}
	}
	return nil
}

type DurableSink struct {
	cfg              SinkConfig
	spool            SpoolAppender
	mu               sync.Mutex
	degraded         bool
	lastErr          ErrorCode
	quarantined      atomic.Uint64
	unboundDropped   atomic.Uint64
	ambiguousDropped atomic.Uint64
	acceptedFlow     atomic.Uint64
	oversizedDropped atomic.Uint64
}

type SinkSnapshot struct {
	Degraded         bool
	LastErrorCode    ErrorCode
	Quarantined      uint64
	UnboundDropped   uint64
	AmbiguousDropped uint64
	UnboundReason    ErrorCode
	AcceptedFlow     uint64
	OversizedDropped uint64
}

func NewDurableSink(cfg SinkConfig, durable SpoolAppender) (*DurableSink, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if durable == nil {
		return nil, &Error{Code: CodeInvalidConfig, Message: "durable Flow spool is required"}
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
		Degraded:         s.degraded,
		LastErrorCode:    s.lastErr,
		Quarantined:      s.quarantined.Load(),
		UnboundDropped:   s.unboundDropped.Load(),
		AmbiguousDropped: s.ambiguousDropped.Load(),
		UnboundReason:    CodeExporterUnbound,
		AcceptedFlow:     s.acceptedFlow.Load(),
		OversizedDropped: s.oversizedDropped.Load(),
	}
}

func (s *DurableSink) AcceptV5(ctx context.Context, pkt *protocolflow.PacketV5) error {
	if s == nil {
		return &Error{Code: CodeStorageUnavailable, Message: "durable Flow sink is not initialized"}
	}
	if pkt == nil {
		return &Error{Code: CodeInvalidConfig, Message: "NetFlow v5 packet is required"}
	}
	return s.acceptResolved(ctx, string(protocolflow.ProtocolNetFlowV5), RecordTypeNetFlowV5Packet, len(pkt.Records), pkt.Transport.ReceivedAt, lookupFromV5(pkt), pkt)
}

func (s *DurableSink) AcceptV9(ctx context.Context, pkt *protocolflow.V9RecordPacket) error {
	if s == nil {
		return &Error{Code: CodeStorageUnavailable, Message: "durable Flow sink is not initialized"}
	}
	if pkt == nil {
		return &Error{Code: CodeInvalidConfig, Message: "NetFlow v9 packet is required"}
	}
	recordCount := 0
	for _, set := range pkt.Sets {
		recordCount += set.Count
	}
	return s.acceptResolved(ctx, string(protocolflow.ProtocolNetFlowV9), RecordTypeNetFlowV9Packet, recordCount, pkt.ReceivedAt, lookupFromV9(pkt, s.cfg.SensorID, s.cfg.IngressContext), decodeV9(pkt))
}

func (s *DurableSink) AcceptIPFIX(ctx context.Context, pkt *protocolflow.IPFIXRecordPacket) error {
	if s == nil {
		return &Error{Code: CodeStorageUnavailable, Message: "durable Flow sink is not initialized"}
	}
	if pkt == nil {
		return &Error{Code: CodeInvalidConfig, Message: "IPFIX packet is required"}
	}
	recordCount := 0
	for _, set := range pkt.DataSets {
		if set != nil {
			recordCount += len(set.Records)
		}
	}
	return s.acceptResolved(ctx, string(protocolflow.ProtocolIPFIX), RecordTypeIPFIXPacket, recordCount, pkt.ReceivedAt, lookupFromIPFIX(pkt, s.cfg.SensorID, s.cfg.IngressContext), decodeIPFIX(pkt))
}

func (s *DurableSink) AcceptSFlow(ctx context.Context, obs *protocolflow.SFlowV5Observation) error {
	if s == nil {
		return &Error{Code: CodeStorageUnavailable, Message: "durable Flow sink is not initialized"}
	}
	if obs == nil || obs.Datagram == nil {
		return &Error{Code: CodeInvalidConfig, Message: "sFlow v5 observation is required"}
	}
	return s.acceptResolved(ctx, string(protocolflow.ProtocolSFlowV5), RecordTypeSFlowV5Packet, len(obs.Datagram.Samples), time.Now().UTC(), lookupFromSFlow(obs, s.cfg.SensorID, s.cfg.IngressContext), decodeSFlow(obs))
}

func (s *DurableSink) acceptResolved(ctx context.Context, protocol, recordType string, recordCount int, createdAt time.Time, lookup BindingLookup, packet any) error {
	resolution, err := s.cfg.Bindings.Resolve(lookup)
	if err != nil {
		// Unconfigured and conflicting-authority sources are counted and dropped
		// without writing quarantine envelopes into the shared upload spool,
		// and a drop must not clear an earlier storage failure.
		switch CodeOf(err) {
		case CodeExporterUnbound:
			return s.dropRejected(ctx, &s.unboundDropped)
		case CodeExporterAmbiguous:
			return s.dropRejected(ctx, &s.ambiguousDropped)
		default:
			return s.quarantine(ctx, protocol, recordType, createdAt, lookup, err)
		}
	}
	return s.appendNormalized(ctx, protocol, recordType, recordCount, createdAt, resolution, packet)
}

func (s *DurableSink) dropRejected(ctx context.Context, counter *atomic.Uint64) error {
	if err := contextError(ctx); err != nil {
		return err
	}
	counter.Add(1)
	return nil
}

func (s *DurableSink) quarantine(ctx context.Context, protocol, attemptedType string, createdAt time.Time, lookup BindingLookup, resolveErr error) error {
	if err := contextError(ctx); err != nil {
		return err
	}
	code := CodeOf(resolveErr)
	qType := RecordTypeQuarantineUnbound
	if code == CodeExporterAmbiguous {
		qType = RecordTypeQuarantineAmbiguous
	} else if code == "" {
		code = CodeExporterUnbound
	}
	if createdAt.IsZero() {
		createdAt = time.Now().UTC()
	}
	env := map[string]any{
		"schemaVersion":    1,
		"disposition":      "QUARANTINE",
		"reasonCode":       string(code),
		"protocol":         protocol,
		"attemptedType":    attemptedType,
		"sensorId":         s.cfg.SensorID,
		"ingressContext":   s.cfg.IngressContext,
		"receivedAt":       createdAt.UTC().Format(time.RFC3339Nano),
		"exporterAddr":     lookup.ExporterAddr.String(),
		"exporterPort":     lookup.ExporterPort,
		"collectorAddr":    lookup.CollectorAddr.String(),
		"collectorPort":    lookup.CollectorPort,
		// Tenant authority is intentionally omitted — unbound traffic must not
		// be attributed to any customer tenant.
	}
	encoded, err := json.Marshal(env)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "Flow quarantine envelope could not be encoded", Cause: err}
	}
	if len(encoded) > s.cfg.MaxEnvelopeBytes {
		s.oversizedDropped.Add(1)
		return &Error{Code: CodeResourceLimit, Message: "encoded Flow quarantine envelope exceeds configured bound"}
	}
	_, err = s.spool.Append(spool.AppendRequest{
		Class:     spool.ClassOperational,
		Type:      qType,
		Payload:   encoded,
		CreatedAt: createdAt,
	})
	if err != nil {
		mapped := mapSpoolError(err)
		s.setFailure(CodeOf(mapped))
		return mapped
	}
	s.quarantined.Add(1)
	s.clearFailure()
	// Quarantine is a successful local acceptance of unbound evidence; the UDP
	// receiver must not treat it as sink failure. Return nil after durable write.
	return nil
}

func (s *DurableSink) appendNormalized(ctx context.Context, protocol, recordType string, recordCount int, createdAt time.Time, resolution BindingResolution, packet any) error {
	if err := contextError(ctx); err != nil {
		return err
	}
	// NetFlow v5 is sent as the packet; the other formats as their decoded flows. A packet that
	// decodes to no flow is kept as evidence, which Core reads as zero flows.
	body := packet
	flows, isDecoded := packet.(decoded)
	if isDecoded {
		body = flows.packet
		if len(flows.flows) > 0 {
			body = flows.flows
		}
	}
	wire, err := json.Marshal(body)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "Flow packet could not be encoded", Cause: err}
	}
	if len(wire) > s.cfg.MaxPacketBytes {
		s.oversizedDropped.Add(1)
		return &Error{Code: CodeResourceLimit, Message: "normalized Flow packet exceeds configured durable bound"}
	}
	if createdAt.IsZero() {
		createdAt = time.Now().UTC()
	}
	env := map[string]any{
		"schemaVersion":    1,
		"protocol":         protocol,
		"sensorId":         s.cfg.SensorID,
		"tenantId":         resolution.TenantID,
		"exporterEntityId": resolution.ExporterEntityID,
		"receivedAt":       createdAt.UTC().Format(time.RFC3339Nano),
		"recordCount":      recordCount,
	}
	if isDecoded {
		env["flows"] = []Tuple{}
		if len(flows.flows) > 0 {
			env["flows"] = json.RawMessage(wire)
		} else {
			env["packet"] = json.RawMessage(wire)
		}
		env["observationDomain"] = flows.domain
		env["exporterSequence"] = flows.sequence
	} else {
		env["packet"] = json.RawMessage(wire)
	}
	encoded, err := json.Marshal(env)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "Flow durable envelope could not be encoded", Cause: err}
	}
	if len(encoded) > s.cfg.MaxEnvelopeBytes {
		s.oversizedDropped.Add(1)
		return &Error{Code: CodeResourceLimit, Message: "encoded Flow envelope exceeds configured bound"}
	}
	if err := contextError(ctx); err != nil {
		return err
	}
	_, err = s.spool.Append(spool.AppendRequest{
		Class:     spool.ClassFlow,
		Type:      recordType,
		Payload:   encoded,
		CreatedAt: createdAt,
	})
	if err != nil {
		mapped := mapSpoolError(err)
		s.setFailure(CodeOf(mapped))
		return mapped
	}
	s.acceptedFlow.Add(1)
	s.clearFailure()
	return nil
}

func mapSpoolError(err error) error {
	switch spool.CodeOf(err) {
	case spool.CodeProtection:
		return &Error{Code: CodeStorageProtection, Message: "Flow durable spool rejected the packet at the storage-protection boundary", Cause: err}
	case spool.CodeCorruption, spool.CodeSequence, spool.CodeUnsafePath:
		return &Error{Code: CodeStorageCorruption, Message: "Flow durable spool integrity is degraded", Cause: err}
	case spool.CodeInvalidRecord:
		return &Error{Code: CodeResourceLimit, Message: "Flow durable record exceeds spool payload bounds", Cause: err}
	default:
		return &Error{Code: CodeStorageUnavailable, Message: "Flow durable spool append failed", Cause: err}
	}
}

func contextError(ctx context.Context) error {
	if ctx == nil || ctx.Err() == nil {
		return nil
	}
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return &Error{Code: CodeDeadlineExceeded, Message: "Flow durable sink deadline exceeded", Cause: ctx.Err()}
	}
	return &Error{Code: CodeCancelled, Message: "Flow durable sink cancelled", Cause: ctx.Err()}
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
