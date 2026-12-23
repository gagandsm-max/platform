package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Actual PostgreSQL transaction/lock/migration obligations. NOT a mock concurrency claim. */
@Tag("postgres")
class ProvisioningCapacityIntegrationTest {
    static PostgresTestSupport postgres;
    MonitoringProfileService profiles;ProvisioningCapacityService capacities;
    String coreResource;
    record Fixture(UUID tenant,UUID entity,String sensor,MonitoringProfileService.ProfileSnapshot profile) {}
    @BeforeAll static void start() throws Exception {postgres=new PostgresTestSupport();postgres.start();postgres.migrate();}
    @AfterAll static void stop(){if(postgres!=null)postgres.stop();}
    @BeforeEach void setup(){
        profiles=QualifiedWorkloadFixtures.profiles(postgres.namedJdbc(),new ObjectMapper());capacities=QualifiedWorkloadFixtures.capacities(postgres.namedJdbc(),new ObjectMapper());coreResource="core-"+UUID.randomUUID();
        postgres.jdbc().update("INSERT INTO platform.provisioning_resource_budget(resource_key,resource_id,kind,capacity,used,model_version,source_reference,observed_at,valid_until) VALUES(?,?,'CORE_STORAGE',1000,100,'BYTES','controlled-core-volume-fixture',clock_timestamp(),clock_timestamp()+interval '5 minutes')",ProvisioningResourceBudgetService.key("CORE_STORAGE",null,null,coreResource),coreResource);
    }
    Fixture fixture(){
        UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID(),id=UUID.randomUUID();String sensor="sensor-"+UUID.randomUUID();String modelVersion="model-"+UUID.randomUUID();
        postgres.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Capacity fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
        postgres.jdbc().update("INSERT INTO platform.entity(entity_id,tenant_id,entity_type,display_name,lifecycle_state,first_seen_at,last_seen_at,created_at,updated_at) VALUES(?,?,'DEVICE','fixture','DISCOVERED',now(),now(),now(),now())",entity,tenant);
        postgres.jdbc().update("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,allow_all_tenant_entities,created_at,updated_at) VALUES(?,?,'NETWORK','ACTIVE',true,now(),now())",sensor,tenant);
        for(String kind:List.of("SENSOR_STORAGE","SENSOR_CAPACITY")){
            String resource="SENSOR_STORAGE".equals(kind)?"spool":modelVersion;
            postgres.jdbc().update("INSERT INTO platform.provisioning_resource_budget(resource_key,tenant_id,sensor_id,resource_id,kind,capacity,used,model_version,source_reference,observed_at,valid_until) VALUES(?,?,?,?,?,1000,0,?,'controlled-authenticated-fixture',clock_timestamp(),clock_timestamp()+interval '5 minutes')",ProvisioningResourceBudgetService.key(kind,tenant,sensor,resource),tenant,sensor,resource,kind,"SENSOR_STORAGE".equals(kind)?"BYTES":modelVersion);
        }
        var monitor=new MonitoringProfileService.MonitorTemplate("icmp","LIVENESS","NETWORK_POLL",60_000,120_000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,1000));
        var definition=new MonitoringProfileService.ProfileDefinition(List.of(monitor),new MonitoringProfileService.Demand(coreResource,300,"spool",100,new BigDecimal("1"),modelVersion,new BigDecimal("1.20")),60_000);
        var profile=postgres.tx().execute(tx->{
            var qualified=QualifiedWorkloadFixtures.seed(postgres.namedJdbc(),new ObjectMapper(),definition);
            QualifiedWorkloadFixtures.bindSensorObservation(postgres.namedJdbc(),tenant,sensor,qualified);
            return profiles.publish(tenant,id,1,definition,"fixture-reviewer","Explicit controlled fixture");
        });
        return new Fixture(tenant,entity,sensor,profile);
    }
    void reserve(Fixture f){capacities.reserve(f.tenant(),f.entity(),f.sensor(),f.profile(),"fixture-reviewer");}
    @Test void qualificationImportRoundTripsUtcExpiryAndOriginalBytesThroughPostgres() throws Exception {
        var f=fixture();
        var json=new ObjectMapper().findAndRegisterModules();
        var models=QualifiedWorkloadFixtures.models(postgres.namedJdbc(),json);
        var previous=postgres.tx().execute(tx->models.locked(f.profile().definition().demand().costModelVersion()));
        var c=previous.calibration();
        // PostgreSQL timestamps have microsecond precision. Use a nonzero exact fraction
        // so this proves the real driver binding without a timezone or precision shortcut.
        var expiry=java.time.Instant.now().plusSeconds(3600)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusNanos(123456000);
        String version="jdbc-time-"+UUID.randomUUID();
        var calibration=new QualifiedWorkloadModelService.Calibration(version,c.controlConfiguration(),
                c.executionCapacity(),c.baselineUnits(),c.activeJobUnits(),c.queuedJobUnits(),
                c.trackedAssignmentUnits(),c.plans(),expiry,false);
        byte[] original=json.writeValueAsBytes(calibration);
        String digest=QualifiedWorkloadModelService.sha(original);
        String approval="TEST_ONLY_SIMULATED_ORDINARY_QUALIFICATION";
        postgres.tx().executeWithoutResult(tx->{
            models.importQualified(original,digest,approval);
            models.importQualified(original,digest,approval);
            assertEquals(expiry,models.locked(version).calibration().validUntil());
            assertFalse(models.locked(version).calibration().synthetic());
        });
        assertEquals(expiry,postgres.jdbc().queryForObject(
                "SELECT valid_until FROM platform.qualified_workload_model WHERE model_version=?",
                java.sql.Timestamp.class,version).toInstant());
        assertArrayEquals(original,postgres.jdbc().queryForObject(
                "SELECT artifact_bytes FROM platform.qualified_workload_model WHERE model_version=?",
                byte[].class,version));
        assertEquals(digest,postgres.jdbc().queryForObject(
                "SELECT artifact_sha256 FROM platform.qualified_workload_model WHERE model_version=?",
                String.class,version));
        assertFalse(postgres.jdbc().queryForObject(
                "SELECT synthetic FROM platform.qualified_workload_model WHERE model_version=?",Boolean.class,version));
        assertEquals(1,postgres.jdbc().queryForObject(
                "SELECT count(*) FROM platform.qualified_workload_model WHERE model_version=?",
                Integer.class,version));
    }
    @Test void exactRetryDoesNotDoubleReserveAndActivationRetainsLedger(){var f=fixture();postgres.tx().executeWithoutResult(tx->{reserve(f);reserve(f);capacities.activate(f.tenant(),f.entity(),"reviewer");});assertEquals(3,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=? AND state='ACTIVE'",Integer.class,f.tenant()));}
    @Test void rollbackReleasesAllUncommittedReservationsAndAudit(){var f=fixture();postgres.tx().executeWithoutResult(tx->{reserve(f);tx.setRollbackOnly();});assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=?",Integer.class,f.tenant()));assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_audit WHERE tenant_id=?",Integer.class,f.tenant()));}
    @Test void releaseIsIdempotentAndAudited(){var f=fixture();postgres.tx().executeWithoutResult(tx->{reserve(f);capacities.release(f.tenant(),f.entity(),"reviewer","Device preflight rolled back");capacities.release(f.tenant(),f.entity(),"reviewer","Exact duplicate release");});assertEquals(3,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=? AND state='RELEASED'",Integer.class,f.tenant()));assertEquals(1,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_audit WHERE tenant_id=? AND action='RELEASE'",Integer.class,f.tenant()));}
    @Test void staleObservationCannotAdmit(){var f=fixture();postgres.jdbc().update("UPDATE platform.provisioning_resource_budget SET observed_at=clock_timestamp()-interval '2 minutes',valid_until=clock_timestamp()-interval '1 minute' WHERE tenant_id=?",f.tenant());assertEquals("CAPACITY_OBSERVATION_UNAVAILABLE",assertThrows(DomainException.class,()->postgres.tx().executeWithoutResult(tx->reserve(f))).getCode());}
    @Test void profileRevisionCannotBeMutatedOrUsedCrossTenant(){var f=fixture();assertThrows(org.springframework.dao.DataAccessException.class,()->postgres.jdbc().update("UPDATE platform.monitoring_profile_revision SET definition='{}'::jsonb WHERE tenant_id=?",f.tenant()));assertEquals("PROFILE_UNAVAILABLE",assertThrows(DomainException.class,()->postgres.tx().execute(tx->profiles.lockedProfile(UUID.randomUUID(),f.profile().profileId(),1))).getCode());}
    @Test void sharedCoreVolumeSerializesCrossTenantConcurrentReservations() throws Exception {
        var a=fixture();var b=fixture();var start=new CyclicBarrier(2);var pool=Executors.newFixedThreadPool(2);
        try{
            Callable<Boolean> first=()->{start.await();try{postgres.tx().executeWithoutResult(tx->reserve(a));return true;}catch(DomainException ex){assertEquals("CAPACITY_EXHAUSTED",ex.getCode());return false;}};
            Callable<Boolean> second=()->{start.await();try{postgres.tx().executeWithoutResult(tx->reserve(b));return true;}catch(DomainException ex){assertEquals("CAPACITY_EXHAUSTED",ex.getCode());return false;}};
            var left=pool.submit(first);var right=pool.submit(second);assertNotEquals(left.get(20,TimeUnit.SECONDS),right.get(20,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
    }
    @Test void successfulPreviewCommitsWithoutReservationsAuditOrBudgetChanges(){
        var f=fixture();
        var before=postgres.jdbc().queryForList("SELECT resource_key,capacity,used,observed_at,valid_until,received_at FROM platform.provisioning_resource_budget WHERE tenant_id=? OR resource_id=? ORDER BY resource_key",f.tenant(),coreResource);
        var preview=postgres.tx().execute(tx->capacities.preview(f.tenant(),f.entity(),f.sensor(),f.profile(),"reviewer"));
        assertNotNull(preview);assertNotNull(preview.validUntil());assertTrue(preview.reference().contains(f.profile().digest()));
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=?",Integer.class,f.tenant()));
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_audit WHERE tenant_id=?",Integer.class,f.tenant()));
        assertEquals(before,postgres.jdbc().queryForList("SELECT resource_key,capacity,used,observed_at,valid_until,received_at FROM platform.provisioning_resource_budget WHERE tenant_id=? OR resource_id=? ORDER BY resource_key",f.tenant(),coreResource));
    }
    @Test void previewDoesNotConsumeCapacityNeededByLaterAdmission(){
        var a=fixture();var b=fixture();
        postgres.tx().executeWithoutResult(tx->capacities.preview(a.tenant(),a.entity(),a.sensor(),a.profile(),"reviewer"));
        postgres.tx().executeWithoutResult(tx->reserve(b));
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=?",Integer.class,a.tenant()));
        assertEquals(3,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=? AND state='RESERVED'",Integer.class,b.tenant()));
    }
    @Test void failedPreviewPreservesExistingReservationsAndAudit(){
        var a=fixture();var b=fixture();postgres.tx().executeWithoutResult(tx->reserve(a));
        var before=postgres.jdbc().queryForList("SELECT * FROM platform.provisioning_capacity_reservation WHERE tenant_id=? ORDER BY resource_key",a.tenant());
        assertEquals("CAPACITY_EXHAUSTED",assertThrows(DomainException.class,()->postgres.tx().executeWithoutResult(tx->capacities.preview(b.tenant(),b.entity(),b.sensor(),b.profile(),"reviewer"))).getCode());
        assertEquals(before,postgres.jdbc().queryForList("SELECT * FROM platform.provisioning_capacity_reservation WHERE tenant_id=? ORDER BY resource_key",a.tenant()));
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_audit WHERE tenant_id=?",Integer.class,b.tenant()));
    }
    @Test void retainedRecurringAssignmentPreventsCapacityReleaseWithoutPartialAudit(){
        var f=fixture();postgres.tx().executeWithoutResult(tx->reserve(f));
        postgres.jdbc().update("INSERT INTO platform.sensor_recurring_assignment(tenant_id,sensor_id,assignment_id,entity_id,monitor_definition_id,scheduling_class,execution_class,cadence_ms,freshness_ms,phase_version,execution_timeout_ms,credential_profile_ref,protocol,protocol_params_json,assigned_by,assigned_at) VALUES(?,?,'icmp',?,'icmp','LIVENESS','NETWORK_POLL',60000,120000,1,1000,'','ICMP','{}','fixture',clock_timestamp())",f.tenant(),f.sensor(),f.entity().toString());
        assertEquals("CAPACITY_RELEASE_UNSAFE",assertThrows(DomainException.class,()->postgres.tx().executeWithoutResult(tx->capacities.release(f.tenant(),f.entity(),"reviewer","Deactivate"))).getCode());
        assertEquals(3,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=? AND state='RESERVED'",Integer.class,f.tenant()));
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.provisioning_capacity_audit WHERE tenant_id=? AND action='RELEASE'",Integer.class,f.tenant()));
    }

}
