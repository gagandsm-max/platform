package flow

import (
	"encoding/binary"
	"fmt"
	"net"
	"time"
)

const (
	// NetFlowV5Version is the required version number in the NetFlow v5 header.
	NetFlowV5Version uint16 = 5

	// NetFlowV5HeaderBytes is the fixed size in bytes of the NetFlow v5 header.
	NetFlowV5HeaderBytes int = 24

	// NetFlowV5RecordBytes is the fixed size in bytes of a single NetFlow v5 record.
	NetFlowV5RecordBytes int = 48

	// DefaultMinRecordsV5 is the minimum number of records in a valid v5 packet.
	DefaultMinRecordsV5 uint16 = 1

	// DefaultMaxRecordsV5 is the maximum number of records in a standard v5 packet (Ethernet MTU bound).
	DefaultMaxRecordsV5 uint16 = 30

	// DefaultMaxDatagramBytes is the standard upper bound for NetFlow v5 UDP datagram buffers (standard UDP maximum payload: 65535).
	DefaultMaxDatagramBytes int = 65535
)

// HeaderV5 represents the raw 24-byte NetFlow v5 packet header.
type HeaderV5 struct {
	Version          uint16 // NetFlow export format version number (must be 5)
	Count            uint16 // Number of flow records in this export packet (1..30)
	SysUptime        uint32 // Current time in milliseconds since the export device booted
	UnixSecs         uint32 // Current count of seconds since 0000 UTC 1970
	UnixNsecs        uint32 // Residual nanoseconds since 0000 UTC 1970
	FlowSequence     uint32 // Sequence counter of total flows exported by this router
	EngineType       uint8  // Type of flow-switching engine
	EngineID         uint8  // Slot/ID of the flow-switching engine
	SamplingInterval uint16 // Sampling mode (top 2 bits) and sampling interval (bottom 14 bits)
}

// RecordV5 represents the raw 48-byte NetFlow v5 flow record.
type RecordV5 struct {
	SrcAddr  [4]byte // Source IPv4 address
	DstAddr  [4]byte // Destination IPv4 address
	NextHop  [4]byte // Next-hop router IPv4 address
	Input    uint16  // SNMP index of input interface
	Output   uint16  // SNMP index of output interface
	DPkts    uint32  // Packets in the flow
	DOctets  uint32  // Total number of bytes in the packets of the flow
	First    uint32  // SysUptime at start of the flow (milliseconds)
	Last     uint32  // SysUptime at time last packet of the flow was received (milliseconds)
	SrcPort  uint16  // TCP/UDP source port or equivalent
	DstPort  uint16  // TCP/UDP destination port or equivalent
	Pad1     uint8   // Unused (zero) byte
	TCPFlags uint8   // Cumulative OR of TCP flags
	Prot     uint8   // IP protocol type (e.g. 6=TCP, 17=UDP)
	ToS      uint8   // IP type of service (ToS)
	SrcAS    uint16  // Autonomous system number of source (origin or peer)
	DstAS    uint16  // Autonomous system number of destination (origin or peer)
	SrcMask  uint8   // Source address subnet mask bits
	DstMask  uint8   // Destination address subnet mask bits
	Pad2     uint16  // Unused (zero) bytes
}

// PacketV5 holds a parsed NetFlow v5 packet in wire-accurate format with provenance.
type PacketV5 struct {
	Header    HeaderV5
	Records   []RecordV5
	Transport TransportProvenance
	Exporter  ExporterProvenance
	StreamID  string
}

// ParserConfig defines bounds and policy for NetFlow v5 parsing.
type ParserConfig struct {
	MinRecords       uint16
	MaxRecords       uint16
	MaxDatagramBytes int
}

// DefaultConfig returns safe, standard-compliant default bounds for NetFlow v5 parsing.
func DefaultConfig() ParserConfig {
	return ParserConfig{
		MinRecords:       DefaultMinRecordsV5,
		MaxRecords:       DefaultMaxRecordsV5,
		MaxDatagramBytes: DefaultMaxDatagramBytes,
	}
}

// Validate checks that the ParserConfig configuration is sound.
func (c ParserConfig) Validate() error {
	if c.MinRecords == 0 {
		return fail(CodeInvalidConfig, "MinRecords must be >= 1", nil)
	}
	if c.MaxRecords < c.MinRecords {
		return fail(CodeInvalidConfig, "MaxRecords cannot be less than MinRecords", nil)
	}
	minBytes := NetFlowV5HeaderBytes + int(c.MinRecords)*NetFlowV5RecordBytes
	if c.MaxDatagramBytes < minBytes {
		return fail(CodeInvalidConfig, fmt.Sprintf("MaxDatagramBytes must be >= %d", minBytes), nil)
	}
	return nil
}

