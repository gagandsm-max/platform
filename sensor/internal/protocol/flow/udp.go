package flow

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	netFlowV9Version uint16 = 9
	ipfixVersion     uint16 = 10
	sFlowV5Version   uint32 = 5
	defaultV9Timeout        = 30 * time.Minute
	defaultV9MaxTemplates   = 512
	defaultV9MaxFields      = 8192
	defaultV9MaxExpanded    = 1 << 20
	defaultIPFIXTimeout     = 30 * time.Minute
	defaultIPFIXMaxTemplates = 512
	defaultIPFIXMaxFields    = 8192
)

// IPFIXRecordPacket is the durable normalized IPFIX observation after template
// cache application and raw data-set expansion for one UDP message.
type IPFIXRecordPacket struct {
	Key                 IPFIXTemplateStreamKey
	ReceivedAt          time.Time
	ExportTime          uint32
	SequenceNumber      uint32
	ObservationDomainID uint32
	TemplatesApplied    int
	DataSets            []*IPFIXRawDataSet
}

// UDPConfig bounds the NetFlow/IPFIX/sFlow UDP listener (v5 + v9 durable first).
type UDPConfig struct {
	BindAddress      string
	Port             int
	MaxDatagramBytes int
	ReadTimeout      time.Duration
	ShutdownGrace    time.Duration
	SensorID         string
	IngressContext   string
}

func (c UDPConfig) Validate() error {
	if strings.TrimSpace(c.BindAddress) == "" || net.ParseIP(c.BindAddress) == nil {
		return fail(CodeInvalidConfig, "Flow UDP bind address must be an IP literal", nil)
	}
	if c.Port < 0 || c.Port > 65535 {
		return fail(CodeInvalidConfig, "Flow UDP port must be in range 0..65535", nil)
	}
	if c.MaxDatagramBytes <= 0 || c.MaxDatagramBytes > 65535 {
		return fail(CodeInvalidConfig, "Flow UDP datagram bound must be in range 1..65535 bytes", nil)
	}
	if c.ReadTimeout <= 0 {
		return fail(CodeInvalidConfig, "Flow UDP read timeout must be positive", nil)
	}
	if c.ShutdownGrace <= 0 {
		return fail(CodeInvalidConfig, "Flow UDP shutdown grace must be positive", nil)
	}
	if strings.TrimSpace(c.SensorID) == "" {
		return fail(CodeInvalidConfig, "Flow UDP Sensor ID is required", nil)
	}
	return nil
}

// PacketSink accepts parsed flow packets for durable normalization.
type PacketSink interface {
	AcceptV5(context.Context, *PacketV5) error
	AcceptV9(context.Context, *V9RecordPacket) error
	AcceptIPFIX(context.Context, *IPFIXRecordPacket) error
	AcceptSFlow(context.Context, *SFlowV5Observation) error
}

type UDPReceiverState string

const (
	UDPReceiverStopped  UDPReceiverState = "STOPPED"
	UDPReceiverRunning  UDPReceiverState = "RUNNING"
	UDPReceiverDraining UDPReceiverState = "DRAINING"
	UDPReceiverFailed   UDPReceiverState = "FAILED"
)

// UDPReceiver listens for flow datagrams and delivers durable NetFlow v5/v9,
// IPFIX and sFlow v5 observations to a sink. J-Flow has no proprietary parser:
// exporters are admitted only when the wire format is NetFlow or IPFIX.
type UDPReceiver struct {
	cfg    UDPConfig
	parser *Parser
	sink   PacketSink

	mu      sync.RWMutex
	state   UDPReceiverState
	started bool
	conn    *net.UDPConn
	cancel  context.CancelFunc
	done    chan struct{}
	v9    map[string]*v9StreamSlot
	ipfix map[string]*ipfixStreamSlot
	sflow map[string]*sflowStreamSlot

	datagramsReceived atomic.Uint64
	parsedV5          atomic.Uint64
	parsedV9          atomic.Uint64
	parsedIPFIX       atomic.Uint64
	parsedSFlow       atomic.Uint64
	unsupported       atomic.Uint64
	malformed         atomic.Uint64
	sinkSuccess       atomic.Uint64
	sinkFailure       atomic.Uint64
}

type v9StreamSlot struct {
	stream *V9Stream
	key    V9StreamKey
}

