package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.ProvisioningAuthority;
import com.platform.core.domain.onboarding.ProvisioningPreflightService;
import com.platform.core.domain.provisioningprofile.EngineeringWorkloadCapacityAuthority;
import com.platform.core.domain.provisioningprofile.MonitoringProfileService;
import com.platform.core.domain.provisioningprofile.ProvisioningCapacityService;
import com.platform.core.domain.provisioningprofile.ProvisioningResourceBudgetService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadFixtures;
import com.platform.core.domain.provisioningprofile.WorkloadCapacityAuthority;
import com.platform.core.sensorcontrol.desiredstate.SensorControlDesiredConfigJson;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The engineering capacity authority against real PostgreSQL: publish, observation, preview and reserve
 * through the product services as the engineering build compiles them.
 *
 * <p>TEST_ONLY. The captured C4 is a synthetic fixture; no coefficient here says anything about a real
 * Sensor. Scheduler counts and storage figures are made up.
 */
@Tag("postgres")
class A1bCapacityPostgresTest extends A1bPostgresFixture {

    @Test
    void previewAndReserveUseTheCapturedC4OfTheApprovedContext() throws Exception {
        prepareObservedSensor();
        var authority = spring.getBean(EngineeringWorkloadCapacityAuthority.class);
        long loads = authority.capturedArtifactLoads();

        preview(entity);
        preview(entity);
        tx.executeWithoutResult(s -> capacity().reserve(tenant, entity, sensor, snapshot(), "a1b"));

        assertEquals(3, reservations());
        assertEquals(0, authority.capturedArtifactLoads() - loads, "captured C4 was read again for one revision");
    }

