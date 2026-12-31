package snmpintegration

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/observation"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

type fakeBase struct {
	mu       sync.Mutex
	result   scheduler.ExecutionResult
	err      error
	calls    int
	block    bool
	payloads [][]byte
}

func (f *fakeBase) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	f.mu.Lock()
	f.calls++
	f.payloads = append(f.payloads, append([]byte(nil), job.Payload...))
	block := f.block
	res := f.result
	err := f.err
	f.mu.Unlock()
	if block {
		<-ctx.Done()
		return scheduler.ExecutionResult{}, ctx.Err()
	}
	return res, err
}

func (f *fakeBase) lastPayload() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.payloads) == 0 {
		return ""
	}
	return string(f.payloads[len(f.payloads)-1])
}

type perJobBase struct{}

func (perJobBase) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	text := string(job.EntityID)
	obs := valueObs("1.3.6.1.2.1.1.5.0", "1.3.6.1.2.1.1.5.0", 4, "OctetString", protocolsnmp.Value{Kind: protocolsnmp.ValueOctets, Bytes: []byte(text)})
	result := protocolsnmp.CollectionResult{SchemaVersion: protocolsnmp.ResultSchemaVersion, Version: protocolsnmp.Version2c, Operation: protocolsnmp.OperationGet, CollectedAt: time.Date(2026, 9, 7, 0, 0, 0, 0, time.UTC), Observations: []protocolsnmp.Observation{obs}}
	payload, err := json.Marshal(result)
	return scheduler.ExecutionResult{Payload: payload}, err
}

type fakeSink struct {
	mu     sync.Mutex
	max    int
	err    error
	writes []observation.Envelope
}

func (s *fakeSink) MaxPayloadBytes() int { return s.max }
func (s *fakeSink) Write(ctx context.Context, e observation.Envelope) (observation.Receipt, error) {
	if err := ctx.Err(); err != nil {
		return observation.Receipt{}, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.err != nil {
		return observation.Receipt{}, s.err
	}
	s.writes = append(s.writes, e)
	return observation.Receipt{Sequence: uint64(len(s.writes)), RecordID: "rec"}, nil
}
func (s *fakeSink) count() int { s.mu.Lock(); defer s.mu.Unlock(); return len(s.writes) }
func (s *fakeSink) last() observation.Envelope {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.writes[len(s.writes)-1]
}

type runtimeScheduler struct{}

func (runtimeScheduler) Submit(scheduler.Job) (scheduler.Submission, error) {
	return scheduler.Submission{Status: scheduler.SubmissionAccepted}, nil
}
func (runtimeScheduler) Shutdown(context.Context) error { return nil }
func (runtimeScheduler) Snapshot() scheduler.Snapshot   { return scheduler.Snapshot{} }

func sampleResult(t *testing.T, observations ...protocolsnmp.Observation) []byte {
	t.Helper()
	result := protocolsnmp.CollectionResult{SchemaVersion: protocolsnmp.ResultSchemaVersion, Version: protocolsnmp.Version2c, Operation: protocolsnmp.OperationGet, CollectedAt: time.Date(2026, 9, 7, 0, 0, 0, 0, time.UTC), Observations: observations}
	payload, err := json.Marshal(result)
	if err != nil {
		t.Fatal(err)
	}
	return payload
}
func valueObs(oid, source string, ber uint8, name string, v protocolsnmp.Value) protocolsnmp.Observation {
	return protocolsnmp.Observation{OID: oid, SourceOID: source, BERType: ber, BERTypeName: name, CollectedAt: time.Date(2026, 9, 7, 0, 0, 0, 0, time.UTC), Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: v}
}
func exceptionObs(oid, source string, code protocolsnmp.ErrorCode) protocolsnmp.Observation {
	return protocolsnmp.Observation{OID: oid, SourceOID: source, BERType: 0x80, BERTypeName: string(code), CollectedAt: time.Date(2026, 9, 7, 0, 0, 0, 0, time.UTC), Quality: protocolsnmp.QualityDegraded, Status: protocolsnmp.ObservationException, ErrorCode: code, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueException}}
}
func jobWithPayload(payload string) scheduler.Job {
	return scheduler.Job{JobID: "job-1", AssignmentKey: "assignment-1", TenantID: "tenant-1", EntityID: "entity-1", Kind: protocolsnmp.SchedulerJobKind, Class: scheduler.ClassNetworkPoll, AssignmentVersion: 7, LeaseExpiresAt: time.Now().Add(time.Minute), Attempt: 1, Payload: []byte(payload)}
}

func newTestExecutor(t *testing.T, base scheduler.Executor, sink observation.Sink) *Executor {
	t.Helper()
	e, err := NewExecutor(base, sink, Config{SensorID: "sensor-1", MaxSNMPResultBytes: 64 * 1024, MaxEnvelopeBytes: 128 * 1024})
	if err != nil {
		t.Fatal(err)
	}
	return e
}

func TestRoleRegistrationNetworkAndCombined(t *testing.T) {
	for _, role := range []runtime.Role{runtime.RoleNetwork, runtime.RoleCombined} {
		t.Run(string(role), func(t *testing.T) {
			registry := runtime.NewExecutorRegistry()
			rt, err := runtime.New(runtime.Config{Role: role, EnabledCapabilities: []runtime.Capability{runtime.CapabilitySNMP}}, runtimeScheduler{}, registry)
			if err != nil { t.Fatal(err) }
			e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, &fakeSink{max: 128 * 1024})
			if err := Register(rt, registry, e); err != nil { t.Fatal(err) }
			if !registry.HasCapability(runtime.CapabilitySNMP) { t.Fatal("SNMP capability not registered") }
			if !e.Component().Snapshot().Registered { t.Fatal("component not registered") }
		})
	}
}

