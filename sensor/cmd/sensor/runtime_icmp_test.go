package main

import (
	"context"
	"encoding/json"
	"log/slog"
	"platform/sensor/internal/coreclient"
	icmpintegration "platform/sensor/internal/integration/icmp"
	"platform/sensor/internal/observation"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
	"time"
)

func TestBootstrapUnsupportedCapabilityFailClosed(t *testing.T) {
	b, _, _ := bootstrapFixture(t, sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP, sensorruntime.CapabilitySSH)
	err := b.Runtime.Start(context.Background())
	if err == nil || !strings.Contains(err.Error(), "SENSOR_RUNTIME_CAPABILITY_UNIMPLEMENTED") || !strings.Contains(err.Error(), "SSH") || b.Runtime.Snapshot().State != sensorruntime.StateFailed {
		t.Fatalf("err=%v", err)
	}
	if len(b.Runtime.Snapshot().EnabledCapabilities) != 3 {
		t.Fatal("capability silently removed")
	}
}

func TestICMPBootstrapLiveLoopbackToDurableSpool(t *testing.T) {
	for _, caps := range [][]sensorruntime.Capability{{sensorruntime.CapabilityICMP}, {sensorruntime.CapabilitySNMP, sensorruntime.CapabilityICMP}} {
		t.Run(strings.Join(capStrings(caps), "+"), func(t *testing.T) {
			b, disk, dir := bootstrapFixture(t, caps...)
			// Local ping-socket fixture uses loopback; production bootstrap keeps it denied.
			b.ICMP.SetAllowLoopbackTargets(true)
			if err := b.Runtime.Start(context.Background()); err != nil {
				t.Fatal(err)
			}
			job := bootstrapJob([]byte(`{"schemaVersion":1,"target":"127.0.0.1","ipVersion":4,"samples":3,"timeoutMillis":100,"intervalMillis":0,"payloadBytes":16,"executionTimeoutMillis":500}`))
			job.Kind = protocolicmp.JobKind
			if _, err := b.Runtime.Submit(job); err != nil {
				t.Fatal(err)
			}
			waitBootstrapJob(t, b, false)
			if s := b.ICMP.Snapshot(); s.Successful != 1 || s.Executions != 1 || s.Failed != 0 {
				t.Fatalf("ICMP=%+v", s)
			}
			ctx, cancel := context.WithTimeout(context.Background(), time.Second)
			defer cancel()
			if err := b.Runtime.Shutdown(ctx); err != nil {
				t.Fatal(err)
			}
			if err := disk.Close(); err != nil {
				t.Fatal(err)
			}
			reopened, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
			if err != nil {
				t.Fatal(err)
			}
			defer reopened.Close()
			batch, err := reopened.ReadBatch(10, 1<<20)
			if err != nil {
				t.Fatal(err)
			}
			if len(batch.Records) != 1 {
				t.Fatalf("records=%d", len(batch.Records))
			}
			env, err := observation.DecodeBounded(batch.Records[0].Payload, 1<<20)
			if err != nil {
				t.Fatal(err)
			}
			if env.RecordType != icmpintegration.RecordType || env.Protocol != "ICMP" || env.ProtocolVersion != "4" || env.SensorID != "sensor-001" || env.TenantID != "tenant-bootstrap" || env.EntityID != "entity-bootstrap" || env.Job.JobID != string(job.JobID) || env.Job.AssignmentVersion != 1 || env.Quality != "GOOD" || env.Status != "COLLECTED" {
				t.Fatalf("env=%+v", env)
			}
			var evidence icmpintegration.Evidence
			if err := json.Unmarshal(env.ProtocolPayload, &evidence); err != nil {
				t.Fatal(err)
			}
			if evidence.Received != 3 || evidence.PacketLossPct == nil || *evidence.PacketLossPct != 0 || evidence.AvgRTTMicros == nil || *evidence.AvgRTTMicros <= 0 || evidence.Source != "SENSOR_PING_SOCKET" || evidence.StartedAt.IsZero() || evidence.CompletedAt.Before(evidence.StartedAt) {
				t.Fatalf("evidence=%+v", evidence)
			}
			t.Logf("live IPv4 ping socket: received=%d loss=%g RTT=%d us; durable sequence=%d", evidence.Received, *evidence.PacketLossPct, *evidence.AvgRTTMicros, batch.Records[0].Sequence)
		})
	}
}
func capStrings(caps []sensorruntime.Capability) []string {
	out := make([]string, len(caps))
	for i, c := range caps {
		out[i] = string(c)
	}
	return out
}