type ipfixStreamSlot struct {
	cache *IPFIXTemplateCache
	key   IPFIXTemplateStreamKey
}

type sflowStreamSlot struct {
	stream *SFlowV5Stream
	key    SFlowV5StreamKey
}

type UDPReceiverSnapshot struct {
	State             UDPReceiverState
	DatagramsReceived uint64
	ParsedV5          uint64
	ParsedV9          uint64
	ParsedIPFIX       uint64
	ParsedSFlow       uint64
	Unsupported       uint64
	Malformed         uint64
	SinkSuccess       uint64
	SinkFailure       uint64
	ListenAddress     string
}

func NewUDPReceiver(cfg UDPConfig, parser *Parser, sink PacketSink) (*UDPReceiver, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if parser == nil {
		return nil, fail(CodeInvalidConfig, "Flow parser is required", nil)
	}
	if sink == nil {
		return nil, fail(CodeInvalidConfig, "Flow packet sink is required", nil)
	}
	return &UDPReceiver{
		cfg: cfg, parser: parser, sink: sink, state: UDPReceiverStopped,
		v9: make(map[string]*v9StreamSlot), ipfix: make(map[string]*ipfixStreamSlot), sflow: make(map[string]*sflowStreamSlot),
	}, nil
}

func (r *UDPReceiver) Start(parent context.Context) error {
	if r == nil {
		return fail(CodeInvalidConfig, "Flow UDP receiver is not initialized", nil)
	}
	if parent == nil {
		parent = context.Background()
	}
	if err := parent.Err(); err != nil {
		return err
	}
	r.mu.Lock()
	if r.started {
		r.mu.Unlock()
		return fail(CodeInvalidConfig, "Flow UDP receiver is already started", nil)
	}
	addr, err := net.ResolveUDPAddr("udp", net.JoinHostPort(r.cfg.BindAddress, itoaPort(r.cfg.Port)))
	if err != nil {
		r.mu.Unlock()
		return fail(CodeInvalidConfig, "Flow UDP bind address could not be resolved", err)
	}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		r.mu.Unlock()
		return fail(CodeResourceLimit, "Flow UDP listen failed", err)
	}
	ctx, cancel := context.WithCancel(parent)
	r.conn = conn
	r.cancel = cancel
	r.done = make(chan struct{})
	r.started = true
	r.state = UDPReceiverRunning
	r.mu.Unlock()
	go r.loop(ctx)
	return nil
}

