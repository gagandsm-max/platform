package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Ordinary simulation only: delegation controls, not genuine workload qualification. */
class MeasuredWorkloadCapacityAdapterTest {
    private final QualifiedWorkloadModelService models=mock(QualifiedWorkloadModelService.class);
    private final MeasuredWorkloadCapacityAdapter adapter=new MeasuredWorkloadCapacityAdapter(models);
    private QualifiedWorkloadModelService.Qualified fixture(boolean synthetic){
        var c=new QualifiedWorkloadModelService.Calibration("fixture-v1",QualifiedWorkloadFixtures.control(),BigDecimal.TEN,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,List.of(new QualifiedWorkloadModelService.PlanCalibration("b".repeat(64),123,456,new BigDecimal("7.5"),Map.of(),List.of(),"core","spool")),Instant.parse("2026-12-31T00:00:00Z"),synthetic);
        return new QualifiedWorkloadModelService.Qualified(c,"a".repeat(64),"TEST_ONLY_SIMULATED_ORDINARY");
    }
    @Test void lockedPreservesAllPublicFieldsAndDoesNotSynthesizeQualifiedRows(){
        var q=fixture(false);when(models.locked("fixture-v1")).thenReturn(q);var s=adapter.locked("fixture-v1");
        assertEquals(WorkloadCapacitySnapshot.Origin.MEASURED,s.origin());assertEquals(q.calibration().modelVersion(),s.modelVersion());
        assertEquals(q.artifactSha256(),s.artifactSha256());assertEquals(q.approvalReference(),s.approvalReference());
        assertEquals(q.calibration().executionCapacity(),s.executionCapacity());assertEquals(q.calibration().validUntil(),s.authorityUntil());
        assertEquals(q.calibration().controlConfiguration(),s.controlConfiguration());assertEquals(QualifiedWorkloadModelService.controlChecksum(q),s.controlChecksum());
        assertEquals(List.of(new WorkloadCapacitySnapshot.PlanDemand("b".repeat(64),123,456,new BigDecimal("7.5"))),s.plans());
        verify(models).locked("fixture-v1");verifyNoMoreInteractions(models);
        assertThrows(UnsupportedOperationException.class,()->s.plans().add(new WorkloadCapacitySnapshot.PlanDemand("x",1,1,BigDecimal.ONE)));
    }
    @Test void requireAndPlanHashDelegateWithoutReplacingDemandOrPlan(){
        var d=mock(MonitoringProfileService.ProfileDefinition.class);var q=fixture(false);
        when(models.require(d)).thenReturn(q);when(models.planSha256(d)).thenReturn("b".repeat(64));
        assertEquals(q.artifactSha256(),adapter.require(d).artifactSha256());assertEquals("b".repeat(64),adapter.planSha256(d));
        verify(models).require(d);verify(models).planSha256(d);verifyNoMoreInteractions(models);
    }
    @Test void occupancyAndCurrentBindingsUseTheOriginalStrictAuthorityObject(){
        var q=fixture(false);when(models.locked("fixture-v1")).thenReturn(q);var s=adapter.locked("fixture-v1");
        var observed=new WorkloadCapacityAuthority.SchedulerObservation("RUNNING",1,2,3,4,5,6);
        var legacy=new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",1,2,3,4,5,6);
        when(models.measuredUnits(q,legacy)).thenReturn(new BigDecimal("123.45"));
        assertEquals(new BigDecimal("123.45"),adapter.occupancyUnits(s,observed));
        UUID tenant=UUID.randomUUID();adapter.requireCurrentPlanQualification(tenant,"sensor",s);adapter.requireCurrentCapacityBinding(new AdmissionScope(tenant,UUID.randomUUID(),"sensor",UUID.randomUUID(),7,"c".repeat(64),"d".repeat(64)),s);
        verify(models).measuredUnits(same(q),eq(legacy));verify(models).requireCurrentPlanQualification(tenant,"sensor",q);verify(models).requireCurrentCapacityBinding(tenant,"sensor",q);
    }
    @Test void anAdapterCannotAcceptAnotherInstancesSnapshotOrProvisionalOrigin(){
        when(models.locked("fixture-v1")).thenReturn(fixture(false));var s=adapter.locked("fixture-v1");
        var other=new MeasuredWorkloadCapacityAdapter(models);
        assertEquals("WORKLOAD_QUALIFICATION_INVALID",assertThrows(DomainException.class,()->other.occupancyUnits(s,null)).getCode());
        var forged=new WorkloadCapacitySnapshot(WorkloadCapacitySnapshot.Origin.ENGINEERING_PROVISIONAL,s.modelVersion(),s.artifactSha256(),s.approvalReference(),s.executionCapacity(),s.authorityUntil(),s.controlConfiguration(),s.controlChecksum(),s.plans(),s.binding());
        assertThrows(DomainException.class,()->adapter.occupancyUnits(forged,null));
    }
    @Test void strictFailuresAreNotRemappedOrSwallowed(){
        var failure=new DomainException("WORKLOAD_MODEL_UNAVAILABLE","fixture refusal");when(models.locked("missing")).thenThrow(failure);
        assertSame(failure,assertThrows(DomainException.class,()->adapter.locked("missing")));
    }
    @Test void syntheticModelNeverBecomesAMeasuredSnapshot(){
        when(models.locked("fixture-v1")).thenReturn(fixture(true));
        assertEquals("WORKLOAD_QUALIFICATION_INVALID",assertThrows(DomainException.class,()->adapter.locked("fixture-v1")).getCode());
    }
}
