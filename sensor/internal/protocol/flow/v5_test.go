package flow

import (
	"encoding/binary"
	"net"
	"testing"
	"time"
)

// helper to build a raw NetFlow v5 datagram byte slice.
func buildV5PacketBytes(
	version, count uint16,
	sysUptime, unixSecs, unixNsecs, flowSeq uint32,
	engineType, engineID uint8,
	samplingInterval uint16,
	recFn func(i int) RecordV5,
) []byte {
	totalLen := NetFlowV5HeaderBytes + int(count)*NetFlowV5RecordBytes
	buf := make([]byte, totalLen)

	// Header (24 bytes)
	binary.BigEndian.PutUint16(buf[0:2], version)
	binary.BigEndian.PutUint16(buf[2:4], count)
	binary.BigEndian.PutUint32(buf[4:8], sysUptime)
	binary.BigEndian.PutUint32(buf[8:12], unixSecs)
	binary.BigEndian.PutUint32(buf[12:16], unixNsecs)
	binary.BigEndian.PutUint32(buf[16:20], flowSeq)
	buf[20] = engineType
	buf[21] = engineID
	binary.BigEndian.PutUint16(buf[22:24], samplingInterval)

	// Records (48 bytes each)
	for i := 0; i < int(count); i++ {
		offset := NetFlowV5HeaderBytes + i*NetFlowV5RecordBytes
		var rec RecordV5
		if recFn != nil {
			rec = recFn(i)
		} else {
			// Default synthetic record
			rec = RecordV5{
				SrcAddr:  [4]byte{10, 0, 1, byte(i + 1)},
				DstAddr:  [4]byte{10, 0, 2, byte(i + 1)},
				NextHop:  [4]byte{10, 0, 0, 1},
				Input:    uint16(100 + i),
				Output:   uint16(200 + i),
				DPkts:    uint32(10 + i),
				DOctets:  uint32(1500 * (10 + i)),
				First:    sysUptime - 5000,
				Last:     sysUptime - 1000,
				SrcPort:  uint16(1024 + i),
				DstPort:  80,
				TCPFlags: 0x18, // PSH, ACK
				Prot:     6,    // TCP
				ToS:      0x00,
				SrcAS:    65001,
				DstAS:    65002,
				SrcMask:  24,
				DstMask:  24,
			}
		}

		copy(buf[offset:offset+4], rec.SrcAddr[:])
		copy(buf[offset+4:offset+8], rec.DstAddr[:])
		copy(buf[offset+8:offset+12], rec.NextHop[:])
		binary.BigEndian.PutUint16(buf[offset+12:offset+14], rec.Input)
		binary.BigEndian.PutUint16(buf[offset+14:offset+16], rec.Output)
		binary.BigEndian.PutUint32(buf[offset+16:offset+20], rec.DPkts)
		binary.BigEndian.PutUint32(buf[offset+20:offset+24], rec.DOctets)
		binary.BigEndian.PutUint32(buf[offset+24:offset+28], rec.First)
		binary.BigEndian.PutUint32(buf[offset+28:offset+32], rec.Last)
		binary.BigEndian.PutUint16(buf[offset+32:offset+34], rec.SrcPort)
		binary.BigEndian.PutUint16(buf[offset+34:offset+36], rec.DstPort)
		buf[offset+36] = rec.Pad1
		buf[offset+37] = rec.TCPFlags
		buf[offset+38] = rec.Prot
		buf[offset+39] = rec.ToS
		binary.BigEndian.PutUint16(buf[offset+40:offset+42], rec.SrcAS)
		binary.BigEndian.PutUint16(buf[offset+42:offset+44], rec.DstAS)
		buf[offset+44] = rec.SrcMask
		buf[offset+45] = rec.DstMask
		binary.BigEndian.PutUint16(buf[offset+46:offset+48], rec.Pad2)
	}

	return buf
}

func defaultTestProvenance() (TransportProvenance, ExporterProvenance) {
	transport := TransportProvenance{
		CollectorAddress: net.ParseIP("192.168.10.50"),
		CollectorPort:    2055,
		ReceivedAt:       time.Date(2026, 11, 20, 12, 0, 0, 0, time.UTC),
		SensorID:         "sensor-net-01",
		IngressContext:   "eth0/vrf-core",
	}
	exporter := ExporterProvenance{
		ExporterAddress:  net.ParseIP("10.254.1.1"),
		ExporterPort:     54321,
		ExporterEntityID: "entity-core-router-01",
		RoutingDomain:    "routing-domain-corp",
	}
	return transport, exporter
}