func (r *UDPReceiver) loop(ctx context.Context) {
	defer close(r.done)
	r.mu.RLock()
	conn := r.conn
	r.mu.RUnlock()
	if conn == nil {
		return
	}
	buf := make([]byte, r.cfg.MaxDatagramBytes)
	for {
		if err := ctx.Err(); err != nil {
			r.setState(UDPReceiverDraining)
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(r.cfg.ReadTimeout))
		n, peer, err := conn.ReadFromUDP(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			if ctx.Err() != nil {
				r.setState(UDPReceiverDraining)
				return
			}
			r.setState(UDPReceiverFailed)
			return
		}
		r.datagramsReceived.Add(1)
		payload := append([]byte(nil), buf[:n]...)
		receivedAt := time.Now().UTC()
		local := conn.LocalAddr().(*net.UDPAddr)
		transport := TransportProvenance{
			CollectorAddress: local.IP,
			CollectorPort:    uint16(local.Port),
			ReceivedAt:       receivedAt,
			SensorID:         r.cfg.SensorID,
			IngressContext:   r.cfg.IngressContext,
		}
		exporter := ExporterProvenance{}
		if peer != nil {
			exporter.ExporterAddress = peer.IP
			exporter.ExporterPort = uint16(peer.Port)
		}
		if n < 2 {
			r.malformed.Add(1)
			continue
		}
		// sFlow v5 encodes version as a 32-bit XDR word (00 00 00 05), which is
		// distinct from NetFlow/IPFIX's 16-bit version field.
		if n >= 4 {
			if v := uint32(payload[0])<<24 | uint32(payload[1])<<16 | uint32(payload[2])<<8 | uint32(payload[3]); v == sFlowV5Version {
				if err := r.handleSFlow(ctx, payload, local, peer); err != nil {
					if errors.Is(err, ErrMalformedSFlowV5) {
						r.malformed.Add(1)
						continue
					}
					r.sinkFailure.Add(1)
				}
				continue
			}
		}
		version := uint16(payload[0])<<8 | uint16(payload[1])
		switch version {
		case NetFlowV5Version:
			pkt, err := r.parser.ParseV5(payload, transport, exporter)
			if err != nil {
				r.malformed.Add(1)
				continue
			}
			r.parsedV5.Add(1)
			if err := r.sink.AcceptV5(ctx, pkt); err != nil {
				r.sinkFailure.Add(1)
				continue
			}
			r.sinkSuccess.Add(1)
		case netFlowV9Version:
			if err := r.handleV9(ctx, payload, local, peer, receivedAt); err != nil {
				if errors.Is(err, ErrV9DuplicatePacket) || errors.Is(err, ErrV9LatePacket) {
					continue
				}
				if errors.Is(err, ErrMalformedV9Envelope) || errors.Is(err, ErrMalformedV9Template) || errors.Is(err, ErrMalformedV9Record) || errors.Is(err, ErrUnsupportedV9Version) {
					r.malformed.Add(1)
					continue
				}
				r.sinkFailure.Add(1)
			}
		case ipfixVersion:
			if err := r.handleIPFIX(ctx, payload, local, peer, receivedAt); err != nil {
				if errors.Is(err, ErrIPFIXTemplateOrder) || errors.Is(err, ErrIPFIXTemplateMissing) || errors.Is(err, ErrIPFIXTemplateExpired) || errors.Is(err, ErrIPFIXTemplateUncertain) {
					continue
				}
				if errors.Is(err, ErrMalformedIPFIXEnvelope) || errors.Is(err, ErrUnsupportedIPFIXVersion) || errors.Is(err, ErrMalformedIPFIXRawTemplate) || errors.Is(err, ErrMalformedIPFIXRawData) {
					r.malformed.Add(1)
					continue
				}
				r.sinkFailure.Add(1)
			}
		default:
			r.unsupported.Add(1)
		}
	}
}

func (r *UDPReceiver) handleV9(ctx context.Context, payload []byte, local, peer *net.UDPAddr, receivedAt time.Time) error {
	env, err := ParseV9Envelope(payload)
	if err != nil {
		return err
	}
	src, ok := udpAddrPort(peer)
	if !ok {
		return ErrV9StreamConfig
	}
	dst, ok := collectorAddrPort(local)
	if !ok {
		return ErrV9StreamConfig
	}
	binding := src.Addr().String()
	baseID := binding + "|" + dst.String() + "|" + strconv.FormatUint(uint64(env.SourceID), 10)
	pkt, err := r.decodeV9(baseID, binding, src, dst, env.SourceID, receivedAt, payload)
	if err != nil {
		return err
	}
	r.parsedV9.Add(1)
	if err := r.sink.AcceptV9(ctx, pkt); err != nil {
		return err
	}
	r.sinkSuccess.Add(1)
	return nil
}

func (r *UDPReceiver) decodeV9(baseID, binding string, src, dst netip.AddrPort, sourceID uint32, receivedAt time.Time, payload []byte) (*V9RecordPacket, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	slot := r.v9[baseID]
	if slot == nil {
		key := V9StreamKey{ExporterBinding: binding, Source: src, Collector: dst, SourceID: sourceID, Epoch: 1}
		stream, err := NewV9Stream(key, V9StreamLimits{
			Timeout: defaultV9Timeout, MaxTemplates: defaultV9MaxTemplates,
			MaxFields: defaultV9MaxFields, MaxExpandedFields: defaultV9MaxExpanded,
		})
		if err != nil {
			return nil, err
		}
		slot = &v9StreamSlot{stream: stream, key: key}
		r.v9[baseID] = slot
	}
	pkt, err := slot.stream.Decode(slot.key, receivedAt, payload)
	if errors.Is(err, ErrV9EpochRequired) {
		next := slot.key
		next.Epoch++
		stream, nerr := NewV9Stream(next, V9StreamLimits{
			Timeout: defaultV9Timeout, MaxTemplates: defaultV9MaxTemplates,
			MaxFields: defaultV9MaxFields, MaxExpandedFields: defaultV9MaxExpanded,
		})
		if nerr != nil {
			return nil, nerr
		}
		slot.stream = stream
		slot.key = next
		return slot.stream.Decode(slot.key, receivedAt, payload)
	}
	return pkt, err
}

