package flowintegration

import (
	"context"
	"fmt"
	"time"

	protocolflow "platform/sensor/internal/protocol/flow"
	sensorruntime "platform/sensor/internal/runtime"
)

type AssemblyConfig struct {
	UDP  protocolflow.UDPConfig
	Sink SinkConfig
}

type Component struct {
	receiver *protocolflow.UDPReceiver
	sink     *DurableSink
}

// Bindings returns the exporter→tenant registry used by the durable sink.
func (c *Component) Bindings() *BindingRegistry {
	if c == nil || c.sink == nil {
		return nil
	}
	return c.sink.cfg.Bindings
}

var _ sensorruntime.Component = (*Component)(nil)

func NewUDPComponent(cfg AssemblyConfig, durable SpoolAppender) (*Component, error) {
	parser, err := protocolflow.NewParser(protocolflow.DefaultConfig())
	if err != nil {
		return nil, err
	}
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
		cfg.UDP.MaxDatagramBytes = protocolflow.DefaultMaxDatagramBytes
	}
	receiver, err := protocolflow.NewUDPReceiver(cfg.UDP, parser, sink)
	if err != nil {
		return nil, err
	}
	return &Component{receiver: receiver, sink: sink}, nil
}

func RegisterUDP(rt *sensorruntime.Runtime, cfg AssemblyConfig, durable SpoolAppender) (*Component, error) {
	if rt == nil {
		return nil, fmt.Errorf("FLOW_INTEGRATION_INVALID_RUNTIME: runtime is required")
	}
	snapshot := rt.Snapshot()
	if !sensorruntime.RoleAllows(snapshot.Role, sensorruntime.CapabilityFlow) {
		return nil, fmt.Errorf("FLOW_INTEGRATION_ROLE_NOT_ALLOWED: role %s does not allow FLOW", snapshot.Role)
	}
	enabled := false
	for _, capability := range snapshot.EnabledCapabilities {
		if capability == sensorruntime.CapabilityFlow {
			enabled = true
			break
		}
	}
	if !enabled {
		return nil, fmt.Errorf("FLOW_INTEGRATION_CAPABILITY_DISABLED: FLOW capability is not enabled")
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

func (c *Component) Name() string                         { return "flow-udp" }
func (c *Component) Capability() sensorruntime.Capability { return sensorruntime.CapabilityFlow }
func (c *Component) Start(ctx context.Context) error      { return c.receiver.Start(ctx) }
func (c *Component) Drain(ctx context.Context) error      { return c.receiver.Drain(ctx) }
func (c *Component) Shutdown(ctx context.Context) error   { return c.receiver.Shutdown(ctx) }
func (c *Component) Ready(context.Context) error {
	snap := c.receiver.Snapshot()
	if snap.State != protocolflow.UDPReceiverRunning {
		return &Error{Code: CodeInternal, Message: "Flow UDP receiver is not ready"}
	}
	health := c.sink.Snapshot()
	if health.Degraded {
		code := health.LastErrorCode
		if code == "" {
			code = CodeStorageUnavailable
		}
		return &Error{Code: code, Message: "Flow durable sink is degraded"}
	}
	return nil
}

type Snapshot struct {
	Receiver protocolflow.UDPReceiverSnapshot
	Sink     SinkSnapshot
}

func (c *Component) Snapshot() Snapshot {
	return Snapshot{Receiver: c.receiver.Snapshot(), Sink: c.sink.Snapshot()}
}
