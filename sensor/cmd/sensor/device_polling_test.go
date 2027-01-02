package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

type fakeDevicePollRuntime struct {
	mu        sync.Mutex
	jobs      []scheduler.Job
	retired   []scheduler.AssignmentKey
	forgotten []scheduler.AssignmentKey
}

func (f *fakeDevicePollRuntime) Submit(job scheduler.Job) (scheduler.Submission, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.jobs = append(f.jobs, job)
	return scheduler.Submission{}, nil
}

func (f *fakeDevicePollRuntime) RetireAssignment(key scheduler.AssignmentKey, _ uint64) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.retired = append(f.retired, key)
	return nil
}

func (f *fakeDevicePollRuntime) ForgetAssignmentFence(key scheduler.AssignmentKey, _ uint64) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.forgotten = append(f.forgotten, key)
	return nil
}

func discardTestLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

func TestDevicePollerSNMPCredentialsRedactedAndLifecycleFailClosed(t *testing.T) {
	t.Parallel()

	tenantID := "018f0e0a-0000-7000-8000-0000000000a1"
	entityID := "018f0e0a-0000-7000-8000-0000000000e1"
	endpointID := "018f0e0a-0000-7000-8000-0000000000f1"
	grantID := "018f0e0a-0000-7000-8000-000000000091"

	now := time.Now().UTC()
	creds := &coreclient.PollSNMPCredentials{
		Version:       "v3",
		Username:      "noc-mon",
		SecurityLevel: "authPriv",
		AuthProtocol:  "SHA256",
		AuthPassword:  protocolsnmp.Secret("super-secret-auth-pw"),
		PrivProtocol:  "AES128",
		PrivPassword:  protocolsnmp.Secret("super-secret-priv-pw"),
	}
	if formatted := fmt.Sprintf("%+v", creds); strings.Contains(formatted, "super-secret") {
		t.Fatalf("credential formatting leaked secret: %s", formatted)
	}

	rt := &fakeDevicePollRuntime{}
	var current *coreclient.PollAssignments
	var fetchErr error

	poller := &devicePoller{
		sensorID:     "sensor-net-1",
		capabilities: []sensorruntime.Capability{sensorruntime.CapabilitySNMP},
		maxPayload:   64 * 1024,
		fetch: func(context.Context) (*coreclient.PollAssignments, error) {
			return current, fetchErr
		},
		submit:      rt,
		retire:      rt,
		logger:      discardTestLogger(),
		assignments: make(map[scheduler.AssignmentKey]*devicePollState),
	}

	current = &coreclient.PollAssignments{
		SchemaVersion: 1,
		TenantID:      tenantID,
		SensorID:      "sensor-net-1",
		Assignments: []coreclient.PollAssignment{
			{
				GrantID:           grantID,
				SensorID:          "sensor-net-1",
				EntityID:          entityID,
				EndpointID:        endpointID,
				Protocol:          "SNMP",
				AddressType:       "IPV4",
				Address:           "192.0.2.20",
				Port:              1161,
				AssignmentVersion: 1,
				IntervalSeconds:   45,
				OIDs:              append([]string(nil), labPollOIDs...),
				WindowStart:       now.Add(-time.Minute),
				WindowEnd:         now.Add(time.Hour),
				SNMPCredentials:   creds,
			},
		},
	}

	poller.tick(context.Background(), now)
	if len(rt.jobs) != 1 {
		t.Fatalf("expected 1 submitted job, got %d", len(rt.jobs))
	}
	req, err := protocolsnmp.DecodeSchedulerPayload(rt.jobs[0].Payload, 64*1024)
	if err != nil {
		t.Fatalf("decode payload: %v", err)
	}
	if req.Port != 1161 || req.Version != protocolsnmp.Version3 || req.Credentials.V3 == nil {
		t.Fatalf("unexpected decoded SNMP request: %+v", req)
	}
	if req.Credentials.V3.AuthProtocol != protocolsnmp.AuthSHA256 || req.Credentials.V3.PrivacyProtocol != protocolsnmp.PrivacyAES {
		t.Fatalf("unexpected SNMPv3 algorithm mapping: %+v", req.Credentials.V3)
	}

	// Custom 45s interval: ticking at +20s does not submit yet; ticking at +45s submits again.
	poller.tick(context.Background(), now.Add(20*time.Second))
	if len(rt.jobs) != 1 {
		t.Fatalf("expected 1 job before interval elapsed, got %d", len(rt.jobs))
	}
	poller.tick(context.Background(), now.Add(45*time.Second))
	if len(rt.jobs) != 2 {
		t.Fatalf("expected 2 jobs after 45s interval, got %d", len(rt.jobs))
	}

	// Core refresh failure must fail closed and retire active assignments.
	fetchErr = errors.New("core unavailable")
	poller.tick(context.Background(), now.Add(60*time.Second))
	if len(poller.assignments) != 0 || len(rt.retired) != 1 {
		t.Fatalf("expected active assignment retired on Core error: active=%d retired=%d",
			len(poller.assignments), len(rt.retired))
	}
}

