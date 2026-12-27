package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QualifiedWorkloadModelServiceTest {
    private final NamedParameterJdbcTemplate jdbc=mock(NamedParameterJdbcTemplate.class);
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private MonitoringProfileService.ProfileDefinition definition(long core,long sensor,String units,long cadence){return new MonitoringProfileService.ProfileDefinition(List.of(new MonitoringProfileService.MonitorTemplate("icmp","LIVENESS","NETWORK_POLL",cadence,120000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,1000))),new MonitoringProfileService.Demand("core-volume",core,"spool-volume",sensor,new BigDecimal(units),"model-v1",new BigDecimal("1.20")),60000);}
    private QualifiedWorkloadModelService.PlanCalibration plan(){return new QualifiedWorkloadModelService.PlanCalibration("a".repeat(64),300,100,new BigDecimal("4"),Map.of(),List.of(),"core","spool");}
    private QualifiedWorkloadModelService.Qualified qualified(){return new QualifiedWorkloadModelService.Qualified(new QualifiedWorkloadModelService.Calibration("test-only",QualifiedWorkloadFixtures.control(),new BigDecimal("1000"),BigDecimal.ONE,new BigDecimal("2"),new BigDecimal("3"),new BigDecimal("4"),List.of(plan()),Instant.now().plusSeconds(60),true),"a".repeat(64),"TEST_ONLY");}
    @Test void originalArbitraryPositiveDemandUnderstatementIsRejectedAgainstIndependentCalibration(){
        var understated=definition(0,0,"0.000000001",60000);
        // This is the exact formerly accepted path: finite arbitrary costs satisfy structural bounds.
        assertDoesNotThrow(()->MonitoringProfileService.validate(understated));
        assertEquals("WORKLOAD_DEMAND_UNDERSTATED",assertThrows(DomainException.class,()->QualifiedWorkloadModelService.requireDemandAtLeast(understated.demand(),plan())).getCode());
    }
    @Test void eachResourceDimensionIsIndependentlyEnforced(){for(var d:List.of(definition(299,100,"4",60000),definition(300,99,"4",60000),definition(300,100,"3.999",60000)))assertThrows(DomainException.class,()->QualifiedWorkloadModelService.requireDemandAtLeast(d.demand(),plan()));assertDoesNotThrow(()->QualifiedWorkloadModelService.requireDemandAtLeast(definition(300,100,"4",60000).demand(),plan()));}
    @Test void callerCostsDoNotChangeExactPlanIdentityButCadenceDoes(){var models=new QualifiedWorkloadModelService(jdbc,json);assertEquals(models.planSha256(definition(1,1,"1",60000)),models.planSha256(definition(999,999,"999",60000)));assertNotEquals(models.planSha256(definition(1,1,"1",60000)),models.planSha256(definition(1,1,"1",1000)));}
    @Test void independentPinMismatchRejectsBeforeParsingOrDatabaseAccess(){assertEquals("WORKLOAD_QUALIFICATION_INTEGRITY",assertThrows(DomainException.class,()->new QualifiedWorkloadModelService(jdbc,json).importQualified("not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8),"a".repeat(64),"independent-review")).getCode());verifyNoInteractions(jdbc);}
    @Test @SuppressWarnings({"unchecked","rawtypes"}) void emptyProductionModelSetFailsClosed(){when(jdbc.query(anyString(),anyMap(),any(RowMapper.class))).thenReturn(List.of());assertEquals("WORKLOAD_MODEL_UNAVAILABLE",assertThrows(DomainException.class,()->new QualifiedWorkloadModelService(jdbc,json).require(definition(300,100,"4",60000))).getCode());}
    @Test void actualOccupancyUsesOnlyQualifiedCoefficientsAndMeasuredCounts(){var measured=new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",1,2,3,3,2,8);assertEquals(new BigDecimal("21"),new QualifiedWorkloadModelService(jdbc,json).measuredUnits(qualified(),measured));}
    @Test void unknownNegativeOrUnqualifiedSchedulerShapeCannotBecomeCapacity(){var models=new QualifiedWorkloadModelService(jdbc,json);for(var measured:List.of(new QualifiedWorkloadModelService.SchedulerObservation("STOPPED",0,0,0,0,2,8),new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",-1,0,0,0,2,8),new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",1,0,0,1,3,8),new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",1,2,0,2,2,8)))assertEquals("WORKLOAD_MEASUREMENT_INVALID",assertThrows(DomainException.class,()->models.measuredUnits(qualified(),measured)).getCode());}
    @Test void ordinaryProductionConstructorRejectsSyntheticCalibrationEvenWithMatchingPin() throws Exception {byte[] bytes=json.writeValueAsBytes(qualified().calibration());assertEquals("WORKLOAD_QUALIFICATION_INVALID",assertThrows(DomainException.class,()->new QualifiedWorkloadModelService(jdbc,json).importQualified(bytes,QualifiedWorkloadModelService.sha(bytes),"test-only")).getCode());verifyNoInteractions(jdbc);}
    @Test void oidVolumeAndTimeoutDimensionsParticipateInExactPlanHash(){
        var models=new QualifiedWorkloadModelService(jdbc,json);
        var limits=new com.platform.core.domain.recurring.SnmpParams.SnmpLimits(16,100,8,100,4096);
        var baseline=new MonitoringProfileService.SnmpTemplate(161,"3","GETBULK",List.of("1.3.6.1.2.1.1.3.0"),500,limits);
        var varied=new MonitoringProfileService.SnmpTemplate(161,"3","GETBULK",List.of("1.3.6.1.2.1.1.3.0","1.3.6.1.2.1.1.5.0"),500,limits);
        var m=new MonitoringProfileService.MonitorTemplate("snmp","OPERATIONAL_DETAIL","NETWORK_POLL",60000,120000,1,1000,"SNMP",baseline,null);
        var n=new MonitoringProfileService.MonitorTemplate("snmp","OPERATIONAL_DETAIL","NETWORK_POLL",60000,120000,1,1000,"SNMP",varied,null);
        var d=definition(300,100,"4",60000).demand();
        assertNotEquals(models.planSha256(new MonitoringProfileService.ProfileDefinition(List.of(m),d,60000)),models.planSha256(new MonitoringProfileService.ProfileDefinition(List.of(n),d,60000)));
        var timeout=new MonitoringProfileService.MonitorTemplate("snmp","OPERATIONAL_DETAIL","NETWORK_POLL",60000,120000,1,999,"SNMP",baseline,null);
        assertNotEquals(models.planSha256(new MonitoringProfileService.ProfileDefinition(List.of(m),d,60000)),models.planSha256(new MonitoringProfileService.ProfileDefinition(List.of(timeout),d,60000)));
    }
    @Test void measuredExecutionOverloadIsPreservedInsteadOfClampedToCapacity(){
        var q=qualified();var c=q.calibration();
        var constrained=new QualifiedWorkloadModelService.Qualified(new QualifiedWorkloadModelService.Calibration(c.modelVersion(),c.controlConfiguration(),BigDecimal.ONE,c.baselineUnits(),c.activeJobUnits(),c.queuedJobUnits(),c.trackedAssignmentUnits(),c.plans(),c.validUntil(),true),q.artifactSha256(),q.approvalReference());
        assertTrue(new QualifiedWorkloadModelService(jdbc,json).measuredUnits(constrained,new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",1,2,3,3,2,8)).compareTo(BigDecimal.ONE)>0);
    }

}
