package syslogintegration

import (
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
)

type SourceBinding struct {
	SourceAddr     netip.Addr
	SourcePort     *uint16
	SensorID       string
	TenantID       string
	SourceEntityID string
}

func (b SourceBinding) validate() error {
	if !b.SourceAddr.IsValid() {
		return &Error{Code: CodeInvalidConfig, Message: "syslog source binding requires a valid source address"}
	}
	if strings.TrimSpace(b.TenantID) == "" || len(b.TenantID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "syslog source binding requires a tenant ID"}
	}
	if strings.TrimSpace(b.SourceEntityID) == "" || len(b.SourceEntityID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "syslog source binding requires a source entity ID"}
	}
	return nil
}

type BindingLookup struct {
	SourceAddr netip.Addr
	SourcePort uint16
	SensorID   string
}

type BindingResolution struct {
	TenantID       string
	SourceEntityID string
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
		return &Error{Code: CodeInvalidConfig, Message: "syslog binding registry is required"}
	}
	if err := b.validate(); err != nil {
		return err
	}
	b.SourceAddr = b.SourceAddr.Unmap()
	r.mu.Lock()
	r.bindings = append(r.bindings, b)
	r.mu.Unlock()
	return nil
}

func (r *BindingRegistry) Resolve(key BindingLookup) (BindingResolution, error) {
	if r == nil {
		return BindingResolution{}, &Error{Code: CodeSourceUnbound, Message: "no syslog binding registry is configured"}
	}
	if !key.SourceAddr.IsValid() {
		return BindingResolution{}, &Error{Code: CodeSourceUnbound, Message: "syslog source address is missing"}
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	var matches []SourceBinding
	for _, b := range r.bindings {
		if b.SourceAddr.Unmap() != key.SourceAddr.Unmap() {
			continue
		}
		if b.SourcePort != nil && *b.SourcePort != key.SourcePort {
			continue
		}
		if b.SensorID != "" && b.SensorID != key.SensorID {
			continue
		}
		matches = append(matches, b)
	}
	if len(matches) == 0 {
		return BindingResolution{}, &Error{Code: CodeSourceUnbound, Message: "no configured syslog binding matches transport provenance"}
	}
	first := matches[0]
	for i := 1; i < len(matches); i++ {
		if matches[i].TenantID != first.TenantID || matches[i].SourceEntityID != first.SourceEntityID {
			return BindingResolution{}, &Error{Code: CodeSourceAmbiguous, Message: "multiple syslog bindings disagree on tenant or source authority"}
		}
	}
	return BindingResolution{TenantID: first.TenantID, SourceEntityID: first.SourceEntityID}, nil
}

func lookupFromSourceAddress(sensorID, address string) BindingLookup {
	host, portText, err := net.SplitHostPort(address)
	if err != nil {
		// Address may be host-only.
		if addr, aerr := netip.ParseAddr(address); aerr == nil {
			return BindingLookup{SourceAddr: addr.Unmap(), SensorID: sensorID}
		}
		if ip := net.ParseIP(address); ip != nil {
			addr, _ := netip.AddrFromSlice(ip)
			return BindingLookup{SourceAddr: addr.Unmap(), SensorID: sensorID}
		}
		return BindingLookup{SensorID: sensorID}
	}
	port, _ := strconv.Atoi(portText)
	lookup := BindingLookup{SourcePort: uint16(port), SensorID: sensorID}
	if addr, err := netip.ParseAddr(host); err == nil {
		lookup.SourceAddr = addr.Unmap()
	} else if ip := net.ParseIP(host); ip != nil {
		addr, _ := netip.AddrFromSlice(ip)
		lookup.SourceAddr = addr.Unmap()
	}
	return lookup
}