func (r *UDPReceiver) handleIPFIX(ctx context.Context, payload []byte, local, peer *net.UDPAddr, receivedAt time.Time) error {
	env, err := ParseIPFIXEnvelope(payload)
	if err != nil {
		return err
	}
	src, ok := udpAddrPort(peer)
	if !ok {
		return ErrIPFIXTemplateConfig
	}
	dst, ok := collectorAddrPort(local)
	if !ok {
		return ErrIPFIXTemplateConfig
	}
	binding := src.Addr().String()
	baseID := binding + "|" + dst.String() + "|" + strconv.FormatUint(uint64(env.ObservationDomainID), 10)
	templates, err := ParseIPFIXRawTemplates(payload)
	if err != nil {
		return err
	}
	slot, key, err := r.ipfixSlot(baseID, binding, src, dst, env.ObservationDomainID)
	if err != nil {
		return err
	}
	if len(templates.Templates) > 0 {
		if err := slot.cache.ApplyOrdered(key, receivedAt, templates); err != nil {
			if errors.Is(err, ErrIPFIXTemplateOrder) || errors.Is(err, ErrIPFIXTemplateCapacity) || errors.Is(err, ErrIPFIXTemplateRedefinitionInvalid) {
				return err
			}
			return err
		}
	}
	out := &IPFIXRecordPacket{
		Key: key, ReceivedAt: receivedAt, ExportTime: env.ExportTime,
		SequenceNumber: env.SequenceNumber, ObservationDomainID: env.ObservationDomainID,
		TemplatesApplied: len(templates.Templates),
	}
	for _, set := range env.Sets {
		if set.ID < 256 {
			continue
		}
		snap, lerr := slot.cache.LookupOrdered(key, receivedAt, env.ExportTime, set.ID)
		if lerr != nil {
			continue
		}
		raw := payload[int(set.Offset) : int(set.Offset)+int(set.Length)]
		ds, derr := ParseIPFIXRawDataSet(append([]byte(nil), raw...), snap.Template, IPFIXRawDataLimits{})
		if derr != nil {
			return derr
		}
		out.DataSets = append(out.DataSets, ds)
	}
	r.parsedIPFIX.Add(1)
	if err := r.sink.AcceptIPFIX(ctx, out); err != nil {
		return err
	}
	r.sinkSuccess.Add(1)
	return nil
}

func (r *UDPReceiver) ipfixSlot(baseID, binding string, src, dst netip.AddrPort, domain uint32) (*ipfixStreamSlot, IPFIXTemplateStreamKey, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	slot := r.ipfix[baseID]
	if slot == nil {
		key := IPFIXTemplateStreamKey{ExporterBinding: binding, Source: src, Collector: dst, ObservationDomainID: domain, Epoch: 1}
		cache, err := NewIPFIXTemplateCache(key, IPFIXTemplateCacheLimits{
			Timeout: defaultIPFIXTimeout, MaxTemplates: defaultIPFIXMaxTemplates, MaxFields: defaultIPFIXMaxFields,
		})
		if err != nil {
			return nil, IPFIXTemplateStreamKey{}, err
		}
		slot = &ipfixStreamSlot{cache: cache, key: key}
		r.ipfix[baseID] = slot
	}
	return slot, slot.key, nil
}

