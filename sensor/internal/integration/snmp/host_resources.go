package snmpintegration

import (
	"encoding/json"
	"math"
	"strings"
	"time"

	protocolsnmp "platform/sensor/internal/protocol/snmp"
)

const (
	cpuMetricID    = "system.cpu.utilization"
	memoryMetricID = "system.memory.utilization"

	hrProcessorLoadPrefix = "1.3.6.1.2.1.25.3.3.1.2."
	hrStorageTypePrefix   = "1.3.6.1.2.1.25.2.3.1.2."
	hrStorageSizePrefix   = "1.3.6.1.2.1.25.2.3.1.5."
	hrStorageUsedPrefix   = "1.3.6.1.2.1.25.2.3.1.6."
	hrStorageRam          = "1.3.6.1.2.1.25.2.1.2"
)

type storageRow struct {
	ram  bool
	size *float64
	used *float64
}

// applyHostResourcePercentages stores HOST-RESOURCES-MIB processor and memory
// use as percentages. Missing, non-numeric, or out-of-range readings produce
// no sample. Optional HOST-RESOURCES exceptions and non-numeric rows are
// omitted so a device without those objects still delivers its other readings.
func applyHostResourcePercentages(result resultWire) (resultWire, []byte, error) {
	kept := make([]observationWire, 0, len(result.Observations)+2)
	var loads []float64
	rows := map[string]*storageRow{}
	row := func(index string) *storageRow {
		if rows[index] == nil {
			rows[index] = &storageRow{}
		}
		return rows[index]
	}

	for _, obs := range result.Observations {
		oid := canonicalOID(obs.OID)
		switch {
		case strings.HasPrefix(oid, hrProcessorLoadPrefix):
			if load, ok := percentReading(obs); ok {
				loads = append(loads, load)
			}
			if obs.Status == protocolsnmp.ObservationValue && numericObservation(obs) {
				kept = append(kept, obs)
			}
		case strings.HasPrefix(oid, hrStorageTypePrefix):
			if obs.Status == protocolsnmp.ObservationValue && obs.Value.Text != nil {
				row(strings.TrimPrefix(oid, hrStorageTypePrefix)).ram = canonicalOID(*obs.Value.Text) == hrStorageRam
			}
		case strings.HasPrefix(oid, hrStorageSizePrefix):
			if size, ok := nonNegativeReading(obs); ok {
				row(strings.TrimPrefix(oid, hrStorageSizePrefix)).size = &size
			}
			if obs.Status == protocolsnmp.ObservationValue && numericObservation(obs) {
				kept = append(kept, obs)
			}
		case strings.HasPrefix(oid, hrStorageUsedPrefix):
			if used, ok := nonNegativeReading(obs); ok {
				row(strings.TrimPrefix(oid, hrStorageUsedPrefix)).used = &used
			}
			if obs.Status == protocolsnmp.ObservationValue && numericObservation(obs) {
				kept = append(kept, obs)
			}
		case optionalHostResourceOID(oid):
			if obs.Status == protocolsnmp.ObservationValue && numericObservation(obs) {
				kept = append(kept, obs)
			}
		default:
			kept = append(kept, obs)
		}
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

func numericObservation(obs observationWire) bool {
	return obs.Value.Integer != nil || obs.Value.Unsigned != nil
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
