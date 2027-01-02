package flowintegration

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"log/slog"
	"net"
	"net/netip"
	"strconv"
	"testing"
	"time"

	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/spool"
)

type wire []byte

func (w wire) u16(v ...uint16) wire {
	for _, x := range v {
		w = binary.BigEndian.AppendUint16(w, x)
	}
	return w
}

func (w wire) u32(v ...uint32) wire {
	for _, x := range v {
		w = binary.BigEndian.AppendUint32(w, x)
	}
	return w
}

var templateFields = []uint16{8, 4, 12, 4, 7, 2, 11, 2, 4, 1, 1, 4, 2, 4}

func dataRow() wire {
	row := wire{10, 0, 0, 1, 10, 0, 0, 2}.u16(40000, 443)
	return append(row, 6).u32(1500, 3)
}

// The listener is on all addresses, as installed. Each case is a real datagram sent over UDP; the assertion is on the envelope Core receives.
func TestDecodedFlowsReachTheSpool(t *testing.T) {
	template := wire{}.u16(256, uint16(len(templateFields)/2)).u16(templateFields...)
	row := append(dataRow(), 0, 0, 0) // set padded to 4 bytes

	v9 := wire{}.u16(9, 2).u32(1000, 1700000000, 1, 5)
	v9 = append(v9.u16(0, uint16(4+len(template))), template...)
	v9 = append(v9.u16(256, uint16(4+len(row))), row...)

	sets := append(wire{}.u16(2, uint16(4+len(template))), template...)
	sets = append(sets.u16(256, uint16(4+len(dataRow()))), dataRow()...)
	ipfix := append(wire{}.u16(10, uint16(16+len(sets))).u32(uint32(time.Now().Unix()), 0, 7), sets...)

	frame := append(make(wire, 12), 0x08, 0x00)
	frame = append(frame, 0x45, 0, 0, 40, 0, 0, 0, 0, 64, 6, 0, 0, 10, 0, 0, 1, 10, 0, 0, 2)
	frame = frame.u16(40000, 443).u32(0, 0).u16(0x5002, 0, 0, 0)
	padded := append(append(wire{}, frame...), make([]byte, (4-len(frame)%4)%4)...)
	header := append(wire{}.u32(1, 1500, 4, uint32(len(frame))), padded...)
	sample := wire{}.u32(1, 3, 512, 1000, 0, 2, 4, 1)
	sample = append(sample.u32(1, uint32(len(header))), header...)
	sflow := wire{}.u32(5, 1)
	sflow = append(sflow, 127, 0, 0, 1)
	sflow = append(sflow.u32(0, 1, 100, 1, 1, uint32(len(sample))), sample...)

	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer disk.Close()
	bindings, err := NewBindingRegistry(ExporterBinding{ExporterAddr: netip.MustParseAddr("127.0.0.1"),
		SensorID: "sensor", TenantID: "tenant", ExporterEntityID: "entity"})
	if err != nil {
		t.Fatal(err)
	}
	probe, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	port := probe.LocalAddr().(*net.UDPAddr).Port
	_ = probe.Close()
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: protocolflow.UDPConfig{BindAddress: "0.0.0.0", Port: port, SensorID: "sensor"},
		Sink: SinkConfig{SensorID: "sensor", IngressContext: "flow-udp", Bindings: bindings,
			MaxPacketBytes: 1 << 18, MaxEnvelopeBytes: 1 << 18},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if err := component.Start(ctx); err != nil {
		t.Fatal(err)
	}
	defer component.Shutdown(context.Background())
	conn, err := net.Dial("udp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	for i, datagram := range []wire{v9, ipfix, sflow} {
		if _, err := conn.Write(datagram); err != nil {
			t.Fatal(err)
		}
		deadline := time.Now().Add(5 * time.Second)
		for component.Snapshot().Sink.AcceptedFlow < uint64(i+1) {
			if time.Now().After(deadline) {
				t.Fatalf("datagram %d not stored: %+v", i, component.Snapshot())
			}
			time.Sleep(10 * time.Millisecond)
		}
	}

	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil || len(batch.Records) != 3 {
		t.Fatalf("records: %d, %v", len(batch.Records), err)
	}
	for _, record := range batch.Records {
		var env struct {
			Protocol         string  `json:"protocol"`
			ExporterSequence string  `json:"exporterSequence"`
			Flows            []Tuple `json:"flows"`
		}
		if err := json.Unmarshal(record.Payload, &env); err != nil {
			t.Fatal(err)
		}
		want := Tuple{SrcIP: "10.0.0.1", DstIP: "10.0.0.2", SrcPort: 40000, DstPort: 443, Proto: 6, Bytes: 1500, Packets: 3}
		if env.Protocol == "SFLOW_V5" {
			want.Packets, want.SamplingRate, want.InIf, want.OutIf, want.TCPFlags = 1, 512, 2, 4, 2
		}
		if env.ExporterSequence == "" || len(env.Flows) != 1 || env.Flows[0] != want {
			t.Fatalf("%s flows = %+v, want %+v", env.Protocol, env.Flows, want)
		}
	}
}
