package flowintegration

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"platform/sensor/internal/control"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/health"
	"platform/sensor/internal/packsync"
	protocolflow "platform/sensor/internal/protocol/flow"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
	"platform/sensor/internal/uploader"
)

// rejectingQuarantineCore accepts a batch unless it contains FLOW_QUARANTINE_UNBOUND
// or FLOW_QUARANTINE_AMBIGUOUS, which Core rejects with ERR_UNSUPPORTED_RECORD_TYPE.
type rejectingQuarantineCore struct {
	uploads       int
	uploadedTypes []string
}

func (c *rejectingQuarantineCore) Upload(_ context.Context, b coreclient.Batch) (coreclient.UploadAck, error) {
	c.uploads++
	var types []string
	for _, raw := range b.Records {
		var rec spool.Record
		if err := json.Unmarshal(raw, &rec); err != nil {
			return coreclient.UploadAck{}, err
		}
		if rec.Type == RecordTypeQuarantineUnbound || rec.Type == RecordTypeQuarantineAmbiguous {
			return coreclient.UploadAck{}, permanentCoreReject{}
		}
		types = append(types, rec.Type)
	}
	c.uploadedTypes = append(c.uploadedTypes, types...)
	seq := b.LastSequence
	return coreclient.UploadAck{Status: "ACCEPTED", AcceptedThroughSequence: &seq, SensorIdentity: b.SensorID}, nil
}

type permanentCoreReject struct{}

func (permanentCoreReject) Error() string   { return "ERR_UNSUPPORTED_RECORD_TYPE" }
func (permanentCoreReject) Transient() bool { return false }

type flowDropHealth struct {
	component *Component
}

func (f flowDropHealth) Snapshot() health.FlowDropStatus {
	snap := f.component.Snapshot().Sink
	return health.FlowDropStatus{UnboundDropped: snap.UnboundDropped, ReasonCode: string(snap.UnboundReason)}
}

type trustedFlowPack struct{}

func (trustedFlowPack) Snapshot() packsync.Status {
	return packsync.Status{TrustedApplied: true, CoreAuthorityEstablished: true}
}

type runningFlowScheduler struct{}

func (runningFlowScheduler) Snapshot() scheduler.Snapshot {
	return scheduler.Snapshot{State: scheduler.StateRunning, ConfiguredWorkers: 1, QueueCapacity: 8}
}

type inSyncFlowControl struct{}

func (inSyncFlowControl) Snapshot() control.Status {
	return control.Status{State: control.StateInSync}
}

