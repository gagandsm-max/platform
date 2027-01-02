package snmpintegration

import (
	"context"
	"slices"
	"strings"

	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
)

// IF-MIB (RFC 2863) columns, which every vendor's switch, router, firewall and access point serves.
const (
	ifOperStatusColumn  = "1.3.6.1.2.1.2.2.1.8"
	ifHCInOctetsColumn  = "1.3.6.1.2.1.31.1.1.1.6"
	ifHCOutOctetsColumn = "1.3.6.1.2.1.31.1.1.1.10"
	ifInOctetsColumn    = "1.3.6.1.2.1.2.2.1.10"
	ifOutOctetsColumn   = "1.3.6.1.2.1.2.2.1.16"

	maxInterfaces          = 512
	interfaceResultBytes   = 512 * 1024
	interfaceBulkRepeaters = 20
)

// Used when an agent has no 64-bit counter.
var counter32Column = map[string]string{
	ifHCInOctetsColumn:  ifInOctetsColumn,
	ifHCOutOctetsColumn: ifOutOctetsColumn,
}

// collectInterfaceObservations reads the requested columns for every interface. A column the agent
// does not serve, or one with more than maxInterfaces rows, is left out.
func (e *Executor) collectInterfaceObservations(ctx context.Context, job scheduler.Job, baseReq protocolsnmp.Request) []observationWire {
	walk := walkLimits{operation: protocolsnmp.OperationWalk, repetitions: 1, entries: maxInterfaces,
		resultBytes: min(interfaceResultBytes, e.cfg.MaxSNMPResultBytes)}
	if baseReq.Version != protocolsnmp.Version1 {
		walk.operation, walk.repetitions = protocolsnmp.OperationBulkWalk, interfaceBulkRepeaters
	}
	var collected []observationWire
	for _, column := range baseReq.InterfaceColumns {
		rows, ok := e.walkColumn(ctx, job, baseReq, column, walk)
		if fallback := counter32Column[canonicalOID(column)]; ok && len(rows) == 0 && fallback != "" {
			rows, _ = e.walkColumn(ctx, job, baseReq, "."+fallback, walk)
		}
		collected = append(collected, rows...)
	}
	return collected
}

// mergeObservations appends the walked rows, which replace a GET of the same object. A GET that found
// no object in a walked column is dropped: Core refuses a whole batch that holds a non-value.
func mergeObservations(got, walked []observationWire, columns []string) []observationWire {
	seen := make(map[string]bool, len(walked))
	for _, o := range walked {
		seen[canonicalOID(o.OID)] = true
	}
	inColumn := func(oid string) bool {
		return slices.ContainsFunc(columns, func(c string) bool { return strings.HasPrefix(oid, canonicalOID(c)+".") })
	}
	merged := make([]observationWire, 0, len(got)+len(walked))
	for _, o := range got {
		oid := canonicalOID(o.OID)
		if seen[oid] || (o.Status != protocolsnmp.ObservationValue && inColumn(oid)) {
			continue
		}
		merged = append(merged, o)
	}
	return append(merged, walked...)
}
