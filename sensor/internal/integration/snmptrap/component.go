package snmptrap

import (
	"context"
	"fmt"
	"time"

	sensorruntime "platform/sensor/internal/runtime"
)

type AssemblyConfig struct {
	UDP  UDPConfig
	Sink SinkConfig
}

type Component struct {
	receiver *UDPReceiver
	sink     *DurableSink
}

var _ sensorruntime.Component = (*Component)(nil)

func NewUDPComponent(cfg AssemblyConfig, durable SpoolAppender) (*Component, error) {
	sink, err := NewDurableSink(cfg.Sink, durable)
	if err != nil {
		return nil, err
	}
	if cfg.UDP.SensorID == "" {
		cfg.UDP.SensorID = cfg.Sink.SensorID
	}
	if cfg.UDP.ReadTimeout <= 0 {
		cfg.UDP.ReadTimeout = 500 * time.Millisecond
	}
	if cfg.UDP.ShutdownGrace <= 0 {
		cfg.UDP.ShutdownGrace = 2 * time.Second
	}
	if cfg.UDP.MaxDatagramBytes <= 0 {
		cfg.UDP.MaxDatagramBytes = 65535
	}
	receiver, err := NewUDPReceiver(cfg.UDP, sink)
	if err != nil {
		return nil, err
	}
	return &Component{receiver: receiver, sink: sink}, nil
}

func RegisterUDP(rt *sensorruntime.Runtime, cfg AssemblyConfig, durable SpoolAppender) (*Component, error) {
	if rt == nil {
		return nil, fmt.Errorf("SNMP_TRAP_INVALID_RUNTIME: runtime is required")
	}
	snapshot := rt.Snapshot()
	if !sensorruntime.RoleAllows(snapshot.Role, sensorruntime.CapabilitySNMPTrap) {
		return nil, fmt.Errorf("SNMP_TRAP_ROLE_NOT_ALLOWED: role %s does not allow SNMP_TRAP", snapshot.Role)
	}
	enabled := false
	for _, capability := range snapshot.EnabledCapabilities {
		if capability == sensorruntime.CapabilitySNMPTrap {
			enabled = true
			break
		}
	}
	if !enabled {
		return nil, fmt.Errorf("SNMP_TRAP_CAPABILITY_DISABLED: SNMP_TRAP capability is not enabled")
	}
	component, err := NewUDPComponent(cfg, durable)
	if err != nil {
		return nil, err
	}
	if err := rt.RegisterComponent(component); err != nil {
		return nil, err
	}
	return component, nil
}

func (c *Component) Name() string                         { return "snmp-trap-udp" }
func (c *Component) Capability() sensorruntime.Capability { return sensorruntime.CapabilitySNMPTrap }
func (c *Component) Start(ctx context.Context) error      { return c.receiver.Start(ctx) }
func (c *Component) Drain(ctx context.Context) error      { return c.receiver.Drain(ctx) }
func (c *Component) Shutdown(ctx context.Context) error   { return c.receiver.Shutdown(ctx) }
func (c *Component) Ready(context.Context) error {
	snap := c.receiver.Snapshot()
	if snap.State != ReceiverRunning {
		return &Error{Code: CodeInternal, Message: "SNMP trap UDP receiver is not ready"}
	}
	health := c.sink.Snapshot()
	if health.Degraded {
		code := health.LastErrorCode
		if code == "" {
			code = CodeStorageUnavailable
		}
		return &Error{Code: code, Message: "SNMP trap durable sink is degraded"}
	}
	return nil
}

func (c *Component) Bindings() *BindingRegistry {
	if c == nil || c.sink == nil {
		return nil
	}
	return c.sink.cfg.Bindings
}

type Snapshot struct {
	Receiver UDPReceiverSnapshot
	Sink     SinkSnapshot
}

func (c *Component) Snapshot() Snapshot {
	return Snapshot{Receiver: c.receiver.Snapshot(), Sink: c.sink.Snapshot()}
}
