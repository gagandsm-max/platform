package flow

import (
	"context"
	"net"
	"sync"
	"testing"
	"time"
)

type capturingSink struct {
	mu      sync.Mutex
	packets []*PacketV5
	v9      []*V9RecordPacket
}

func (s *capturingSink) AcceptV5(_ context.Context, pkt *PacketV5) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.packets = append(s.packets, pkt)
	return nil
}

func (s *capturingSink) AcceptV9(_ context.Context, pkt *V9RecordPacket) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.v9 = append(s.v9, pkt)
	return nil
}

func (s *capturingSink) AcceptIPFIX(_ context.Context, pkt *IPFIXRecordPacket) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = pkt
	return nil
}

func (s *capturingSink) AcceptSFlow(_ context.Context, obs *SFlowV5Observation) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = obs
	return nil
}

func TestUDPReceiverParsesNetFlowV5(t *testing.T) {
	sink := &capturingSink{}
	parser := DefaultParser()
	r, err := NewUDPReceiver(UDPConfig{
		BindAddress:      "127.0.0.1",
		Port:             0,
		MaxDatagramBytes: DefaultMaxDatagramBytes,
		ReadTimeout:      200 * time.Millisecond,
		ShutdownGrace:    time.Second,
		SensorID:         "sensor-flow-1",
		IngressContext:   "lab",
	}, parser, sink)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = r.Shutdown(context.Background()) })

	listen := r.Snapshot().ListenAddress
	if listen == "" {
		t.Fatal("expected listen address")
	}
	dst, err := net.ResolveUDPAddr("udp", listen)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	wire := buildV5PacketBytes(5, 1, 1000, 1763640000, 0, 1, 0, 0, 0, nil)
	if _, err := conn.Write(wire); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		sink.mu.Lock()
		n := len(sink.packets)
		sink.mu.Unlock()
		if n == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	snap := r.Snapshot()
	if snap.ParsedV5 != 1 || snap.SinkSuccess != 1 || snap.Malformed != 0 {
		t.Fatalf("snapshot=%+v", snap)
	}
	sink.mu.Lock()
	defer sink.mu.Unlock()
	if len(sink.packets) != 1 || sink.packets[0].Header.Count != 1 {
		t.Fatalf("packets=%+v", sink.packets)
	}
}

func TestUDPReceiverParsesNetFlowV9(t *testing.T) {
	sink := &capturingSink{}
	r, err := NewUDPReceiver(UDPConfig{
		BindAddress:      "127.0.0.1",
		Port:             0,
		MaxDatagramBytes: DefaultMaxDatagramBytes,
		ReadTimeout:      200 * time.Millisecond,
		ShutdownGrace:    time.Second,
		SensorID:         "sensor-flow-v9",
		IngressContext:   "lab",
	}, DefaultParser(), sink)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = r.Shutdown(context.Background()) })

	dst, err := net.ResolveUDPAddr("udp", r.Snapshot().ListenAddress)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	def := v9TemplateTestSet(0, v9TemplateTestWords(256, 1, 8, 4))
	data := v9TemplateTestSet(256, []byte{1, 2, 3, 4})
	if _, err := conn.Write(v9WirePacket(1, 10, 100, def)); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write(v9WirePacket(2, 11, 101, data)); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if r.Snapshot().ParsedV9 >= 2 && r.Snapshot().SinkSuccess >= 2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	snap := r.Snapshot()
	if snap.ParsedV9 < 2 || snap.SinkSuccess < 2 || snap.Malformed != 0 {
		t.Fatalf("snapshot=%+v", snap)
	}
	sink.mu.Lock()
	defer sink.mu.Unlock()
	if len(sink.v9) < 2 {
		t.Fatalf("v9 packets=%d", len(sink.v9))
	}
}

// TestUDPReceiverAcceptsJFlowCompatibleNetFlowWire documents that J-Flow is
// not a separate parser: a J-Flow exporter whose wire format is NetFlow v5 is
// accepted on the same UDP reception path (Platform_10 / Platform_17).
func TestUDPReceiverAcceptsJFlowCompatibleNetFlowWire(t *testing.T) {
	sink := &capturingSink{}
	r, err := NewUDPReceiver(UDPConfig{
		BindAddress:      "127.0.0.1",
		Port:             0,
		MaxDatagramBytes: DefaultMaxDatagramBytes,
		ReadTimeout:      200 * time.Millisecond,
		ShutdownGrace:    time.Second,
		SensorID:         "sensor-jflow-1",
		IngressContext:   "jflow-compatible",
	}, DefaultParser(), sink)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = r.Shutdown(context.Background()) })

	dst, err := net.ResolveUDPAddr("udp", r.Snapshot().ListenAddress)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	// Simulated Juniper J-Flow export using certified NetFlow v5 wire bytes.
	wire := buildV5PacketBytes(5, 1, 1000, 1763640000, 0, 1, 0, 0, 0, nil)
	if _, err := conn.Write(wire); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		snap := r.Snapshot()
		if snap.ParsedV5 >= 1 && snap.SinkSuccess >= 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	snap := r.Snapshot()
	if snap.ParsedV5 < 1 || snap.SinkSuccess < 1 || snap.Malformed != 0 || snap.Unsupported != 0 {
		t.Fatalf("J-Flow-compatible NetFlow v5 not accepted: snapshot=%+v", snap)
	}
	sink.mu.Lock()
	defer sink.mu.Unlock()
	if len(sink.packets) < 1 {
		t.Fatal("expected durable V5 packet from J-Flow-compatible wire")
	}
}

func TestUDPReceiverParsesIPFIXAndSFlow(t *testing.T) {
	sink := &capturingSink{}
	r, err := NewUDPReceiver(UDPConfig{
		BindAddress:      "127.0.0.1",
		Port:             0,
		MaxDatagramBytes: DefaultMaxDatagramBytes,
		ReadTimeout:      200 * time.Millisecond,
		ShutdownGrace:    time.Second,
		SensorID:         "sensor-flow-mixed",
		IngressContext:   "lab",
	}, DefaultParser(), sink)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = r.Shutdown(context.Background()) })

	dst, err := net.ResolveUDPAddr("udp", r.Snapshot().ListenAddress)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	field := ipfixRawTestField(8, 4, 0, false)
	templateBody := ipfixRawTestDefinition(256, false, 0, field)
	templateSet := ipfixRawTestSet(2, templateBody)
	dataSet := ipfixRawDataTestSet(256, []byte{1, 2, 3, 4})
	ipfixWire := ipfixRawTestWire(99, templateSet, dataSet)
	if _, err := conn.Write(ipfixWire); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write(sequenceDatagram(1, 10)); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		snap := r.Snapshot()
		if snap.ParsedIPFIX >= 1 && snap.ParsedSFlow >= 1 && snap.SinkSuccess >= 2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	snap := r.Snapshot()
	if snap.ParsedIPFIX < 1 || snap.ParsedSFlow < 1 || snap.SinkSuccess < 2 || snap.Malformed != 0 {
		t.Fatalf("snapshot=%+v", snap)
	}
}
