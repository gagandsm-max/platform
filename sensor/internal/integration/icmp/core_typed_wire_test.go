package icmpintegration

import (
	"context"
	"encoding/json"
	"os"
	"strings"
	"testing"
	"time"
)

func TestCoreTypedWireFixture(t *testing.T) {
	result := fixtureResult()
	result.StartedAt = time.Date(2026, 12, 6, 23, 59, 59, 0, time.UTC)
	result.CompletedAt = time.Date(2026, 12, 7, 0, 0, 0, 0, time.UTC)
	executor, disk := integrationFixture(t, fixtureExecutor{result: result})
	executor.cfg.SensorID = "sensor-net-01"
	job := fixtureJob()
	job.TenantID = "11111111-1111-1111-1111-111111111111"
	job.EntityID = "22222222-2222-2222-2222-222222222222"
	job.Attempt = 1
	if _, err := executor.Execute(context.Background(), job); err != nil {
		t.Fatal(err)
	}
	batch, err := disk.ReadBatch(1, 65536)
	if err != nil || len(batch.Records) != 1 {
		t.Fatalf("batch=%+v err=%v", batch, err)
	}
	wire, err := json.Marshal(batch.Records[0])
	if err != nil {
		t.Fatal(err)
	}
	t.Log("CORE_TYPED_WIRE=" + string(wire))
	expected, err := os.ReadFile("../../../../core/src/test/resources/typed-evidence/icmp-go-spool.json")
	if err != nil {
		t.Fatal(err)
	}
	if strings.TrimSpace(string(expected)) != string(wire) {
		t.Fatalf("Go source wire drifted from independently consumed Core fixture: %s", wire)
	}
}