// Parser implements bounded, deterministic NetFlow v5 decoding from []byte.
type Parser struct {
	config ParserConfig
}

// NewParser creates a new Parser with the supplied configuration.
func NewParser(cfg ParserConfig) (*Parser, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	return &Parser{config: cfg}, nil
}

// DefaultParser returns a parser initialized with default bounds.
func DefaultParser() *Parser {
	return &Parser{config: DefaultConfig()}
}

// ParseV5 decodes a raw UDP NetFlow v5 datagram into a wire-accurate PacketV5.
// Strict invariants:
//   - Header must be at least 24 bytes.
//   - Version must be exactly 5.
//   - Count must be within configured bounds [MinRecords, MaxRecords].
//   - Datagram length must match EXACTLY: 24 + count*48 bytes.
//   - Truncated packets or packets with trailing bytes are strictly rejected.
func (p *Parser) ParseV5(data []byte, transport TransportProvenance, exporter ExporterProvenance) (*PacketV5, error) {
	if len(data) < NetFlowV5HeaderBytes {
		return nil, fail(CodeTruncatedLength, fmt.Sprintf("datagram length %d bytes is shorter than v5 header length %d bytes", len(data), NetFlowV5HeaderBytes), nil)
	}
	if len(data) > p.config.MaxDatagramBytes {
		return nil, fail(CodeResourceLimit, fmt.Sprintf("datagram length %d bytes exceeds configured maximum %d bytes", len(data), p.config.MaxDatagramBytes), nil)
	}

	version := binary.BigEndian.Uint16(data[0:2])
	if version != NetFlowV5Version {
		return nil, fail(CodeUnsupportedProtocolVersion, fmt.Sprintf("unsupported NetFlow version %d, expected %d", version, NetFlowV5Version), nil)
	}

	count := binary.BigEndian.Uint16(data[2:4])
	if count == 0 {
		return nil, fail(CodeInvalidRecordCount, "NetFlow v5 record count must be > 0, got 0", nil)
	}
	if count < p.config.MinRecords {
		return nil, fail(CodeInvalidRecordCount, fmt.Sprintf("record count %d is below minimum configured %d", count, p.config.MinRecords), nil)
	}
	if count > p.config.MaxRecords {
		return nil, fail(CodeRecordCountExceeded, fmt.Sprintf("record count %d exceeds maximum allowed %d", count, p.config.MaxRecords), nil)
	}

	expectedLen := NetFlowV5HeaderBytes + int(count)*NetFlowV5RecordBytes
	if len(data) < expectedLen {
		return nil, fail(CodeTruncatedLength, fmt.Sprintf("datagram truncated: expected %d bytes for %d records, got %d bytes", expectedLen, count, len(data)), nil)
	}
	if len(data) > expectedLen {
		return nil, fail(CodeTrailingBytes, fmt.Sprintf("datagram contains trailing bytes: expected %d bytes for %d records, got %d bytes", expectedLen, count, len(data)), nil)
	}

	header := HeaderV5{
		Version:          version,
		Count:            count,
		SysUptime:        binary.BigEndian.Uint32(data[4:8]),
		UnixSecs:         binary.BigEndian.Uint32(data[8:12]),
		UnixNsecs:        binary.BigEndian.Uint32(data[12:16]),
		FlowSequence:     binary.BigEndian.Uint32(data[16:20]),
		EngineType:       data[20],
		EngineID:         data[21],
		SamplingInterval: binary.BigEndian.Uint16(data[22:24]),
	}

	records := make([]RecordV5, count)
	for i := 0; i < int(count); i++ {
		offset := NetFlowV5HeaderBytes + i*NetFlowV5RecordBytes
		recBytes := data[offset : offset+NetFlowV5RecordBytes]
		var rec RecordV5
		copy(rec.SrcAddr[:], recBytes[0:4])
		copy(rec.DstAddr[:], recBytes[4:8])
		copy(rec.NextHop[:], recBytes[8:12])
		rec.Input = binary.BigEndian.Uint16(recBytes[12:14])
		rec.Output = binary.BigEndian.Uint16(recBytes[14:16])
		rec.DPkts = binary.BigEndian.Uint32(recBytes[16:20])
		rec.DOctets = binary.BigEndian.Uint32(recBytes[20:24])
		rec.First = binary.BigEndian.Uint32(recBytes[24:28])
		rec.Last = binary.BigEndian.Uint32(recBytes[28:32])
		rec.SrcPort = binary.BigEndian.Uint16(recBytes[32:34])
		rec.DstPort = binary.BigEndian.Uint16(recBytes[34:36])
		rec.Pad1 = recBytes[36]
		rec.TCPFlags = recBytes[37]
		rec.Prot = recBytes[38]
		rec.ToS = recBytes[39]
		rec.SrcAS = binary.BigEndian.Uint16(recBytes[40:42])
		rec.DstAS = binary.BigEndian.Uint16(recBytes[42:44])
		rec.SrcMask = recBytes[44]
		rec.DstMask = recBytes[45]
		rec.Pad2 = binary.BigEndian.Uint16(recBytes[46:48])
		records[i] = rec
	}

	streamID := BuildStreamIdentity(ProtocolNetFlowV5, exporter, header.EngineType, header.EngineID)

	return &PacketV5{
		Header:    header,
		Records:   records,
		Transport: transport,
		Exporter:  exporter,
		StreamID:  streamID,
	}, nil
}