// 1. Deterministic valid single record packet test
func TestParseV5_ValidDeterministic(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	raw := buildV5PacketBytes(5, 1, 100000, 1763640000, 500000000, 42, 1, 2, 0, nil)

	pktV5, err := parser.ParseV5(raw, transport, exporter)
	if err != nil {
		t.Fatalf("expected successful parse, got err: %v", err)
	}

	// Verify Header fields
	if pktV5.Header.Version != 5 {
		t.Errorf("expected version 5, got %d", pktV5.Header.Version)
	}
	if pktV5.Header.Count != 1 {
		t.Errorf("expected count 1, got %d", pktV5.Header.Count)
	}
	if pktV5.Header.SysUptime != 100000 {
		t.Errorf("expected sysUptime 100000, got %d", pktV5.Header.SysUptime)
	}
	if pktV5.Header.UnixSecs != 1763640000 {
		t.Errorf("expected unixSecs 1763640000, got %d", pktV5.Header.UnixSecs)
	}
	if pktV5.Header.UnixNsecs != 500000000 {
		t.Errorf("expected unixNsecs 500000000, got %d", pktV5.Header.UnixNsecs)
	}
	if pktV5.Header.FlowSequence != 42 {
		t.Errorf("expected flowSequence 42, got %d", pktV5.Header.FlowSequence)
	}
	if pktV5.Header.EngineType != 1 || pktV5.Header.EngineID != 2 {
		t.Errorf("expected engine 1:2, got %d:%d", pktV5.Header.EngineType, pktV5.Header.EngineID)
	}

	// Verify Record fields
	if len(pktV5.Records) != 1 {
		t.Fatalf("expected 1 record, got %d", len(pktV5.Records))
	}
	rec := pktV5.Records[0]
	if rec.SrcAddr != [4]byte{10, 0, 1, 1} {
		t.Errorf("unexpected SrcAddr: %v", rec.SrcAddr)
	}
	if rec.DstAddr != [4]byte{10, 0, 2, 1} {
		t.Errorf("unexpected DstAddr: %v", rec.DstAddr)
	}
	if rec.NextHop != [4]byte{10, 0, 0, 1} {
		t.Errorf("unexpected NextHop: %v", rec.NextHop)
	}
	if rec.Input != 100 || rec.Output != 200 {
		t.Errorf("unexpected interfaces in=%d out=%d", rec.Input, rec.Output)
	}
	if rec.DPkts != 10 || rec.DOctets != 15000 {
		t.Errorf("unexpected dPkts=%d dOctets=%d", rec.DPkts, rec.DOctets)
	}
	if rec.SrcPort != 1024 || rec.DstPort != 80 {
		t.Errorf("unexpected ports src=%d dst=%d", rec.SrcPort, rec.DstPort)
	}
	if rec.Prot != 6 || rec.TCPFlags != 0x18 {
		t.Errorf("unexpected prot=%d flags=%d", rec.Prot, rec.TCPFlags)
	}
	if rec.SrcAS != 65001 || rec.DstAS != 65002 {
		t.Errorf("unexpected AS src=%d dst=%d", rec.SrcAS, rec.DstAS)
	}
	if rec.SrcMask != 24 || rec.DstMask != 24 {
		t.Errorf("unexpected masks src=%d dst=%d", rec.SrcMask, rec.DstMask)
	}

	// Verify Neutral representation
	neutral, err := pktV5.ToNeutral()
	if err != nil {
		t.Fatalf("expected successful neutral conversion, got err: %v", err)
	}
	if neutral.RecordCount != 1 {
		t.Errorf("expected neutral record count 1, got %d", neutral.RecordCount)
	}
	nRec := neutral.Records[0]
	if nRec.ObservedBytes != 15000 || nRec.ObservedPackets != 10 {
		t.Errorf("unexpected observed bytes=%d packets=%d", nRec.ObservedBytes, nRec.ObservedPackets)
	}
	if nRec.EstimatedBytes != nil || nRec.EstimatedPackets != nil {
		t.Errorf("expected estimated values to be nil, got %v / %v", nRec.EstimatedBytes, nRec.EstimatedPackets)
	}
	if nRec.Direction != DirectionUnknown {
		t.Errorf("direction must be UNKNOWN, got %s", nRec.Direction)
	}
	if nRec.Quality != QualityGood {
		t.Errorf("quality must be GOOD, got %s", nRec.Quality)
	}
	if nRec.SamplingState != SamplingStateUnsampled {
		t.Errorf("samplingState must be UNSAMPLED, got %s", nRec.SamplingState)
	}
	if nRec.SamplingCohortID != "cohort/unsampled" {
		t.Errorf("unexpected cohort ID: %s", nRec.SamplingCohortID)
	}
}

// 2. Max count test (30 records, 1464 bytes)
func TestParseV5_MaxCount(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	raw := buildV5PacketBytes(5, 30, 200000, 1763640000, 0, 100, 0, 0, 0, nil)
	if len(raw) != 1464 {
		t.Fatalf("expected 1464 bytes for 30 records, got %d", len(raw))
	}

	pkt, err := parser.Parse(raw, transport, exporter)
	if err != nil {
		t.Fatalf("expected successful parse of max count 30, got err: %v", err)
	}
	if pkt.RecordCount != 30 {
		t.Errorf("expected 30 records, got %d", pkt.RecordCount)
	}
	if len(pkt.Records) != 30 {
		t.Errorf("expected 30 decoded records, got %d", len(pkt.Records))
	}
}

