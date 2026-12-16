package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.sensorcontrol.SensorCertificateCredential;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.sensorcontrol.SensorCredentialStatus;
import com.platform.core.sensorcontrol.SensorLifecycleStatus;
import com.platform.core.sensorcontrol.SensorPrincipal;
import com.platform.core.sensorcontrol.SensorRole;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Real PostgreSQL writers and persisted UTC/fencing/credential boundaries, not capacity certification. */
@Tag("postgres")
class ProvisioningResourceBudgetIntegrationTest {
    private static PostgresTestSupport pg;
    private UUID tenant;
    private String sensor;
    private UUID credential;
    private ResolvedSensorAuthority authority;
    private SensorControlRepository sensors;
    private ProvisioningResourceBudgetService service;
    private QualifiedWorkloadModelService.Qualified qualified;

    @BeforeAll static void start() throws Exception {
        pg=new PostgresTestSupport();pg.start();pg.migrate();
    }
    @AfterAll static void stop(){if(pg!=null)pg.stop();}

    @BeforeEach void fixture(){
        tenant=UUID.randomUUID();sensor="jdbc-budget-"+UUID.randomUUID();credential=UUID.randomUUID();
        String fingerprint=UUID.randomUUID().toString().replace("-","")
                +UUID.randomUUID().toString().replace("-","");
        pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'JDBC budget fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
        sensors=new SensorControlRepository(pg.namedJdbc());
        Instant now=databaseNow();
        sensors.insertPrincipal(new SensorPrincipal(sensor,tenant,null,SensorRole.NETWORK,
                SensorLifecycleStatus.ACTIVE,true,now,now));
        sensors.insertCredential(new SensorCertificateCredential(credential,tenant,sensor,fingerprint,null,
                "fixture-serial","fixture-issuer",null,now.minusSeconds(600),now.plusSeconds(3600),
                SensorCredentialStatus.ACTIVE,now.minusSeconds(600),null,now,now));
        authority=new ResolvedSensorAuthority(new SensorScope(sensor,tenant,null,Set.of(),true),credential,fingerprint);
        var models=QualifiedWorkloadFixtures.models(pg.namedJdbc(),new ObjectMapper());
        String model="jdbc-model-"+UUID.randomUUID();
        var monitor=new MonitoringProfileService.MonitorTemplate("icmp","LIVENESS","NETWORK_POLL",
                60000,120000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,1000));
        var definition=new MonitoringProfileService.ProfileDefinition(List.of(monitor),
                new MonitoringProfileService.Demand("fixture-core",300,"fixture-spool",100,
                        BigDecimal.ONE,model,new BigDecimal("1.20")),60000);
        qualified=pg.tx().execute(tx->{
            var q=QualifiedWorkloadFixtures.seed(pg.namedJdbc(),new ObjectMapper(),definition);
            QualifiedWorkloadFixtures.bindSensorObservation(pg.namedJdbc(),tenant,sensor,q);
            return q;
        });
        service=new ProvisioningResourceBudgetService(pg.namedJdbc(),sensors,Duration.ofMinutes(1));
        // Test-only simulated ordinary fixture; the service is the unmodified strict reader.
        // No measured/runtime qualification is claimed. SQL and denial assertions remain real.
        ReflectionTestUtils.setField(service,"workload",new MeasuredWorkloadCapacityAdapter(models));
    }

    @Test void coreStorageRoundTripsUtcTimesAndRejectsNonAdvancingObservation(){
        Instant observed=databaseNow().minusSeconds(1);
        String resource="core-time-"+UUID.randomUUID();
        pg.tx().executeWithoutResult(tx->service.recordCoreStorage(resource,1000,100,observed,observed.plusSeconds(600)));
        String key=ProvisioningResourceBudgetService.key("CORE_STORAGE",null,null,resource);
        var before=budget(key);
        assertEquals(observed,((Timestamp)before.get("observed_at")).toInstant());
        assertEquals(observed.plusSeconds(60),((Timestamp)before.get("valid_until")).toInstant());
        assertEquals(0,new BigDecimal("100").compareTo((BigDecimal)before.get("used")));
        for(Instant stale:List.of(observed,observed.minusMillis(1))){
            var failure=assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(
                    tx->service.recordCoreStorage(resource,1000,999,stale,stale.plusSeconds(600))));
            assertEquals("CAPACITY_OBSERVATION_STALE",failure.getCode());
            assertEquals(before,budget(key));
        }
    }

    @Test void sensorStorageClampsToActualCredentialExpiryAndRejectsWrongFingerprint(){
        Instant observed=databaseNow().minusSeconds(1);
        Instant credentialExpiry=databaseNow().plusSeconds(20);
        pg.jdbc().update("UPDATE platform.sensor_certificate_credential SET not_after=? WHERE credential_id=?",
                Timestamp.from(credentialExpiry),credential);
        pg.tx().executeWithoutResult(tx->service.recordSensorStorage(authority,"fixture-spool",1000,100,
                observed,observed.plusSeconds(600)));
        String key=ProvisioningResourceBudgetService.key("SENSOR_STORAGE",tenant,sensor,"fixture-spool");
        var before=budget(key);
        assertEquals(tenant,before.get("tenant_id"));
        assertEquals(sensor,before.get("sensor_id"));
        assertEquals(observed,((Timestamp)before.get("observed_at")).toInstant());
        assertEquals(credentialExpiry,((Timestamp)before.get("valid_until")).toInstant());
        var forged=new ResolvedSensorAuthority(authority.scope(),credential,"b".repeat(64));
        assertEquals("SENSOR_AUTHORITY_INVALID",assertThrows(DomainException.class,
                ()->pg.tx().executeWithoutResult(tx->service.recordSensorStorage(forged,"fixture-spool",1000,999,
                        observed.plusMillis(1),observed.plusSeconds(600)))).getCode());
        assertEquals(before,budget(key));
    }

    @Test void envelopeAndMeasuredSchedulerObservationRoundTripWithExactFences(){
        String model=qualified.calibration().modelVersion();
        Instant envelopeExpiry=databaseNow().plusSeconds(600);
        String reference="sha256:"+qualified.artifactSha256();
        pg.tx().executeWithoutResult(tx->{
            service.configureSensorEnvelope(tenant,sensor,model,qualified.calibration().executionCapacity(),reference,envelopeExpiry);
            service.configureSensorEnvelope(tenant,sensor,model,qualified.calibration().executionCapacity(),reference,envelopeExpiry);
        });
        assertEquals(envelopeExpiry,pg.jdbc().queryForObject(
                "SELECT valid_until FROM platform.provisioning_sensor_envelope WHERE tenant_id=? AND sensor_id=? AND model_version=?",
                Timestamp.class,tenant,sensor,model).toInstant());
        Instant observed=databaseNow().minusSeconds(1);
        String checksum=QualifiedWorkloadModelService.controlChecksum(qualified);
        var scheduler=new QualifiedWorkloadModelService.SchedulerObservation("RUNNING",1,1,1,2,2,8);
        pg.tx().executeWithoutResult(tx->service.recordMeasuredSensorCapacity(authority,model,0,"",1,checksum,
                scheduler,observed,observed.plusSeconds(600)));
        String key=ProvisioningResourceBudgetService.key("SENSOR_CAPACITY",tenant,sensor,model);
        var before=budget(key);
        assertEquals(observed,((Timestamp)before.get("observed_at")).toInstant());
        assertEquals(observed.plusSeconds(60),((Timestamp)before.get("valid_until")).toInstant());
        assertEquals(0,new BigDecimal("4").compareTo((BigDecimal)before.get("used")));
        assertEquals(0L,((Number)before.get("recurring_generation")).longValue());
        assertEquals(1L,((Number)before.get("control_generation")).longValue());
        assertEquals(checksum,before.get("control_checksum"));
        assertEquals(qualified.artifactSha256(),before.get("qualification_sha256"));
        assertEquals("WORKLOAD_MEASUREMENT_STALE",assertThrows(DomainException.class,
                ()->pg.tx().executeWithoutResult(tx->service.recordMeasuredSensorCapacity(authority,model,0,"",2,checksum,
                        scheduler,observed.plusMillis(1),observed.plusSeconds(600)))).getCode());
        assertEquals(before,budget(key));
        assertEquals("CAPACITY_MODEL_CONFLICT",assertThrows(DomainException.class,
                ()->pg.tx().executeWithoutResult(tx->service.configureSensorEnvelope(tenant,sensor,model,
                        qualified.calibration().executionCapacity(),reference,envelopeExpiry.plusSeconds(1)))).getCode());
    }

    @Test void ordinaryProductionReaderStillRejectsSyntheticCalibration() throws Exception {
        var json=new ObjectMapper().findAndRegisterModules();
        var c=qualified.calibration();
        // Distinct immutable row: never mutate the ordinary fixture or bypass V036.
        String model="jdbc-synthetic-"+UUID.randomUUID();
        var synthetic=new QualifiedWorkloadModelService.Calibration(model,c.controlConfiguration(),
                c.executionCapacity(),c.baselineUnits(),c.activeJobUnits(),c.queuedJobUnits(),
                c.trackedAssignmentUnits(),c.plans(),c.validUntil(),true);
        byte[] bytes=json.writeValueAsBytes(synthetic);
        String sha=QualifiedWorkloadModelService.sha(bytes);
        pg.jdbc().update("INSERT INTO platform.qualified_workload_model(model_version,artifact,artifact_bytes,artifact_sha256,approval_reference,valid_until,synthetic) VALUES(?,CAST(? AS jsonb),?,?,?,?,true)",
                model,new String(bytes,java.nio.charset.StandardCharsets.UTF_8),bytes,sha,
                "TEST_ONLY_REJECTED_SYNTHETIC_QUALIFICATION",Timestamp.from(c.validUntil()));
        assertTrue(pg.jdbc().queryForObject(
                "SELECT synthetic FROM platform.qualified_workload_model WHERE model_version=?",Boolean.class,model));
        assertArrayEquals(bytes,pg.jdbc().queryForObject(
                "SELECT artifact_bytes FROM platform.qualified_workload_model WHERE model_version=?",byte[].class,model));
        assertEquals(sha,pg.jdbc().queryForObject(
                "SELECT artifact_sha256 FROM platform.qualified_workload_model WHERE model_version=?",String.class,model));
        var strict=new QualifiedWorkloadModelService(pg.namedJdbc(),json);
        var ordinary=pg.tx().execute(tx->strict.locked(c.modelVersion()));
        assertFalse(ordinary.calibration().synthetic());
        assertEquals(qualified.artifactSha256(),ordinary.artifactSha256());
        var production=new ProvisioningResourceBudgetService(pg.namedJdbc(),sensors,Duration.ofMinutes(1));
        assertEquals("WORKLOAD_QUALIFICATION_INVALID",assertThrows(DomainException.class,
                ()->pg.tx().executeWithoutResult(tx->production.configureSensorEnvelope(tenant,sensor,model,
                        c.executionCapacity(),"sha256:"+sha,
                        databaseNow().plusSeconds(60)))).getCode());
        assertEquals(0,pg.jdbc().queryForObject(
                "SELECT count(*) FROM platform.provisioning_sensor_envelope WHERE tenant_id=? AND sensor_id=?",
                Integer.class,tenant,sensor));
        assertEquals(qualified.artifactSha256(),pg.jdbc().queryForObject(
                "SELECT artifact_sha256 FROM platform.qualified_workload_model WHERE model_version=?",String.class,c.modelVersion()));
    }

    private Instant databaseNow(){return pg.jdbc().queryForObject("SELECT clock_timestamp()",Timestamp.class)
            .toInstant().truncatedTo(ChronoUnit.MICROS);}
    private Map<String,Object> budget(String key){return pg.jdbc().queryForMap(
            "SELECT * FROM platform.provisioning_resource_budget WHERE resource_key=?",key);}
}
