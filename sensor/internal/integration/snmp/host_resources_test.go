package snmpintegration

import (
	"encoding/json"
	"testing"
	"time"

	protocolsnmp "platform/sensor/internal/protocol/snmp"
)

func TestHostResourcesStoreProcessorAndMemoryPercentages(t *testing.T) {
	collected := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	result := resultWire{
		SchemaVersion: 1,
		Version:       protocolsnmp.Version2c,
		Operation:     protocolsnmp.OperationGet,
		CollectedAt:   collected,
		Observations: []observationWire{
			integerObs(".1.3.6.1.2.1.2.2.1.8.1", 1, collected),
			integerObs(".1.3.6.1.2.1.25.3.3.1.2.1", 20, collected),
			oidObs(".1.3.6.1.2.1.25.2.3.1.2.1", ".1.3.6.1.2.1.25.2.1.2", collected),
			integerObs(".1.3.6.1.2.1.25.2.3.1.5.1", 1048576, collected),
			integerObs(".1.3.6.1.2.1.25.2.3.1.6.1", 524288, collected),
		},
	}
	got, encoded, err := applyHostResourcePercentages(result)
	if err != nil {
		t.Fatal(err)
	}
	if metricValue(got, cpuMetricID) != 20 {
		t.Fatalf("cpu = %v", metricValue(got, cpuMetricID))
	}
	if metricValue(got, memoryMetricID) != 50 {
		t.Fatalf("memory = %v", metricValue(got, memoryMetricID))
	}
	if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
		t.Fatal("interface reading was dropped")
	}
	var decoded resultWire
	if err := json.Unmarshal(encoded, &decoded); err != nil {
		t.Fatal(err)
	}
}

func TestHostResourcesMissingObjectsProduceNoNamedSample(t *testing.T) {
	collected := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	result := resultWire{
		SchemaVersion: 1,
		Version:       protocolsnmp.Version2c,
		Operation:     protocolsnmp.OperationGet,
		CollectedAt:   collected,
		Observations: []observationWire{
			integerObs(".1.3.6.1.2.1.2.2.1.8.1", 1, collected),
			hostResourceExceptionObs(".1.3.6.1.2.1.25.3.3.1.2.1", collected),
			hostResourceExceptionObs(".1.3.6.1.2.1.25.2.3.1.2.1", collected),
			hostResourceExceptionObs(".1.3.6.1.2.1.25.2.3.1.5.1", collected),
			hostResourceExceptionObs(".1.3.6.1.2.1.25.2.3.1.6.1", collected),
		},
	}
	got, _, err := applyHostResourcePercentages(result)
	if err != nil {
		t.Fatal(err)
	}
	if hasMetric(got, cpuMetricID) || hasMetric(got, memoryMetricID) {
		t.Fatalf("missing HOST-RESOURCES objects invented a sample: %+v", got.Observations)
	}
	if len(got.Observations) != 1 || got.Observations[0].OID != ".1.3.6.1.2.1.2.2.1.8.1" {
		t.Fatalf("optional exceptions were kept: %+v", got.Observations)
	}
}

func TestHostResourcesRejectOutOfRangeAndNonRamWithoutInventing(t *testing.T) {
	collected := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	result := resultWire{
		SchemaVersion: 1,
		CollectedAt:   collected,
		Observations: []observationWire{
			integerObs(".1.3.6.1.2.1.25.3.3.1.2.1", 140, collected),
			oidObs(".1.3.6.1.2.1.25.2.3.1.2.1", ".1.3.6.1.2.1.25.2.1.4", collected),
			integerObs(".1.3.6.1.2.1.25.2.3.1.5.1", 100, collected),
			integerObs(".1.3.6.1.2.1.25.2.3.1.6.1", 40, collected),
		},
	}
	got, _, err := applyHostResourcePercentages(result)
	if err != nil {
		t.Fatal(err)
	}
	if hasMetric(got, cpuMetricID) || hasMetric(got, memoryMetricID) {
		t.Fatalf("invalid readings became percentages: %+v", got.Observations)
	}
}

func TestHostResourcesAverageProcessorsAndKeepFractionalMemory(t *testing.T) {
	collected := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	result := resultWire{
		SchemaVersion: 1,
		CollectedAt:   collected,
		Observations: []observationWire{
			integerObs(".1.3.6.1.2.1.25.3.3.1.2.1", 10, collected),
			integerObs(".1.3.6.1.2.1.25.3.3.1.2.2", 30, collected),
			oidObs(".1.3.6.1.2.1.25.2.3.1.2.4", "1.3.6.1.2.1.25.2.1.2", collected),
			integerObs(".1.3.6.1.2.1.25.2.3.1.5.4", 3, collected),
			integerObs(".1.3.6.1.2.1.25.2.3.1.6.4", 1, collected),
		},
	}
	got, _, err := applyHostResourcePercentages(result)
	if err != nil {
		t.Fatal(err)
	}
	if metricValue(got, cpuMetricID) != 20 {
		t.Fatalf("cpu average = %v", metricValue(got, cpuMetricID))
	}
	memory := metricValue(got, memoryMetricID)
	if memory < 33.3 || memory > 33.4 {
		t.Fatalf("memory percent = %v", memory)
	}
}

func integerObs(oid string, value int64, collected time.Time) observationWire {
	v := value
	return observationWire{
		OID: oid, SourceOID: oid, BERType: 2, BERTypeName: "Integer",
		CollectedAt: collected, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue,
		Value: valueWire{Kind: protocolsnmp.ValueInteger, Integer: &v},
	}
}

func oidObs(oid, value string, collected time.Time) observationWire {
	text := value
	return observationWire{
		OID: oid, SourceOID: oid, BERType: 6, BERTypeName: "ObjectIdentifier",
		CollectedAt: collected, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue,
		Value: valueWire{Kind: protocolsnmp.ValueOID, Text: &text},
	}
}

func hostResourceExceptionObs(oid string, collected time.Time) observationWire {
	return observationWire{
		OID: oid, SourceOID: oid, BERType: 128, BERTypeName: "NoSuchObject",
		CollectedAt: collected, Quality: protocolsnmp.QualityUnknown, Status: protocolsnmp.ObservationException,
		ErrorCode: protocolsnmp.CodeNoSuchObject, Value: valueWire{Kind: protocolsnmp.ValueException},
	}
}

func hasMetric(result resultWire, metricID string) bool {
	for _, obs := range result.Observations {
		if obs.OID == metricID {
			return true
		}
	}
	return false
}

func metricValue(result resultWire, metricID string) float64 {
	for _, obs := range result.Observations {
		if obs.OID != metricID {
			continue
		}
		if obs.Value.Integer != nil {
			return float64(*obs.Value.Integer)
		}
		if obs.Value.Number != nil {
			return *obs.Value.Number
		}
	}
	return -1
}