// 3. Short packet test (< 24 bytes)
func TestParseV5_ShortPacket(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	shortLengths := []int{0, 1, 5, 12, 23}
	for _, l := range shortLengths {
		data := make([]byte, l)
		_, err := parser.Parse(data, transport, exporter)
		if err == nil {
			t.Errorf("expected error for short packet of length %d, got nil", l)
		}
		if CodeOf(err) != CodeTruncatedLength {
			t.Errorf("expected CodeTruncatedLength for length %d, got %s", l, CodeOf(err))
		}
	}
}

// 4. Trailing bytes test (exact length violation)
func TestParseV5_TrailingBytes(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	// 1 record = 24 + 48 = 72 bytes. Add trailing bytes.
	raw := buildV5PacketBytes(5, 1, 100000, 1763640000, 0, 1, 0, 0, 0, nil)
	withTrailing := append(raw, []byte{0xDE, 0xAD, 0xBE, 0xEF}...)

	_, err := parser.Parse(withTrailing, transport, exporter)
	if err == nil {
		t.Fatal("expected error for packet with trailing bytes, got nil")
	}
	if CodeOf(err) != CodeTrailingBytes {
		t.Errorf("expected CodeTrailingBytes, got %s", CodeOf(err))
	}
}

// 5. Unknown version test (version != 5)
func TestParseV5_UnknownVersion(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	invalidVersions := []uint16{0, 1, 4, 6, 9, 10, 65535}
	for _, v := range invalidVersions {
		raw := buildV5PacketBytes(v, 1, 100000, 1763640000, 0, 1, 0, 0, 0, nil)
		_, err := parser.Parse(raw, transport, exporter)
		if err == nil {
			t.Errorf("expected error for version %d, got nil", v)
		}
		if CodeOf(err) != CodeUnsupportedProtocolVersion {
			t.Errorf("expected CodeUnsupportedProtocolVersion for version %d, got %s", v, CodeOf(err))
		}
		if !IsVersionMismatch(err) {
			t.Errorf("expected IsVersionMismatch(err) to be true for version %d", v)
		}
	}
}

// 6. Zero count test (count == 0)
func TestParseV5_ZeroCount(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	// Header only with count = 0 (24 bytes)
	raw := buildV5PacketBytes(5, 0, 100000, 1763640000, 0, 1, 0, 0, 0, nil)

	_, err := parser.Parse(raw, transport, exporter)
	if err == nil {
		t.Fatal("expected error for zero record count, got nil")
	}
	if CodeOf(err) != CodeInvalidRecordCount {
		t.Errorf("expected CodeInvalidRecordCount, got %s", CodeOf(err))
	}
}

// 7. Count bound exceeded (count > 30)
func TestParseV5_CountBoundExceeded(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	// Case A: Wire datagram contains 31 records (1512 bytes)
	raw31 := buildV5PacketBytes(5, 31, 100000, 1763640000, 0, 1, 0, 0, 0, nil)
	_, err := parser.Parse(raw31, transport, exporter)
	if err == nil {
		t.Fatal("expected error for count 31, got nil")
	}
	if CodeOf(err) != CodeRecordCountExceeded {
		t.Errorf("expected CodeRecordCountExceeded for 31 records, got %s", CodeOf(err))
	}

	// Case B: Header specifies count = 100 on smaller buffer
	hdr100 := make([]byte, 24)
	binary.BigEndian.PutUint16(hdr100[0:2], 5)
	binary.BigEndian.PutUint16(hdr100[2:4], 100)
	_, err = parser.Parse(hdr100, transport, exporter)
	if err == nil {
		t.Fatal("expected error for count 100, got nil")
	}
	if CodeOf(err) != CodeRecordCountExceeded {
		t.Errorf("expected CodeRecordCountExceeded for count 100, got %s", CodeOf(err))
	}
}

// 7b. Resource limit test (len(data) > MaxDatagramBytes)
func TestParseV5_ResourceLimit(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	cfg := DefaultConfig()
	cfg.MaxDatagramBytes = 1464
	parser, err := NewParser(cfg)
	if err != nil {
		t.Fatalf("unexpected parser creation err: %v", err)
	}

	oversize := make([]byte, 1465)
	_, err = parser.Parse(oversize, transport, exporter)
	if err == nil {
		t.Fatal("expected error for oversized datagram, got nil")
	}
	if CodeOf(err) != CodeResourceLimit {
		t.Errorf("expected CodeResourceLimit, got %s", CodeOf(err))
	}
}

