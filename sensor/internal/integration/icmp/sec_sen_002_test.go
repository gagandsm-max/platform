package icmpintegration

import (
	"context"
	"log/slog"
	"strings"
	"testing"

	"platform/sensor/internal/observation"
	"platform/sensor/internal/spool"
)

// SEC-SEN-002: ICMP destination policy rejects loopback/link-local/unspecified
// unless loopback is explicitly authorized; RFC1918 remains permitted.
func TestSEC_SEN_002_ICMPDestinationPolicy(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 8192, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	sink, err := observation.NewDiskSink(disk, 8192)
	if err != nil {
		t.Fatal(err)
	}

	base := fixtureExecutor{result: fixtureResult()}
	prod, err := NewExecutor(base, sink, Config{
		SensorID: "sensor", MaxResultBytes: 4096, MaxEnvelopeBytes: 8192, MaxSamples: 8,
		AllowLoopbackTargets: false,
	})
	if err != nil {
		t.Fatal(err)
	}

	for _, target := range []string{"127.0.0.1", "::1", "0.0.0.0", "::", "169.254.169.254", "fe80::1"} {
		job := fixtureJob()
		if strings.Contains(target, ":") {
			job.Payload = []byte(`{"schemaVersion":1,"target":"` + target + `","ipVersion":6}`)
		} else {
			job.Payload = []byte(`{"schemaVersion":1,"target":"` + target + `","ipVersion":4}`)
		}
		_, err := prod.Execute(context.Background(), job)
		if err == nil || !strings.Contains(err.Error(), "ICMP_INTEGRATION_SECURITY_VIOLATION") {
			t.Fatalf("target %q: want security violation got %v", target, err)
		}
	}

	job := fixtureJob()
	job.Payload = []byte(`{"schemaVersion":1,"target":"192.168.1.1","ipVersion":4}`)
	// Fixture base ignores payload target; policy must allow the request through.
	if _, err := prod.Execute(context.Background(), job); err != nil {
		t.Fatalf("RFC1918 target rejected: %v", err)
	}

	auth, err := NewExecutor(base, sink, Config{
		SensorID: "sensor", MaxResultBytes: 4096, MaxEnvelopeBytes: 8192, MaxSamples: 8,
		AllowLoopbackTargets: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := auth.Execute(context.Background(), fixtureJob()); err != nil {
		t.Fatalf("authorized loopback rejected: %v", err)
	}
	link := fixtureJob()
	link.Payload = []byte(`{"schemaVersion":1,"target":"169.254.1.1","ipVersion":4}`)
	if _, err := auth.Execute(context.Background(), link); err == nil || !strings.Contains(err.Error(), "ICMP_INTEGRATION_SECURITY_VIOLATION") {
		t.Fatalf("link-local must remain prohibited with AllowLoopbackTargets: %v", err)
	}
}
