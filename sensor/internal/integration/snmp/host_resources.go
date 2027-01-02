package snmpintegration

import (
	"context"
	"encoding/json"
	"math"
	"strings"
	"time"

	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
)

const (
	cpuMetricID    = "system.cpu.utilization"
	memoryMetricID = "system.memory.utilization"

	hrProcessorLoadColumn = "1.3.6.1.2.1.25.3.3.1.2"
	hrStorageTypeColumn   = "1.3.6.1.2.1.25.2.3.1.2"
	hrStorageSizeColumn   = "1.3.6.1.2.1.25.2.3.1.5"
	hrStorageUsedColumn   = "1.3.6.1.2.1.25.2.3.1.6"

	hrProcessorLoadPrefix = hrProcessorLoadColumn + "."
	hrStorageTypePrefix   = hrStorageTypeColumn + "."
	hrStorageSizePrefix   = hrStorageSizeColumn + "."
	hrStorageUsedPrefix   = hrStorageUsedColumn + "."
	hrStorageRam          = "1.3.6.1.2.1.25.2.1.2"

	defaultHostResourceMaxWalkEntries = 128
	hostResourceSpoolReserve          = 250 * time.Millisecond
)

type storageRow struct {
	ram  bool
	size *float64
	used *float64
}

func (e *Executor) collectHostResourceObservations(ctx context.Context, job scheduler.Job, baseReq protocolsnmp.Request) []observationWire {
	var processorRoot, storageTypeRoot, storageSizeRoot, storageUsedRoot string
	for _, raw := range baseReq.HostResourceOIDs {
		switch canonicalOID(raw) {
		case hrProcessorLoadColumn:
			processorRoot = raw
		case hrStorageTypeColumn:
			storageTypeRoot = raw
		case hrStorageSizeColumn:
			storageSizeRoot = raw
		case hrStorageUsedColumn:
			storageUsedRoot = raw
		}
	}

	maxWalkEntries := baseReq.Limits.MaxWalkEntries
	if maxWalkEntries <= 0 {
		maxWalkEntries = defaultHostResourceMaxWalkEntries
	}

	resultBytes := min(65536, e.cfg.MaxSNMPResultBytes)
	if baseReq.Limits.MaxResultBytes > 0 {
		resultBytes = min(resultBytes, baseReq.Limits.MaxResultBytes)
	}
	walk := walkLimits{operation: protocolsnmp.OperationWalk, repetitions: 1, entries: maxWalkEntries, resultBytes: resultBytes}

	var collected []observationWire
	if processorRoot != "" {
		if obs, ok := e.walkColumn(ctx, job, baseReq, processorRoot, walk); ok {
			collected = append(collected, obs...)
		}
	}

	if storageTypeRoot != "" && storageSizeRoot != "" && storageUsedRoot != "" {
		if typeObs, ok := e.walkColumn(ctx, job, baseReq, storageTypeRoot, walk); ok {
			if sizeObs, ok := e.walkColumn(ctx, job, baseReq, storageSizeRoot, walk); ok {
				if usedObs, ok := e.walkColumn(ctx, job, baseReq, storageUsedRoot, walk); ok {
					collected = append(collected, typeObs...)
					collected = append(collected, sizeObs...)
					collected = append(collected, usedObs...)
				}
			}
		}
	}

	return collected
}

type walkLimits struct {
	operation   protocolsnmp.Operation
	repetitions uint32
	entries     int
	resultBytes int
}

func (e *Executor) walkColumn(
	ctx context.Context,
	job scheduler.Job,
	baseReq protocolsnmp.Request,
	rootOID string,
	limits walkLimits,
) ([]observationWire, bool) {
	budget := baseReq.Timeout
	if budget <= 0 {
		budget = 2 * time.Second
	}
	if deadline, ok := ctx.Deadline(); ok {
		remaining := time.Until(deadline)
		if remaining <= hostResourceSpoolReserve {
			return nil, false
		}
		if maxBudget := remaining - hostResourceSpoolReserve; maxBudget < budget {
			budget = maxBudget
		}
	}
	budget = budget.Truncate(time.Millisecond)
	if budget <= 0 {
		return nil, false
	}

	walkReq := baseReq
	walkReq.OIDs = []string{rootOID}
	walkReq.HostResourceOIDs = nil
	walkReq.InterfaceColumns = nil
	walkReq.Operation = limits.operation
	walkReq.Timeout = budget
	walkReq.ExecutionTimeout = budget
	walkReq.Retry = protocolsnmp.RetryPolicy{MaxAttempts: 1}
	walkReq.Limits = protocolsnmp.Limits{
		MaxOIDs:            1,
		MaxWalkEntries:     limits.entries,
		MaxBulkRepetitions: limits.repetitions,
		MaxResults:         limits.entries,
		MaxResultBytes:     limits.resultBytes,
	}

	payload, err := protocolsnmp.EncodeSchedulerPayload(walkReq)
	if err != nil {
		return nil, false
	}

	walkJob := job
	walkJob.Payload = payload
	walkJob.Timeout = budget

	walkCtx, cancel := context.WithTimeout(ctx, budget)
	defer cancel()

	res, err := e.base.Execute(walkCtx, walkJob)
	if err != nil || len(res.Payload) == 0 || len(res.Payload) > e.cfg.MaxSNMPResultBytes {
		return nil, false
	}
	decoded, err := decodeResult(res.Payload, e.cfg.MaxSNMPResultBytes)
	if err != nil || len(decoded.Observations) > limits.entries {
		return nil, false
	}
	return decoded.Observations, true
}

