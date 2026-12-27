package com.platform.core.domain.provisioningprofile;

import java.math.BigDecimal;
import java.util.UUID;

/** Read-only authority boundary; no import, install, synthetic opt-in or measurement fabrication. */
public interface WorkloadCapacityAuthority {
 QualifiedWorkloadModelService.Qualified locked(String modelVersion);
 QualifiedWorkloadModelService.Qualified require(MonitoringProfileService.ProfileDefinition definition);
 String planSha256(MonitoringProfileService.ProfileDefinition definition);
 BigDecimal measuredUnits(QualifiedWorkloadModelService.Qualified qualified,QualifiedWorkloadModelService.SchedulerObservation observed);
 void requireCurrentPlanQualification(UUID tenant,String sensor,QualifiedWorkloadModelService.Qualified qualified);
 void requireCurrentCapacityBinding(UUID tenant,String sensor,QualifiedWorkloadModelService.Qualified qualified);
}