// 8. Incorrect length / truncated packet (header specifies 3 records, but bytes for 2)
func TestParseV5_IncorrectLength_Truncated(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	// Build valid 3 records (168 bytes), then slice it down to 120 bytes
	raw := buildV5PacketBytes(5, 3, 100000, 1763640000, 0, 1, 0, 0, 0, nil)
	truncated := raw[:120]

	_, err := parser.Parse(truncated, transport, exporter)
	if err == nil {
		t.Fatal("expected error for truncated packet, got nil")
	}
	if CodeOf(err) != CodeTruncatedLength {
		t.Errorf("expected CodeTruncatedLength, got %s", CodeOf(err))
	}
}

// 9. Sampling mode and rate tests
func TestParseV5_SamplingModes(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	tests := []struct {
		name          string
		samplingRaw   uint16
		expectedState SamplingState
		expectedMode  SamplingMode
		expectedRate  uint32
		expectedCID   string
	}{
		{
			name:          "Mode 00 - Unsampled (rate 0)",
			samplingRaw:   0x0000,
			expectedState: SamplingStateUnsampled,
			expectedMode:  SamplingModeNone,
			expectedRate:  1,
			expectedCID:   "cohort/unsampled",
		},
		{
			name:          "Mode 00 - Unsampled (rate 1)",
			samplingRaw:   0x0001,
			expectedState: SamplingStateUnsampled,
			expectedMode:  SamplingModeNone,
			expectedRate:  1,
			expectedCID:   "cohort/unsampled",
		},
		{
			name:          "Mode 00 - Legacy Deterministic (rate 100)",
			samplingRaw:   100, // mode 00, interval 100
			expectedState: SamplingStateSampledKnown,
			expectedMode:  SamplingModeDeterministic,
			expectedRate:  100,
			expectedCID:   "cohort/deterministic/rate:100/engine:1:2",
		},
		{
			name:          "Mode 01 - Deterministic (rate 500)",
			samplingRaw:   (0x01 << 14) | 500, // mode 01, interval 500
			expectedState: SamplingStateSampledKnown,
			expectedMode:  SamplingModeDeterministic,
			expectedRate:  500,
			expectedCID:   "cohort/deterministic/rate:500/engine:1:2",
		},
		{
			name:          "Mode 01 - Deterministic (invalid interval 0)",
			samplingRaw:   0x01 << 14, // mode 01, interval 0
			expectedState: SamplingStateSampledUnknown,
			expectedMode:  SamplingModeDeterministic,
			expectedRate:  0,
			expectedCID:   "cohort/sampled_unknown",
		},
		{
			name:          "Mode 02 - Random (rate 1000)",
			samplingRaw:   (0x02 << 14) | 1000, // mode 02, interval 1000
			expectedState: SamplingStateSampledKnown,
			expectedMode:  SamplingModeRandom,
			expectedRate:  1000,
			expectedCID:   "cohort/random/rate:1000/engine:1:2",
		},
		{
			name:          "Mode 02 - Random (invalid interval 0)",
			samplingRaw:   0x02 << 14, // mode 02, interval 0
			expectedState: SamplingStateSampledUnknown,
			expectedMode:  SamplingModeRandom,
			expectedRate:  0,
			expectedCID:   "cohort/sampled_unknown",
		},
		{
			name:          "Mode 03 - Reserved/Unknown",
			samplingRaw:   (0x03 << 14) | 100,
			expectedState: SamplingStateSampledUnknown,
			expectedMode:  SamplingModeUnknown,
			expectedRate:  0,
			expectedCID:   "cohort/sampled_unknown",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			raw := buildV5PacketBytes(5, 1, 100000, 1763640000, 0, 1, 1, 2, tc.samplingRaw, nil)
			pkt, err := parser.Parse(raw, transport, exporter)
			if err != nil {
				t.Fatalf("unexpected parse err: %v", err)
			}

			if pkt.SamplingState != tc.expectedState {
				t.Errorf("expected sampling state %s, got %s", tc.expectedState, pkt.SamplingState)
			}
			if pkt.SamplingCohortID != tc.expectedCID {
				t.Errorf("expected cohort ID %s, got %s", tc.expectedCID, pkt.SamplingCohortID)
			}

			rec := pkt.Records[0]
			if rec.SamplingState != tc.expectedState {
				t.Errorf("record: expected sampling state %s, got %s", tc.expectedState, rec.SamplingState)
			}
			if rec.SamplingMode != tc.expectedMode {
				t.Errorf("record: expected sampling mode %s, got %s", tc.expectedMode, rec.SamplingMode)
			}
			if rec.SamplingRate != tc.expectedRate {
				t.Errorf("record: expected sampling rate %d, got %d", tc.expectedRate, rec.SamplingRate)
			}

			// Invariant: Decoder MUST NOT fabricate estimated bytes or packets
			if rec.EstimatedBytes != nil {
				t.Errorf("invariant violated: EstimatedBytes must be nil, got %v", *rec.EstimatedBytes)
			}
			if rec.EstimatedPackets != nil {
				t.Errorf("invariant violated: EstimatedPackets must be nil, got %v", *rec.EstimatedPackets)
			}
			if rec.EstimationMethod != "" {
				t.Errorf("invariant violated: EstimationMethod must be empty, got %s", rec.EstimationMethod)
			}
		})
	}
}