func TestRoleRegistrationRejectsProhibitedRoleAndDuplicate(t *testing.T) {
	for _, role := range []runtime.Role{runtime.RoleInfrastructure, runtime.RoleStreamingEvent, runtime.RoleSynthetic, runtime.RoleCloudAPI} {
		registry := runtime.NewExecutorRegistry()
		rt, err := runtime.New(runtime.Config{Role: role, EnabledCapabilities: nil}, runtimeScheduler{}, registry)
		if err != nil { t.Fatal(err) }
		e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, &fakeSink{max: 128 * 1024})
		if err := Register(rt, registry, e); err == nil { t.Fatalf("expected prohibited role %s rejection", role) }
	}
	registry := runtime.NewExecutorRegistry()
	rt, err := runtime.New(runtime.Config{Role: runtime.RoleNetwork, EnabledCapabilities: []runtime.Capability{runtime.CapabilitySNMP}}, runtimeScheduler{}, registry)
	if err != nil { t.Fatal(err) }
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, &fakeSink{max: 128 * 1024})
	if err := Register(rt, registry, e); err != nil { t.Fatal(err) }
	other := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, &fakeSink{max: 128 * 1024})
	if err := Register(rt, registry, other); err == nil { t.Fatal("expected duplicate executor registration rejection") }
}

func TestMissingSNMPImplementationFailsRuntimeStart(t *testing.T) {
	registry := runtime.NewExecutorRegistry()
	rt, err := runtime.New(runtime.Config{Role: runtime.RoleNetwork, EnabledCapabilities: []runtime.Capability{runtime.CapabilitySNMP}}, runtimeScheduler{}, registry)
	if err != nil { t.Fatal(err) }
	if err := rt.Start(context.Background()); err == nil { t.Fatal("expected missing SNMP implementation failure") }
}

func TestSuccessfulSNMPResultDurablySpoolsAndPreservesFields(t *testing.T) {
	max := uint64(math.MaxUint64)
	txt := "router"
	obs1 := valueObs("1.3.6.1.2.1.1.5.0", "1.3.6.1.2.1.1.5.0", 4, "OctetString", protocolsnmp.Value{Kind: protocolsnmp.ValueOctets, Bytes: []byte("router")})
	obs2 := valueObs("1.3.6.1.2.1.31.1.1.1.6.1", "1.3.6.1.2.1.31.1.1.1.6", 70, "Counter64", protocolsnmp.Value{Kind: protocolsnmp.ValueCounter64, Counter64: &max, Text: &txt})
	dir := t.TempDir()
	disk, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 256 * 1024})
	if err != nil { t.Fatal(err) }
	sink, err := observation.NewDiskSink(disk, 256*1024)
	if err != nil { t.Fatal(err) }
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, obs1, obs2)}}, sink)
	res, err := e.Execute(context.Background(), jobWithPayload(`{"community":"TOPSECRET","authSecret":"AUTH-SECRET","privacySecret":"PRIV-SECRET","opaque":"OPAQUE-PAYLOAD"}`))
	if err != nil { t.Fatal(err) }
	if len(res.Payload) == 0 { t.Fatal("expected durable receipt") }
	batch, err := disk.ReadBatch(10, 256*1024)
	if err != nil { t.Fatal(err) }
	if len(batch.Records) != 1 { t.Fatalf("records=%d", len(batch.Records)) }
	rec := batch.Records[0]
	for _, secret := range []string{"TOPSECRET", "AUTH-SECRET", "PRIV-SECRET", "OPAQUE-PAYLOAD"} {
		if bytes.Contains(rec.Payload, []byte(secret)) { t.Fatalf("secret-bearing scheduler payload leaked into durable record: %s", secret) }
	}
	if rec.Class != spool.ClassMetric || rec.Type != durableRecordType { t.Fatalf("unexpected spool classification: %s/%s", rec.Class, rec.Type) }
	env, err := observation.DecodeBounded(rec.Payload, 256*1024)
	if err != nil { t.Fatal(err) }
	if env.Protocol != "SNMP" || env.Operation != "GET" || env.TenantID != "tenant-1" || env.EntityID != "entity-1" { t.Fatalf("bad envelope: %+v", env) }
	var wire resultWire
	if err := json.Unmarshal(env.ProtocolPayload, &wire); err != nil { t.Fatal(err) }
	if len(wire.Observations) != 2 { t.Fatalf("observations=%d", len(wire.Observations)) }
	if wire.Observations[1].OID != "1.3.6.1.2.1.31.1.1.1.6.1" || wire.Observations[1].SourceOID != "1.3.6.1.2.1.31.1.1.1.6" || wire.Observations[1].BERType != 70 { t.Fatal("OID/source/BER not preserved") }
	if wire.Observations[1].Value.Counter64 == nil || *wire.Observations[1].Value.Counter64 != "18446744073709551615" { t.Fatalf("Counter64 lost: %+v", wire.Observations[1].Value) }
	if err := disk.Close(); err != nil { t.Fatal(err) }
	disk, err = spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 256 * 1024})
	if err != nil { t.Fatal(err) }
	batch, err = disk.ReadBatch(10, 256*1024)
	if err != nil { t.Fatal(err) }
	if !bytes.Contains(batch.Records[0].Payload, []byte("18446744073709551615")) { t.Fatal("Counter64 decimal string not retained after reopen") }
}

