package flowintegration

import (
	"encoding/binary"
	"fmt"
	"net/netip"

	protocolflow "platform/sensor/internal/protocol/flow"
)

// Tuple is one flow as Core stores it. NetFlow v9, IPFIX and sFlow are decoded here, where the
// templates and captured headers are available.
type Tuple struct {
	SrcIP    string `json:"srcIp"`
	DstIP    string `json:"dstIp"`
	SrcPort  uint16 `json:"srcPort"`
	DstPort  uint16 `json:"dstPort"`
	Proto    uint8  `json:"proto"`
	Bytes    uint64 `json:"bytes"`
	Packets  uint64 `json:"packets"`
	TCPFlags uint16 `json:"tcpFlags"`
	InIf     uint32 `json:"inIf"`
	OutIf    uint32 `json:"outIf"`
	// SamplingRate is 0 when the exporter does not state it.
	SamplingRate uint64 `json:"samplingRate"`
}

// decoded is what a packet contributes beside its raw form.
type decoded struct {
	packet   any // the parsed packet, kept when it yields no flow
	flows    []Tuple
	domain   uint32
	sequence string // identifies the export packet, so a repeated datagram is stored once
}

// IANA information elements, shared by NetFlow v9 and IPFIX.
func (t *Tuple) set(element uint16, value []byte) {
	number := func() uint64 {
		var n uint64
		if len(value) <= 8 {
			for _, b := range value {
				n = n<<8 | uint64(b)
			}
		}
		return n
	}
	address := func(width int) string {
		if len(value) != width {
			return ""
		}
		addr, _ := netip.AddrFromSlice(value)
		return addr.String()
	}
	switch element {
	case 1, 85: // octetDeltaCount, octetTotalCount
		t.Bytes = number()
	case 23: // out bytes, when the exporter reports only egress
		if t.Bytes == 0 {
			t.Bytes = number()
		}
	case 2, 86:
		t.Packets = number()
	case 24:
		if t.Packets == 0 {
			t.Packets = number()
		}
	case 4:
		t.Proto = uint8(number())
	case 6:
		t.TCPFlags = uint16(number())
	case 7:
		t.SrcPort = uint16(number())
	case 11:
		t.DstPort = uint16(number())
	case 8:
		t.SrcIP = address(4)
	case 12:
		t.DstIP = address(4)
	case 27:
		t.SrcIP = address(16)
	case 28:
		t.DstIP = address(16)
	case 10:
		t.InIf = uint32(number())
	case 14:
		t.OutIf = uint32(number())
	case 34, 305: // samplingInterval, samplingPacketInterval
		t.SamplingRate = number()
	}
}

// add keeps only records that describe traffic between two addresses; option records do not.
func (d *decoded) add(t Tuple) {
	if t.SrcIP != "" && t.DstIP != "" {
		d.flows = append(d.flows, t)
	}
}

func decodeV9(pkt *protocolflow.V9RecordPacket) decoded {
	out := decoded{packet: pkt, domain: pkt.Key.SourceID, sequence: fmt.Sprintf("%d:%d:%d", pkt.SequenceNumber, pkt.UnixSecs, pkt.SysUpTime)}
	for _, set := range pkt.Sets {
		for row := 0; row < set.Count; row++ {
			var t Tuple
			if set.VisitRow(row, func(f protocolflow.V9TemplateField, value []byte) bool {
				t.set(f.Type, value)
				return true
			}) {
				out.add(t)
			}
		}
	}
	return out
}

func decodeIPFIX(pkt *protocolflow.IPFIXRecordPacket) decoded {
	out := decoded{packet: pkt, domain: pkt.ObservationDomainID, sequence: fmt.Sprintf("%d:%d", pkt.SequenceNumber, pkt.ExportTime)}
	for _, set := range pkt.DataSets {
		if set == nil || set.Options {
			continue
		}
		for _, record := range set.Records {
			var t Tuple
			for _, f := range record.Fields {
				if !f.Enterprise {
					t.set(f.ElementID, f.Value)
				}
			}
			out.add(t)
		}
	}
	return out
}

// sFlow v5 flow samples are sampled frames: each raw packet header is one packet of FrameLength bytes.
func decodeSFlow(obs *protocolflow.SFlowV5Observation) decoded {
	d := obs.Datagram
	out := decoded{packet: obs, domain: d.SubAgentID, sequence: fmt.Sprintf("%s:%d:%d", d.AgentAddress, d.SequenceNumber, d.Uptime)}
	for _, sample := range d.Samples {
		for _, record := range sample.Records {
			if record.Enterprise != 0 || record.Format != 1 || record.Header == nil {
				continue
			}
			t := Tuple{Bytes: uint64(record.Header.FrameLength), Packets: 1,
				SamplingRate: uint64(sample.SamplingRate), InIf: sample.InputValue, OutIf: sample.OutputValue}
			readHeader(&t, record.Header.Protocol, record.Header.Captured)
			out.add(t)
		}
	}
	return out
}

// readHeader reads addresses and ports from a captured Ethernet (1), IPv4 (11) or IPv6 (12) header.
func readHeader(t *Tuple, protocol uint32, b []byte) {
	etherType := uint16(0)
	switch protocol {
	case 1:
		if len(b) < 14 {
			return
		}
		etherType, b = binary.BigEndian.Uint16(b[12:]), b[14:]
		for (etherType == 0x8100 || etherType == 0x88a8) && len(b) >= 4 {
			etherType, b = binary.BigEndian.Uint16(b[2:]), b[4:]
		}
	case 11:
		etherType = 0x0800
	case 12:
		etherType = 0x86dd
	}
	switch {
	case etherType == 0x0800 && len(b) >= 20 && b[0]>>4 == 4:
		length := int(b[0]&0x0f) * 4
		t.Proto = b[9]
		t.set(8, b[12:16])
		t.set(12, b[16:20])
		// Only a first fragment carries the transport header.
		if length < 20 || len(b) < length || binary.BigEndian.Uint16(b[6:])&0x1fff != 0 {
			return
		}
		b = b[length:]
	case etherType == 0x86dd && len(b) >= 40 && b[0]>>4 == 6:
		t.Proto = b[6]
		t.set(27, b[8:24])
		t.set(28, b[24:40])
		b = b[40:]
	default:
		return
	}
	if (t.Proto == 6 || t.Proto == 17 || t.Proto == 132) && len(b) >= 4 {
		t.SrcPort, t.DstPort = binary.BigEndian.Uint16(b), binary.BigEndian.Uint16(b[2:])
		if t.Proto == 6 && len(b) >= 14 {
			t.TCPFlags = uint16(b[13])
		}
	}
}
