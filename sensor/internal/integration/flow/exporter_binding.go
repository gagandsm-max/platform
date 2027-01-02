package flowintegration

import (
	"net"
	"net/netip"
	"strings"
	"sync"

	protocolflow "platform/sensor/internal/protocol/flow"
)

// ExporterBinding is Core-configured exporter→tenant authority.
// Matching uses transport provenance only — never Flow packet payload fields.
type ExporterBinding struct {
	ExporterAddr     netip.Addr
	ExporterPort     *uint16 // nil = any source port
	CollectorAddr    netip.Addr
	CollectorPort    *uint16 // nil = any collector port; zero Addr = any collector
	SensorID         string  // empty = any sensor
	IngressContext   string  // empty = any ingress context
	TenantID         string
	ExporterEntityID string
}

func (b ExporterBinding) validate() error {
	if !b.ExporterAddr.IsValid() {
		return &Error{Code: CodeInvalidConfig, Message: "exporter binding requires a valid exporter address"}
	}
	if strings.TrimSpace(b.TenantID) == "" || len(b.TenantID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "exporter binding requires a tenant ID within envelope bounds"}
	}
	if strings.TrimSpace(b.ExporterEntityID) == "" || len(b.ExporterEntityID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "exporter binding requires an exporter entity ID within envelope bounds"}
	}
	return nil
}

// BindingLookup is the transport-provenance key used to resolve tenant authority.
type BindingLookup struct {
	ExporterAddr     netip.Addr
	ExporterPort     uint16
	CollectorAddr    netip.Addr
	CollectorPort    uint16
	SensorID         string
	IngressContext   string
}

// BindingResolution is the authoritative tenant/exporter identity for a datagram.
type BindingResolution struct {
	TenantID         string
	ExporterEntityID string
}

// BindingRegistry holds configured exporter bindings. Empty registry fails closed
// (unbound) rather than inventing tenant authority from UDP peer addresses.
type BindingRegistry struct {
	mu       sync.RWMutex
	bindings []ExporterBinding
	synced   []ExporterBinding // from Core; static configuration takes precedence
}

