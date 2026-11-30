package snmptrap

import (
	"net"
	"net/netip"
	"strings"
	"sync"
)

// SourceBinding maps trap transport provenance to tenant authority.
// Packet fields never select tenant.
type SourceBinding struct {
	SourceAddr       netip.Addr
	SourcePort       *uint16
	CollectorAddr    netip.Addr
	CollectorPort    *uint16
	SensorID         string
	TenantID         string
	NotifierEntityID string
}

func (b SourceBinding) validate() error {
	if !b.SourceAddr.IsValid() {
		return &Error{Code: CodeInvalidConfig, Message: "trap source binding requires a valid source address"}
	}
	if strings.TrimSpace(b.TenantID) == "" || len(b.TenantID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "trap source binding requires a tenant ID"}
	}
	if strings.TrimSpace(b.NotifierEntityID) == "" || len(b.NotifierEntityID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "trap source binding requires a notifier entity ID"}
	}
	return nil
}

type BindingLookup struct {
	SourceAddr, CollectorAddr netip.Addr
	SourcePort, CollectorPort uint16
	SensorID                  string
}

type BindingResolution struct {
	TenantID         string
	NotifierEntityID string
}

type BindingRegistry struct {
	mu       sync.RWMutex
	bindings []SourceBinding
}

func NewBindingRegistry(bindings ...SourceBinding) (*BindingRegistry, error) {
	r := &BindingRegistry{}
	for _, b := range bindings {
		if err := r.Add(b); err != nil {
			return nil, err
		}
	}
	return r, nil
}

func (r *BindingRegistry) Add(b SourceBinding) error {
	if r == nil {
		return &Error{Code: CodeInvalidConfig, Message: "trap binding registry is required"}
	}
	if err := b.validate(); err != nil {
		return err
	}
	b.SourceAddr = b.SourceAddr.Unmap()
	if b.CollectorAddr.IsValid() {
		b.CollectorAddr = b.CollectorAddr.Unmap()
	}
	r.mu.Lock()
	r.bindings = append(r.bindings, b)
	r.mu.Unlock()
	return nil
}

func (r *BindingRegistry) Resolve(key BindingLookup) (BindingResolution, error) {
	if r == nil {
		return BindingResolution{}, &Error{Code: CodeSourceUnbound, Message: "no trap binding registry is configured"}
	}
	if !key.SourceAddr.IsValid() {
		return BindingResolution{}, &Error{Code: CodeSourceUnbound, Message: "trap source address is missing"}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	var matches []SourceBinding
	for _, b := range r.bindings {
		if !sourceMatches(b, key) {
			continue
		}
		matches = append(matches, b)
	}
	if len(matches) == 0 {
		return BindingResolution{}, &Error{Code: CodeSourceUnbound, Message: "no configured trap binding matches transport provenance"}
	}
	first := matches[0]
	for i := 1; i < len(matches); i++ {
		if matches[i].TenantID != first.TenantID || matches[i].NotifierEntityID != first.NotifierEntityID {
			return BindingResolution{}, &Error{Code: CodeSourceAmbiguous, Message: "multiple trap bindings disagree on tenant or notifier authority"}
		}
	}
	return BindingResolution{TenantID: first.TenantID, NotifierEntityID: first.NotifierEntityID}, nil
}

func sourceMatches(b SourceBinding, key BindingLookup) bool {
	if b.SourceAddr.Unmap() != key.SourceAddr.Unmap() {
		return false
	}
	if b.SourcePort != nil && *b.SourcePort != key.SourcePort {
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
	return true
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