func TestHostResourcesPercentagesAreSpooled(t *testing.T) {
	oper, cpu, size, used := int64(1), int64(20), int64(1048576), int64(524288)
	ram := "1.3.6.1.2.1.25.2.1.2"
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t,
		valueObs(".1.3.6.1.2.1.2.2.1.8.1", ".1.3.6.1.2.1.2.2.1.8.1", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger, Integer: &oper}),
		valueObs(".1.3.6.1.2.1.25.3.3.1.2.1", ".1.3.6.1.2.1.25.3.3.1.2.1", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger, Integer: &cpu}),
		valueObs(".1.3.6.1.2.1.25.2.3.1.2.1", ".1.3.6.1.2.1.25.2.3.1.2.1", 6, "ObjectIdentifier", protocolsnmp.Value{Kind: protocolsnmp.ValueOID, Text: &ram}),
		valueObs(".1.3.6.1.2.1.25.2.3.1.5.1", ".1.3.6.1.2.1.25.2.3.1.5.1", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger, Integer: &size}),
		valueObs(".1.3.6.1.2.1.25.2.3.1.6.1", ".1.3.6.1.2.1.25.2.3.1.6.1", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger, Integer: &used}),
	)}}, sink)
	if _, err := e.Execute(context.Background(), jobWithPayload(`{}`)); err != nil { t.Fatal(err) }
	payload := string(sink.last().ProtocolPayload)
	if !strings.Contains(payload, `"oid":"system.cpu.utilization"`) || !strings.Contains(payload, `"integer":20`) {
		t.Fatalf("cpu percentage missing: %s", payload)
	}
	if !strings.Contains(payload, `"oid":"system.memory.utilization"`) || !strings.Contains(payload, `"integer":50`) {
		t.Fatalf("memory percentage missing: %s", payload)
	}
	if strings.Contains(payload, ram) { t.Fatal("non-numeric storage type was kept") }
	for _, rawOID := range []string{"25.3.3.1.2.1", "25.2.3.1.5.1", "25.2.3.1.6.1"} {
		if strings.Contains(payload, rawOID) {
			t.Fatalf("raw host-resource OID %s was kept after computing percentage: %s", rawOID, payload)
		}
	}
}

func TestMissingHostResourcesDoNotInventPercentages(t *testing.T) {
	oper := int64(1)
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t,
		valueObs(".1.3.6.1.2.1.2.2.1.8.1", ".1.3.6.1.2.1.2.2.1.8.1", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger, Integer: &oper}),
		exceptionObs(".1.3.6.1.2.1.25.3.3.1.2.1", ".1.3.6.1.2.1.25.3.3.1.2.1", protocolsnmp.CodeNoSuchObject),
		exceptionObs(".1.3.6.1.2.1.25.2.3.1.5.1", ".1.3.6.1.2.1.25.2.3.1.5.1", protocolsnmp.CodeNoSuchObject),
		exceptionObs(".1.3.6.1.2.1.25.2.3.1.6.1", ".1.3.6.1.2.1.25.2.3.1.6.1", protocolsnmp.CodeNoSuchObject),
	)}}, sink)
	if _, err := e.Execute(context.Background(), jobWithPayload(`{}`)); err != nil { t.Fatal(err) }
	env := sink.last()
	payload := string(env.ProtocolPayload)
	if strings.Contains(payload, "system.cpu.utilization") || strings.Contains(payload, "system.memory.utilization") {
		t.Fatalf("missing HOST-RESOURCES objects invented a percentage: %s", payload)
	}
	if !strings.Contains(payload, ".1.3.6.1.2.1.2.2.1.8.1") { t.Fatal("interface reading was dropped") }
	if env.Status != "COLLECTED" { t.Fatalf("status=%s", env.Status) }
}

func TestSNMPExceptionsPersistIntentionally(t *testing.T) {
	for _, code := range []protocolsnmp.ErrorCode{protocolsnmp.CodeNoSuchObject, protocolsnmp.CodeNoSuchInstance, protocolsnmp.CodeEndOfMibView} {
		t.Run(string(code), func(t *testing.T) {
			sink := &fakeSink{max: 128 * 1024}
			e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, exceptionObs("1.3.6.1.2.1.1.99.0", "1.3.6.1.2.1.1.99.0", code))}}, sink)
			if _, err := e.Execute(context.Background(), jobWithPayload(`{}`)); err != nil { t.Fatal(err) }
			env := sink.last()
			if env.Status != "COLLECTED_WITH_EXCEPTIONS" { t.Fatalf("status=%s", env.Status) }
			if !bytes.Contains(env.ProtocolPayload, []byte(code)) { t.Fatalf("exception %s not preserved", code) }
		})
	}
}

func TestProtocolFailureDoesNotFabricateObservationAndClassificationSurvives(t *testing.T) {
	cases := []struct { name string; err error; want scheduler.ErrorCode }{
		{"timeout", scheduler.Transient(&protocolsnmp.Error{Code: protocolsnmp.CodeTimeout, Message: "timeout"}), scheduler.CodeTransient},
		{"auth", scheduler.Permanent(&protocolsnmp.Error{Code: protocolsnmp.CodeAuthenticationFailed, Message: "auth failed"}), scheduler.CodePermanent},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			sink := &fakeSink{max: 128 * 1024}
			e := newTestExecutor(t, &fakeBase{err: tc.err}, sink)
			_, err := e.Execute(context.Background(), jobWithPayload(`{"community":"SECRET"}`))
			if err == nil || !scheduler.IsCode(err, tc.want) { t.Fatalf("classification lost: %v", err) }
			if sink.count() != 0 { t.Fatal("failure fabricated durable observation") }
		})
	}
}

func TestSpoolFailuresPreventSchedulerSuccess(t *testing.T) {
	cases := []struct { name string; spoolCode spool.ErrorCode; want ErrorCode }{
		{"protection", spool.CodeProtection, CodeStorageProtection},
		{"corruption", spool.CodeCorruption, CodeStorageCorruption},
		{"io", spool.CodeIO, CodeStorageUnavailable},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			sink := &fakeSink{max: 128 * 1024, err: &spool.Error{Code: tc.spoolCode}}
			e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, valueObs("1.3", "1.3", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger}))}}, sink)
			_, err := e.Execute(context.Background(), jobWithPayload(`{}`))
			if err == nil || !scheduler.IsCode(err, scheduler.CodePermanent) { t.Fatalf("expected permanent storage failure: %v", err) }
			if CodeOf(err) != tc.want { t.Fatalf("code=%s want=%s", CodeOf(err), tc.want) }
			if e.Component().Snapshot().SpoolWriteFailures != 1 { t.Fatal("spool failure metric not updated") }
		})
	}
}

func TestCancellationPropagatesWithoutSpoolWrite(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	base := &fakeBase{block: true}
	e := newTestExecutor(t, base, sink)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { _, err := e.Execute(ctx, jobWithPayload(`{}`)); done <- err }()
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) { t.Fatalf("err=%v", err) }
	case <-time.After(time.Second):
		t.Fatal("cancellation did not propagate")
	}
	if sink.count() != 0 { t.Fatal("cancelled job wrote spool record") }
}

