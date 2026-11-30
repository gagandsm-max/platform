package syntheticintegration

import (
	"context"
	"fmt"

	protocolsynthetic "platform/sensor/internal/protocol/synthetic"
	"platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

// Component is the runtime presence for CapabilitySynthetic. Bootstrap admits no
// recurring synthetic work; BUILD-021 owns job admission.
type Component struct {
	executor *protocolsynthetic.Executor
}

var _ runtime.Component = (*Component)(nil)

func NewComponent(executor *protocolsynthetic.Executor) (*Component, error) {
	if executor == nil {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_INVALID_CONFIG: protocol synthetic executor is required")
	}
	return &Component{executor: executor}, nil
}

func Register(rt *runtime.Runtime, registry *runtime.ExecutorRegistry, protocolExec *protocolsynthetic.Executor, durable scheduler.Executor) (*Component, error) {
	if rt == nil || registry == nil || protocolExec == nil || durable == nil {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_INVALID_CONFIG: runtime, registry, protocol and durable executors are required")
	}
	snapshot := rt.Snapshot()
	if snapshot.State != runtime.StateInitializing {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_REGISTRATION_CLOSED: runtime must be INITIALIZING")
	}
	if !runtime.RoleAllows(snapshot.Role, runtime.CapabilitySynthetic) {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_ROLE_NOT_ALLOWED: role %s does not allow SYNTHETIC", snapshot.Role)
	}
	enabled := false
	for _, capability := range snapshot.EnabledCapabilities {
		if capability == runtime.CapabilitySynthetic {
			enabled = true
			break
		}
	}
	if !enabled {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_CAPABILITY_DISABLED: SYNTHETIC capability is not enabled")
	}
	component, err := NewComponent(protocolExec)
	if err != nil {
		return nil, err
	}
	kinds := []scheduler.JobKind{
		protocolsynthetic.JobKindTCP,
		protocolsynthetic.JobKindDNS,
		protocolsynthetic.JobKindTLS,
		protocolsynthetic.JobKindHTTP,
	}
	for _, kind := range kinds {
		if err := registry.Register(runtime.CapabilitySynthetic, kind, scheduler.ClassSynthetic, durable); err != nil {
			return nil, err
		}
	}
	if err := rt.RegisterComponent(component); err != nil {
		return nil, err
	}
	return component, nil
}

func (c *Component) Name() string                         { return "synthetic" }
func (c *Component) Capability() runtime.Capability       { return runtime.CapabilitySynthetic }
func (c *Component) Start(context.Context) error          { return nil }
func (c *Component) Ready(context.Context) error          { return nil }
func (c *Component) Drain(context.Context) error          { return nil }
func (c *Component) Shutdown(context.Context) error       { return nil }