func TestDevicePollerRejectsLoopbackTarget(t *testing.T) {
	t.Parallel()

	now := time.Now().UTC()
	err := validateDevicePollAssignment(
		func(proto string) bool { return proto == "SNMP" },
		coreclient.PollAssignment{
			GrantID:           "018f0e0a-0000-7000-8000-000000000091",
			SensorID:          "sensor-net-1",
			EntityID:          "018f0e0a-0000-7000-8000-0000000000e1",
			EndpointID:        "018f0e0a-0000-7000-8000-0000000000f1",
			Protocol:          "SNMP",
			AddressType:       "IPV4",
			Address:           "127.0.0.1",
			Port:              161,
			AssignmentVersion: 1,
			IntervalSeconds:   30,
			OIDs:              append([]string(nil), labPollOIDs...),
			WindowStart:       now.Add(-time.Minute),
			WindowEnd:         now.Add(time.Hour),
			SNMPCredentials: &coreclient.PollSNMPCredentials{
				Version:   "v2c",
				Community: "public",
			},
		},
	)
	if err == nil {
		t.Fatal("expected loopback target to be rejected")
	}
}

func TestDevicePollerSNMPv1AndCompanionICMP(t *testing.T) {
	t.Parallel()

	tenantID := "018f0e0a-0000-7000-8000-0000000000a1"
	entityID := "018f0e0a-0000-7000-8000-0000000000e2"
	endpointID := "018f0e0a-0000-7000-8000-0000000000f2"
	snmpGrantID := "018f0e0a-0000-7000-8000-000000000092"
	icmpGrantID := "018f0e0a-0000-7000-8000-000000000093"

	now := time.Now().UTC()
	if err := validateDevicePollAssignment(
		func(proto string) bool { return proto == "ICMP" },
		coreclient.PollAssignment{
			GrantID:           icmpGrantID,
			SensorID:          "sensor-net-1",
			EntityID:          entityID,
			EndpointID:        endpointID,
			Protocol:          "ICMP",
			AddressType:       "FQDN",
			Address:           "sim-router.lab",
			AssignmentVersion: 1,
			IntervalSeconds:   30,
			WindowStart:       now.Add(-time.Minute),
			WindowEnd:         now.Add(time.Hour),
		},
	); err != nil {
		t.Fatalf("expected valid FQDN ICMP companion assignment, got: %v", err)
	}

	if _, _, err := mapSNMPCredentials(&coreclient.PollSNMPCredentials{Version: "v1", Community: ""}); err == nil {
		t.Fatal("expected empty SNMPv1 community to be rejected")
	}

	rt := &fakeDevicePollRuntime{}
	snmpAssignment := coreclient.PollAssignment{
		GrantID:           snmpGrantID,
		SensorID:          "sensor-net-1",
		EntityID:          entityID,
		EndpointID:        endpointID,
		Protocol:          "SNMP",
		AddressType:       "IPV4",
		Address:           "192.0.2.21",
		Port:              1161,
		AssignmentVersion: 1,
		IntervalSeconds:   30,
		OIDs:              append([]string(nil), labPollOIDs...),
		WindowStart:       now.Add(-time.Minute),
		WindowEnd:         now.Add(time.Hour),
		SNMPCredentials: &coreclient.PollSNMPCredentials{
			Version:   "v1",
			Community: protocolsnmp.Secret("v1-community"),
		},
	}
	icmpAssignment := coreclient.PollAssignment{
		GrantID:           icmpGrantID,
		SensorID:          "sensor-net-1",
		EntityID:          entityID,
		EndpointID:        endpointID,
		Protocol:          "ICMP",
		AddressType:       "IPV4",
		Address:           "192.0.2.21",
		AssignmentVersion: 2,
		IntervalSeconds:   30,
		WindowStart:       now.Add(-time.Minute),
		WindowEnd:         now.Add(time.Hour),
	}

	current := &coreclient.PollAssignments{
		SchemaVersion: 1,
		TenantID:      tenantID,
		SensorID:      "sensor-net-1",
		Assignments:   []coreclient.PollAssignment{snmpAssignment, icmpAssignment},
	}

	poller := &devicePoller{
		sensorID:     "sensor-net-1",
		capabilities: []sensorruntime.Capability{sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP},
		maxPayload:   64 * 1024,
		fetch: func(context.Context) (*coreclient.PollAssignments, error) {
			return current, nil
		},
		submit:      rt,
		retire:      rt,
		logger:      discardTestLogger(),
		assignments: make(map[scheduler.AssignmentKey]*devicePollState),
	}

	poller.tick(context.Background(), now)
	if len(rt.jobs) != 2 {
		t.Fatalf("expected 2 jobs (SNMPv1 + ICMP), got %d", len(rt.jobs))
	}
	var sawSNMP, sawICMP bool
	for _, job := range rt.jobs {
		switch job.Kind {
		case protocolsnmp.SchedulerJobKind:
			req, err := protocolsnmp.DecodeSchedulerPayload(job.Payload, 64*1024)
			if err != nil {
				t.Fatalf("decode SNMPv1 payload: %v", err)
			}
			if req.Version != protocolsnmp.Version1 || req.Credentials.Community == nil || req.Credentials.Community.Community != "v1-community" {
				t.Fatalf("unexpected SNMPv1 request: %+v", req)
			}
			if !slices.Equal(req.OIDs, labV1InterfaceOIDs) {
				t.Fatalf("expected SNMPv1 32-bit IF-MIB OIDs %v, got %v", labV1InterfaceOIDs, req.OIDs)
			}
			sawSNMP = true
		case protocolicmp.JobKind:
			var icmpReq labICMPPayload
			if err := json.Unmarshal(job.Payload, &icmpReq); err != nil {
				t.Fatalf("decode ICMP payload: %v", err)
			}
			if icmpReq.Target != "192.0.2.21" || icmpReq.IPVersion != 4 {
				t.Fatalf("unexpected ICMP request: %+v", icmpReq)
			}
			sawICMP = true
		}
	}
	if !sawSNMP || !sawICMP {
		t.Fatalf("expected both SNMP and ICMP jobs, got snmp=%v icmp=%v", sawSNMP, sawICMP)
	}

	// Disabling companion ICMP retires only the ICMP key while SNMPv1 continues polling.
	current = &coreclient.PollAssignments{
		SchemaVersion: 1,
		TenantID:      tenantID,
		SensorID:      "sensor-net-1",
		Assignments:   []coreclient.PollAssignment{snmpAssignment},
	}
	poller.tick(context.Background(), now.Add(devicePollRefresh+time.Second))
	if len(rt.retired) != 1 || rt.retired[0] != scheduler.AssignmentKey("device-poll:icmp:"+entityID) {
		t.Fatalf("expected only ICMP key retired, got %+v", rt.retired)
	}
	poller.tick(context.Background(), now.Add(30*time.Second))
	if len(rt.jobs) != 3 {
		t.Fatalf("expected continued SNMPv1 poll submission after ICMP disable, got %d jobs", len(rt.jobs))
	}
}