// 10. Provenance and tenant isolation verification
func TestParseV5_ProvenanceAndTenantIsolation(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	raw := buildV5PacketBytes(5, 1, 100000, 1763640000, 0, 1, 1, 2, 0, nil)
	pkt, err := parser.Parse(raw, transport, exporter)
	if err != nil {
		t.Fatalf("unexpected parse err: %v", err)
	}

	// Verify transport provenance matches caller input
	if !pkt.Transport.CollectorAddress.Equal(transport.CollectorAddress) {
		t.Errorf("collector address mismatch")
	}
	if pkt.Transport.CollectorPort != transport.CollectorPort {
		t.Errorf("collector port mismatch")
	}
	if pkt.Transport.SensorID != transport.SensorID {
		t.Errorf("sensor ID mismatch")
	}
	if pkt.Transport.IngressContext != transport.IngressContext {
		t.Errorf("ingress context mismatch")
	}

	// Verify exporter provenance matches caller input
	if !pkt.Exporter.ExporterAddress.Equal(exporter.ExporterAddress) {
		t.Errorf("exporter address mismatch")
	}
	if pkt.Exporter.ExporterEntityID != exporter.ExporterEntityID {
		t.Errorf("exporter entity ID mismatch")
	}

	// Verify StreamID calculation: NetFlow v5 binds exporter binding + routing domain + source IP/port + engine type/ID
	expectedStreamID := "NETFLOW_V5/routing-domain-corp/entity-core-router-01/10.254.1.1:54321/engine:1:2"
	if pkt.StreamID != expectedStreamID {
		t.Errorf("expected streamID %s, got %s", expectedStreamID, pkt.StreamID)
	}

	// Invariant: Tenant identity is NOT present in NetFlow datagrams and must not be guessed
	rec := pkt.Records[0]
	if rec.ExporterEntityID != "entity-core-router-01" {
		t.Errorf("record exporter entity ID mismatch")
	}
	if rec.TrustedIngressID != "eth0/vrf-core" {
		t.Errorf("record trusted ingress ID mismatch")
	}
}

// 11. Timestamps & Rollover tests
func TestParseV5_Timestamps(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	exportSecs := uint32(1763640000) // 2025-11-20 12:00:00 UTC
	exportNsecs := uint32(0)
	sysUptime := uint32(100000) // 100,000 ms = 100 sec uptime

	t.Run("Normal linear uptime", func(t *testing.T) {
		recFn := func(i int) RecordV5 {
			return RecordV5{
				SrcAddr: [4]byte{192, 168, 1, 10},
				DstAddr: [4]byte{192, 168, 1, 20},
				First:   sysUptime - 20000, // 20s before export
				Last:    sysUptime - 5000,  // 5s before export
				DPkts:   1,
				DOctets: 64,
			}
		}
		raw := buildV5PacketBytes(5, 1, sysUptime, exportSecs, exportNsecs, 1, 0, 0, 0, recFn)
		pkt, err := parser.Parse(raw, transport, exporter)
		if err != nil {
			t.Fatalf("unexpected parse err: %v", err)
		}

		rec := pkt.Records[0]
		expectedExport := time.Unix(int64(exportSecs), 0).UTC()
		expectedStart := expectedExport.Add(-20 * time.Second)
		expectedEnd := expectedExport.Add(-5 * time.Second)

		if !rec.StartTime.Equal(expectedStart) {
			t.Errorf("expected startTime %v, got %v", expectedStart, rec.StartTime)
		}
		if !rec.EndTime.Equal(expectedEnd) {
			t.Errorf("expected endTime %v, got %v", expectedEnd, rec.EndTime)
		}
		if rec.StartUptimeMillis != sysUptime-20000 {
			t.Errorf("raw StartUptimeMillis mismatch")
		}
		if rec.EndUptimeMillis != sysUptime-5000 {
			t.Errorf("raw EndUptimeMillis mismatch")
		}
	})

	t.Run("32-bit uptime rollover", func(t *testing.T) {
		// SysUptime rolled over to 1000 ms, First was at 0xFFFFFF00 (256 ms before wrap)
		wrappedUptime := uint32(1000)
		first := uint32(0xFFFFFF00) // 256 ms before wrap + 1000 ms after wrap = 1256 ms diff
		recFn := func(i int) RecordV5 {
			return RecordV5{
				First:   first,
				Last:    wrappedUptime,
				DPkts:   1,
				DOctets: 64,
			}
		}
		raw := buildV5PacketBytes(5, 1, wrappedUptime, exportSecs, exportNsecs, 1, 0, 0, 0, recFn)
		pkt, err := parser.Parse(raw, transport, exporter)
		if err != nil {
			t.Fatalf("unexpected parse err: %v", err)
		}

		rec := pkt.Records[0]
		expectedExport := time.Unix(int64(exportSecs), 0).UTC()
		expectedStart := expectedExport.Add(-1256 * time.Millisecond)
		if !rec.StartTime.Equal(expectedStart) {
			t.Errorf("expected rolled-over startTime %v, got %v", expectedStart, rec.StartTime)
		}
	})

	t.Run("Zero UnixSecs preserves raw facts and marks QualityPartial", func(t *testing.T) {
		raw := buildV5PacketBytes(5, 1, sysUptime, 0, 0, 1, 0, 0, 0, nil)
		pkt, err := parser.Parse(raw, transport, exporter)
		if err != nil {
			t.Fatalf("unexpected parse err: %v", err)
		}
		if pkt.Quality != QualityPartial {
			t.Errorf("expected QualityPartial for zero epoch, got %s", pkt.Quality)
		}
		rec := pkt.Records[0]
		if rec.Quality != QualityPartial {
			t.Errorf("expected record QualityPartial, got %s", rec.Quality)
		}
		if rec.StartUptimeMillis == 0 {
			t.Errorf("StartUptimeMillis should preserve raw value")
		}
	})
}

