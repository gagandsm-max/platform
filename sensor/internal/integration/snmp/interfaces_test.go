package snmpintegration

import (
	"context"
	"fmt"
	"strings"
	"testing"

	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
)

// An agent with three interfaces and no 64-bit counters.
type threeInterfaces struct{ t *testing.T }

func (a threeInterfaces) Execute(_ context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	req, err := protocolsnmp.DecodeSchedulerPayload(job.Payload, len(job.Payload))
	if err != nil {
		return scheduler.ExecutionResult{}, err
	}
	var rows []protocolsnmp.Observation
	row := func(oid string) {
		n := int64(1)
		rows = append(rows, valueObs(oid, oid, 2, "Integer", protocolsnmp.Value{Kind: protocolsnmp.ValueInteger, Integer: &n}))
	}
	switch root := strings.TrimPrefix(req.OIDs[0], "."); {
	case req.Operation == protocolsnmp.OperationGet:
		row(ifOperStatusColumn + ".1")
		missing := ifHCInOctetsColumn + ".1"
		rows = append(rows, exceptionObs(missing, missing, protocolsnmp.CodeNoSuchInstance))
	case root != ifHCInOctetsColumn && root != ifHCOutOctetsColumn:
		for i := 1; i <= 3; i++ {
			oid := fmt.Sprintf("%s.%d", root, i)
			if root == ifOperStatusColumn {
				row(oid)
				continue
			}
			n := uint64(i)
			rows = append(rows, valueObs(oid, oid, 65, "Counter32",
				protocolsnmp.Value{Kind: protocolsnmp.ValueUnsigned, Unsigned: &n}))
		}
	}
	return scheduler.ExecutionResult{Payload: sampleResult(a.t, rows...)}, nil
}

func TestEveryInterfaceIsReadAndCountersFallBackTo32Bit(t *testing.T) {
	sink := &fakeSink{max: 128 * 1024}
	executor := newTestExecutor(t, threeInterfaces{t}, sink)
	payload, err := protocolsnmp.EncodeSchedulerPayload(protocolsnmp.Request{
		Target: "192.0.2.10", Port: 161, Version: protocolsnmp.Version2c,
		Credentials: protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: "test-community"}},
		OIDs:        []string{"." + ifOperStatusColumn + ".1"}, Operation: protocolsnmp.OperationGet,
		InterfaceColumns: []string{"." + ifOperStatusColumn, "." + ifHCInOctetsColumn, "." + ifHCOutOctetsColumn},
		Timeout:          1e9, ExecutionTimeout: 5e9, Retry: protocolsnmp.RetryPolicy{MaxAttempts: 1},
		Limits: protocolsnmp.Limits{MaxOIDs: 4, MaxWalkEntries: 128, MaxBulkRepetitions: 1, MaxResults: 128,
			MaxResultBytes: 65536},
		CorrelationID: "job-1",
	})
	if err != nil {
		t.Fatal(err)
	}
	result, err := executor.Execute(context.Background(), jobWithPayload(string(payload)))
	if err != nil {
		t.Fatal(err)
	}
	// Status, 32-bit in and 32-bit out for three interfaces; the GET of interface 1 is not repeated.
	if !strings.Contains(string(result.Payload), `"observationCount":9`) {
		t.Fatalf("receipt: %s", result.Payload)
	}
	if tracked := executor.CounterTracker().Stats().TrackedSeries; tracked != 0 {
		t.Fatalf("walked interface counters were tracked: %d", tracked)
	}
}