func TestLabPollerICMPUnreachableTargetWritesUnknownEvidenceToSpool(t *testing.T) {
	b, disk, dir := bootstrapFixture(t, sensorruntime.CapabilityICMP)
	if err := b.Runtime.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	poller := &labPoller{
		sensorID:     "sensor-001",
		capabilities: []sensorruntime.Capability{sensorruntime.CapabilityICMP},
		maxPayload:   1 << 20,
		fetch: func(context.Context) (*coreclient.PollAssignments, error) {
			return &coreclient.PollAssignments{
				SchemaVersion: 1,
				TenantID:      "018f0e0a-0000-7000-8000-000000000001",
				SensorID:      "sensor-001",
				Assignments: []coreclient.PollAssignment{
					{
						GrantID: "018f0e0a-0000-7000-8000-000000000901", SensorID: "sensor-001",
						EntityID:   "018f0e0a-0000-7000-8000-000000000902",
						EndpointID: "018f0e0a-0000-7000-8000-000000000903",
						Protocol:   "ICMP", AddressType: "IPV4", Address: "192.0.2.1", Port: 0,
						AssignmentVersion: 1, IntervalSeconds: 30,
						WindowStart: now.Add(-time.Minute), WindowEnd: now.Add(15 * time.Second),
					},
				},
			}, nil
		},
		submit:      b.Runtime,
		retire:      b.Scheduler,
		logger:      slog.Default(),
		assignments: make(map[scheduler.AssignmentKey]*labPollState),
	}
	poller.tick(context.Background(), now)
	deadline := time.Now().Add(10 * time.Second)
	for {
		snap := b.Runtime.Snapshot().Scheduler
		if snap.TrackedJobs == 0 && snap.Completed == 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("unreachable ICMP job did not complete: %+v", b.Scheduler.Snapshot())
		}
		time.Sleep(10 * time.Millisecond)
	}
	if s := b.ICMP.Snapshot(); s.Executions != 1 || s.Successful != 1 || s.Failed != 0 {
		t.Fatalf("ICMP=%+v", s)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := b.Runtime.Shutdown(ctx); err != nil {
		t.Fatal(err)
	}
	if err := disk.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	batch, err := reopened.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 {
		t.Fatalf("records=%d", len(batch.Records))
	}
	env, err := observation.DecodeBounded(batch.Records[0].Payload, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if env.RecordType != icmpintegration.RecordType || env.Protocol != "ICMP" || env.ProtocolVersion != "4" {
		t.Fatalf("env=%+v", env)
	}
	var evidence icmpintegration.Evidence
	if err := json.Unmarshal(env.ProtocolPayload, &evidence); err != nil {
		t.Fatal(err)
	}
	if evidence.Target != "192.0.2.1" || evidence.Received != 0 || evidence.RequestedSamples != 3 || evidence.MinRTTMicros != nil || evidence.AvgRTTMicros != nil || evidence.MaxRTTMicros != nil {
		t.Fatalf("unreachable target fabricated metrics: %+v", evidence)
	}
	switch {
	case env.Status == "PARTIAL" && env.Quality == "UNKNOWN":
		if evidence.PacketLossPct != nil {
			t.Fatalf("expected omitted packetLossPct for ENETUNREACH/EHOSTUNREACH, got %v", *evidence.PacketLossPct)
		}
	case env.Status == "COLLECTED_WITH_LOSS" && env.Quality == "PARTIAL":
		if evidence.PacketLossPct == nil || *evidence.PacketLossPct != 100 {
			t.Fatalf("expected 100%% packet loss on timeout, got %+v", evidence)
		}
	default:
		t.Fatalf("unexpected unreachable status/quality: status=%s quality=%s evidence=%+v", env.Status, env.Quality, evidence)
	}
	if len(evidence.Samples) != 3 {
		t.Fatalf("samples=%d", len(evidence.Samples))
	}
	for _, sample := range evidence.Samples {
		if sample.Success || (sample.ErrorCode != protocolicmp.CodeUnreachable && sample.ErrorCode != protocolicmp.CodeTimeout) {
			t.Fatalf("unexpected sample for unreachable target: %+v", sample)
		}
	}
}