func (r *UDPReceiver) handleSFlow(ctx context.Context, payload []byte, local, peer *net.UDPAddr) error {
	parsed, err := ParseSFlowV5(payload)
	if err != nil {
		return err
	}
	src, ok := udpAddrPort(peer)
	if !ok {
		return ErrSFlowV5StreamScope
	}
	dst, ok := collectorAddrPort(local)
	if !ok {
		return ErrSFlowV5StreamScope
	}
	// Tenant authority is resolved at the durable sink via exporter bindings.
	// Protocol sequence state uses a sensor-scoped quarantine sentinel so unbound
	// streams never share keys with a real customer tenant.
	key := SFlowV5StreamKey{
		TenantID:        "quarantine/" + r.cfg.SensorID,
		ExporterBinding: src.Addr().String(),
		VantageID:       r.cfg.SensorID,
		Source:          src,
		Collector:       dst,
		AgentAddress:    parsed.AgentAddress,
		SubAgentID:      parsed.SubAgentID,
	}
	baseID := key.ExporterBinding + "|" + dst.String() + "|" + key.AgentAddress.String() + "|" + strconv.FormatUint(uint64(key.SubAgentID), 10)
	r.mu.Lock()
	slot := r.sflow[baseID]
	if slot == nil {
		stream, nerr := NewSFlowV5Stream(key)
		if nerr != nil {
			r.mu.Unlock()
			return nerr
		}
		slot = &sflowStreamSlot{stream: stream, key: key}
		r.sflow[baseID] = slot
	}
	stream := slot.stream
	streamKey := slot.key
	r.mu.Unlock()
	obs, err := stream.Observe(streamKey, true, payload)
	if err != nil {
		return err
	}
	if obs == nil || obs.Datagram == nil {
		return nil
	}
	r.parsedSFlow.Add(1)
	if err := r.sink.AcceptSFlow(ctx, obs); err != nil {
		return err
	}
	r.sinkSuccess.Add(1)
	return nil
}

// collectorAddrPort names this listener in stream keys. A listener on all addresses reports an
// unspecified local address, which the keys refuse, so loopback stands for "this Sensor".
func collectorAddrPort(local *net.UDPAddr) (netip.AddrPort, bool) {
	ap, ok := udpAddrPort(local)
	if ok && ap.Addr().IsUnspecified() {
		ap = netip.AddrPortFrom(netip.AddrFrom4([4]byte{127, 0, 0, 1}), ap.Port())
	}
	return ap, ok
}

func udpAddrPort(a *net.UDPAddr) (netip.AddrPort, bool) {
	if a == nil || a.IP == nil {
		return netip.AddrPort{}, false
	}
	ip, ok := netip.AddrFromSlice(a.IP)
	if !ok {
		return netip.AddrPort{}, false
	}
	return netip.AddrPortFrom(ip.Unmap(), uint16(a.Port)), true
}

func (r *UDPReceiver) Shutdown(ctx context.Context) error {
	if r == nil {
		return nil
	}
	r.mu.Lock()
	if !r.started {
		r.mu.Unlock()
		return nil
	}
	cancel := r.cancel
	conn := r.conn
	done := r.done
	r.mu.Unlock()
	if cancel != nil {
		cancel()
	}
	if conn != nil {
		_ = conn.Close()
	}
	grace := r.cfg.ShutdownGrace
	if ctx != nil {
		if deadline, ok := ctx.Deadline(); ok {
			remaining := time.Until(deadline)
			if remaining > 0 && remaining < grace {
				grace = remaining
			}
		}
	}
	timer := time.NewTimer(grace)
	defer timer.Stop()
	select {
	case <-done:
	case <-timer.C:
	}
	r.mu.Lock()
	r.started = false
	r.state = UDPReceiverStopped
	r.conn = nil
	r.mu.Unlock()
	return nil
}

func (r *UDPReceiver) Drain(context.Context) error { return nil }

func (r *UDPReceiver) Snapshot() UDPReceiverSnapshot {
	if r == nil {
		return UDPReceiverSnapshot{State: UDPReceiverStopped}
	}
	r.mu.RLock()
	state := r.state
	listen := ""
	if r.conn != nil {
		listen = r.conn.LocalAddr().String()
	}
	r.mu.RUnlock()
	return UDPReceiverSnapshot{
		State:             state,
		DatagramsReceived: r.datagramsReceived.Load(),
		ParsedV5:          r.parsedV5.Load(),
		ParsedV9:          r.parsedV9.Load(),
		ParsedIPFIX:       r.parsedIPFIX.Load(),
		ParsedSFlow:       r.parsedSFlow.Load(),
		Unsupported:       r.unsupported.Load(),
		Malformed:         r.malformed.Load(),
		SinkSuccess:       r.sinkSuccess.Load(),
		SinkFailure:       r.sinkFailure.Load(),
		ListenAddress:     listen,
	}
}

func (r *UDPReceiver) setState(state UDPReceiverState) {
	r.mu.Lock()
	r.state = state
	r.mu.Unlock()
}

func itoaPort(port int) string {
	if port == 0 {
		return "0"
	}
	var b [6]byte
	i := len(b)
	for port > 0 {
		i--
		b[i] = byte('0' + port%10)
		port /= 10
	}
	return string(b[i:])
}
