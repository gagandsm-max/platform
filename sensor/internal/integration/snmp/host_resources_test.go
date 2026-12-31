package snmpintegration

import (
	"context"
	"encoding/json"
	"net"
	"sort"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gosnmp/gosnmp"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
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

type snmpMibEntry struct {
	oid     string
	pduType gosnmp.Asn1BER
	value   any
}

type snmpTableServer struct {
	port       int
	mu         sync.Mutex
	getCalls   [][]string
	nextCalls  []string
	failPrefix string
	slowPrefix string
	closeFn    func()
}

func oidLess(a, b string) bool {
	pa := strings.Split(strings.TrimPrefix(a, "."), ".")
	pb := strings.Split(strings.TrimPrefix(b, "."), ".")
	for i := 0; i < len(pa) && i < len(pb); i++ {
		va, _ := strconv.Atoi(pa[i])
		vb, _ := strconv.Atoi(pb[i])
		if va != vb {
			return va < vb
		}
	}
	return len(pa) < len(pb)
}

func startSNMPTableServer(t *testing.T, entries []snmpMibEntry, failPrefix, slowPrefix string) *snmpTableServer {
	t.Helper()
	sorted := append([]snmpMibEntry(nil), entries...)
	sort.Slice(sorted, func(i, j int) bool {
		return oidLess(sorted[i].oid, sorted[j].oid)
	})
	byOID := make(map[string]snmpMibEntry, len(sorted))
	for _, e := range sorted {
		byOID[strings.TrimPrefix(e.oid, ".")] = e
	}

	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("listen UDP: %v", err)
	}
	srv := &snmpTableServer{
		port:       conn.LocalAddr().(*net.UDPAddr).Port,
		failPrefix: strings.TrimPrefix(failPrefix, "."),
		slowPrefix: strings.TrimPrefix(slowPrefix, "."),
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		buf := make([]byte, 8192)
		for {
			_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			n, remote, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			req, err := (&gosnmp.GoSNMP{}).UnmarshalTrap(buf[:n], false)
			if err != nil {
				continue
			}

			resp := &gosnmp.SnmpPacket{
				Version:   gosnmp.Version2c,
				Community: req.Community,
				PDUType:   gosnmp.GetResponse,
				RequestID: req.RequestID,
				Error:     gosnmp.NoError,
			}

			switch req.PDUType {
			case gosnmp.GetRequest:
				oids := make([]string, 0, len(req.Variables))
				for _, v := range req.Variables {
					key := strings.TrimPrefix(v.Name, ".")
					oids = append(oids, "."+key)
					if entry, ok := byOID[key]; ok {
						resp.Variables = append(resp.Variables, gosnmp.SnmpPDU{
							Name:  "." + strings.TrimPrefix(entry.oid, "."),
							Type:  entry.pduType,
							Value: entry.value,
						})
					} else {
						resp.Variables = append(resp.Variables, gosnmp.SnmpPDU{
							Name: "." + key,
							Type: gosnmp.NoSuchObject,
						})
					}
				}
				srv.mu.Lock()
				srv.getCalls = append(srv.getCalls, oids)
				srv.mu.Unlock()
			case gosnmp.GetNextRequest:
				if len(req.Variables) == 0 {
					continue
				}
				reqKey := strings.TrimPrefix(req.Variables[0].Name, ".")
				srv.mu.Lock()
				srv.nextCalls = append(srv.nextCalls, "."+reqKey)
				srv.mu.Unlock()

				if srv.slowPrefix != "" && strings.HasPrefix(reqKey, srv.slowPrefix) {
					// Intentionally drop response to simulate a slow/hung walk column.
					continue
				}
				if srv.failPrefix != "" && strings.HasPrefix(reqKey, srv.failPrefix) {
					resp.Error = gosnmp.GenErr
					resp.ErrorIndex = 1
					resp.Variables = []gosnmp.SnmpPDU{{Name: "." + reqKey, Type: gosnmp.Null}}
					break
				}
				var matched *snmpMibEntry
				for i := range sorted {
					if oidLess(reqKey, sorted[i].oid) {
						matched = &sorted[i]
						break
					}
				}
				if matched != nil {
					resp.Variables = []gosnmp.SnmpPDU{{
						Name:  "." + strings.TrimPrefix(matched.oid, "."),
						Type:  matched.pduType,
						Value: matched.value,
					}}
				} else {
					resp.Variables = []gosnmp.SnmpPDU{{
						Name: "." + reqKey,
						Type: gosnmp.EndOfMibView,
					}}
				}
			default:
				continue
			}

			bytesOut, err := resp.MarshalMsg()
			if err != nil {
				continue
			}
			_, _ = conn.WriteToUDP(bytesOut, remote)
		}
	}()
	srv.closeFn = func() {
		_ = conn.Close()
		<-done
	}
	t.Cleanup(srv.closeFn)
	return srv
}

