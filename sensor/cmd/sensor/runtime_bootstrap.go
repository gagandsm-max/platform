package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"strings"
	icmpintegration "platform/sensor/internal/integration/icmp"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	"time"

	"platform/sensor/internal/config"
	flowintegration "platform/sensor/internal/integration/flow"
	snmpintegration "platform/sensor/internal/integration/snmp"
	snmptrapintegration "platform/sensor/internal/integration/snmptrap"
	syslogintegration "platform/sensor/internal/integration/syslog"
	syntheticintegration "platform/sensor/internal/integration/synthetic"
	"platform/sensor/internal/observation"
	protocolflow "platform/sensor/internal/protocol/flow"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	protocolsyslog "platform/sensor/internal/protocol/syslog"
	protocolsynthetic "platform/sensor/internal/protocol/synthetic"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

// snmpBootstrap composes the existing runtime, scheduler and durable observation
// path. It admits no recurring work: BUILD-021 owns that boundary. Runtime is the
// sole shutdown owner of Scheduler once construction succeeds.
type snmpBootstrap struct {
	Runtime   *sensorruntime.Runtime
	Scheduler *scheduler.Scheduler
	registry  *sensorruntime.ExecutorRegistry
	SNMP      *snmpintegration.Component
	ICMP      *icmpintegration.Component
	Flow      *flowintegration.Component
	Syslog    *syslogintegration.Component
	Trap      *snmptrapintegration.Component
	Synthetic *syntheticintegration.Component
}

// startProductionBootstrap activates the integrated runtime for NETWORK,
// STREAMING_EVENT and SYNTHETIC. Other roles retain their existing composition
// and single scheduler until their real runtime components are integrated. A
// nil Runtime is never a ready claim.
func startProductionBootstrap(ctx context.Context, cfg config.RuntimeConfig, sink observation.Sink, logger *slog.Logger) (*snmpBootstrap, error) {
	return startProductionBootstrapWithSpool(ctx, cfg, sink, nil, logger)
}

// startProductionBootstrapWithSpool is the production entry used when FLOW/SYSLOG
// UDP durable reception must append ClassFlow/ClassSyslog records to the Sensor spool.
func startProductionBootstrapWithSpool(ctx context.Context, cfg config.RuntimeConfig, sink observation.Sink, durableSpool *spool.DiskSpool, logger *slog.Logger) (*snmpBootstrap, error) {
	if err := sensorruntime.ValidateCapabilities(cfg.Role, cfg.EnabledCapabilities); err != nil {
		return nil, err
	}
	switch cfg.Role {
	case sensorruntime.RoleNetwork, sensorruntime.RoleSynthetic, sensorruntime.RoleStreamingEvent:
	default:
		registry := sensorruntime.NewExecutorRegistry()
		sched, err := newProductionScheduler(cfg, registry, logger)
		if err != nil {
			return nil, err
		}
		logger.Warn("Sensor retains legacy operational composition; runtime integration is NETWORK/SYNTHETIC/STREAMING_EVENT-only",
			"event_code", "SENSOR_RUNTIME_ROLE_NOT_INTEGRATED",
			"safe_context", map[string]any{"sensor_role": string(cfg.Role), "runtime_activated": false, "reason_class": "interim_role_compatibility"})
		return &snmpBootstrap{Scheduler: sched, registry: registry}, nil
	}
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var b *snmpBootstrap
	var err error
	switch cfg.Role {
	case sensorruntime.RoleSynthetic:
		b, err = newSyntheticBootstrap(cfg, sink, logger)
	case sensorruntime.RoleStreamingEvent, sensorruntime.RoleNetwork:
		b, err = newSNMPBootstrap(cfg, sink, durableSpool, logger)
	default:
		return nil, fmt.Errorf("SENSOR_RUNTIME_ROLE_NOT_INTEGRATED: role %s", cfg.Role)
	}
	if err != nil {
		return nil, err
	}
	if err := b.Runtime.Start(ctx); err != nil {
		// Cancelled/deadline startup must not activate a runtime that continued
		// on its separate root context. Tear down before returning.
		if cerr := ctx.Err(); cerr != nil {
			return nil, errors.Join(cerr, shutdownBootstrap(b, cfg.Scheduler.ShutdownGracePeriod))
		}
		// Collector-local DEGRADED (for example ICMP ping-socket denial) is a
		// truthful readiness outcome, not a bootstrap abort. Only hard FAILED
		// startup tears the activated runtime down.
		if b.Runtime.Snapshot().State == sensorruntime.StateDegraded {
			logger.Warn("Sensor runtime activated degraded",
				"event_code", "SENSOR_RUNTIME_STARTED_DEGRADED",
				"error_code", "SENSOR_RUNTIME_DEGRADED",
				"safe_context", map[string]any{"sensor_role": string(cfg.Role), "runtime_activated": true, "reason_class": "collector_capability"})
			return b, nil
		}
		return nil, errors.Join(err, shutdownBootstrap(b, cfg.Scheduler.ShutdownGracePeriod))
	}
	if err := ctx.Err(); err != nil {
		return nil, errors.Join(err, shutdownBootstrap(b, cfg.Scheduler.ShutdownGracePeriod))
	}
	logger.Info("Sensor runtime activated",
		"event_code", "SENSOR_RUNTIME_STARTED",
		"safe_context", map[string]any{"sensor_role": string(cfg.Role), "runtime_activated": true})
	return b, nil
}

