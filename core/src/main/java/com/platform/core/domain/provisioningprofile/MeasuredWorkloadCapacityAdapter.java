package com.platform.core.domain.provisioningprofile;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/** Strict measured delegation only. Selected by release wiring; no engineering adapter exists here. */
public final class MeasuredWorkloadCapacityAdapter implements WorkloadCapacityAuthority {
    private final QualifiedWorkloadModelService models;
    private record Binding(MeasuredWorkloadCapacityAdapter owner,QualifiedWorkloadModelService.Qualified qualified) {}
    public MeasuredWorkloadCapacityAdapter(QualifiedWorkloadModelService models){this.models=Objects.requireNonNull(models);}
    public WorkloadCapacitySnapshot locked(String modelVersion){return snapshot(models.locked(modelVersion));}
    public WorkloadCapacitySnapshot require(MonitoringProfileService.ProfileDefinition definition){return snapshot(models.require(definition));}
    public String planSha256(MonitoringProfileService.ProfileDefinition definition){return models.planSha256(definition);}
    public BigDecimal occupancyUnits(WorkloadCapacitySnapshot snapshot,SchedulerObservation observed){
        var qualified=qualified(snapshot);
        var legacy=observed==null?null:new QualifiedWorkloadModelService.SchedulerObservation(observed.state(),observed.activeWorkers(),observed.queueDepth(),observed.trackedAssignments(),observed.trackedJobs(),observed.configuredWorkers(),observed.queueCapacity());
        return models.measuredUnits(qualified,legacy);
    }
    public void requireCurrentPlanQualification(UUID tenant,String sensor,WorkloadCapacitySnapshot snapshot){models.requireCurrentPlanQualification(tenant,sensor,qualified(snapshot));}
    public void requireCurrentCapacityBinding(AdmissionScope scope,WorkloadCapacitySnapshot snapshot){models.requireCurrentCapacityBinding(scope.tenant(),scope.sensor(),qualified(snapshot));}
    private WorkloadCapacitySnapshot snapshot(QualifiedWorkloadModelService.Qualified qualified){
        var c=qualified.calibration();
        // This adapter cannot bless a synthetic calibration, even through a substituted service.
        if(c.synthetic())throw QualifiedWorkloadModelService.deny("WORKLOAD_QUALIFICATION_INVALID");
        return new WorkloadCapacitySnapshot(WorkloadCapacitySnapshot.Origin.MEASURED,c.modelVersion(),qualified.artifactSha256(),qualified.approvalReference(),c.executionCapacity(),c.validUntil(),c.controlConfiguration(),QualifiedWorkloadModelService.controlChecksum(qualified),
                c.plans().stream().map(p->new WorkloadCapacitySnapshot.PlanDemand(p.planSha256(),p.coreBytes(),p.sensorBytes(),p.sensorUnits())).toList(),new Binding(this,qualified));
    }
    private QualifiedWorkloadModelService.Qualified qualified(WorkloadCapacitySnapshot snapshot){
        if(snapshot==null||snapshot.origin()!=WorkloadCapacitySnapshot.Origin.MEASURED||!(snapshot.binding() instanceof Binding b)||b.owner()!=this)
            throw QualifiedWorkloadModelService.deny("WORKLOAD_QUALIFICATION_INVALID");
        return b.qualified();
    }
}