    @Test
    void theNextRevisionIsReadOnce() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);
        var authority = spring.getBean(EngineeringWorkloadCapacityAuthority.class);
        publish(2);
        long loads = authority.capturedArtifactLoads();

        install(2L, 1L, approved, null);
        publish(3);
        publish(4);

        assertEquals(1, authority.capturedArtifactLoads() - loads);
    }

    /**
     * The product keeps a Sensor envelope immutable for each model version, so a new context whose C4
     * differs needs a new model version before the Sensor's occupancy can be certified again.
     */
    @Test
    void aChangedC4UnderTheSameModelVersionCannotReuseTheSensorEnvelope() throws Exception {
        prepareObservedSensor();
        Thread.sleep(1_100); // the fixture's C4 carries the current second
        install(2L, 1L, desired, null);

        assertCode("CAPACITY_MODEL_CONFLICT", this::envelope);
    }

    @Test
    void anEntityOutsideTheContextIsRefusedAndNothingIsReserved() throws Exception {
        prepareObservedSensor();

        assertCode("WORKLOAD_PLAN_UNQUALIFIED", () -> preview(UUID.randomUUID()));
        assertEquals(0, reservations());
    }

    @Test
    void aRevokedContextIsRefusedAndNothingIsReserved() throws Exception {
        prepareObservedSensor();
        tx.executeWithoutResult(s -> contexts.revokeContext(deployment, tenant, 1L, "a1b-capacity", "tester"));

        assertCode("ENG_CONTEXT_REVOKED", () -> tx.executeWithoutResult(
                s -> capacity().reserve(tenant, entity, sensor, snapshot(), "a1b")));
        assertEquals(0, reservations());
    }

    @Test
    void anApprovedControlConfigurationThatIsNotTheC4OneIsRefused() throws Exception {
        approvedControlChecksum = sha256("another-control-configuration".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        install(1L, null, approveRow(), null);

        assertCode("WORKLOAD_CONTROL_UNQUALIFIED", () -> publish(2));
    }

    @Test
    void aQuestionWithoutABoundContextIsRefused() throws Exception {
        install(1L, null, approveRow(), null);

        assertCode("WORKLOAD_MODEL_UNAVAILABLE", () -> tx.executeWithoutResult(
                s -> spring.getBean(WorkloadCapacityAuthority.class).locked("v1")));
    }

    @Test
    void aProfileRevisionOfTheApprovedPlanCanBePublished() throws Exception {
        install(1L, null, approveRow(), null);

        publish(2);

        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM platform.monitoring_profile_revision "
                + "WHERE tenant_id=:t", Map.of("t", tenant), Integer.class));
    }

    @Test
    void everyCapacityEntrypointLocksTheDeploymentBeforeTheTenant() throws Exception {
        prepareObservedSensor();
        var preflight = spring.getBean(ProvisioningPreflightService.class);
        var request = new ProvisioningPreflightService.Request(1, "a1b",
                new ProvisioningAuthority.Selection(profile, 1, sensor, null));
        Map<String, Runnable> entrypoints = Map.of(
                "preview", () -> preview(entity),
                "publish", () -> publish(3),
                "envelope", this::envelope,
                "measured", this::measured,
                "preflight", () -> assertCode("RESOURCE_NOT_FOUND",
                        () -> preflight.activate(tenant, UUID.randomUUID(), request, "a1b-key", "a1b")));
        for (var entry : entrypoints.entrySet()) {
            var pool = Executors.newSingleThreadExecutor();
            try (var holder = pg.dataSource().getConnection()) {
                holder.setAutoCommit(false);
                lockRow(holder, "SELECT 1 FROM platform.licence_deployment WHERE deployment_id=? FOR UPDATE", deployment);
                Future<?> waiting = pool.submit(entry.getValue());
                awaitLockWaiter();
                assertTrue(free("SELECT 1 FROM platform.tenant WHERE tenant_id=? FOR UPDATE NOWAIT", tenant),
                        entry.getKey() + " took the tenant before the deployment");
                holder.commit();
                waiting.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ---- helpers ----

    private String desired;

    /** Approved assignment, installed context, applied control state and fresh observations. */
    private void prepareObservedSensor() throws Exception {
        desired = approveRow();
        sql("UPDATE platform.sensor_recurring_state SET applied_generation=desired_generation, "
                + "applied_checksum=desired_checksum WHERE tenant_id=:t", Map.of("t", tenant));
        sql("INSERT INTO platform.sensor_control_state(tenant_id,sensor_id,desired_schema_version,desired_generation,"
                + "desired_checksum,desired_config_json,desired_by,desired_at,applied_generation,applied_checksum,"
                + "applied_at,observed_generation,updated_at) VALUES (:t,:s,1,1,:c,CAST(:j AS jsonb),'test',"
                + "clock_timestamp(),1,:c,clock_timestamp(),0,clock_timestamp())",
                Map.of("t", tenant, "s", sensor, "c", approvedControlChecksum,
                        "j", SensorControlDesiredConfigJson.toJson(QualifiedWorkloadFixtures.control())));
        install(1L, null, desired, null);
        observe();
    }

    private void observe() {
        Instant now = databaseNow();
        tx.executeWithoutResult(s -> {
            budgets().recordCoreStorage("core-vol", 100_000_000L, 0L, now, now.plusSeconds(60));
            budgets().recordSensorStorage(authority(), "sensor-vol", 100_000_000L, 0L, now, now.plusSeconds(60));
        });
        envelope();
        measured();
    }

    private void envelope() {
        String artifact = jdbc.queryForObject("SELECT encode(sha256(captured_bytes),'hex') "
                + "FROM platform.eng_lab_context_artifact WHERE context_uuid=:c AND artifact_kind='c4_artifact'",
                Map.of("c", contextUuid), String.class);
        Instant limit = contextLimit();
        tx.executeWithoutResult(s -> budgets().configureSensorEnvelope(
                tenant, sensor, "v1", new BigDecimal("100"), "sha256:" + artifact, limit));
    }

    private void measured() {
        Instant now = databaseNow();
        tx.executeWithoutResult(s -> budgets().recordMeasuredSensorCapacity(authority(), "v1", 1, desired, 1,
                approvedControlChecksum, new WorkloadCapacityAuthority.SchedulerObservation("RUNNING", 0, 0, 1, 0, 2, 8),
                now, now.plusSeconds(60)));
    }

    private Instant databaseNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), java.sql.Timestamp.class).toInstant();
    }

    private ProvisioningResourceBudgetService budgets() {
        return spring.getBean(ProvisioningResourceBudgetService.class);
    }

    private ProvisioningCapacityService capacity() {
        return spring.getBean(ProvisioningCapacityService.class);
    }

    private MonitoringProfileService.ProfileDefinition definition() {
        try {
            return json.readValue(PROFILE, MonitoringProfileService.ProfileDefinition.class);
        } catch (java.io.IOException ex) {
            throw new AssertionError(ex);
        }
    }

    private MonitoringProfileService.ProfileSnapshot snapshot() {
        return new MonitoringProfileService.ProfileSnapshot(tenant, profile, 1, profileDigest, definition());
    }

    private void preview(UUID forEntity) {
        tx.executeWithoutResult(s -> capacity().preview(tenant, forEntity, sensor, snapshot(), "a1b"));
    }

    private void publish(long version) {
        tx.executeWithoutResult(s -> spring.getBean(MonitoringProfileService.class)
                .publish(tenant, profile, version, definition(), "a1b", "a1b"));
    }

    private int reservations() {
        return jdbc.queryForObject("SELECT count(*) FROM platform.provisioning_capacity_reservation WHERE tenant_id=:t",
                Map.of("t", tenant), Integer.class);
    }
}