// ToNeutral converts a parsed PacketV5 into canonical protocol-neutral Packet and Record models.
// Raw facts are strictly preserved. Estimated bytes/packets are explicitly nil (no manufactured estimates).
func (p *PacketV5) ToNeutral() (*Packet, error) {
	if p == nil {
		return nil, fail(CodeMalformedPacket, "nil packet cannot be converted to neutral representation", nil)
	}

	hdr := p.Header
	samplingState, samplingMode, samplingRate, samplingCohortID := decodeSampling(hdr.SamplingInterval, hdr.EngineType, hdr.EngineID)

	var exportEpoch time.Time
	hasValidEpoch := hdr.UnixSecs > 0
	if hasValidEpoch {
		exportEpoch = time.Unix(int64(hdr.UnixSecs), int64(hdr.UnixNsecs)).UTC()
	}

	quality := QualityGood
	if !hasValidEpoch {
		quality = QualityPartial
	}

	neutralRecords := make([]Record, len(p.Records))
	for i, rec := range p.Records {
		var startTime, endTime time.Time
		if hasValidEpoch {
			startTime = calculateFlowTime(exportEpoch, hdr.SysUptime, rec.First)
			endTime = calculateFlowTime(exportEpoch, hdr.SysUptime, rec.Last)
		}

		srcIP := net.IPv4(rec.SrcAddr[0], rec.SrcAddr[1], rec.SrcAddr[2], rec.SrcAddr[3])
		dstIP := net.IPv4(rec.DstAddr[0], rec.DstAddr[1], rec.DstAddr[2], rec.DstAddr[3])
		nextHopIP := net.IPv4(rec.NextHop[0], rec.NextHop[1], rec.NextHop[2], rec.NextHop[3])

		neutralRecords[i] = Record{
			StreamID:         p.StreamID,
			ExporterEntityID: p.Exporter.ExporterEntityID,
			SensorID:         p.Transport.SensorID,
			TrustedIngressID: p.Transport.IngressContext,
			ProtocolFamily:   ProtocolNetFlowV5,
			EvidenceClass:    EvidenceClassNetFlowCounter,

			SrcAddr:         srcIP,
			DstAddr:         dstIP,
			NextHop:         nextHopIP,
			SrcPort:         rec.SrcPort,
			DstPort:         rec.DstPort,
			Protocol:        rec.Prot,
			IPVersion:       4,
			InputInterface:  uint32(rec.Input),
			OutputInterface: uint32(rec.Output),

			// Observed raw facts - immutable
			ObservedBytes:   uint64(rec.DOctets),
			ObservedPackets: uint64(rec.DPkts),

			// Estimates strictly nil per Platform_17 §13.9
			EstimatedBytes:   nil,
			EstimatedPackets: nil,
			EstimationMethod: "",

			SamplingState:    samplingState,
			SamplingMode:     samplingMode,
			SamplingInterval: hdr.SamplingInterval,
			SamplingRate:     samplingRate,
			SamplingCohortID: samplingCohortID,

			StartTime:         startTime,
			EndTime:           endTime,
			StartUptimeMillis: rec.First,
			EndUptimeMillis:   rec.Last,

			TCPFlags: rec.TCPFlags,
			ToS:      rec.ToS,
			SrcAS:    uint32(rec.SrcAS),
			DstAS:    uint32(rec.DstAS),
			SrcMask:  rec.SrcMask,
			DstMask:  rec.DstMask,

			Direction: DirectionUnknown, // Invariant: no fabricated direction
			Quality:   quality,

			RawExportEpoch:     exportEpoch,
			RawSysUptimeMillis: hdr.SysUptime,
			RawFlowSequence:    hdr.FlowSequence,
			EngineType:         hdr.EngineType,
			EngineID:           hdr.EngineID,
		}
	}

	return &Packet{
		ProtocolFamily:   ProtocolNetFlowV5,
		StreamID:         p.StreamID,
		RecordCount:      len(neutralRecords),
		FlowSequence:     hdr.FlowSequence,
		SysUptimeMillis:  hdr.SysUptime,
		ExportEpoch:      exportEpoch,
		EngineType:       hdr.EngineType,
		EngineID:         hdr.EngineID,
		SamplingState:    samplingState,
		SamplingCohortID: samplingCohortID,
		Transport:        p.Transport,
		Exporter:         p.Exporter,
		Records:          neutralRecords,
		Quality:          quality,
	}, nil
}

