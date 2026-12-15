package com.platform.core.domain.provisioningprofile;

import com.platform.core.sensorcontrol.desiredstate.SensorRuntimeDesiredConfig;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Immutable view of checked authority. The private binding is not a public capability/DTO. */
public final class WorkloadCapacitySnapshot {
    public enum Origin { MEASURED, ENGINEERING_PROVISIONAL }
    public record PlanDemand(String planSha256,long coreBytes,long sensorBytes,BigDecimal sensorUnits) {}
    private final Origin origin;
    private final String modelVersion,artifactSha256,approvalReference,controlChecksum;
    private final BigDecimal executionCapacity;
    private final Instant authorityUntil;
    private final SensorRuntimeDesiredConfig controlConfiguration;
    private final List<PlanDemand> plans;
    private final Object binding;

    WorkloadCapacitySnapshot(Origin origin,String modelVersion,String artifactSha256,String approvalReference,
            BigDecimal executionCapacity,Instant authorityUntil,SensorRuntimeDesiredConfig controlConfiguration,
            String controlChecksum,List<PlanDemand> plans,Object binding) {
        this.origin=Objects.requireNonNull(origin);this.modelVersion=Objects.requireNonNull(modelVersion);
        this.artifactSha256=Objects.requireNonNull(artifactSha256);this.approvalReference=Objects.requireNonNull(approvalReference);
        this.executionCapacity=Objects.requireNonNull(executionCapacity);this.authorityUntil=Objects.requireNonNull(authorityUntil);
        this.controlConfiguration=Objects.requireNonNull(controlConfiguration);this.controlChecksum=Objects.requireNonNull(controlChecksum);
        this.plans=List.copyOf(plans);this.binding=Objects.requireNonNull(binding);
    }
    public Origin origin(){return origin;}
    public String modelVersion(){return modelVersion;}
    public String artifactSha256(){return artifactSha256;}
    public String approvalReference(){return approvalReference;}
    public BigDecimal executionCapacity(){return executionCapacity;}
    public Instant authorityUntil(){return authorityUntil;}
    public SensorRuntimeDesiredConfig controlConfiguration(){return controlConfiguration;}
    public String controlChecksum(){return controlChecksum;}
    public List<PlanDemand> plans(){return plans;}
    Object binding(){return binding;}
}
