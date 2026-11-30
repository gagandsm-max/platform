package flow

import (
	"fmt"
	"net"
	"net/url"
	"time"
)

// ProtocolFamily represents the flow protocol family.
type ProtocolFamily string

const (
	ProtocolNetFlowV5 ProtocolFamily = "NETFLOW_V5"
	ProtocolNetFlowV9 ProtocolFamily = "NETFLOW_V9"
	ProtocolIPFIX     ProtocolFamily = "IPFIX"
	ProtocolSFlowV5   ProtocolFamily = "SFLOW_V5"
)

// FlowEvidenceClass categorizes the flow evidence according to Platform_05 §5.4.
// Note: sFlow interface/device counter samples are NOT flow records and belong to metric paths.
type FlowEvidenceClass string

const (
	EvidenceClassNetFlowCounter    FlowEvidenceClass = "NETFLOW_COUNTER"
	EvidenceClassIPFIXCounter      FlowEvidenceClass = "IPFIX_COUNTER"
	EvidenceClassSFlowSampledFrame FlowEvidenceClass = "SFLOW_SAMPLED_FRAME"
	EvidenceClassOtherQualified    FlowEvidenceClass = "OTHER_QUALIFIED"
)

// SamplingState specifies whether sampling is active and certified (Platform_17 §13.9).
// Invariants:
//   - Estimation is eligible ONLY under SAMPLED_KNOWN.
//   - SAMPLED_UNKNOWN MUST NOT be treated as UNSAMPLED and must not silently scale observed traffic.
//   - Never silently average different sampling rates/models.
type SamplingState string

const (
	SamplingStateUnsampled      SamplingState = "UNSAMPLED"
	SamplingStateSampledKnown   SamplingState = "SAMPLED_KNOWN"
	SamplingStateSampledUnknown SamplingState = "SAMPLED_UNKNOWN"
)

// SamplingMode represents the mode of sampling if reported by the exporter header.
type SamplingMode string

const (
	SamplingModeNone          SamplingMode = "NONE"
	SamplingModeDeterministic SamplingMode = "DETERMINISTIC"
	SamplingModeRandom        SamplingMode = "RANDOM"
	SamplingModeUnknown       SamplingMode = "UNKNOWN"
)

// Direction represents flow direction (Platform_17 §13.9).
// Invariant: Direction MUST NOT be fabricated. If direction cannot be derived from a
// certified observation point / interface relation, it MUST remain UNKNOWN.
type Direction string

const (
	DirectionIngress Direction = "INGRESS"
	DirectionEgress  Direction = "EGRESS"
	DirectionUnknown Direction = "UNKNOWN"
)

// Quality represents flow observation quality.
type Quality string

const (
	QualityGood    Quality = "GOOD"
	QualityPartial Quality = "PARTIAL"
	QualityUnknown Quality = "UNKNOWN"
)

// TransportProvenance captures collector-side transport context.
// Caller-supplied; bare UDP datagrams cannot establish this context on their own.
type TransportProvenance struct {
	CollectorAddress net.IP    `json:"collectorAddress"`
	CollectorPort    uint16    `json:"collectorPort"`
	ReceivedAt       time.Time `json:"receivedAt"`
	SensorID         string    `json:"sensorId"`
	IngressContext   string    `json:"ingressContext"` // Verified listener/interface/VRF/routing domain
}

// ExporterProvenance captures exporter identity separately from untrusted datagram fields.
// Invariant per Platform_10 §209: Tenant identity MUST NEVER be inferred from datagram contents.
// Resolving exporter authority to a tenant belongs to Core configuration/binding, not the parser.
type ExporterProvenance struct {
	ExporterAddress  net.IP `json:"exporterAddress"`
	ExporterPort     uint16 `json:"exporterPort"`
	ExporterEntityID string `json:"exporterEntityId"` // Authoritative resolved exporter binding (if known)
	RoutingDomain    string `json:"routingDomain"`    // Verified VRF/routing domain
}

// BuildStreamIdentity generates a deterministic stream key for exporter stream correlation.
// Per Platform_10 §211-§212: NetFlow v5 binds authoritative exporter binding + verified routing domain +
// source IP/port + engine type/ID. Separated trusted routing domains MUST NOT share stream state.
// Tenant authority MUST NEVER be inferred from raw UDP packet fields.
func BuildStreamIdentity(protocol ProtocolFamily, exporter ExporterProvenance, engineType, engineID uint8) string {
	rd := exporter.RoutingDomain
	if rd == "" {
		rd = "default"
	}
	entity := exporter.ExporterEntityID
	if entity == "" {
		entity = "unbound"
	}
	addr := "<nil>"
	if exporter.ExporterAddress != nil {
		if exporter.ExporterAddress.To4() != nil {
			addr = exporter.ExporterAddress.String()
		} else {
			addr = "[" + exporter.ExporterAddress.String() + "]"
		}
	}
	return fmt.Sprintf("%s/%s/%s/%s:%d/engine:%d:%d", protocol, url.QueryEscape(rd), url.QueryEscape(entity), addr, exporter.ExporterPort, engineType, engineID)
}