// applyHostResourcePercentages stores HOST-RESOURCES-MIB processor and memory
// use as percentages. Missing, non-numeric, or out-of-range readings produce
// no sample. Raw HOST-RESOURCES rows are dropped after computing the named
// utilization percentages so unused OIDs are not stored.
func applyHostResourcePercentages(result resultWire, extra ...observationWire) (resultWire, []byte, error) {
	kept := make([]observationWire, 0, len(result.Observations)+2)
	var loads []float64
	rows := map[string]*storageRow{}
	row := func(index string) *storageRow {
		if rows[index] == nil {
			rows[index] = &storageRow{}
		}
		return rows[index]
	}

	consume := func(obs observationWire, keepOther bool) {
		oid := canonicalOID(obs.OID)
		switch {
		case strings.HasPrefix(oid, hrProcessorLoadPrefix):
			if load, ok := percentReading(obs); ok {
				loads = append(loads, load)
			}
		case strings.HasPrefix(oid, hrStorageTypePrefix):
			if obs.Status == protocolsnmp.ObservationValue && obs.Value.Text != nil {
				row(strings.TrimPrefix(oid, hrStorageTypePrefix)).ram = canonicalOID(*obs.Value.Text) == hrStorageRam
			}
		case strings.HasPrefix(oid, hrStorageSizePrefix):
			if size, ok := nonNegativeReading(obs); ok {
				row(strings.TrimPrefix(oid, hrStorageSizePrefix)).size = &size
			}
		case strings.HasPrefix(oid, hrStorageUsedPrefix):
			if used, ok := nonNegativeReading(obs); ok {
				row(strings.TrimPrefix(oid, hrStorageUsedPrefix)).used = &used
			}
		case optionalHostResourceOID(oid):
			// Dropped after computing percentages; no raw host-resource OIDs are stored.
		default:
			if keepOther {
				kept = append(kept, obs)
			}
		}
	}

	for _, obs := range result.Observations {
		consume(obs, true)
	}
	for _, obs := range extra {
		consume(obs, false)
	}

	if cpu, ok := averagePercent(loads); ok {
		kept = append(kept, namedPercent(cpuMetricID, ".1.3.6.1.2.1.25.3.3.1.2", cpu, result.CollectedAt))
	}
	if memory, ok := ramPercent(rows); ok {
		kept = append(kept, namedPercent(memoryMetricID, ".1.3.6.1.2.1.25.2.3.1.6", memory, result.CollectedAt))
	}
	result.Observations = kept
	encoded, err := json.Marshal(result)
	if err != nil {
		return resultWire{}, nil, err
	}
	return result, encoded, nil
}

func optionalHostResourceOID(oid string) bool {
	return strings.HasPrefix(oid, "1.3.6.1.2.1.25.3.3.1.") ||
		strings.HasPrefix(oid, "1.3.6.1.2.1.25.2.3.1.") ||
		oid == "1.3.6.1.2.1.25.2.2.0"
}

func canonicalOID(oid string) string {
	return strings.TrimPrefix(strings.TrimSpace(oid), ".")
}

func percentReading(obs observationWire) (float64, bool) {
	value, ok := nonNegativeReading(obs)
	if !ok || value > 100 {
		return 0, false
	}
	return value, true
}

func nonNegativeReading(obs observationWire) (float64, bool) {
	if obs.Status != protocolsnmp.ObservationValue {
		return 0, false
	}
	switch {
	case obs.Value.Integer != nil && *obs.Value.Integer >= 0:
		return float64(*obs.Value.Integer), true
	case obs.Value.Unsigned != nil:
		return float64(*obs.Value.Unsigned), true
	default:
		return 0, false
	}
}

func averagePercent(loads []float64) (float64, bool) {
	if len(loads) == 0 {
		return 0, false
	}
	var sum float64
	for _, load := range loads {
		sum += load
	}
	return sum / float64(len(loads)), true
}

func ramPercent(rows map[string]*storageRow) (float64, bool) {
	var bestSize float64
	var bestPercent float64
	found := false
	for _, row := range rows {
		if row == nil || !row.ram || row.size == nil || row.used == nil || *row.size <= 0 || *row.used > *row.size {
			continue
		}
		if !found || *row.size > bestSize {
			bestSize = *row.size
			bestPercent = (*row.used / *row.size) * 100
			found = true
		}
	}
	if !found || math.IsNaN(bestPercent) || math.IsInf(bestPercent, 0) || bestPercent < 0 || bestPercent > 100 {
		return 0, false
	}
	return bestPercent, true
}

func namedPercent(metricID, sourceOID string, percent float64, collectedAt time.Time) observationWire {
	obs := observationWire{
		OID:         metricID,
		SourceOID:   sourceOID,
		BERType:     2,
		BERTypeName: "Integer",
		CollectedAt: collectedAt.UTC(),
		Quality:     protocolsnmp.QualityGood,
		Status:      protocolsnmp.ObservationValue,
	}
	if percent == math.Trunc(percent) && percent >= math.MinInt64 && percent <= math.MaxInt64 {
		value := int64(percent)
		obs.Value = valueWire{Kind: protocolsnmp.ValueInteger, Integer: &value}
		return obs
	}
	obs.BERTypeName = "Percent"
	obs.Value = valueWire{Kind: "NUMBER", Number: &percent}
	return obs
}