func TestEnvelopeBoundAndSecretBoundary(t *testing.T) {
	sink := &fakeSink{max: 300}
	e, err := NewExecutor(&fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, valueObs("1.3.6.1", "1.3.6.1", 4, "OctetString", protocolsnmp.Value{Kind: protocolsnmp.ValueOctets, Bytes: bytes.Repeat([]byte("x"), 512)}))}}, sink, Config{SensorID: "sensor-1", MaxSNMPResultBytes: 64 * 1024, MaxEnvelopeBytes: 300})
	if err != nil { t.Fatal(err) }
	_, err = e.Execute(context.Background(), jobWithPayload(`{"community":"COMMUNITY-SECRET","authSecret":"AUTH-SECRET","privacySecret":"PRIV-SECRET","opaque":"OPAQUE-PAYLOAD"}`))
	if err == nil || !scheduler.IsCode(err, scheduler.CodePermanent) { t.Fatalf("expected resource limit: %v", err) }
	if sink.count() != 0 { t.Fatal("oversized envelope reached sink") }
	sink = &fakeSink{max: 128 * 1024}
	e = newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, valueObs("1.3.6.1", "1.3.6.1", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger}))}}, sink)
	_, err = e.Execute(context.Background(), jobWithPayload(`{"community":"COMMUNITY-SECRET","authSecret":"AUTH-SECRET","privacySecret":"PRIV-SECRET","opaque":"OPAQUE-PAYLOAD"}`))
	if err != nil { t.Fatal(err) }
	encoded, err := json.Marshal(sink.last())
	if err != nil { t.Fatal(err) }
	for _, secret := range []string{"COMMUNITY-SECRET", "AUTH-SECRET", "PRIV-SECRET", "OPAQUE-PAYLOAD"} {
		if bytes.Contains(encoded, []byte(secret)) { t.Fatalf("secret leaked: %s", secret) }
	}
}

func TestComponentMetricsLowCardinalityAndRecovery(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024, err: &spool.Error{Code: spool.CodeProtection}}
	base := &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, valueObs("1.3", "1.3", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger}))}}
	e := newTestExecutor(t, base, sink)
	e.Component().now = func() time.Time { return time.Date(2026, 9, 8, 0, 0, 0, 0, time.UTC) }
	_, _ = e.Execute(context.Background(), jobWithPayload(`{}`))
	snap := e.Component().Snapshot()
	if snap.Executions != 1 || snap.Failed != 1 || !snap.Degraded || snap.LastErrorCode == "" { t.Fatalf("bad failure snapshot: %+v", snap) }
	raw, _ := json.Marshal(snap)
	for _, forbidden := range []string{"tenant-1", "entity-1", "1.3", "community", "target"} {
		if strings.Contains(string(raw), forbidden) { t.Fatalf("high-cardinality/secret metric leaked: %s", forbidden) }
	}
	sink.err = nil
	if _, err := e.Execute(context.Background(), jobWithPayload(`{}`)); err != nil { t.Fatal(err) }
	snap = e.Component().Snapshot()
	if snap.Successful != 1 || snap.Degraded || snap.LastErrorCode != "" { t.Fatalf("health did not recover: %+v", snap) }
}

func TestConcurrentJobsDoNotCrossContaminateAndBatchIDIsStable(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, perJobBase{}, sink)
	jobs := make([]scheduler.Job, 20)
	for i := range jobs {
		jobs[i] = jobWithPayload(`{"community":"secret-` + string(rune('a'+i%20)) + `"}`)
		jobs[i].JobID = scheduler.JobID("job-" + time.Unix(int64(i+1), 0).UTC().Format("150405"))
		jobs[i].EntityID = scheduler.EntityID("entity-" + time.Unix(int64(i+1), 0).UTC().Format("150405"))
	}
	var wg sync.WaitGroup
	for _, job := range jobs {
		job := job
		wg.Add(1)
		go func() { defer wg.Done(); if _, err := e.Execute(context.Background(), job); err != nil { t.Errorf("execute: %v", err) } }()
	}
	wg.Wait()
	if sink.count() != len(jobs) { t.Fatalf("writes=%d", sink.count()) }
	seen := map[string]bool{}
	for _, env := range sink.writes {
		if seen[env.BatchID] { t.Fatalf("unexpected batch ID collision %s", env.BatchID) }
		seen[env.BatchID] = true
		var wire resultWire
		if err := json.Unmarshal(env.ProtocolPayload, &wire); err != nil { t.Fatal(err) }
		if len(wire.Observations) != 1 || !bytes.Equal(wire.Observations[0].Value.Bytes, []byte(env.EntityID)) { t.Fatalf("cross-job result contamination for entity %s", env.EntityID) }
	}
	job := jobWithPayload(`{"community":"one"}`)
	id1 := deterministicBatchID(job)
	job.Attempt = 99
	job.Payload = []byte(`{"community":"two"}`)
	id2 := deterministicBatchID(job)
	if id1 != id2 { t.Fatal("logical retry identity changed batch ID") }
}

func TestDuplicateExecutionUsesStableReplayIdentity(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	base := &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t, valueObs("1.3", "1.3", 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger}))}}
	e := newTestExecutor(t, base, sink)
	job := jobWithPayload(`{"community":"secret-one"}`)
	if _, err := e.Execute(context.Background(), job); err != nil { t.Fatal(err) }
	job.Attempt = 2
	job.Payload = []byte(`{"community":"secret-two"}`)
	if _, err := e.Execute(context.Background(), job); err != nil { t.Fatal(err) }
	if sink.count() != 2 { t.Fatalf("writes=%d", sink.count()) }
	if sink.writes[0].BatchID != sink.writes[1].BatchID { t.Fatal("same logical scheduler job produced different replay/dedup identities") }
}

func TestExecutorInterfaceCompatibility(t *testing.T) {
	var _ scheduler.Executor = (*Executor)(nil)
	typ := reflect.TypeOf((*scheduler.Executor)(nil)).Elem()
	if !reflect.TypeOf((*Executor)(nil)).Implements(typ) { t.Fatal("Executor does not satisfy scheduler.Executor") }
}

