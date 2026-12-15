package com.platform.core.domain.provisioningprofile;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CapacityBoundaryTest {
    @Test void commonSnapshotHasAnExplicitOriginAndNoQualifiedReturnType() throws Exception {
        var snapshot=Class.forName("com.platform.core.domain.provisioningprofile.WorkloadCapacitySnapshot");
        assertEquals("Origin",snapshot.getMethod("origin").getReturnType().getSimpleName());
        for(var method:WorkloadCapacityAuthority.class.getMethods())
            assertNotEquals(QualifiedWorkloadModelService.Qualified.class,method.getReturnType());
    }
    @Test void allThreeConsumersUseTheAuthorityBoundary() throws Exception {
        for(var consumer:java.util.List.of(MonitoringProfileService.class,ProvisioningCapacityService.class,ProvisioningResourceBudgetService.class))
            assertEquals(WorkloadCapacityAuthority.class,consumer.getDeclaredField("workload").getType(),consumer.getSimpleName());
    }
    @Test void ingressSchedulerShapeIsOwnedByTheBoundary() throws Exception {
        var input=Class.forName("com.platform.core.controller.ProvisioningResourceObservationController$Observation");
        assertEquals(WorkloadCapacityAuthority.class.getName()+"$SchedulerObservation",input.getMethod("scheduler").getReturnType().getName());
    }
}