// 12. Invariant test: No false DEVICE_DOWN
func TestParseV5_NoFalseDeviceDown(t *testing.T) {
	transport, exporter := defaultTestProvenance()
	parser := DefaultParser()

	// Corrupt packet must return error, not panic, not assert device down
	garbage := []byte{0x00, 0x05, 0x00, 0x01, 0xFF, 0xFF}
	_, err := parser.Parse(garbage, transport, exporter)
	if err == nil {
		t.Fatal("expected error on garbage, got nil")
	}

	code := CodeOf(err)
	if code == "" {
		t.Error("error must have a classified Platform ErrorCode")
	}
	if !IsMalformed(err) {
		t.Error("error must be classified as malformed")
	}
}

// 13. Sequence Tracking & Loss Accounting
func TestSequenceTracker_NetFlowV5(t *testing.T) {
	tracker := NewStreamSequenceTracker()

	// Initial packet: sequence 0, count 30
	hdr1 := HeaderV5{FlowSequence: 0, Count: 30, SysUptime: 10000, UnixSecs: 1763640000}
	o1 := tracker.Observe(hdr1)
	if o1.State != SequenceStateInitial {
		t.Errorf("expected SequenceStateInitial, got %s", o1.State)
	}

	// Contiguous packet: sequence 30, count 30 (expected = 0 + 30 = 30)
	hdr2 := HeaderV5{FlowSequence: 30, Count: 30, SysUptime: 11000, UnixSecs: 1763640001}
	o2 := tracker.Observe(hdr2)
	if o2.State != SequenceStateOK {
		t.Errorf("expected SequenceStateOK, got %s", o2.State)
	}

	// Sequence gap: sequence 70, count 10 (expected = 30 + 30 = 60; missing = 10)
	hdr3 := HeaderV5{FlowSequence: 70, Count: 10, SysUptime: 12000, UnixSecs: 1763640002}
	o3 := tracker.Observe(hdr3)
	if o3.State != SequenceStateGap {
		t.Errorf("expected SequenceStateGap, got %s", o3.State)
	}
	if o3.MissingFlows != 10 {
		t.Errorf("expected 10 missing flows, got %d", o3.MissingFlows)
	}

	// Duplicate packet: sequence 70 received again
	o4 := tracker.Observe(hdr3)
	if o4.State != SequenceStateDuplicate {
		t.Errorf("expected SequenceStateDuplicate, got %s", o4.State)
	}

	// Exporter restart: uptime reset to 500ms, sequence reset to 0, monotonically newer epoch (1763640010)
	hdrRestart := HeaderV5{FlowSequence: 0, Count: 10, SysUptime: 500, UnixSecs: 1763640010}
	o5 := tracker.Observe(hdrRestart)
	if o5.State != SequenceStateRestart {
		t.Errorf("expected SequenceStateRestart, got %s", o5.State)
	}

	stats := tracker.Stats()
	if stats.PacketsSeen != 4 { // hdr1, hdr2, hdr3, hdrRestart (duplicate not counted as new datagram)
		t.Errorf("expected 4 packets seen, got %d", stats.PacketsSeen)
	}
	if stats.FlowsLost != 10 {
		t.Errorf("expected 10 flows lost, got %d", stats.FlowsLost)
	}
	if stats.RestartsSeen != 1 {
		t.Errorf("expected 1 restart seen, got %d", stats.RestartsSeen)
	}
}