// Record is the canonical protocol-neutral flow record representing observed flow telemetry.
// All observed raw facts are immutable. Estimated totals are strictly nullable and nil by default.
type Record struct {
	// Identity and provenance
	StreamID         string            `json:"streamId"`
	ExporterEntityID string            `json:"exporterEntityId,omitempty"`
	SensorID         string            `json:"sensorId,omitempty"`
	TrustedIngressID string            `json:"trustedIngressId,omitempty"`
	ProtocolFamily   ProtocolFamily    `json:"protocolFamily"`
	EvidenceClass    FlowEvidenceClass `json:"flowEvidenceClass"`

	// Flow addressing and tuple
	SrcAddr         net.IP `json:"srcAddr"`
	DstAddr         net.IP `json:"dstAddr"`
	NextHop         net.IP `json:"nextHop,omitempty"`
	SrcPort         uint16 `json:"srcPort"`
	DstPort         uint16 `json:"dstPort"`
	Protocol        uint8  `json:"protocol"`
	IPVersion       uint8  `json:"ipVersion"`
	InputInterface  uint32 `json:"inputInterface"`
	OutputInterface uint32 `json:"outputInterface"`

	// Observed metrics (raw facts - immutable, never replaced by estimates)
	ObservedBytes   uint64 `json:"observedBytes"`
	ObservedPackets uint64 `json:"observedPackets"`

	// Estimated metrics (strictly nullable, not fabricated by decoder)
	EstimatedBytes   *uint64 `json:"estimatedBytes,omitempty"`
	EstimatedPackets *uint64 `json:"estimatedPackets,omitempty"`
	EstimationMethod string  `json:"estimationMethod,omitempty"`

	// Sampling metadata
	SamplingState    SamplingState `json:"samplingState"`
	SamplingMode     SamplingMode  `json:"samplingMode"`
	SamplingInterval uint16        `json:"samplingInterval"`
	SamplingRate     uint32        `json:"samplingRate"`
	SamplingCohortID string        `json:"samplingCohortId"`

	// Flow timestamps
	StartTime         time.Time `json:"startTime,omitempty"`
	EndTime           time.Time `json:"endTime,omitempty"`
	StartUptimeMillis uint32    `json:"startUptimeMillis"`
	EndUptimeMillis   uint32    `json:"endUptimeMillis"`

	// Protocol flags & routing
	TCPFlags uint8  `json:"tcpFlags"`
	ToS      uint8  `json:"tos"`
	SrcAS    uint32 `json:"srcAs"`
	DstAS    uint32 `json:"dstAs"`
	SrcMask  uint8  `json:"srcMask"`
	DstMask  uint8  `json:"dstMask"`

	// Classification and quality
	Direction Direction `json:"direction"`
	Quality   Quality   `json:"quality"`

	// Raw datagram header evidence (raw facts)
	RawExportEpoch     time.Time `json:"rawExportEpoch,omitempty"`
	RawSysUptimeMillis uint32    `json:"rawSysUptimeMillis"`
	RawFlowSequence    uint32    `json:"rawFlowSequence"`
	EngineType         uint8     `json:"engineType"`
	EngineID           uint8     `json:"engineId"`
}

// Packet is a decoded flow packet holding header facts, decoded records, and provenance.
type Packet struct {
	ProtocolFamily   ProtocolFamily      `json:"protocolFamily"`
	StreamID         string              `json:"streamId"`
	RecordCount      int                 `json:"recordCount"`
	FlowSequence     uint32              `json:"flowSequence"`
	SysUptimeMillis  uint32              `json:"sysUptimeMillis"`
	ExportEpoch      time.Time           `json:"exportEpoch,omitempty"`
	EngineType       uint8               `json:"engineType"`
	EngineID         uint8               `json:"engineId"`
	SamplingState    SamplingState       `json:"samplingState"`
	SamplingCohortID string              `json:"samplingCohortId"`
	Transport        TransportProvenance `json:"transport"`
	Exporter         ExporterProvenance  `json:"exporter"`
	Records          []Record            `json:"records"`
	Quality          Quality             `json:"quality"`
}
