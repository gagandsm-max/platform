package com.platform.core.domain.licensing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.*;
import com.platform.core.domain.provisioningprofile.*;
import com.platform.core.persistence.*;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real PostgreSQL aggregate activation transaction, real profiles/capacity/licence verification.
 * Device proof and installer are explicitly synthetic boundaries; this is not Sensor/network E2E.
 * Core storage uses the actual isolated test FileStore and may truthfully refuse an unsafe host.
 * NOT_RUN until separately admitted qualification. No production trust or customer grant is issued.
 */
@Tag("postgres")
class ProductionProvisioningTransactionIntegrationTest {
    static PostgresTestSupport pg;
    @TempDir Path testVolume;
    LicenceFixtures signed;
    UUID entity,candidateId,profileId;
    String sensor,coreResource,modelVersion;
    QualifiedWorkloadModelService.Qualified qualified;
    MonitoringProfileService profiles;
    ProvisioningCapacityService capacity;
    EntitlementAdmissionService licensing;
    ProvisioningDevicePreflightService device;
    ProvisioningAssignmentInstaller installer;
    ProductionProvisioningAuthority authority;
    ProvisioningPreflightService journey;
    ProvisioningAuthority.Selection selection;
    boolean failInstaller;

    @BeforeAll static void start()throws Exception {
        pg=new PostgresTestSupport();pg.start();pg.migrate();
        applyIfAbsent("platform.monitoring_profile_revision","V034__provisioning_profiles_capacity.sql");
        applyIfAbsent("platform.licence_deployment","V035__licence_admission.sql");
    }
    static void applyIfAbsent(String table,String migration)throws Exception {
        if(!Boolean.TRUE.equals(pg.jdbc().queryForObject("SELECT to_regclass(?) IS NOT NULL",Boolean.class,table)))
            try(var c=pg.dataSource().getConnection()){ScriptUtils.executeSqlScript(c,new ClassPathResource("db/migrations/"+migration));}
    }
    @AfterAll static void stop(){if(pg!=null)pg.stop();}