func shutdownBootstrap(b *snmpBootstrap, grace time.Duration) error {
	if b == nil {
		return nil
	}
	shutdownCtx, cancel := context.WithTimeout(context.Background(), grace)
	defer cancel()
	return b.shutdown(shutdownCtx)
}

func (b *snmpBootstrap) shutdown(ctx context.Context) error {
	if b.Runtime != nil {
		return b.Runtime.Shutdown(ctx)
	}
	return b.Scheduler.Shutdown(ctx)
}

// newSNMPBootstrap registers real SNMP, ICMP, NetFlow v5 UDP and Syslog UDP
// implementations. All requested capabilities are retained for runtime
// fail-closed validation; no recurring poll work is admitted by bootstrap
// (BUILD-021 owns admission).
func newSNMPBootstrap(cfg config.RuntimeConfig, sink observation.Sink, durableSpool *spool.DiskSpool, logger *slog.Logger) (*snmpBootstrap, error) {
	if sink == nil {
		return nil, fmt.Errorf("SNMP_INTEGRATION_INVALID_CONFIG: observation sink is required")
	}
	registry := sensorruntime.NewExecutorRegistry()
	sched, err := newProductionScheduler(cfg, registry, logger)
	if err != nil {
		return nil, err
	}
	rt, err := sensorruntime.New(sensorruntime.Config{
		Role:                 cfg.Role,
		EnabledCapabilities:  append([]sensorruntime.Capability(nil), cfg.EnabledCapabilities...),
		DesiredConfigVersion: cfg.ConfigurationVersion,
	}, sched, registry)
	if err != nil {
		return nil, errors.Join(err, sched.Shutdown(context.Background()))
	}
	b := &snmpBootstrap{Runtime: rt, Scheduler: sched, registry: registry}
	for _, capability := range cfg.EnabledCapabilities {
		switch capability {
		case sensorruntime.CapabilityICMP:
			collector, err := protocolicmp.NewCollector(protocolicmp.Limits{MaxSamples: 8, MaxPayloadBytes: 128, MaxExecutionTimeout: 10 * time.Second, MaxReplyPacketsPerSample: 32, MaxSchedulerPayloadBytes: cfg.Scheduler.MaxPayloadBytes})
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			exec, err := icmpintegration.NewExecutor(protocolicmp.NewExecutor(collector), sink, icmpintegration.Config{SensorID: cfg.SensorID, MaxResultBytes: sink.MaxPayloadBytes(), MaxEnvelopeBytes: sink.MaxPayloadBytes(), MaxSamples: 8})
			if err == nil {
				err = icmpintegration.Register(rt, registry, exec)
			}
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			// One-time local ping-socket open/close at Component.Start — no
			// customer probe traffic and no per-/readyz privilege checks.
			exec.Component().SetLocalCapabilityCheck(collector.VerifyLocalCapability)
			b.ICMP = exec.Component()
		case sensorruntime.CapabilitySNMP:
			base, err := protocolsnmp.NewExecutor(protocolsnmp.NewCollector(logger), cfg.Scheduler.MaxPayloadBytes)
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			exec, err := snmpintegration.NewExecutor(base, sink, snmpintegration.Config{
				SensorID:           cfg.SensorID,
				MaxSNMPResultBytes: sink.MaxPayloadBytes(),
				MaxEnvelopeBytes:   sink.MaxPayloadBytes(),
			})
			if err == nil {
				err = snmpintegration.Register(rt, registry, exec)
			}
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			b.SNMP = exec.Component()
		case sensorruntime.CapabilitySNMPTrap:
			if durableSpool == nil {
				return nil, errors.Join(fmt.Errorf("SNMP_TRAP_INVALID_CONFIG: durable spool is required for SNMP_TRAP"), rt.Shutdown(context.Background()))
			}
			trapPort := cfg.TrapUDPPort
			if trapPort == 0 {
				trapPort = 162
			}
			trapBindings, err := snmptrapintegration.NewBindingRegistry()
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			trapComponent, err := snmptrapintegration.RegisterUDP(rt, snmptrapintegration.AssemblyConfig{
				UDP: snmptrapintegration.UDPConfig{
					BindAddress:      "0.0.0.0",
					Port:             trapPort,
					MaxDatagramBytes: 65535,
					ReadTimeout:      500 * time.Millisecond,
					ShutdownGrace:    2 * time.Second,
					SensorID:         cfg.SensorID,
				},
				Sink: snmptrapintegration.SinkConfig{
					SensorID:         cfg.SensorID,
					Bindings:         trapBindings,
					MaxEnvelopeBytes: sink.MaxPayloadBytes(),
				},
			}, durableSpool)
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			b.Trap = trapComponent
		case sensorruntime.CapabilityFlow:
			if durableSpool == nil {
				return nil, errors.Join(fmt.Errorf("FLOW_INTEGRATION_INVALID_CONFIG: durable spool is required for FLOW"), rt.Shutdown(context.Background()))
			}
			// Tenant authority comes only from configured exporter bindings
			// (transport provenance). Empty registry quarantines unbound exporters
			// until Core assignment-scoped bindings are wired (BUILD-021).
			flowPort := cfg.FlowUDPPort
			if flowPort == 0 {
				flowPort = 2055
			}
			flowBindings, err := buildFlowBindingRegistry(cfg)
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			maxFlowEnvelopeBytes := sink.MaxPayloadBytes()
			if maxFlowEnvelopeBytes > flowintegration.MaxCoreSafeEnvelopeBytes {
				maxFlowEnvelopeBytes = flowintegration.MaxCoreSafeEnvelopeBytes
			}
			flowComponent, err := flowintegration.RegisterUDP(rt, flowintegration.AssemblyConfig{
				UDP: protocolflow.UDPConfig{
					BindAddress:      "0.0.0.0",
					Port:             flowPort,
					MaxDatagramBytes: protocolflow.DefaultMaxDatagramBytes,
					ReadTimeout:      500 * time.Millisecond,
					ShutdownGrace:    2 * time.Second,
					SensorID:         cfg.SensorID,
					IngressContext:   "flow-udp",
				},
				Sink: flowintegration.SinkConfig{
					SensorID:         cfg.SensorID,
					IngressContext:   "flow-udp",
					Bindings:         flowBindings,
					MaxPacketBytes:   maxFlowEnvelopeBytes,
					MaxEnvelopeBytes: maxFlowEnvelopeBytes,
				},
			}, durableSpool)
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			b.Flow = flowComponent
		case sensorruntime.CapabilitySyslog:
			if durableSpool == nil {
				return nil, errors.Join(fmt.Errorf("SYSLOG_INTEGRATION_INVALID_CONFIG: durable spool is required for SYSLOG"), rt.Shutdown(context.Background()))
			}
			maxPayload := sink.MaxPayloadBytes()
			maxEvent := maxPayload / 2
			if maxEvent < 1024 {
				maxEvent = maxPayload - 1
			}
			syslogPort := cfg.SyslogUDPPort
			if syslogPort == 0 {
				syslogPort = 514
			}
			syslogBindings, err := syslogintegration.NewBindingRegistry()
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			syslogComponent, err := syslogintegration.RegisterUDP(rt, syslogintegration.AssemblyConfig{
				UDP: protocolsyslog.UDPConfig{
					// IANA syslog/udp is 514; packaging must grant CAP_NET_BIND_SERVICE.
					// Override with PLATFORM_SENSOR_SYSLOG_UDP_PORT for unprivileged labs.
					BindAddress:      "0.0.0.0",
					Port:             syslogPort,
					MaxDatagramBytes: 65535,
					WorkerCount:      2,
					QueueDepth:       256,
					ReadTimeout:      500 * time.Millisecond,
					ShutdownGrace:    2 * time.Second,
				},
				Parser: protocolsyslog.ParserConfig{
					MaxInputMessageBytes: 65535, MaxRawEvidenceBytes: 4096,
					MaxHostnameBytes: 255, MaxAppNameBytes: 48, MaxProcessIDBytes: 128,
					MaxMessageIDBytes: 32, MaxMessageBytes: 8192,
					MaxStructuredDataElements: 16, MaxStructuredDataParamsPerElement: 16,
					MaxStructuredDataIDBytes: 128, MaxStructuredDataParamNameBytes: 64,
					MaxStructuredDataParamValueBytes: 1024, MaxSourceAddressBytes: 256,
				},
				Sink: syslogintegration.SinkConfig{
					SensorID:         cfg.SensorID,
					Bindings:         syslogBindings,
					MaxEventBytes:    maxEvent,
					MaxEnvelopeBytes: maxPayload,
				},
			}, durableSpool)
			if err != nil {
				return nil, errors.Join(err, rt.Shutdown(context.Background()))
			}
			b.Syslog = syslogComponent
		}
	}
	return b, nil
}