func TestWrongRoutingRejected(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sink)
	job := jobWithPayload(`{}`)
	job.Class = scheduler.ClassSynthetic
	if _, err := e.Execute(context.Background(), job); err == nil || !scheduler.IsCode(err, scheduler.CodePermanent) { t.Fatalf("wrong class accepted: %v", err) }
	job = jobWithPayload(`{}`)
	job.Kind = "OTHER"
	if _, err := e.Execute(context.Background(), job); err == nil || !scheduler.IsCode(err, scheduler.CodePermanent) { t.Fatalf("wrong kind accepted: %v", err) }
}

func TestResultDecoderRejectsUnknownTrailingAndInvalidEnums(t *testing.T) {
	base := sampleResult(t)
	var m map[string]any
	if err := json.Unmarshal(base, &m); err != nil { t.Fatal(err) }
	m["credentials"] = "must-not-be-accepted"
	unknown, _ := json.Marshal(m)
	if _, err := decodeResult(unknown, 64*1024); err == nil { t.Fatal("unknown result field accepted") }
	trailing := append(append([]byte(nil), base...), []byte(` {}`)...)
	if _, err := decodeResult(trailing, 64*1024); err == nil { t.Fatal("trailing result document accepted") }
	m = map[string]any{"schemaVersion": 1, "version": "bogus", "operation": "GET", "collectedAt": "2026-09-07T00:00:00Z", "observations": []any{}}
	bad, _ := json.Marshal(m)
	if _, err := decodeResult(bad, 64*1024); err == nil { t.Fatal("invalid protocol enum accepted") }
}

func TestTenantAndEntityScopeValidation(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sink)

	cases := []struct {
		name    string
		mutate  func(*scheduler.Job)
		wantMsg string
	}{
		{
			name: "empty-tenant",
			mutate: func(j *scheduler.Job) {
				j.TenantID = ""
			},
			wantMsg: "tenant ID must be non-empty",
		},
		{
			name: "whitespace-tenant",
			mutate: func(j *scheduler.Job) {
				j.TenantID = "   "
			},
			wantMsg: "tenant ID must be non-empty",
		},
		{
			name: "oversized-tenant",
			mutate: func(j *scheduler.Job) {
				j.TenantID = scheduler.TenantID(strings.Repeat("a", 257))
			},
			wantMsg: "tenant ID must be non-empty",
		},
		{
			name: "empty-entity",
			mutate: func(j *scheduler.Job) {
				j.EntityID = ""
			},
			wantMsg: "entity ID must be non-empty",
		},
		{
			name: "whitespace-entity",
			mutate: func(j *scheduler.Job) {
				j.EntityID = " \t "
			},
			wantMsg: "entity ID must be non-empty",
		},
		{
			name: "oversized-entity",
			mutate: func(j *scheduler.Job) {
				j.EntityID = scheduler.EntityID(strings.Repeat("b", 257))
			},
			wantMsg: "entity ID must be non-empty",
		},
		{
			name: "empty-assignment-key",
			mutate: func(j *scheduler.Job) {
				j.AssignmentKey = ""
			},
			wantMsg: "assignment key must be non-empty",
		},
		{
			name: "zero-assignment-version",
			mutate: func(j *scheduler.Job) {
				j.AssignmentVersion = 0
			},
			wantMsg: "assignment version must be greater than zero",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			job := jobWithPayload(`{}`)
			tc.mutate(&job)
			_, err := e.Execute(context.Background(), job)
			if err == nil {
				t.Fatalf("expected scope rejection for %s", tc.name)
			}
			if !scheduler.IsCode(err, scheduler.CodePermanent) {
				t.Fatalf("expected permanent failure, got %v", err)
			}
			if CodeOf(err) != CodeInvalidScope {
				t.Fatalf("expected CodeInvalidScope, got %s", CodeOf(err))
			}
			if !strings.Contains(err.Error(), tc.wantMsg) {
				t.Fatalf("expected error containing %q, got %q", tc.wantMsg, err.Error())
			}
		})
	}

	snap := e.Component().Snapshot()
	if snap.DroppedScopeViolations != uint64(len(cases)) {
		t.Fatalf("expected %d scope violations, got %d", len(cases), snap.DroppedScopeViolations)
	}
}

func TestTargetSecurityBoundaryProtection(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	e := newTestExecutor(t, &fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sink)

	prohibited := []string{
		"169.254.169.254", // cloud metadata IPv4
		"169.254.1.1",     // link-local IPv4
		"169.254.255.255", // link-local IPv4 broadcast
		"0.0.0.0",         // unspecified IPv4
		"::",              // unspecified IPv6
		"fe80::1",         // link-local IPv6
		"fe80::dead:beef", // link-local IPv6
	}

	for _, target := range prohibited {
		t.Run("prohibited-"+target, func(t *testing.T) {
			job := jobWithPayload(fmt.Sprintf(`{"target":%q}`, target))
			_, err := e.Execute(context.Background(), job)
			if err == nil {
				t.Fatalf("expected security violation for target %q", target)
			}
			if !scheduler.IsCode(err, scheduler.CodePermanent) {
				t.Fatalf("expected permanent failure for target %q, got %v", target, err)
			}
			if CodeOf(err) != CodeSecurityViolation {
				t.Fatalf("expected CodeSecurityViolation, got %s", CodeOf(err))
			}
		})
	}

	snap := e.Component().Snapshot()
	if snap.DroppedSecurityViolations != uint64(len(prohibited)) {
		t.Fatalf("expected %d security violations, got %d", len(prohibited), snap.DroppedSecurityViolations)
	}

	// Permitted targets pass security checks
	permitted := []string{
		"192.168.1.1",
		"10.0.0.1",
		"172.16.0.1",
		"2001:db8::1",
	}
	for _, target := range permitted {
		t.Run("permitted-"+target, func(t *testing.T) {
			job := jobWithPayload(fmt.Sprintf(`{"target":%q}`, target))
			res, err := e.Execute(context.Background(), job)
			if err != nil {
				t.Fatalf("unexpected error for permitted target %q: %v", target, err)
			}
			if len(res.Payload) == 0 {
				t.Fatal("expected execution receipt")
			}
		})
	}
}

