package main

import (
    "context"
    "log/slog"
    "reflect"
    "time"
    "platform/sensor/internal/config"
    "platform/sensor/internal/control"
    "platform/sensor/internal/coreclient"
    "platform/sensor/internal/recurring"
    "platform/sensor/internal/scheduler"
)
type schedulerMeasurementProvider interface {Snapshot() scheduler.Snapshot}
type recurringAppliedProvider interface {Applied() recurring.AppliedState}
type controlAppliedProvider interface {Load()(*control.AppliedSnapshot,error)}
type runtimeConfigurationProvider interface {Snapshot() config.RuntimeConfig}
type schedulerObservationClient interface {RecordSchedulerObservation(context.Context,coreclient.SchedulerCapacityObservation) error}

// Existing control iteration owns cancellation and execution. No independent loop
// or authority exists here; Core maps these measurements through its qualified model.
func schedulerObservationIteration(modelVersion string,scheduled schedulerMeasurementProvider,plans recurringAppliedProvider,
        controls controlAppliedProvider,runtime runtimeConfigurationProvider,client schedulerObservationClient,logger *slog.Logger) func(context.Context){
    if modelVersion=="" || scheduled==nil || plans==nil{return nil}
    return func(ctx context.Context){
        if ctx.Err()!=nil{return}
        applied,err:=controls.Load()
        if err!=nil || applied==nil{return}
        current:=runtime.Snapshot();overlay,err:=control.OverlayDesired(current,applied.Configuration)
        if err!=nil || !reflect.DeepEqual(current.Scheduler,overlay.Scheduler) || !reflect.DeepEqual(current.Transport,overlay.Transport) || current.LogLevel!=overlay.LogLevel {
            logger.Warn("Scheduler measurement lacks applied control proof","error_code","SENSOR_WORKLOAD_CONTROL_UNVERIFIED");return
        }
        plan:=plans.Applied()
        if (plan.Generation>0 && !plan.CoreAuthorityEstablished) || (plan.Generation==0 && (plan.Checksum!="" || len(plan.Definitions)!=0)) {return}
        measured:=scheduled.Snapshot();after:=plans.Applied()
        if plan.Generation!=after.Generation || plan.Checksum!=after.Checksum || measured.State!=scheduler.StateRunning{return}
        observed:=time.Now().UTC();request,cancel:=context.WithTimeout(ctx,5*time.Second);defer cancel()
        err=client.RecordSchedulerObservation(request,coreclient.SchedulerCapacityObservation{
            Kind:"SENSOR_CAPACITY",ModelVersion:modelVersion,RecurringGeneration:plan.Generation,RecurringChecksum:plan.Checksum,
            ControlGeneration:applied.Generation,ControlChecksum:applied.Checksum,
            Scheduler:coreclient.SchedulerObservation{State:string(measured.State),ActiveWorkers:measured.ActiveWorkers,QueueDepth:measured.QueueDepth,
                TrackedAssignments:measured.TrackedAssignments,TrackedJobs:measured.TrackedJobs,ConfiguredWorkers:measured.ConfiguredWorkers,QueueCapacity:measured.QueueCapacity},
            ObservedAt:observed,ValidUntil:observed.Add(time.Minute),
        })
        if err!=nil && ctx.Err()==nil{logger.Warn("Qualified scheduler measurement not accepted","error_code","SENSOR_WORKLOAD_MEASUREMENT_REPORT_FAILED")}
    }
}
