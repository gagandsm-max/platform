package com.platform.core.domain.provisioningprofile;

import java.math.BigDecimal;
import java.util.UUID;

/** Compiled authority boundary. No import, install, trust selector or measurement fabrication. */
public interface WorkloadCapacityAuthority {
 record SchedulerObservation(String state,int activeWorkers,int queueDepth,int trackedAssignments,
                             int trackedJobs,int configuredWorkers,int queueCapacity) {}
 WorkloadCapacitySnapshot locked(String modelVersion);
 WorkloadCapacitySnapshot require(MonitoringProfileService.ProfileDefinition definition);
 String planSha256(MonitoringProfileService.ProfileDefinition definition);
 BigDecimal occupancyUnits(WorkloadCapacitySnapshot snapshot,SchedulerObservation observed);
 void requireCurrentPlanQualification(UUID tenant,String sensor,WorkloadCapacitySnapshot snapshot);
 void requireCurrentCapacityBinding(UUID tenant,String sensor,WorkloadCapacitySnapshot snapshot);
}