// Parse decodes a raw UDP NetFlow v5 datagram directly into canonical protocol-neutral representation.
func (p *Parser) Parse(data []byte, transport TransportProvenance, exporter ExporterProvenance) (*Packet, error) {
	pktV5, err := p.ParseV5(data, transport, exporter)
	if err != nil {
		return nil, err
	}
	return pktV5.ToNeutral()
}

// decodeSampling extracts sampling state, mode, rate, and cohort ID from the 16-bit sampling field.
// Bits 15-14 (top 2 bits): Sampling Mode (00=None/Legacy, 01=Deterministic, 02=Random, 03=Reserved).
// Bits 13-0 (bottom 14 bits): Sampling Rate / Interval.
func decodeSampling(rawSampling uint16, engineType, engineID uint8) (SamplingState, SamplingMode, uint32, string) {
	modeBits := uint8((rawSampling >> 14) & 0x03)
	intervalVal := rawSampling & 0x3FFF

	switch modeBits {
	case 0x00:
		if intervalVal <= 1 {
			return SamplingStateUnsampled, SamplingModeNone, 1, "cohort/unsampled"
		}
		// Legacy Cisco IOS deterministic sampling with mode 00
		rate := uint32(intervalVal)
		cohortID := fmt.Sprintf("cohort/deterministic/rate:%d/engine:%d:%d", rate, engineType, engineID)
		return SamplingStateSampledKnown, SamplingModeDeterministic, rate, cohortID

	case 0x01:
		if intervalVal >= 1 {
			rate := uint32(intervalVal)
			cohortID := fmt.Sprintf("cohort/deterministic/rate:%d/engine:%d:%d", rate, engineType, engineID)
			return SamplingStateSampledKnown, SamplingModeDeterministic, rate, cohortID
		}
		// Deterministic mode indicated, but interval is 0 (contradictory / uncertified)
		return SamplingStateSampledUnknown, SamplingModeDeterministic, 0, "cohort/sampled_unknown"

	case 0x02:
		if intervalVal >= 1 {
			rate := uint32(intervalVal)
			cohortID := fmt.Sprintf("cohort/random/rate:%d/engine:%d:%d", rate, engineType, engineID)
			return SamplingStateSampledKnown, SamplingModeRandom, rate, cohortID
		}
		// Random mode indicated, but interval is 0 (contradictory / uncertified)
		return SamplingStateSampledUnknown, SamplingModeRandom, 0, "cohort/sampled_unknown"

	case 0x03:
		fallthrough
	default:
		// Reserved or unknown mode
		return SamplingStateSampledUnknown, SamplingModeUnknown, 0, "cohort/sampled_unknown"
	}
}

// calculateFlowTime resolves a wall-clock time from export epoch and relative SysUptime offsets.
func calculateFlowTime(exportEpoch time.Time, sysUptime, flowUptime uint32) time.Time {
	if sysUptime >= flowUptime {
		diffMs := sysUptime - flowUptime
		return exportEpoch.Add(-time.Duration(diffMs) * time.Millisecond)
	}

	// 32-bit uptime milliseconds rollover (~49.7 days rollover period)
	diffMs := (uint64(1)<<32 + uint64(sysUptime)) - uint64(flowUptime)
	const maxRolloverWindowMs = uint64(50 * 24 * 3600 * 1000)
	if diffMs <= maxRolloverWindowMs {
		return exportEpoch.Add(-time.Duration(diffMs) * time.Millisecond)
	}

	// Unresolvable jitter or skew: fall back safely to exportEpoch
	return exportEpoch
}