    @BeforeEach void fixture(){
        signed=new LicenceFixtures();entity=UUID.randomUUID();candidateId=UUID.randomUUID();profileId=UUID.randomUUID();
        modelVersion="fixture-cost-"+UUID.randomUUID();
        sensor="aggregate-"+UUID.randomUUID();coreResource="fixture-core-"+UUID.randomUUID();
        pg.jdbc().update("UPDATE platform.licence_deployment SET active=false WHERE active");
        pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Aggregate engineering fixture','SINGLE','ACTIVE','UTC',now(),now())",signed.tenant);
        pg.jdbc().update("INSERT INTO platform.entity(entity_id,tenant_id,entity_type,display_name,lifecycle_state,first_seen_at,last_seen_at,created_at,updated_at) VALUES(?,?,'NETWORK_DEVICE','fixture','DISCOVERED',now(),now(),now(),now())",entity,signed.tenant);
        pg.jdbc().update("INSERT INTO platform.entity_management_endpoint VALUES (?, ?, ?, 'IPV4','192.0.2.21','ACTIVE','DISCOVERY',true,'fixture',now(),'fixture',now())",UUID.randomUUID(),signed.tenant,entity);
        pg.jdbc().update("INSERT INTO platform.onboarding_candidate(candidate_id,tenant_id,source_type,source_ref,dedupe_key,discovery_candidate_id,target_address,entity_id,lifecycle_state,identity_conflict_state,revision,first_seen_at,last_seen_at) VALUES (?,?,'NETWORK_DISCOVERY','aggregate-fixture',?,?,'192.0.2.21',?,'PROVISIONING','NONE',2,now(),now())",candidateId,signed.tenant,candidateId.toString(),UUID.randomUUID(),entity);
        pg.jdbc().update("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,created_at,updated_at) VALUES (?,?,'NETWORK','ACTIVE',now(),now())",sensor,signed.tenant);
        pg.jdbc().update("INSERT INTO platform.sensor_recurring_state VALUES (?,?,0,NULL,0,NULL,NULL,'fixture',now())",signed.tenant,sensor);
        pg.jdbc().update("INSERT INTO platform.licence_deployment VALUES (?,1,?,'1.0.0',?,1,now()+interval '1 hour','isolated-engineering-fixture',true)",signed.deployment,"a".repeat(64),EffectiveGrantVerifier.PROFILE);
        pg.jdbc().update("INSERT INTO platform.licence_trust_key VALUES (?,'fixture-only','fixture-issuer','issuer.grant',?,1,?,now()-interval '1 hour',now()+interval '1 hour',false,'isolated-engineering-fixture')",signed.deployment,signed.keys.getPublic().getEncoded(),EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws"));
        pg.jdbc().update("INSERT INTO platform.licence_catalogue VALUES (?,?,'COUNT','CANONICAL_ENTITY_COUNT',1,true,'isolated-engineering-fixture') ON CONFLICT DO NOTHING",LicenceFixtures.MODULE,LicenceFixtures.METER);
        profiles=QualifiedWorkloadFixtures.profiles(pg.namedJdbc(),new ObjectMapper());capacity=QualifiedWorkloadFixtures.capacities(pg.namedJdbc(),new ObjectMapper());licensing=new EntitlementAdmissionService(pg.namedJdbc());
        var definition=new MonitoringProfileService.ProfileDefinition(List.of(new MonitoringProfileService.MonitorTemplate("fixture-icmp","LIVENESS","NETWORK_POLL",1000,1000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,100))),new MonitoringProfileService.Demand(coreResource,1,"fixture-sensor-volume",1,BigDecimal.ONE,modelVersion,new BigDecimal("1.20")),60_000);
        pg.tx().executeWithoutResult(tx->{
            licensing.importEffective(signed.sign(signed.payload(null,1)),"fixture-import");
            licensing.importEffective(signed.sign(signed.payload(signed.tenant,1)),"fixture-import");
            qualified=QualifiedWorkloadFixtures.seed(pg.namedJdbc(),new ObjectMapper(),definition);
            profiles.publish(signed.tenant,profileId,1,definition,"fixture","Explicit synthetic resource model");
        });
        pg.jdbc().update("INSERT INTO platform.licence_profile_binding VALUES (?,?,1,?,?,'isolated-engineering-fixture')",signed.tenant,profileId,LicenceFixtures.MODULE,LicenceFixtures.METER);
        sensorBudget("SENSOR_STORAGE","fixture-sensor-volume","BYTES");sensorBudget("SENSOR_CAPACITY",modelVersion,modelVersion);
        pg.tx().executeWithoutResult(tx->QualifiedWorkloadFixtures.bindSensorObservation(pg.namedJdbc(),signed.tenant,sensor,qualified));
        var settings=new ProvisioningRuntimeSettings();settings.setCoreVolumes(Map.of(coreResource,testVolume.toAbsolutePath().toString()));settings.setObservationTtl(Duration.ofMinutes(5));
        var budgetService=new ProvisioningResourceBudgetService(pg.namedJdbc(),new SensorControlRepository(pg.namedJdbc()),Duration.ofHours(1));
        var actualCoreProbe=new CoreProvisioningResourceProbe(settings,budgetService,pg.namedJdbc());
        device=mock(ProvisioningDevicePreflightService.class);
        when(device.require(any(),any(),anyList(),any(),any())).thenAnswer(call->new ProvisioningDevicePreflightService.Verified(0,1,"synthetic-device-proof-boundary",Instant.now().plusSeconds(300)));
        installer=mock(ProvisioningAssignmentInstaller.class);
        doAnswer(call->{
            OnboardingCandidate c=call.getArgument(0);ProvisioningAuthority.Selection selected=call.getArgument(1);
            @SuppressWarnings("unchecked") var plan=(List<com.platform.core.domain.recurring.SensorRecurringAssignmentService.AssignmentInput>)call.getArgument(3);
            for(var item:plan)pg.jdbc().update("INSERT INTO platform.sensor_recurring_assignment VALUES (?,?,?,?,?,'LIVENESS','NETWORK_POLL',1000,1000,1,1000,'','ICMP','{}','synthetic-installer-boundary',now())",c.tenantId(),selected.sensorId(),item.assignmentId(),c.entityId().toString(),item.monitorDefinitionId());
            pg.jdbc().update("UPDATE platform.sensor_recurring_state SET desired_generation=1,desired_checksum=? WHERE tenant_id=? AND sensor_id=?","a".repeat(64),c.tenantId(),selected.sensorId());
            if(failInstaller)throw new DomainException("SYNTHETIC_INSTALL_FAILURE","Failure after assignment writes");
            return null;
        }).when(installer).install(any(),any(),any(),anyList());
        authority=new ProductionProvisioningAuthority(profiles,capacity,device,installer,licensing,actualCoreProbe,new EntityManagementEndpointRepository(pg.namedJdbc()),pg.namedJdbc());
        var beans=new StaticListableBeanFactory(Map.of("actualProductionProvisioningAuthority",authority));
        journey=new ProvisioningPreflightService(new OnboardingRepository(pg.namedJdbc()),new ProvisioningRepository(pg.namedJdbc(),new ObjectMapper()),beans.getBeanProvider(ProvisioningAuthority.class));
        selection=new ProvisioningAuthority.Selection(profileId,1,sensor,null);
    }
    void sensorBudget(String kind,String resource,String model){
        pg.jdbc().update("INSERT INTO platform.provisioning_resource_budget(resource_key,tenant_id,sensor_id,resource_id,kind,capacity,used,model_version,source_reference,observed_at,valid_until) VALUES (?,?,?,?,?,10000,0,?,'synthetic-authenticated-observation-fixture',clock_timestamp(),clock_timestamp()+interval '5 minutes')",kind+":"+signed.tenant+":"+sensor+":"+resource,signed.tenant,sensor,resource,kind,model);
    }
    ProvisioningPreflightService.Result activate(String key){return pg.tx().execute(tx->journey.activate(signed.tenant,candidateId,new ProvisioningPreflightService.Request(2,"Activate explicit engineering fixture",selection),key,"fixture-actor"));}
    long count(String table,String where){return pg.jdbc().queryForObject("SELECT count(*) FROM platform."+table+" WHERE tenant_id=? AND "+where,Long.class,signed.tenant);}