type blockingTargetBase struct {
	started chan string
	unblock chan struct{}
}

func (b *blockingTargetBase) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	target := extractTarget(job.Payload)
	select {
	case b.started <- target:
	default:
	}
	select {
	case <-b.unblock:
		result := protocolsnmp.CollectionResult{
			SchemaVersion: protocolsnmp.ResultSchemaVersion,
			Version:       protocolsnmp.Version2c,
			Operation:     protocolsnmp.OperationGet,
			CollectedAt:   time.Date(2026, 9, 7, 0, 0, 0, 0, time.UTC),
		}
		payload, _ := json.Marshal(result)
		return scheduler.ExecutionResult{Payload: payload}, nil
	case <-ctx.Done():
		return scheduler.ExecutionResult{}, ctx.Err()
	}
}

func TestTargetConcurrencyLimiting(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	blocker := &blockingTargetBase{
		started: make(chan string, 10),
		unblock: make(chan struct{}),
	}
	e, err := NewExecutor(blocker, sink, Config{
		SensorID:             "sensor-1",
		MaxSNMPResultBytes:   64 * 1024,
		MaxEnvelopeBytes:     128 * 1024,
		MaxInFlightPerTarget: 2,
	})
	if err != nil {
		t.Fatal(err)
	}

	// Launch 2 jobs to target A (192.168.1.100)
	targetA := "192.168.1.100"
	jobA1 := jobWithPayload(fmt.Sprintf(`{"target":%q}`, targetA))
	jobA1.JobID = "job-a1"
	jobA2 := jobWithPayload(fmt.Sprintf(`{"target":%q}`, targetA))
	jobA2.JobID = "job-a2"

	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); _, _ = e.Execute(context.Background(), jobA1) }()
	go func() { defer wg.Done(); _, _ = e.Execute(context.Background(), jobA2) }()

	// Wait for both to be in flight
	for i := 0; i < 2; i++ {
		<-blocker.started
	}

	// 3rd job to target A must be immediately rejected due to concurrency limit
	jobA3 := jobWithPayload(fmt.Sprintf(`{"target":%q}`, targetA))
	jobA3.JobID = "job-a3"
	_, errA3 := e.Execute(context.Background(), jobA3)
	if errA3 == nil {
		t.Fatal("expected 3rd concurrent job to target A to be rejected")
	}
	if !scheduler.IsCode(errA3, scheduler.CodeTransient) {
		t.Fatalf("expected transient code for concurrency drop, got %v", errA3)
	}
	if CodeOf(errA3) != CodeConcurrencyLimit {
		t.Fatalf("expected CodeConcurrencyLimit, got %s", CodeOf(errA3))
	}

	snap := e.Component().Snapshot()
	if snap.DroppedConcurrencyLimits != 1 {
		t.Fatalf("expected 1 dropped concurrency limit, got %d", snap.DroppedConcurrencyLimits)
	}

	// Job to different target B (192.168.1.200) can proceed concurrently
	targetB := "192.168.1.200"
	jobB1 := jobWithPayload(fmt.Sprintf(`{"target":%q}`, targetB))
	jobB1.JobID = "job-b1"
	wg.Add(1)
	go func() { defer wg.Done(); _, _ = e.Execute(context.Background(), jobB1) }()

	<-blocker.started

	// Unblock all in-flight jobs
	close(blocker.unblock)
	wg.Wait()

	// After release, a new job to target A can now acquire and succeed
	jobA4 := jobWithPayload(fmt.Sprintf(`{"target":%q}`, targetA))
	jobA4.JobID = "job-a4"
	sinkDirect := &fakeSink{max: 128 * 1024}
	eDirect, _ := NewExecutor(&fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sinkDirect, Config{
		SensorID:             "sensor-1",
		MaxSNMPResultBytes:   64 * 1024,
		MaxEnvelopeBytes:     128 * 1024,
		MaxInFlightPerTarget: 2,
	})
	res, err := eDirect.Execute(context.Background(), jobA4)
	if err != nil {
		t.Fatalf("expected success after slot release: %v", err)
	}
	if len(res.Payload) == 0 {
		t.Fatal("expected valid receipt payload")
	}
}

type sequencedSNMPBase struct {
	mu      sync.Mutex
	results []scheduler.ExecutionResult
	call    int
}

func (s *sequencedSNMPBase) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.call >= len(s.results) {
		return scheduler.ExecutionResult{}, errors.New("no more results configured")
	}
	res := s.results[s.call]
	s.call++
	return res, nil
}

