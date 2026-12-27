package main

import (
    "context"
    "errors"
    "strings"
    "testing"
    "platform/sensor/internal/config"
    "platform/sensor/internal/control"
    "platform/sensor/internal/coreclient"
    "platform/sensor/internal/recurring"
    "platform/sensor/internal/scheduler"
)
type qualifiedSchedulerFixture struct {state scheduler.Snapshot;calls int}
func(f *qualifiedSchedulerFixture) Snapshot()scheduler.Snapshot{f.calls++;return f.state}
type qualifiedPlanFixture struct {state recurring.AppliedState;rotate bool;calls int}
func(f *qualifiedPlanFixture) Applied()recurring.AppliedState{f.calls++;state:=f.state;if f.rotate&&f.calls>1{state.Generation++};return state}
type qualifiedControlFixture struct {state *control.AppliedSnapshot;err error}
func(f *qualifiedControlFixture) Load()(*control.AppliedSnapshot,error){return f.state,f.err}
type qualifiedRuntimeFixture struct {state config.RuntimeConfig}
func(f *qualifiedRuntimeFixture) Snapshot()config.RuntimeConfig{return f.state}
type qualifiedObservationFixture struct {calls int;body coreclient.SchedulerCapacityObservation}
func(f *qualifiedObservationFixture) RecordSchedulerObservation(ctx context.Context,body coreclient.SchedulerCapacityObservation)error{f.calls++;f.body=body;return nil}
func qualifiedMeasurementFixtures(t *testing.T)(*qualifiedSchedulerFixture,*qualifiedPlanFixture,*qualifiedControlFixture,*qualifiedRuntimeFixture,*qualifiedObservationFixture){
    t.Helper();desired:=control.GoldenConfiguration();current,err:=control.OverlayDesired(testRuntime(),desired);if err!=nil{t.Fatal(err)}
    checksum,err:=control.ComputeDesiredChecksum(desired);if err!=nil{t.Fatal(err)}
    return &qualifiedSchedulerFixture{state:scheduler.Snapshot{State:scheduler.StateRunning,ActiveWorkers:1,QueueDepth:1,TrackedAssignments:2,TrackedJobs:2,ConfiguredWorkers:3,QueueCapacity:12}},
        &qualifiedPlanFixture{state:recurring.AppliedState{Generation:4,Checksum:strings.Repeat("a",64),CoreAuthorityEstablished:true}},
        &qualifiedControlFixture{state:&control.AppliedSnapshot{Generation:3,Checksum:checksum,Configuration:desired}},&qualifiedRuntimeFixture{state:current},&qualifiedObservationFixture{}
}
func TestQualifiedSchedulerReportsRealCountsWithBothAppliedFences(t *testing.T){s,p,c,r,client:=qualifiedMeasurementFixtures(t);schedulerObservationIteration("qualified-v1",s,p,c,r,client,observationLogger())(context.Background());if client.calls!=1||s.calls!=1||client.body.Scheduler.ActiveWorkers!=1||client.body.RecurringGeneration!=4||client.body.ControlGeneration!=3{t.Fatalf("measurement=%+v calls=%d",client.body,client.calls)}}
func TestQualifiedSchedulerDoesNotInventModelOrInitialRecurringState(t *testing.T){s,p,c,r,client:=qualifiedMeasurementFixtures(t);if schedulerObservationIteration("",s,p,c,r,client,observationLogger())!=nil{t.Fatal("missing model invented")};p.state.CoreAuthorityEstablished=false;schedulerObservationIteration("model",s,p,c,r,client,observationLogger())(context.Background());if client.calls!=0{t.Fatal("local unadmitted plan became occupancy authority")}}
func TestQualifiedSchedulerRejectsPlanRotationDuringMeasurement(t *testing.T){s,p,c,r,client:=qualifiedMeasurementFixtures(t);p.rotate=true;schedulerObservationIteration("model",s,p,c,r,client,observationLogger())(context.Background());if client.calls!=0{t.Fatal("mixed-generation observation sent")}}
func TestQualifiedSchedulerRejectsUnverifiedAppliedControlOrRuntimeMismatch(t *testing.T){s,p,c,r,client:=qualifiedMeasurementFixtures(t);c.err=errors.New("untrusted durable state");schedulerObservationIteration("model",s,p,c,r,client,observationLogger())(context.Background());c.err=nil;r.state.Scheduler.RetryMaxAttempts++;schedulerObservationIteration("model",s,p,c,r,client,observationLogger())(context.Background());if client.calls!=0{t.Fatal("changed retry envelope used old qualification")}}
func TestQualifiedSchedulerCancelledIterationDoesNotMeasureOrReport(t *testing.T){s,p,c,r,client:=qualifiedMeasurementFixtures(t);ctx,cancel:=context.WithCancel(context.Background());cancel();schedulerObservationIteration("model",s,p,c,r,client,observationLogger())(ctx);if s.calls!=0||client.calls!=0{t.Fatal("cancelled observation executed")}}