// ReplaceSynced swaps the Core-supplied bindings. Invalid entries are left out.
func (r *BindingRegistry) ReplaceSynced(bindings []ExporterBinding) {
	valid := make([]ExporterBinding, 0, len(bindings))
	for _, b := range bindings {
		if b.validate() == nil {
			b.ExporterAddr = b.ExporterAddr.Unmap()
			valid = append(valid, b)
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.synced = valid
}

func NewBindingRegistry(bindings ...ExporterBinding) (*BindingRegistry, error) {
	r := &BindingRegistry{}
	for _, b := range bindings {
		if err := r.Add(b); err != nil {
			return nil, err
		}
	}
	return r, nil
}

func (r *BindingRegistry) Add(b ExporterBinding) error {
	if r == nil {
		return &Error{Code: CodeInvalidConfig, Message: "exporter binding registry is required"}
	}
	if err := b.validate(); err != nil {
		return err
	}
	b.ExporterAddr = b.ExporterAddr.Unmap()
	if b.CollectorAddr.IsValid() {
		b.CollectorAddr = b.CollectorAddr.Unmap()
		// The flow listener binds 0.0.0.0, and a dual-stack socket reports its
		// local address as ::. An unspecified collector address means any local
		// address, matching the zero-value "any collector" rule.
		if b.CollectorAddr.IsUnspecified() {
			b.CollectorAddr = netip.Addr{}
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.bindings = append(r.bindings, b)
	return nil
}

// Resolve returns the unique matching binding. Zero matches → unbound.
// Multiple matches that disagree on tenant/entity → ambiguous.
func (r *BindingRegistry) Resolve(key BindingLookup) (BindingResolution, error) {
	if r == nil {
		return BindingResolution{}, &Error{Code: CodeExporterUnbound, Message: "no exporter binding registry is configured"}
	}
	if !key.ExporterAddr.IsValid() {
		return BindingResolution{}, &Error{Code: CodeExporterUnbound, Message: "exporter transport address is missing"}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()

	var matches []ExporterBinding
	for _, b := range r.bindings {
		if !bindingMatches(b, key) {
			continue
		}
		matches = append(matches, b)
	}
	if len(matches) == 0 {
		for _, b := range r.synced {
			if bindingMatches(b, key) {
				matches = append(matches, b)
			}
		}
	}
	if len(matches) == 0 {
		return BindingResolution{}, &Error{Code: CodeExporterUnbound, Message: "no configured exporter binding matches transport provenance"}
	}
	first := matches[0]
	for i := 1; i < len(matches); i++ {
		if matches[i].TenantID != first.TenantID || matches[i].ExporterEntityID != first.ExporterEntityID {
			return BindingResolution{}, &Error{Code: CodeExporterAmbiguous, Message: "multiple exporter bindings disagree on tenant or entity authority"}
		}
	}
	return BindingResolution{TenantID: first.TenantID, ExporterEntityID: first.ExporterEntityID}, nil
}

func bindingMatches(b ExporterBinding, key BindingLookup) bool {
	if b.ExporterAddr.Unmap() != key.ExporterAddr.Unmap() {
		return false
	}
	if b.ExporterPort != nil && *b.ExporterPort != key.ExporterPort {
		return false
	}
	if b.CollectorAddr.IsValid() && b.CollectorAddr.Unmap() != key.CollectorAddr.Unmap() {
		return false
	}
	if b.CollectorPort != nil && *b.CollectorPort != key.CollectorPort {
		return false
	}
	if b.SensorID != "" && b.SensorID != key.SensorID {
		return false
	}
	if b.IngressContext != "" && b.IngressContext != key.IngressContext {
		return false
	}
	return true
}

func lookupFromV5(pkt *protocolflow.PacketV5) BindingLookup {
	return BindingLookup{
		ExporterAddr:   ipToAddr(pkt.Exporter.ExporterAddress),
		ExporterPort:   pkt.Exporter.ExporterPort,
		CollectorAddr:  ipToAddr(pkt.Transport.CollectorAddress),
		CollectorPort:  pkt.Transport.CollectorPort,
		SensorID:       pkt.Transport.SensorID,
		IngressContext: pkt.Transport.IngressContext,
	}
}

func lookupFromV9(pkt *protocolflow.V9RecordPacket, sensorID, ingress string) BindingLookup {
	return BindingLookup{
		ExporterAddr:   pkt.Key.Source.Addr().Unmap(),
		ExporterPort:   pkt.Key.Source.Port(),
		CollectorAddr:  pkt.Key.Collector.Addr().Unmap(),
		CollectorPort:  pkt.Key.Collector.Port(),
		SensorID:       sensorID,
		IngressContext: ingress,
	}
}

func lookupFromIPFIX(pkt *protocolflow.IPFIXRecordPacket, sensorID, ingress string) BindingLookup {
	return BindingLookup{
		ExporterAddr:   pkt.Key.Source.Addr().Unmap(),
		ExporterPort:   pkt.Key.Source.Port(),
		CollectorAddr:  pkt.Key.Collector.Addr().Unmap(),
		CollectorPort:  pkt.Key.Collector.Port(),
		SensorID:       sensorID,
		IngressContext: ingress,
	}
}

func lookupFromSFlow(obs *protocolflow.SFlowV5Observation, sensorID, ingress string) BindingLookup {
	return BindingLookup{
		ExporterAddr:   obs.Key.Source.Addr().Unmap(),
		ExporterPort:   obs.Key.Source.Port(),
		CollectorAddr:  obs.Key.Collector.Addr().Unmap(),
		CollectorPort:  obs.Key.Collector.Port(),
		SensorID:       sensorID,
		IngressContext: ingress,
	}
}

func ipToAddr(ip net.IP) netip.Addr {
	if ip == nil {
		return netip.Addr{}
	}
	addr, ok := netip.AddrFromSlice(ip)
	if !ok {
		return netip.Addr{}
	}
	return addr.Unmap()
}