func runRealLabPollThroughExecutor(
	t *testing.T,
	srv *snmpTableServer,
	maxWalkEntries int,
	requestTimeout time.Duration,
) (resultWire, *snmpTableServer) {
	t.Helper()
	baseExec, err := protocolsnmp.NewExecutor(protocolsnmp.NewCollector(nil), 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	sink := &fakeSink{max: 128 * 1024}
	exec, err := NewExecutor(baseExec, sink, Config{
		SensorID:             "sensor-net-01",
		MaxSNMPResultBytes:   64 * 1024,
		MaxEnvelopeBytes:     128 * 1024,
		AllowLoopbackTargets: true,
	})
	if err != nil {
		t.Fatal(err)
	}

	maxResults := maxWalkEntries
	if maxResults < 3 {
		maxResults = 3
	}
	req := protocolsnmp.Request{
		Target:      "127.0.0.1",
		Port:        srv.port,
		Version:     protocolsnmp.Version2c,
		Credentials: protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: protocolsnmp.Secret("public")}},
		OIDs: []string{
			".1.3.6.1.2.1.2.2.1.8.1",
			".1.3.6.1.2.1.31.1.1.1.6.1",
			".1.3.6.1.2.1.31.1.1.1.10.1",
		},
		HostResourceOIDs: []string{
			".1.3.6.1.2.1.25.3.3.1.2",
			".1.3.6.1.2.1.25.2.3.1.2",
			".1.3.6.1.2.1.25.2.3.1.5",
			".1.3.6.1.2.1.25.2.3.1.6",
		},
		Operation:        protocolsnmp.OperationGet,
		Timeout:          requestTimeout,
		ExecutionTimeout: 10 * time.Second,
		Retry:            protocolsnmp.RetryPolicy{MaxAttempts: 1},
		Limits: protocolsnmp.Limits{
			MaxOIDs:            3,
			MaxWalkEntries:     maxWalkEntries,
			MaxBulkRepetitions: 1,
			MaxResults:         maxResults,
			MaxResultBytes:     65536,
		},
		CorrelationID: "real-poll-test",
	}
	payload, err := protocolsnmp.EncodeSchedulerPayload(req)
	if err != nil {
		t.Fatal(err)
	}
	job := scheduler.Job{
		JobID:             "real-poll-job",
		AssignmentKey:     "lab-poll:snmp:entity-1",
		TenantID:          "018f0e0a-0000-7000-8000-000000000001",
		EntityID:          "018f0e0a-0000-7000-8000-000000000201",
		Kind:              protocolsnmp.SchedulerJobKind,
		Class:             scheduler.ClassNetworkPoll,
		AssignmentVersion: 1,
		LeaseExpiresAt:    time.Now().Add(20 * time.Second),
		Timeout:           10 * time.Second,
		Payload:           payload,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, err := exec.Execute(ctx, job); err != nil {
		t.Fatalf("Execute() failed: %v", err)
	}
	if sink.count() != 1 {
		t.Fatalf("expected 1 spooled envelope, got %d", sink.count())
	}
	var out resultWire
	if err := json.Unmarshal(sink.last().ProtocolPayload, &out); err != nil {
		t.Fatal(err)
	}
	return out, srv
}

func standardInterfaceMIB() []snmpMibEntry {
	return []snmpMibEntry{
		{oid: "1.3.6.1.2.1.2.2.1.8.1", pduType: gosnmp.Integer, value: 1},
		{oid: "1.3.6.1.2.1.31.1.1.1.6.1", pduType: gosnmp.Counter64, value: uint64(1000)},
		{oid: "1.3.6.1.2.1.31.1.1.1.10.1", pduType: gosnmp.Counter64, value: uint64(2000)},
	}
}