// 14. ParserConfig Validation
func TestParserConfig_Validation(t *testing.T) {
	badConfigs := []ParserConfig{
		{MinRecords: 0, MaxRecords: 30, MaxDatagramBytes: 1500},
		{MinRecords: 10, MaxRecords: 5, MaxDatagramBytes: 1500},
		{MinRecords: 1, MaxRecords: 30, MaxDatagramBytes: 50}, // < 24 + 1*48 = 72
	}

	for i, cfg := range badConfigs {
		err := cfg.Validate()
		if err == nil {
			t.Errorf("config %d: expected validation error, got nil", i)
		}
		if CodeOf(err) != CodeInvalidConfig {
			t.Errorf("config %d: expected CodeInvalidConfig, got %s", i, CodeOf(err))
		}
	}
}

// 15. Regression: Delayed old datagram must NOT be mistaken for exporter reboot (Failure 1)
func TestSequenceTracker_DelayedOldDatagramNotRestart(t *testing.T) {
	tracker := NewStreamSequenceTracker()

	// 1. Initial datagram: FlowSequence: 1000, Count: 5, SysUptime: 100000, UnixSecs: 1000
	hdr1 := HeaderV5{FlowSequence: 1000, Count: 5, SysUptime: 100000, UnixSecs: 1000}
	o1 := tracker.Observe(hdr1)
	if o1.State != SequenceStateInitial {
		t.Fatalf("expected SequenceStateInitial, got %s", o1.State)
	}

	// 2. Contiguous datagram: FlowSequence: 1005, Count: 5, SysUptime: 101000, UnixSecs: 1001
	hdr2 := HeaderV5{FlowSequence: 1005, Count: 5, SysUptime: 101000, UnixSecs: 1001}
	o2 := tracker.Observe(hdr2)
	if o2.State != SequenceStateOK {
		t.Fatalf("expected SequenceStateOK, got %s", o2.State)
	}

	// 3. Delayed first datagram arrives late: FlowSequence: 1000, Count: 5, SysUptime: 100000, UnixSecs: 1000
	hdrDelayed := HeaderV5{FlowSequence: 1000, Count: 5, SysUptime: 100000, UnixSecs: 1000}
	o3 := tracker.Observe(hdrDelayed)

	// Invariant: Tracker MUST NOT mistake delayed datagram for EXPORTER_RESTART
	if o3.State == SequenceStateRestart {
		t.Fatalf("regression: tracker falsely classified delayed datagram as EXPORTER_RESTART: %s", o3.Message)
	}
	if o3.State != SequenceStateOutOfOrder {
		t.Errorf("expected SequenceStateOutOfOrder for delayed datagram, got %s", o3.State)
	}

	// High-water state must be preserved
	stats := tracker.Stats()
	if stats.RestartsSeen != 0 {
		t.Errorf("expected 0 restarts seen, got %d", stats.RestartsSeen)
	}

	// 4. Next contiguous datagram (FlowSequence: 1010, Count: 5, SysUptime: 102000, UnixSecs: 1002)
	// Because high-water state was preserved, this should be contiguous SequenceStateOK
	hdr4 := HeaderV5{FlowSequence: 1010, Count: 5, SysUptime: 102000, UnixSecs: 1002}
	o4 := tracker.Observe(hdr4)
	if o4.State != SequenceStateOK {
		t.Errorf("expected SequenceStateOK for subsequent contiguous datagram, got %s", o4.State)
	}
}

// 16. Confirmed reboot with monotonically newer export clock/epoch
func TestSequenceTracker_ConfirmedRestartWithNewerEpoch(t *testing.T) {
	tracker := NewStreamSequenceTracker()

	// Initial stream datagram
	hdr1 := HeaderV5{FlowSequence: 1000, Count: 5, SysUptime: 100000, UnixSecs: 1000}
	tracker.Observe(hdr1)

	hdr2 := HeaderV5{FlowSequence: 1005, Count: 5, SysUptime: 101000, UnixSecs: 1001}
	tracker.Observe(hdr2)

	// Confirmed reboot: SysUptime dropped to 500, sequence dropped to 0, but UnixSecs is 1010 (monotonically newer)
	hdrRestart := HeaderV5{FlowSequence: 0, Count: 5, SysUptime: 500, UnixSecs: 1010}
	oRestart := tracker.Observe(hdrRestart)

	if oRestart.State != SequenceStateRestart {
		t.Fatalf("expected SequenceStateRestart on confirmed reboot with newer epoch, got %s", oRestart.State)
	}

	// Verify message correctly formats old uptime (101000) and new uptime (500), not overwritten state
	expectedMsg := "exporter restarted: uptime reset from 101000 ms to 500 ms"
	if oRestart.Message != expectedMsg {
		t.Errorf("expected message %q, got %q", expectedMsg, oRestart.Message)
	}

	stats := tracker.Stats()
	if stats.RestartsSeen != 1 {
		t.Errorf("expected 1 restart seen, got %d", stats.RestartsSeen)
	}
}

