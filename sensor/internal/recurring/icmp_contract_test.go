package recurring_test

import (
	"context"
	"encoding/json"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/recurring"
	"platform/sensor/internal/scheduler"
	"testing"
	"time"
)

func TestICMPDefinitionUsesExistingNonSecretPlan(t *testing.T) {
	raw := `{"assignmentId":"icmp-a","tenantId":"tenant-a","entityId":"entity-1","monitorDefinitionId":"icmp-live","schedulingClass":"LIVENESS","executionClass":"NETWORK_POLL","cadenceMs":1000,"freshnessMs":2000,"phaseVersion":1,"executionTimeoutMs":2000,"credentialProfileRef":"","protocol":"ICMP","icmp":{"target":"192.0.2.10","ipVersion":4,"samples":1,"timeoutMs":500}}`
	var def recurring.RecurringDefinition
	if err := json.Unmarshal([]byte(raw), &def); err != nil {
		t.Fatal(err)
	}
	if err := recurring.ValidateDefinition(def); err != nil {
		t.Fatal(err)
	}
}

func TestAppliedSnapshotCannotMutateAuthorizedTargets(t *testing.T) {
	syncer, err := recurring.New(recurring.SyncerConfig{Dir: t.TempDir(), ExpectedTenant: "tenant-a"}, &staticCore{}, recurring.NewDueEngine())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := syncer.ApplyInMemory(desiredFrom(validDef("asg"))); err != nil {
		t.Fatal(err)
	}
	snapshot := syncer.Applied()
	snapshot.Definitions[0].SNMP.Target = "203.0.113.44"
	snapshot.Definitions[0].SNMP.OIDs[0] = "1.3.6.999"
	fresh := syncer.Applied()
	if fresh.Definitions[0].SNMP.Target == "203.0.113.44" || fresh.Definitions[0].SNMP.OIDs[0] == "1.3.6.999" {
		t.Fatal("caller mutated applied authority through snapshot alias")
	}
}

func TestExecutionGateRejectsContradictoryCollectionPlan(t *testing.T) {
	def := icmpDef()
	provider := &staticApplied{state: recurring.AppliedState{Generation: 1, CoreAuthorityEstablished: true, Definitions: []recurring.RecurringDefinition{def}}}
	invoked := false
	base := executorFunc(func(context.Context, scheduler.Job) (scheduler.ExecutionResult, error) {
		invoked = true
		return scheduler.ExecutionResult{}, nil
	})
	gate := recurring.NewExecutionGate(base)
	gate.Configure(provider, recurring.NewDueEngine())
	job := scheduler.Job{AssignmentKey: "recurring:icmp-a", AssignmentVersion: 1, TenantID: "tenant-a", EntityID: "entity-1", Class: scheduler.ClassNetworkPoll, Kind: "ICMP", Timeout: 2 * time.Second, Payload: []byte(`{"schemaVersion":1,"target":"203.0.113.45","ipVersion":4,"samples":1,"timeoutMillis":500,"intervalMillis":0,"payloadBytes":64,"executionTimeoutMillis":2000}`)}
	if _, err := gate.Execute(context.Background(), job); err == nil || invoked {
		t.Fatal("contradictory target crossed the recurring authority gate")
	}
}

type desiredCore struct {
	desired coreclient.RecurringScheduleDesiredState
}

func (c *desiredCore) FetchRecurringScheduleDesiredState(context.Context) (coreclient.RecurringScheduleDesiredState, error) {
	return c.desired, nil
}
func (c *desiredCore) AckRecurringScheduleAppliedState(_ context.Context, generation int64, checksum string) (coreclient.AppliedStateAck, error) {
	return coreclient.AppliedStateAck{Status: "OK", Generation: generation, Checksum: checksum}, nil
}
func TestFreshCoreApplyPreservesPhaseInsteadOfFleetBurst(t *testing.T) {
	desired := desiredFrom(icmpDef())
	raw, _ := json.Marshal(desired)
	client := &desiredCore{}
	if err := json.Unmarshal(raw, &client.desired); err != nil {
		t.Fatal(err)
	}
	engine := recurring.NewDueEngine()
	syncer, err := recurring.New(recurring.SyncerConfig{Dir: t.TempDir()}, client, engine)
	if err != nil {
		t.Fatal(err)
	}
	if err := syncer.SyncOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	state, ok := engine.RuntimeSnapshot("icmp-a")
	if !ok || state.LastSubmittedDue.IsZero() {
		t.Fatal("fresh Core state caused immediate fleet-wide catch-up admission")
	}
}