func TestRealPollWalksNonUnitProcessorsAndStorageSeparatelyFromInterfaceGet(t *testing.T) {
	entries := append(standardInterfaceMIB(),
		// Several processors with net-snmp style non-.1 numbering (196608..196610)
		snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196608", pduType: gosnmp.Integer, value: 10},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196609", pduType: gosnmp.Integer, value: 30},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196610", pduType: gosnmp.Integer, value: 50},
		// Storage table: index .1 is disk (non-RAM), index .4 is Physical memory (RAM)
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.1", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.4"},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.4", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.2"},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.1", pduType: gosnmp.Integer, value: 500000},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.4", pduType: gosnmp.Integer, value: 1000},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.1", pduType: gosnmp.Integer, value: 400000},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.4", pduType: gosnmp.Integer, value: 250},
	)
	srv := startSNMPTableServer(t, entries, "", "")
	got, _ := runRealLabPollThroughExecutor(t, srv, 128, 2*time.Second)

	// Interface GET must NOT include HOST-RESOURCES OIDs.
	srv.mu.Lock()
	getCalls := append([][]string(nil), srv.getCalls...)
	nextCalls := append([]string(nil), srv.nextCalls...)
	srv.mu.Unlock()
	if len(getCalls) != 1 || len(getCalls[0]) != 3 {
		t.Fatalf("expected 1 GET of 3 interface OIDs, got %v", getCalls)
	}
	for _, oid := range getCalls[0] {
		if strings.Contains(oid, "1.3.6.1.2.1.25.") {
			t.Fatalf("GET leaked HOST-RESOURCES OID %s", oid)
		}
	}
	if len(nextCalls) == 0 {
		t.Fatal("expected GetNext walk requests for HOST-RESOURCES columns")
	}

	if metricValue(got, cpuMetricID) != 30 {
		t.Fatalf("cpu average across 196608..196610 = %v, want 30", metricValue(got, cpuMetricID))
	}
	if metricValue(got, memoryMetricID) != 25 {
		t.Fatalf("memory percent from index .4 = %v, want 25", metricValue(got, memoryMetricID))
	}
	if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
		t.Fatalf("interface status lost: %+v", got.Observations)
	}
	for _, obs := range got.Observations {
		if strings.Contains(obs.OID, "25.3.3") || strings.Contains(obs.OID, "25.2.3") {
			t.Fatalf("raw host-resource OID %s was not dropped after computing", obs.OID)
		}
	}
}