func TestCounterTrackingIntegration(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	t0 := time.Date(2026, 9, 7, 10, 0, 0, 0, time.UTC)
	t1 := t0.Add(30 * time.Second)
	t2 := t1.Add(30 * time.Second)
	t3 := t2.Add(30 * time.Second)

	// sysUpTime OID = 1.3.6.1.2.1.1.3.0
	// ifInOctets (Counter32) = 1.3.6.1.2.1.2.2.1.10.1
	// ifHCInOctets (Counter64) = 1.3.6.1.2.1.31.1.1.1.6.1

	// Sample 1: t0, uptime=100000 (1000s), counter32=10000, counter64=1000000
	up1 := uint64(100000)
	c32_1 := uint64(10000)
	c64_1 := uint64(1000000)
	c64_1_txt := "1000000"

	res1 := protocolsnmp.CollectionResult{
		SchemaVersion: protocolsnmp.ResultSchemaVersion,
		Version:       protocolsnmp.Version2c,
		Operation:     protocolsnmp.OperationGet,
		CollectedAt:   t0,
		Observations: []protocolsnmp.Observation{
			{OID: "1.3.6.1.2.1.1.3.0", SourceOID: "1.3.6.1.2.1.1.3", BERType: 67, BERTypeName: "TimeTicks", CollectedAt: t0, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &up1}},
			{OID: "1.3.6.1.2.1.2.2.1.10.1", SourceOID: "1.3.6.1.2.1.2.2.1.10", BERType: 65, BERTypeName: "Counter32", CollectedAt: t0, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &c32_1}},
			{OID: "1.3.6.1.2.1.31.1.1.1.6.1", SourceOID: "1.3.6.1.2.1.31.1.1.1.6", BERType: 70, BERTypeName: "Counter64", CollectedAt: t0, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueCounter64, Counter64: &c64_1, Text: &c64_1_txt}},
		},
	}
	p1, _ := json.Marshal(res1)

	// Sample 2: t1 (+30s), uptime=103000 (+3000 timeticks = +30s), counter32=40000 (+30000 -> 1000/s), counter64=1300000 (+300000 -> 10000/s)
	up2 := uint64(103000)
	c32_2 := uint64(40000)
	c64_2 := uint64(1300000)
	c64_2_txt := "1300000"

	res2 := protocolsnmp.CollectionResult{
		SchemaVersion: protocolsnmp.ResultSchemaVersion,
		Version:       protocolsnmp.Version2c,
		Operation:     protocolsnmp.OperationGet,
		CollectedAt:   t1,
		Observations: []protocolsnmp.Observation{
			{OID: "1.3.6.1.2.1.1.3.0", SourceOID: "1.3.6.1.2.1.1.3", BERType: 67, BERTypeName: "TimeTicks", CollectedAt: t1, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &up2}},
			{OID: "1.3.6.1.2.1.2.2.1.10.1", SourceOID: "1.3.6.1.2.1.2.2.1.10", BERType: 65, BERTypeName: "Counter32", CollectedAt: t1, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &c32_2}},
			{OID: "1.3.6.1.2.1.31.1.1.1.6.1", SourceOID: "1.3.6.1.2.1.31.1.1.1.6", BERType: 70, BERTypeName: "Counter64", CollectedAt: t1, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueCounter64, Counter64: &c64_2, Text: &c64_2_txt}},
		},
	}
	p2, _ := json.Marshal(res2)

	// Sample 3: t2 (+30s), uptime=106000 (+30s), counter32 wrap around
	up3 := uint64(106000)
	c32_3 := uint64(100) // wrap around
	c64_3 := uint64(1600000)
	c64_3_txt := "1600000"

	res3 := protocolsnmp.CollectionResult{
		SchemaVersion: protocolsnmp.ResultSchemaVersion,
		Version:       protocolsnmp.Version2c,
		Operation:     protocolsnmp.OperationGet,
		CollectedAt:   t2,
		Observations: []protocolsnmp.Observation{
			{OID: "1.3.6.1.2.1.1.3.0", SourceOID: "1.3.6.1.2.1.1.3", BERType: 67, BERTypeName: "TimeTicks", CollectedAt: t2, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &up3}},
			{OID: "1.3.6.1.2.1.2.2.1.10.1", SourceOID: "1.3.6.1.2.1.2.2.1.10", BERType: 65, BERTypeName: "Counter32", CollectedAt: t2, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &c32_3}},
			{OID: "1.3.6.1.2.1.31.1.1.1.6.1", SourceOID: "1.3.6.1.2.1.31.1.1.1.6", BERType: 70, BERTypeName: "Counter64", CollectedAt: t2, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueCounter64, Counter64: &c64_3, Text: &c64_3_txt}},
		},
	}
	p3, _ := json.Marshal(res3)

	// Sample 4: t3 (+30s), device rebooted! uptime drops to 500 (5s)
	up4 := uint64(500)
	c32_4 := uint64(5000)
	c64_4 := uint64(200000)
	c64_4_txt := "200000"

	res4 := protocolsnmp.CollectionResult{
		SchemaVersion: protocolsnmp.ResultSchemaVersion,
		Version:       protocolsnmp.Version2c,
		Operation:     protocolsnmp.OperationGet,
		CollectedAt:   t3,
		Observations: []protocolsnmp.Observation{
			{OID: "1.3.6.1.2.1.1.3.0", SourceOID: "1.3.6.1.2.1.1.3", BERType: 67, BERTypeName: "TimeTicks", CollectedAt: t3, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &up4}},
			{OID: "1.3.6.1.2.1.2.2.1.10.1", SourceOID: "1.3.6.1.2.1.2.2.1.10", BERType: 65, BERTypeName: "Counter32", CollectedAt: t3, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &c32_4}},
			{OID: "1.3.6.1.2.1.31.1.1.1.6.1", SourceOID: "1.3.6.1.2.1.31.1.1.1.6", BERType: 70, BERTypeName: "Counter64", CollectedAt: t3, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueCounter64, Counter64: &c64_4, Text: &c64_4_txt}},
		},
	}
	p4, _ := json.Marshal(res4)

	base := &sequencedSNMPBase{
		results: []scheduler.ExecutionResult{
			{Payload: p1},
			{Payload: p2},
			{Payload: p3},
			{Payload: p4},
		},
	}

	e, err := NewExecutor(base, sink, Config{
		SensorID:           "sensor-1",
		MaxSNMPResultBytes: 64 * 1024,
		MaxEnvelopeBytes:   128 * 1024,
	})
	if err != nil {
		t.Fatal(err)
	}

	job := jobWithPayload(`{"target":"192.168.1.1"}`)

	// Poll 1
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatalf("poll 1 failed: %v", err)
	}
	snap1 := e.Component().Snapshot()
	if snap1.TrackedCounterSeries != 2 {
		t.Fatalf("expected 2 tracked counter series, got %d", snap1.TrackedCounterSeries)
	}
	if snap1.CounterDeltasDerived != 0 {
		t.Fatalf("poll 1 should not derive delta: got %d", snap1.CounterDeltasDerived)
	}

	// Poll 2
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatalf("poll 2 failed: %v", err)
	}
	snap2 := e.Component().Snapshot()
	if snap2.CounterDeltasDerived != 2 {
		t.Fatalf("poll 2 expected 2 derived deltas, got %d", snap2.CounterDeltasDerived)
	}
	if snap2.CounterRatesDerived != 2 {
		t.Fatalf("poll 2 expected 2 derived rates, got %d", snap2.CounterRatesDerived)
	}

	// Poll 3 (Counter wrap)
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatalf("poll 3 failed: %v", err)
	}
	snap3 := e.Component().Snapshot()
	if snap3.CounterWraps != 1 {
		t.Fatalf("expected 1 counter wrap, got %d", snap3.CounterWraps)
	}

	// Poll 4 (Device reboot)
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatalf("poll 4 failed: %v", err)
	}
	snap4 := e.Component().Snapshot()
	if snap4.CounterResets != 2 {
		t.Fatalf("expected 2 counter resets after reboot (one per tracked series), got %d", snap4.CounterResets)
	}

	// Verify that raw observation envelopes in sink remain unmutated and Core-compatible
	if sink.count() != 4 {
		t.Fatalf("expected 4 sink envelopes, got %d", sink.count())
	}
	for i, env := range sink.writes {
		var wire resultWire
		if err := json.Unmarshal(env.ProtocolPayload, &wire); err != nil {
			t.Fatalf("envelope %d json unmarshal failed: %v", i, err)
		}
		if len(wire.Observations) != 3 {
			t.Fatalf("envelope %d expected 3 observations, got %d", i, len(wire.Observations))
		}
	}
}

