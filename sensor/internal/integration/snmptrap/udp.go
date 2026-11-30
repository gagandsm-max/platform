package snmptrap

import (
	"context"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gosnmp/gosnmp"
)

type UDPConfig struct {
	BindAddress      string
	Port             int
	MaxDatagramBytes int
	ReadTimeout      time.Duration
	ShutdownGrace    time.Duration
	SensorID         string
}

func (c UDPConfig) Validate() error {
	if strings.TrimSpace(c.BindAddress) == "" || net.ParseIP(c.BindAddress) == nil {
		return &Error{Code: CodeInvalidConfig, Message: "trap UDP bind address must be an IP literal"}
	}
	if c.Port < 0 || c.Port > 65535 {
		return &Error{Code: CodeInvalidConfig, Message: "trap UDP port must be in range 0..65535"}
	}
	if c.MaxDatagramBytes <= 0 || c.MaxDatagramBytes > 65535 {
		return &Error{Code: CodeInvalidConfig, Message: "trap UDP datagram bound must be in range 1..65535"}
	}
	if c.ReadTimeout <= 0 || c.ShutdownGrace <= 0 {
		return &Error{Code: CodeInvalidConfig, Message: "trap UDP timeouts must be positive"}
	}
	if strings.TrimSpace(c.SensorID) == "" {
		return &Error{Code: CodeInvalidConfig, Message: "trap UDP Sensor ID is required"}
	}
	return nil
}

type ReceiverState string

const (
	ReceiverStopped  ReceiverState = "STOPPED"
	ReceiverRunning  ReceiverState = "RUNNING"
	ReceiverDraining ReceiverState = "DRAINING"
	ReceiverFailed   ReceiverState = "FAILED"
)

type UDPReceiver struct {
	cfg  UDPConfig
	sink *DurableSink
	snmp *gosnmp.GoSNMP

	mu      sync.RWMutex
	state   ReceiverState
	conn    *net.UDPConn
	cancel  context.CancelFunc
	done    chan struct{}

	datagrams atomic.Uint64
	parsed    atomic.Uint64
	malformed atomic.Uint64
	accepted  atomic.Uint64
	failed    atomic.Uint64
	informACK atomic.Uint64
}

type UDPReceiverSnapshot struct {
	State         ReceiverState
	ListenAddress string
	Datagrams     uint64
	Parsed        uint64
	Malformed     uint64
	Accepted      uint64
	Failed        uint64
	InformACKs    uint64
}

func NewUDPReceiver(cfg UDPConfig, sink *DurableSink) (*UDPReceiver, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	if sink == nil {
		return nil, &Error{Code: CodeInvalidConfig, Message: "durable trap sink is required"}
	}
	return &UDPReceiver{
		cfg:  cfg,
		sink: sink,
		snmp: &gosnmp.GoSNMP{Version: gosnmp.Version2c},
		state: ReceiverStopped,
	}, nil
}

func (r *UDPReceiver) Start(ctx context.Context) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.state == ReceiverRunning {
		return nil
	}
	addr := &net.UDPAddr{IP: net.ParseIP(r.cfg.BindAddress), Port: r.cfg.Port}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		r.state = ReceiverFailed
		return &Error{Code: CodeInternal, Message: "trap UDP listen failed", Cause: err}
	}
	runCtx, cancel := context.WithCancel(context.Background())
	r.conn = conn
	r.cancel = cancel
	r.done = make(chan struct{})
	r.state = ReceiverRunning
	go r.loop(runCtx)
	return nil
}

func (r *UDPReceiver) Drain(ctx context.Context) error {
	r.setState(ReceiverDraining)
	return nil
}

func (r *UDPReceiver) Shutdown(ctx context.Context) error {
	r.mu.Lock()
	cancel := r.cancel
	conn := r.conn
	done := r.done
	r.cancel = nil
	r.conn = nil
	r.mu.Unlock()
	if cancel != nil {
		cancel()
	}
	if conn != nil {
		_ = conn.Close()
	}
	if done != nil {
		select {
		case <-done:
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(r.cfg.ShutdownGrace):
			return &Error{Code: CodeInternal, Message: "trap UDP shutdown grace exceeded"}
		}
	}
	r.setState(ReceiverStopped)
	return nil
}