func TestRealPollSlowOrFailedHostResourcesNeverLosesInterfacesOrInventsPartialAverage(t *testing.T) {
	baseEntries := append(standardInterfaceMIB(),
		snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196608", pduType: gosnmp.Integer, value: 10},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196609", pduType: gosnmp.Integer, value: 30},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.4", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.2"},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.4", pduType: gosnmp.Integer, value: 1000},
		snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.4", pduType: gosnmp.Integer, value: 400},
	)

	t.Run("failed processor walk keeps interfaces and memory", func(t *testing.T) {
		srv := startSNMPTableServer(t, baseEntries, "1.3.6.1.2.1.25.3.3.1.2", "")
		got, _ := runRealLabPollThroughExecutor(t, srv, 128, 2*time.Second)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when processor walk failed")
		}
		if hasMetric(got, cpuMetricID) {
			t.Fatalf("invented CPU percentage on failed walk: %+v", got.Observations)
		}
		if metricValue(got, memoryMetricID) != 40 {
			t.Fatalf("memory percent = %v, want 40", metricValue(got, memoryMetricID))
		}
	})

	t.Run("processor walk error after the first row stores no CPU percentage", func(t *testing.T) {
		srv := startSNMPTableServer(t, baseEntries, "1.3.6.1.2.1.25.3.3.1.2.196608", "")
		got, _ := runRealLabPollThroughExecutor(t, srv, 128, 2*time.Second)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when processor walk failed after the first row")
		}
		if hasMetric(got, cpuMetricID) {
			t.Fatalf("stored a partial CPU percentage after the processor walk failed: %+v", got.Observations)
		}
		if metricValue(got, memoryMetricID) != 40 {
			t.Fatalf("memory percent = %v, want 40", metricValue(got, memoryMetricID))
		}
	})

	t.Run("storage walk error after the first row stores no memory percentage", func(t *testing.T) {
		entries := append(standardInterfaceMIB(),
			snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196608", pduType: gosnmp.Integer, value: 10},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196609", pduType: gosnmp.Integer, value: 30},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.1", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.2"},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.4", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.2"},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.1", pduType: gosnmp.Integer, value: 1000},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.4", pduType: gosnmp.Integer, value: 4000},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.1", pduType: gosnmp.Integer, value: 400},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.4", pduType: gosnmp.Integer, value: 1000},
		)
		srv := startSNMPTableServer(t, entries, "1.3.6.1.2.1.25.2.3.1.5.1", "")
		got, _ := runRealLabPollThroughExecutor(t, srv, 128, 2*time.Second)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when storage walk failed after the first row")
		}
		if metricValue(got, cpuMetricID) != 20 {
			t.Fatalf("cpu average = %v, want 20", metricValue(got, cpuMetricID))
		}
		if hasMetric(got, memoryMetricID) {
			t.Fatalf("stored a partial memory percentage after the storage walk failed: %+v", got.Observations)
		}
	})

	t.Run("slow processor walk keeps interfaces and memory", func(t *testing.T) {
		srv := startSNMPTableServer(t, baseEntries, "", "1.3.6.1.2.1.25.3.3.1.2")
		got, _ := runRealLabPollThroughExecutor(t, srv, 128, 120*time.Millisecond)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when processor walk timed out")
		}
		if hasMetric(got, cpuMetricID) {
			t.Fatalf("invented CPU percentage on slow walk: %+v", got.Observations)
		}
		if metricValue(got, memoryMetricID) != 40 {
			t.Fatalf("memory percent = %v, want 40", metricValue(got, memoryMetricID))
		}
	})

	t.Run("failed storage walk keeps interfaces and CPU", func(t *testing.T) {
		srv := startSNMPTableServer(t, baseEntries, "1.3.6.1.2.1.25.2.3.1.5", "")
		got, _ := runRealLabPollThroughExecutor(t, srv, 128, 2*time.Second)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when storage walk failed")
		}
		if metricValue(got, cpuMetricID) != 20 {
			t.Fatalf("cpu average = %v, want 20", metricValue(got, cpuMetricID))
		}
		if hasMetric(got, memoryMetricID) {
			t.Fatalf("invented memory percentage on failed storage walk: %+v", got.Observations)
		}
	})

	t.Run("walk hitting row bound stores no partial CPU or memory percentage", func(t *testing.T) {
		entries := append(standardInterfaceMIB(),
			snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196608", pduType: gosnmp.Integer, value: 10},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196609", pduType: gosnmp.Integer, value: 30},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.3.3.1.2.196610", pduType: gosnmp.Integer, value: 80},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.1", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.4"},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.2", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.4"},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.2.4", pduType: gosnmp.ObjectIdentifier, value: ".1.3.6.1.2.1.25.2.1.2"},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.1", pduType: gosnmp.Integer, value: 100},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.2", pduType: gosnmp.Integer, value: 100},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.5.4", pduType: gosnmp.Integer, value: 1000},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.1", pduType: gosnmp.Integer, value: 50},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.2", pduType: gosnmp.Integer, value: 50},
			snmpMibEntry{oid: "1.3.6.1.2.1.25.2.3.1.6.4", pduType: gosnmp.Integer, value: 250},
		)
		srv := startSNMPTableServer(t, entries, "", "")
		// MaxWalkEntries=2, while both processor and storage tables have 3 entries.
		got, _ := runRealLabPollThroughExecutor(t, srv, 2, 2*time.Second)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when walk hit bound")
		}
		if hasMetric(got, cpuMetricID) || hasMetric(got, memoryMetricID) {
			t.Fatalf("invented partial percentage after hitting walk bound: %+v", got.Observations)
		}
	})

	t.Run("missing HOST-RESOURCES-MIB keeps interfaces without inventing samples", func(t *testing.T) {
		srv := startSNMPTableServer(t, standardInterfaceMIB(), "", "")
		got, _ := runRealLabPollThroughExecutor(t, srv, 128, 2*time.Second)
		if metricValue(got, ".1.3.6.1.2.1.2.2.1.8.1") != 1 {
			t.Fatal("interface reading lost when HOST-RESOURCES-MIB absent")
		}
		if hasMetric(got, cpuMetricID) || hasMetric(got, memoryMetricID) {
			t.Fatalf("invented CPU/memory when HOST-RESOURCES-MIB absent: %+v", got.Observations)
		}
	})
}