// 17. Ambiguous restart without monotonic epoch authority fails closed
func TestSequenceTracker_AmbiguousRestartFailsClosed(t *testing.T) {
	tracker := NewStreamSequenceTracker()

	// Stream established with zero UnixSecs (no export epoch available)
	hdr1 := HeaderV5{FlowSequence: 1000, Count: 5, SysUptime: 100000, UnixSecs: 0}
	tracker.Observe(hdr1)

	hdr2 := HeaderV5{FlowSequence: 1005, Count: 5, SysUptime: 101000, UnixSecs: 0}
	tracker.Observe(hdr2)

	// Datagram with lower uptime and sequence arrives, but no export epoch is available
	hdrAmbiguous := HeaderV5{FlowSequence: 0, Count: 5, SysUptime: 500, UnixSecs: 0}
	o := tracker.Observe(hdrAmbiguous)

	// Invariant: Without monotonic export epoch or extra authority, fail closed and preserve high-water state
	if o.State == SequenceStateRestart {
		t.Fatalf("regression: tracker falsely returned EXPORTER_RESTART without monotonic epoch authority")
	}
	if o.State != SequenceStateOutOfOrder {
		t.Errorf("expected SequenceStateOutOfOrder for ambiguous datagram, got %s", o.State)
	}

	stats := tracker.Stats()
	if stats.RestartsSeen != 0 {
		t.Errorf("expected 0 restarts seen, got %d", stats.RestartsSeen)
	}
}

// 18. Regression: Cross-VRF separation and collision safety (Failure 2)
func TestBuildStreamIdentity_CrossVRFAndCollisionSafety(t *testing.T) {
	// Cross-VRF separation: identical exporter entity, port, engine, but different routing domains
	expVRFA := ExporterProvenance{
		ExporterEntityID: "same-exporter",
		ExporterPort:     2055,
		RoutingDomain:    "vrf-A",
	}
	expVRFB := ExporterProvenance{
		ExporterEntityID: "same-exporter",
		ExporterPort:     2055,
		RoutingDomain:    "vrf-B",
	}

	idA := BuildStreamIdentity(ProtocolNetFlowV5, expVRFA, 0, 1)
	idB := BuildStreamIdentity(ProtocolNetFlowV5, expVRFB, 0, 1)

	if idA == idB {
		t.Fatalf("regression: cross-VRF stream identity collision: vrf-A and vrf-B produced identical stream ID: %s", idA)
	}

	// Stable same-input ID test
	idA2 := BuildStreamIdentity(ProtocolNetFlowV5, expVRFA, 0, 1)
	if idA != idA2 {
		t.Errorf("expected stable same-input stream ID, got %s vs %s", idA, idA2)
	}

	// Separator and escaping ambiguity test:
	// exp1: RoutingDomain="vrf/A", ExporterEntityID="B"
	// exp2: RoutingDomain="vrf", ExporterEntityID="A/B"
	expSep1 := ExporterProvenance{
		ExporterEntityID: "B",
		ExporterPort:     2055,
		RoutingDomain:    "vrf/A",
	}
	expSep2 := ExporterProvenance{
		ExporterEntityID: "A/B",
		ExporterPort:     2055,
		RoutingDomain:    "vrf",
	}
	idSep1 := BuildStreamIdentity(ProtocolNetFlowV5, expSep1, 0, 1)
	idSep2 := BuildStreamIdentity(ProtocolNetFlowV5, expSep2, 0, 1)
	if idSep1 == idSep2 {
		t.Fatalf("regression: separator ambiguity collision: %s == %s", idSep1, idSep2)
	}

	// Colon / escaping ambiguity test
	expColon1 := ExporterProvenance{
		ExporterEntityID: "sub:domain",
		ExporterPort:     2055,
		RoutingDomain:    "default",
	}
	expColon2 := ExporterProvenance{
		ExporterEntityID: "sub",
		ExporterPort:     2055,
		RoutingDomain:    "default:domain",
	}
	if BuildStreamIdentity(ProtocolNetFlowV5, expColon1, 0, 1) == BuildStreamIdentity(ProtocolNetFlowV5, expColon2, 0, 1) {
		t.Fatalf("regression: colon separator collision")
	}

	// Exporter / engine / port distinction
	idEngineDiff := BuildStreamIdentity(ProtocolNetFlowV5, expVRFA, 1, 0)
	if idA == idEngineDiff {
		t.Errorf("engineType/engineID inversion must produce distinct stream IDs")
	}
	expPortDiff := expVRFA
	expPortDiff.ExporterPort = 2056
	if idA == BuildStreamIdentity(ProtocolNetFlowV5, expPortDiff, 0, 1) {
		t.Errorf("different exporter ports must produce distinct stream IDs")
	}
}