    @Test void realProfileLicenceAndCapacityCommitWithCanonicalActivationAndIdempotentReceipt(){
        var result=activate("aggregate-success");assertEquals("ACTIVE",result.state());assertTrue(result.blockers().isEmpty());
        assertEquals(1L,count("licence_usage_reservation","state='ACTIVE'"));assertEquals(3L,count("provisioning_capacity_reservation","state='ACTIVE'"));
        assertEquals(1L,count("monitoring_profile_assignment","profile_version_no=1"));assertEquals("ACTIVE",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.entity WHERE tenant_id=? AND entity_id=?",String.class,signed.tenant,entity));
        assertEquals("ACTIVE",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.onboarding_candidate WHERE tenant_id=? AND candidate_id=?",String.class,signed.tenant,candidateId));
        assertEquals(result,activate("aggregate-success"));verify(installer,times(1)).install(any(),any(),any(),anyList());assertEquals(1L,count("licence_usage_reservation","state='ACTIVE'"));
    }
    @Test void installerFailureRollsBackRealCommercialTechnicalProfileAndDesiredStateWrites(){
        failInstaller=true;var failure=assertThrows(DomainException.class,()->activate("aggregate-rollback"));assertEquals("SYNTHETIC_INSTALL_FAILURE",failure.getCode());
        assertEquals(0L,count("licence_usage_reservation","true"));assertEquals(0L,count("provisioning_capacity_reservation","true"));assertEquals(0L,count("monitoring_profile_assignment","true"));assertEquals(0L,count("sensor_recurring_assignment","true"));assertEquals(0L,count("provisioning_request","true"));
        assertEquals("DISCOVERED",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.entity WHERE tenant_id=? AND entity_id=?",String.class,signed.tenant,entity));assertEquals("PROVISIONING",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.onboarding_candidate WHERE tenant_id=? AND candidate_id=?",String.class,signed.tenant,candidateId));
        assertEquals(0L,pg.jdbc().queryForObject("SELECT desired_generation FROM platform.sensor_recurring_state WHERE tenant_id=? AND sensor_id=?",Long.class,signed.tenant,sensor));assertEquals(0L,count("licence_state_history","action IN ('RESERVED','ACTIVATED')"));
    }
    @Test void foreignTenantCannotResolveCandidateOrConsumeItsEntitlement(){
        UUID foreign=UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Foreign aggregate fixture','SINGLE','ACTIVE','UTC',now(),now())",foreign);
        assertThrows(DomainException.class,()->pg.tx().execute(tx->journey.activate(foreign,candidateId,new ProvisioningPreflightService.Request(2,"Foreign fixture attempt",selection),"foreign-key","fixture-actor")));
        assertEquals(0L,count("licence_usage_reservation","true"));assertEquals(0L,count("provisioning_capacity_reservation","true"));verifyNoInteractions(installer);
    }
    @Test void missingExactCommercialProfileBindingPersistsPreflightAndCreatesNoReservations(){
        pg.jdbc().update("DELETE FROM platform.licence_profile_binding WHERE tenant_id=? AND profile_id=?",signed.tenant,profileId);
        var result=activate("unbound-profile");assertEquals("PREFLIGHT",result.state());assertTrue(result.blockers().stream().anyMatch(s->s.contains("LICENCE_PROFILE_UNBOUND")));assertEquals(1L,count("provisioning_request","state='PREFLIGHT'"));assertEquals(0L,count("licence_usage_reservation","true"));assertEquals(0L,count("provisioning_capacity_reservation","true"));verifyNoInteractions(installer);
    }
}