// newSyntheticBootstrap registers the DNS/HTTP/TCP/TLS synthetic executor for
// RoleSynthetic with durable observation spool writes. No recurring synthetic
// jobs are admitted by bootstrap.
func newSyntheticBootstrap(cfg config.RuntimeConfig, sink observation.Sink, logger *slog.Logger) (*snmpBootstrap, error) {
	_ = logger
	if sink == nil {
		return nil, fmt.Errorf("SYNTHETIC_INTEGRATION_INVALID_CONFIG: observation sink is required")
	}
	registry := sensorruntime.NewExecutorRegistry()
	sched, err := newProductionScheduler(cfg, registry, logger)
	if err != nil {
		return nil, err
	}
	rt, err := sensorruntime.New(sensorruntime.Config{
		Role:                 cfg.Role,
		EnabledCapabilities:  append([]sensorruntime.Capability(nil), cfg.EnabledCapabilities...),
		DesiredConfigVersion: cfg.ConfigurationVersion,
	}, sched, registry)
	if err != nil {
		return nil, errors.Join(err, sched.Shutdown(context.Background()))
	}
	b := &snmpBootstrap{Runtime: rt, Scheduler: sched, registry: registry}
	for _, capability := range cfg.EnabledCapabilities {
		if capability != sensorruntime.CapabilitySynthetic {
			continue
		}
		collector, err := protocolsynthetic.NewCollector(protocolsynthetic.Limits{
			MaxTimeout: 10 * time.Second, MaxSchedulerPayloadBytes: cfg.Scheduler.MaxPayloadBytes,
			MaxResultBytes: cfg.Scheduler.MaxPayloadBytes, MaxTargetBytes: 512, MaxURLBytes: 4096,
			MaxDNSAnswers: 32, MaxRedirects: 8, MaxResponseBytes: 1 << 20, MaxExpectedStatuses: 16,
			MaxExpectedContentBytes: 4096, MaxHeaders: 32, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 2048,
			MaxCABundleBytes: 64 << 10, MaxCertificateChain: 8, MaxSANs: 32, MaxDiagnosticTextBytes: 2048,
		})
		if err != nil {
			return nil, errors.Join(err, rt.Shutdown(context.Background()))
		}
		protocolExec := protocolsynthetic.NewExecutor(collector)
		durable, err := syntheticintegration.NewDurableExecutor(protocolExec, sink, syntheticintegration.DurableConfig{
			SensorID: cfg.SensorID, MaxEnvelopeBytes: sink.MaxPayloadBytes(),
		})
		if err != nil {
			return nil, errors.Join(err, rt.Shutdown(context.Background()))
		}
		component, err := syntheticintegration.Register(rt, registry, protocolExec, durable)
		if err != nil {
			return nil, errors.Join(err, rt.Shutdown(context.Background()))
		}
		b.Synthetic = component
	}
	if b.Synthetic == nil {
		return nil, errors.Join(fmt.Errorf("SYNTHETIC_INTEGRATION_CAPABILITY_DISABLED: SYNTHETIC capability is not enabled"), rt.Shutdown(context.Background()))
	}
	return b, nil
}