func TestUnconfiguredFlowDropKeepsSharedUploadQueueMoving(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })

	empty, err := NewBindingRegistry()
	if err != nil {
		t.Fatal(err)
	}
	component := startFlowComponent(t, disk, "sensor-drop-1", empty)
	before, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}

	sendFlowDatagram(t, component, buildV5Wire(1))
	waitSinkSuccess(t, component, 1)
	assertUnboundDrop(t, component, disk, before, 1)

	if _, err := disk.Append(spool.AppendRequest{
		Class: spool.ClassMetric, Type: "metric.sample", Payload: []byte(`{"value":1}`), CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	core := &rejectingQuarantineCore{}
	up, err := uploader.New(uploader.Config{
		SensorID: "sensor-drop-1", StreamID: disk.StreamID(),
		MaxBatchRecords: 10, MaxBatchPayloadBytes: 1 << 20, MaxRequestBytes: 2 << 20,
		MaxAttempts: 3, InitialBackoff: 20 * time.Millisecond, MaxBackoff: 50 * time.Millisecond,
		JitterFraction: 0, IdleInterval: 50 * time.Millisecond,
	}, disk, core)
	if err != nil {
		t.Fatal(err)
	}
	uploaded, err := up.RunOnce(context.Background())
	if err != nil || !uploaded {
		t.Fatalf("metric upload=%v err=%v", uploaded, err)
	}
	afterMetric, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if afterMetric.RecordCount != 0 || afterMetric.AckedThrough == 0 {
		t.Fatalf("metric was not acknowledged: %+v", afterMetric)
	}

	drops := component.Snapshot().Sink.UnboundDropped
	for _, wire := range [][]byte{v9DropWire(1), ipfixDropWire(), sflowDropWire(1)} {
		prior := component.Snapshot().Receiver.SinkSuccess
		sendFlowDatagram(t, component, wire)
		waitSinkSuccess(t, component, prior+1)
		drops++
		stats, statErr := disk.Stats()
		if statErr != nil {
			t.Fatal(statErr)
		}
		if stats.RecordCount != 0 || component.Snapshot().Sink.UnboundDropped != drops {
			t.Fatalf("protocol drop count=%d stats=%+v", component.Snapshot().Sink.UnboundDropped, stats)
		}
	}

	other, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr: netip.MustParseAddr("203.0.113.10"), SensorID: "sensor-drop-2",
		TenantID: "tenant-other", ExporterEntityID: "entity-other",
	})
	if err != nil {
		t.Fatal(err)
	}
	boundElsewhere := startFlowComponent(t, disk, "sensor-drop-2", other)
	otherBefore, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	for i, wire := range [][]byte{buildV5Wire(1), v9DropWire(2), ipfixDropWire(), sflowDropWire(2)} {
		sendFlowDatagram(t, boundElsewhere, wire)
		waitSinkSuccess(t, boundElsewhere, uint64(i+1))
	}
	assertUnboundDrop(t, boundElsewhere, disk, otherBefore, 4)

	sink, err := NewDurableSink(SinkConfig{
		SensorID: "sensor-drop-1", IngressContext: "lab", Bindings: empty,
		MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20,
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	sourceBefore, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 16; i++ {
		pkt := &protocolflow.PacketV5{
			Transport: protocolflow.TransportProvenance{
				CollectorAddress: net.ParseIP("127.0.0.1"), CollectorPort: 2055,
				ReceivedAt: time.Now().UTC(), SensorID: "sensor-drop-1", IngressContext: "lab",
			},
			Exporter: protocolflow.ExporterProvenance{
				ExporterAddress: net.IPv4(198, 51, 100, byte(i+1)), ExporterPort: uint16(40000 + i),
			},
		}
		if err := sink.AcceptV5(context.Background(), pkt); err != nil {
			t.Fatal(err)
		}
	}
	if sink.Snapshot().UnboundDropped != 16 {
		t.Fatalf("distinct sources drop=%d", sink.Snapshot().UnboundDropped)
	}
	sourceAfter, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if sourceAfter.RecordCount != sourceBefore.RecordCount || sourceAfter.NextSequence != sourceBefore.NextSequence {
		t.Fatalf("distinct sources wrote spool: before=%+v after=%+v", sourceBefore, sourceAfter)
	}
	if len(emptyBindings(t, empty)) != 0 {
		t.Fatal("unbound sources grew the binding registry")
	}

	hs := health.NewHealthServer(":0", disk, slog.Default())
	hs.SetPackSync(trustedFlowPack{})
	hs.SetScheduler(runningFlowScheduler{})
	hs.SetControl(inSyncFlowControl{})
	hs.SetFlowUnboundDrops(flowDropHealth{component: component})
	healthBody := readHealth(t, hs, "/health")
	counters, _ := healthBody["counters"].(map[string]any)
	if counters["flow_unbound_dropped"] != float64(component.Snapshot().Sink.UnboundDropped) {
		t.Fatalf("health counters=%v sink=%+v", counters, component.Snapshot().Sink)
	}
	if healthBody["flow_unbound_reason_code"] != string(CodeExporterUnbound) {
		t.Fatalf("health reason=%v", healthBody["flow_unbound_reason_code"])
	}
	ready := readHealth(t, hs, "/readyz")
	if ready["status"] != "UP" || ready["ready"] != true {
		t.Fatalf("unbound drops changed readiness: %v", ready)
	}

	matching, err := NewBindingRegistry(ExporterBinding{
		ExporterAddr: netip.MustParseAddr("127.0.0.1"), SensorID: "sensor-drop-3",
		TenantID: "tenant-bound", ExporterEntityID: "entity-bound",
	})
	if err != nil {
		t.Fatal(err)
	}
	bound := startFlowComponent(t, disk, "sensor-drop-3", matching)
	sendFlowDatagram(t, bound, buildV5Wire(1))
	waitSinkSuccess(t, bound, 1)
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassFlow || batch.Records[0].Type != RecordTypeNetFlowV5Packet {
		t.Fatalf("bound datagram was not spooled: %+v", batch.Records)
	}
	if bound.Snapshot().Sink.AcceptedFlow != 1 || bound.Snapshot().Sink.UnboundDropped != 0 {
		t.Fatalf("bound sink=%+v", bound.Snapshot().Sink)
	}
}

func TestPreUpgradeFlowQuarantineUnblocksUploadQueueAcrossRestart(t *testing.T) {
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}

	// Simulate a spool upgraded from before this fix: queued unbound & ambiguous flow
	// quarantine records (with addresses on disk), valid SNMP & ICMP records, plus a
	// frozen outbound-window.json batch spanning seq 1..2 that Core permanently rejects.
	if _, err := disk.Append(spool.AppendRequest{
		Class:     spool.ClassOperational,
		Type:      RecordTypeQuarantineUnbound,
		Payload:   []byte(`{"exporterAddr":"198.51.100.77","collectorAddr":"192.0.2.88"}`),
		CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := disk.Append(spool.AppendRequest{
		Class:     spool.ClassMetric,
		Type:      "snmp.if_in_octets",
		Payload:   []byte(`{"metric":"snmp"}`),
		CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := disk.Append(spool.AppendRequest{
		Class:     spool.ClassMetric,
		Type:      "icmp.rtt_ms",
		Payload:   []byte(`{"metric":"ping"}`),
		CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := disk.Append(spool.AppendRequest{
		Class:     spool.ClassOperational,
		Type:      RecordTypeQuarantineAmbiguous,
		Payload:   []byte(`{"exporterAddr":"198.51.100.99","collectorAddr":"192.0.2.88"}`),
		CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := disk.Append(spool.AppendRequest{
		Class:     spool.ClassMetric,
		Type:      "metric.sample",
		Payload:   []byte(`{"value":42}`),
		CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	frozenWindow, err := json.Marshal(map[string]any{
		"schemaVersion": 1,
		"streamId":      disk.StreamID(),
		"firstSequence": 1,
		"lastSequence":  2,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "outbound-window.json"), frozenWindow, 0640); err != nil {
		t.Fatal(err)
	}
	if err := disk.Close(); err != nil {
		t.Fatal(err)
	}

	var logBuf bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&logBuf, nil))
	reopened, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: logger})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reopened.Close() })

	core := &rejectingQuarantineCore{}
	up, err := uploader.New(uploader.Config{
		SensorID: "sensor-upgrade-1", StreamID: reopened.StreamID(),
		MaxBatchRecords: 10, MaxBatchPayloadBytes: 1 << 20, MaxRequestBytes: 2 << 20,
		MaxAttempts: 2, InitialBackoff: 10 * time.Millisecond, MaxBackoff: 20 * time.Millisecond,
		JitterFraction: 0, IdleInterval: 20 * time.Millisecond,
	}, reopened, core)
	if err != nil {
		t.Fatal(err)
	}

	if ok, uerr := up.RunOnce(context.Background()); uerr != nil || !ok {
		t.Fatalf("first upload pass ok=%v err=%v", ok, uerr)
	}
	if ok, uerr := up.RunOnce(context.Background()); uerr != nil || !ok {
		t.Fatalf("second upload pass ok=%v err=%v", ok, uerr)
	}

	if len(core.uploadedTypes) != 3 ||
		core.uploadedTypes[0] != "snmp.if_in_octets" ||
		core.uploadedTypes[1] != "icmp.rtt_ms" ||
		core.uploadedTypes[2] != "metric.sample" {
		t.Fatalf("valid SNMP/ping/metric records lost or reordered: %v", core.uploadedTypes)
	}
	stats, err := reopened.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if stats.RecordCount != 0 || stats.AckedThrough != 5 || stats.FlowQuarantineCleared != 2 ||
		reopened.FlowQuarantineCleared() != 2 || stats.CorruptionDetected || stats.QuarantinedRecords != 0 {
		t.Fatalf("unexpected post-recovery stats=%+v", stats)
	}
	if logs := logBuf.String(); strings.Contains(logs, "198.51.100") || strings.Contains(logs, "192.0.2") {
		t.Fatalf("quarantine cleanup logged IP address: %s", logs)
	}
}

func startFlowComponent(t *testing.T, disk *spool.DiskSpool, sensorID string, bindings *BindingRegistry) *Component {
	t.Helper()
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: protocolflow.UDPConfig{
			BindAddress: "127.0.0.1", Port: 0, MaxDatagramBytes: protocolflow.DefaultMaxDatagramBytes,
			ReadTimeout: 200 * time.Millisecond, ShutdownGrace: time.Second,
			SensorID: sensorID, IngressContext: "lab",
		},
		Sink: SinkConfig{
			SensorID: sensorID, IngressContext: "lab", Bindings: bindings,
			MaxPacketBytes: 1 << 20, MaxEnvelopeBytes: 1 << 20,
		},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	if err := component.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = component.Shutdown(context.Background()) })
	return component
}

func sendFlowDatagram(t *testing.T, component *Component, wire []byte) {
	t.Helper()
	dst, err := net.ResolveUDPAddr("udp", component.Snapshot().Receiver.ListenAddress)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialUDP("udp", nil, dst)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := conn.Write(wire); err != nil {
		t.Fatal(err)
	}
}

func waitSinkSuccess(t *testing.T, component *Component, want uint64) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if component.Snapshot().Receiver.SinkSuccess >= want {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("sink success=%d want>=%d receiver=%+v", component.Snapshot().Receiver.SinkSuccess, want, component.Snapshot().Receiver)
}

func assertUnboundDrop(t *testing.T, component *Component, disk *spool.DiskSpool, before spool.Stats, want uint64) {
	t.Helper()
	snap := component.Snapshot().Sink
	if snap.UnboundDropped != want || snap.UnboundReason != CodeExporterUnbound || snap.Degraded || snap.AcceptedFlow != 0 {
		t.Fatalf("sink=%+v want drops=%d", snap, want)
	}
	after, err := disk.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if after.RecordCount != before.RecordCount || after.NextSequence != before.NextSequence {
		t.Fatalf("unbound drop changed spool: before=%+v after=%+v", before, after)
	}
}

func emptyBindings(t *testing.T, reg *BindingRegistry) []ExporterBinding {
	t.Helper()
	reg.mu.RLock()
	defer reg.mu.RUnlock()
	out := make([]ExporterBinding, len(reg.bindings))
	copy(out, reg.bindings)
	return out
}

func readHealth(t *testing.T, hs *health.HealthServer, path string) map[string]any {
	t.Helper()
	rr := httptest.NewRecorder()
	hs.Handler().ServeHTTP(rr, httptest.NewRequest(http.MethodGet, path, nil))
	var body map[string]any
	if err := json.Unmarshal(rr.Body.Bytes(), &body); err != nil {
		t.Fatalf("%s decode: %v body=%s", path, err, rr.Body.String())
	}
	if path == "/readyz" && rr.Code != http.StatusOK {
		t.Fatalf("%s status=%d body=%v", path, rr.Code, body)
	}
	return body
}

func v9DropWire(seq uint32) []byte {
	template := v9DropSet(0, v9DropWords(256, 1, 8, 4))
	data := v9DropSet(256, []byte{1, 2, 3, 4})
	packet := []byte{0, 9, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}
	binary.BigEndian.PutUint32(packet[12:], seq)
	packet = append(packet, template...)
	return append(packet, data...)
}

func v9DropSet(id uint16, body []byte) []byte {
	set := make([]byte, 4, 4+len(body))
	binary.BigEndian.PutUint16(set, id)
	binary.BigEndian.PutUint16(set[2:], uint16(cap(set)))
	return append(set, body...)
}

func v9DropWords(words ...uint16) []byte {
	var wire []byte
	for _, word := range words {
		wire = binary.BigEndian.AppendUint16(wire, word)
	}
	return wire
}

func ipfixDropWire() []byte {
	field := make([]byte, 4)
	binary.BigEndian.PutUint16(field[:2], 8)
	binary.BigEndian.PutUint16(field[2:], 4)
	definition := make([]byte, 4)
	binary.BigEndian.PutUint16(definition[:2], 256)
	binary.BigEndian.PutUint16(definition[2:], 1)
	definition = append(definition, field...)
	template := make([]byte, 4)
	binary.BigEndian.PutUint16(template[:2], 2)
	binary.BigEndian.PutUint16(template[2:], uint16(len(definition)+4))
	template = append(template, definition...)
	data := make([]byte, 8)
	binary.BigEndian.PutUint16(data[0:2], 256)
	binary.BigEndian.PutUint16(data[2:4], 8)
	copy(data[4:], []byte{1, 2, 3, 4})
	wire := make([]byte, 16)
	binary.BigEndian.PutUint16(wire[:2], 10)
	binary.BigEndian.PutUint32(wire[4:8], 1700000000)
	binary.BigEndian.PutUint32(wire[12:16], 99)
	wire = append(wire, template...)
	wire = append(wire, data...)
	binary.BigEndian.PutUint16(wire[2:4], uint16(len(wire)))
	return wire
}

func sflowDropWire(seq uint32) []byte {
	words := []uint32{5, 1, 0xc0000204, 7, seq, 10, 0}
	wire := make([]byte, 0, 4*len(words))
	for _, word := range words {
		wire = binary.BigEndian.AppendUint32(wire, word)
	}
	return wire
}