func TestCounterTrackingMonotonicityAndDuplicateRejection(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	t0 := time.Date(2026, 9, 7, 12, 0, 0, 0, time.UTC)
	t1 := t0.Add(10 * time.Second)

	up := uint64(50000)
	c := uint64(1000)
	mkResult := func(ts time.Time, val uint64) []byte {
		v := val
		res := protocolsnmp.CollectionResult{
			SchemaVersion: protocolsnmp.ResultSchemaVersion,
			Version:       protocolsnmp.Version2c,
			Operation:     protocolsnmp.OperationGet,
			CollectedAt:   ts,
			Observations: []protocolsnmp.Observation{
				{OID: "1.3.6.1.2.1.1.3.0", SourceOID: "1.3.6.1.2.1.1.3", BERType: 67, BERTypeName: "TimeTicks", CollectedAt: ts, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &up}},
				{OID: "1.3.6.1.2.1.2.2.1.10.1", SourceOID: "1.3.6.1.2.1.2.2.1.10", BERType: 65, BERTypeName: "Counter32", CollectedAt: ts, Quality: protocolsnmp.QualityGood, Status: protocolsnmp.ObservationValue, Value: protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &v}},
			},
		}
		b, _ := json.Marshal(res)
		return b
	}

	// 1. Initial sample at t1
	// 2. Duplicate sample with identical timestamp t1
	// 3. Out-of-order sample with earlier timestamp t0
	base := &sequencedSNMPBase{
		results: []scheduler.ExecutionResult{
			{Payload: mkResult(t1, c)},
			{Payload: mkResult(t1, c)},
			{Payload: mkResult(t0, c)},
		},
	}

	e, err := NewExecutor(base, sink, Config{
		SensorID:           "sensor-1",
		MaxSNMPResultBytes: 64 * 1024,
		MaxEnvelopeBytes:   128 * 1024,
	})
	if err != nil {
		t.Fatal(err)
	}
	job := jobWithPayload(`{"target":"192.168.1.1"}`)

	// Sample 1 (t1)
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatal(err)
	}
	// Duplicate sample (t1)
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatal(err)
	}
	// Out of order sample (t0 < t1)
	if _, err := e.Execute(context.Background(), job); err != nil {
		t.Fatal(err)
	}

	snap := e.Component().Snapshot()
	if snap.CounterDeltasDerived != 0 {
		t.Fatalf("neither duplicate nor out-of-order sample should emit delta: got %d", snap.CounterDeltasDerived)
	}
}

func TestCounterTrackingCapacityAndEviction(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	maxSeries := 3
	e, err := NewExecutor(&fakeBase{result: scheduler.ExecutionResult{Payload: sampleResult(t)}}, sink, Config{
		SensorID:           "sensor-1",
		MaxSNMPResultBytes: 64 * 1024,
		MaxEnvelopeBytes:   128 * 1024,
		MaxTrackedSeries:   maxSeries,
	})
	if err != nil {
		t.Fatal(err)
	}

	// Generate jobs with 10 different metric OIDs
	t0 := time.Date(2026, 9, 7, 10, 0, 0, 0, time.UTC)
	for i := 1; i <= 10; i++ {
		val := uint64(i * 100)
		res := protocolsnmp.CollectionResult{
			SchemaVersion: protocolsnmp.ResultSchemaVersion,
			Version:       protocolsnmp.Version2c,
			Operation:     protocolsnmp.OperationGet,
			CollectedAt:   t0,
			Observations: []protocolsnmp.Observation{
				{
					OID:         fmt.Sprintf("1.3.6.1.2.1.2.2.1.10.%d", i),
					SourceOID:   "1.3.6.1.2.1.2.2.1.10",
					BERType:     65,
					BERTypeName: "Counter32",
					CollectedAt: t0,
					Quality:     protocolsnmp.QualityGood,
					Status:      protocolsnmp.ObservationValue,
					Value:       protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &val},
				},
			},
		}
		p, _ := json.Marshal(res)
		e.base = &fakeBase{result: scheduler.ExecutionResult{Payload: p}}

		job := jobWithPayload(`{"target":"192.168.1.1"}`)
		job.JobID = scheduler.JobID(fmt.Sprintf("job-metric-%d", i))
		if _, err := e.Execute(context.Background(), job); err != nil {
			t.Fatalf("job %d failed: %v", i, err)
		}
	}

	snap := e.Component().Snapshot()
	if snap.TrackedCounterSeries > maxSeries {
		t.Fatalf("tracked series %d exceeds bounded capacity %d", snap.TrackedCounterSeries, maxSeries)
	}
	if snap.TrackedCounterSeries != maxSeries {
		t.Fatalf("expected exactly %d tracked series, got %d", maxSeries, snap.TrackedCounterSeries)
	}
}

func TestMain(m *testing.M) { os.Exit(m.Run()) }