// buildFlowBindingRegistry builds the transport-provenance exporter registry from
// configured Sensor flow bindings. When no bindings are configured, it returns an empty
// registry so unbound exporters stay fail-closed and quarantine instead of guessing tenant scope.
func buildFlowBindingRegistry(cfg config.RuntimeConfig) (*flowintegration.BindingRegistry, error) {
	if err := config.ValidateFlowBindings(cfg.FlowBindings); err != nil {
		return nil, err
	}
	registry, err := flowintegration.NewBindingRegistry()
	if err != nil {
		return nil, err
	}
	for _, b := range cfg.FlowBindings {
		addr, err := netip.ParseAddr(strings.TrimSpace(b.ExporterAddr))
		if err != nil {
			return nil, fmt.Errorf("FLOW_BINDING_INVALID: %w", err)
		}
		var collectorAddr netip.Addr
		if strings.TrimSpace(b.CollectorAddr) != "" {
			collectorAddr, err = netip.ParseAddr(strings.TrimSpace(b.CollectorAddr))
			if err != nil {
				return nil, fmt.Errorf("FLOW_BINDING_INVALID: %w", err)
			}
			// 0.0.0.0 is the only collector address validation accepts. Leave it
			// unset so the binding matches the listener's reported local address.
			if collectorAddr.Unmap().IsUnspecified() {
				collectorAddr = netip.Addr{}
			}
		}
		if err := registry.Add(flowintegration.ExporterBinding{
			ExporterAddr:     addr,
			ExporterPort:     b.ExporterPort,
			CollectorAddr:    collectorAddr,
			CollectorPort:    b.CollectorPort,
			SensorID:         cfg.SensorID,
			IngressContext:   strings.TrimSpace(b.IngressContext),
			TenantID:         strings.TrimSpace(b.TenantID),
			ExporterEntityID: strings.TrimSpace(b.ExporterEntityID),
		}); err != nil {
			return nil, err
		}
	}
	return registry, nil
}