func (r *UDPReceiver) Snapshot() UDPReceiverSnapshot {
	r.mu.RLock()
	state := r.state
	listen := ""
	if r.conn != nil {
		listen = r.conn.LocalAddr().String()
	}
	r.mu.RUnlock()
	return UDPReceiverSnapshot{
		State: state, ListenAddress: listen,
		Datagrams: r.datagrams.Load(), Parsed: r.parsed.Load(), Malformed: r.malformed.Load(),
		Accepted: r.accepted.Load(), Failed: r.failed.Load(), InformACKs: r.informACK.Load(),
	}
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
		if ctx.Err() != nil {
			r.setState(ReceiverDraining)
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(r.cfg.ReadTimeout))
		n, peer, err := conn.ReadFromUDP(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			if ctx.Err() != nil {
				r.setState(ReceiverDraining)
				return
			}
			r.setState(ReceiverFailed)
			return
		}
		r.datagrams.Add(1)
		payload := append([]byte(nil), buf[:n]...)
		receivedAt := time.Now().UTC()
		local := conn.LocalAddr().(*net.UDPAddr)
		pkt, err := r.snmp.UnmarshalTrap(payload, false)
		if err != nil || pkt == nil {
			r.malformed.Add(1)
			continue
		}
		if pkt.Version != gosnmp.Version2c {
			r.malformed.Add(1)
			continue
		}
		if pkt.PDUType != gosnmp.SNMPv2Trap && pkt.PDUType != gosnmp.InformRequest {
			r.malformed.Add(1)
			continue
		}
		r.parsed.Add(1)
		lookup := BindingLookup{
			SourceAddr:    ipToAddr(peer.IP),
			SourcePort:    uint16(peer.Port),
			CollectorAddr: ipToAddr(local.IP),
			CollectorPort: uint16(local.Port),
			SensorID:      r.cfg.SensorID,
		}
		vars := make([]TrapVarBind, 0, len(pkt.Variables))
		for _, v := range pkt.Variables {
			vars = append(vars, TrapVarBind{
				OID:   v.Name,
				Type:  v.Type.String(),
				Value: fmt.Sprint(v.Value),
			})
		}
		version := "2c"
		if pkt.PDUType == gosnmp.InformRequest {
			version = "2c-inform"
		}
		err = r.sink.Accept(ctx, AcceptedTrap{
			Lookup: lookup, Version: version, Community: pkt.Community,
			Variables: vars, RawBytes: n, ReceivedAt: receivedAt,
		})
		if err != nil {
			r.failed.Add(1)
			continue
		}
		r.accepted.Add(1)
		// Inform ACK only after durable acceptance (Platform Inform integrity).
		if pkt.PDUType == gosnmp.InformRequest {
			resp := *pkt
			resp.PDUType = gosnmp.GetResponse
			resp.Error = gosnmp.NoError
			resp.ErrorIndex = 0
			if sendErr := r.sendInformACK(&resp, peer); sendErr != nil {
				r.failed.Add(1)
				continue
			}
			r.informACK.Add(1)
		}
	}
}

func (r *UDPReceiver) sendInformACK(pkt *gosnmp.SnmpPacket, peer *net.UDPAddr) error {
	r.mu.RLock()
	conn := r.conn
	r.mu.RUnlock()
	if conn == nil {
		return &Error{Code: CodeInternal, Message: "trap UDP connection closed before Inform ACK"}
	}
	bytesOut, err := pkt.MarshalMsg()
	if err != nil {
		return &Error{Code: CodeInternal, Message: "Inform ACK marshal failed", Cause: err}
	}
	_, err = conn.WriteToUDP(bytesOut, peer)
	if err != nil {
		return &Error{Code: CodeInternal, Message: "Inform ACK send failed", Cause: err}
	}
	return nil
}

func (r *UDPReceiver) setState(state ReceiverState) {
	r.mu.Lock()
	r.state = state
	r.mu.Unlock()
}
