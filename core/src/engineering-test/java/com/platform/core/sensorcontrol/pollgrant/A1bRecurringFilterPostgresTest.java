package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.core.controller.SensorRecurringScheduleController;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The Sensor's recurring desired-state pull through whatever controller the build compiled, against real
 * PostgreSQL. Built unwired, the product controller delivers every persisted row and these tests fail.
 *
 * <p>TEST_ONLY. The client certificate and its resolution are stand-ins; the approval context, the
 * assignments and their checksums are the real ones.
 */
@Tag("postgres")
class A1bRecurringFilterPostgresTest extends A1bPostgresFixture {

    @Test
    void anApprovedSnapshotIsDeliveredUnchanged() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);

        JsonNode delivered = pull();
        assertEquals(1, delivered.get("generation").asLong());
        assertEquals(approved, delivered.get("checksum").asText());
        assertEquals(1, delivered.get("definitions").size());
    }

    @Test
    void aRowOutsideThePlanSetWithholdsTheWholeSnapshotAndKeepsTheRows() throws Exception {
        approveRow();
        copyRow("assign-extra", "mon-not-approved", entity);
        String both = storeChecksum();
        install(1L, null, both, null);

        assertWithheld(pull());
        assertEquals(2, assignmentCount());
    }

    @Test
    void aRowThatDiffersFromTheApprovedProfileIsWithheldEvenWithAnApprovedChecksum() throws Exception {
        approveRow();
        sql("UPDATE platform.sensor_recurring_assignment SET cadence_ms=60000, freshness_ms=120000 WHERE tenant_id=:t",
                Map.of("t", tenant));
        install(1L, null, storeChecksum(), null);

        assertWithheld(pull());
    }

    @Test
    void aChangedDesiredStateIsWithheldAndAReturnToTheApprovedStateIsDeliveredAtANewGeneration() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);
        copyRow("assign-extra", "mon-not-approved", entity);
        nextGeneration();
        storeChecksum();
        assertWithheld(pull());

        sql("DELETE FROM platform.sensor_recurring_assignment WHERE tenant_id=:t AND assignment_id='assign-extra'",
                Map.of("t", tenant));
        nextGeneration();
        assertEquals(approved, storeChecksum());
        JsonNode delivered = pull();
        assertEquals(3, delivered.get("generation").asLong());
        assertEquals(approved, delivered.get("checksum").asText());
    }

    @Test
    void withoutAnInstalledContextNothingIsDelivered() {
        approveRow();

        assertWithheld(pull());
        assertEquals(1, assignmentCount());
    }

    @Test
    void aRevokedContextWithholdsAndDeletesNothing() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);
        tx.executeWithoutResult(s -> contexts.revokeContext(deployment, tenant, 1L, "a1b-filter", "tester"));

        assertWithheld(pull());
        assertEquals(1, assignmentCount());
    }

    @Test
    void anExpiredContextWithholds() throws Exception {
        contextLifetimeSeconds = 4;
        String approved = approveRow();
        install(1L, null, approved, null);
        assertEquals(1, pull().get("definitions").size());

        Thread.sleep(5_000);
        assertWithheld(pull());
    }

    @Test
    void anotherSensorOfTheTenantGetsNothing() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);
        String other = sensor + "-other";
        UUID otherCredential = UUID.randomUUID();
        String otherPrint = sha256(other.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        seedSensor(other, otherCredential, otherPrint);
        seedAssignment(other, "assign-other-sensor", entity);
        sensor = other;
        credential = otherCredential;
        fingerprint = otherPrint;

        assertWithheld(pull());
    }

    @Test
    void theExistingScopeCleanupStillCommitsWhenTheContextRefuses() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);
        tx.executeWithoutResult(s -> contexts.revokeContext(deployment, tenant, 1L, "a1b-cleanup", "tester"));
        copyRow("assign-gone", MONITOR, UUID.randomUUID());

        assertWithheld(pull());
        assertEquals(1, assignmentCount());
        assertEquals(2, jdbc.queryForObject("SELECT desired_generation FROM platform.sensor_recurring_state "
                + "WHERE tenant_id=:t", Map.of("t", tenant), Long.class));
    }

    @Test
    void aSnapshotWithNoDefinitionsAddsNoWorkAndIsDelivered() throws Exception {
        install(1L, null, approveRow(), null);
        sql("DELETE FROM platform.sensor_recurring_assignment WHERE tenant_id=:t", Map.of("t", tenant));
        nextGeneration();
        storeChecksum();

        JsonNode delivered = pull();
        assertEquals(2, delivered.get("generation").asLong());
        assertEquals(0, delivered.get("definitions").size());
    }

    /** CC484-05: a replay does not compare bindingPins, so the first pin stays in force. */
    @Test
    void theAssignmentPinOfTheFirstInstallGovernsAfterAReplayWithAnotherPin() throws Exception {
        String approved = approveRow();
        Fixture same = fixture(1L, approved);
        install(same, null, approved, "assign-other");
        assertWithheld(pull());

        install(same, null, approved, ASSIGNMENT);
        assertWithheld(pull());
    }

    @Test
    void theDeploymentIsLockedBeforeTheTenant() throws Exception {
        String approved = approveRow();
        install(1L, null, approved, null);
        var pool = Executors.newSingleThreadExecutor();
        try (var holder = pg.dataSource().getConnection()) {
            holder.setAutoCommit(false);
            lockRow(holder, "SELECT 1 FROM platform.licence_deployment WHERE deployment_id=? FOR UPDATE", deployment);
            Future<JsonNode> waiting = pool.submit(this::pull);
            awaitLockWaiter();
            assertTrue(free("SELECT 1 FROM platform.tenant WHERE tenant_id=? FOR UPDATE NOWAIT", tenant));
            holder.commit();
            assertEquals(1, waiting.get(20, TimeUnit.SECONDS).get("definitions").size());
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode pull() {
        var request = mock(HttpServletRequest.class);
        when(request.getAttribute("jakarta.servlet.request.X509Certificate"))
                .thenReturn(new X509Certificate[] {mock(X509Certificate.class)});
        var response = spring.getBean(SensorRecurringScheduleController.class).desiredState(request);
        assertEquals(200, response.getStatusCode().value());
        return json.valueToTree(response.getBody());
    }

    private static void assertWithheld(JsonNode delivered) {
        assertEquals(0, delivered.get("definitions").size(), delivered.toString());
        assertEquals(0, delivered.get("generation").asLong(), delivered.toString());
        assertTrue(delivered.path("checksum").isNull() || delivered.path("checksum").isMissingNode(),
                delivered.toString());
    }

    private void copyRow(String assignmentId, String monitor, UUID onEntity) {
        sql("INSERT INTO platform.sensor_recurring_assignment(tenant_id,sensor_id,assignment_id,entity_id,"
                + "monitor_definition_id,scheduling_class,execution_class,cadence_ms,freshness_ms,phase_version,"
                + "execution_timeout_ms,credential_profile_ref,protocol,protocol_params_json,assigned_by,assigned_at) "
                + "SELECT tenant_id,sensor_id,:a,:e,:m,scheduling_class,execution_class,cadence_ms,freshness_ms,"
                + "phase_version,execution_timeout_ms,credential_profile_ref,protocol,protocol_params_json,assigned_by,"
                + "assigned_at FROM platform.sensor_recurring_assignment WHERE tenant_id=:t AND assignment_id=:o",
                Map.of("a", assignmentId, "e", onEntity.toString(), "m", monitor, "t", tenant, "o", ASSIGNMENT));
    }

    private void nextGeneration() {
        sql("UPDATE platform.sensor_recurring_state SET desired_generation=desired_generation+1 WHERE tenant_id=:t",
                Map.of("t", tenant));
    }

    private int assignmentCount() {
        return jdbc.queryForObject("SELECT count(*) FROM platform.sensor_recurring_assignment WHERE tenant_id=:t "
                + "AND sensor_id=:s", Map.of("t", tenant, "s", sensor), Integer.class);
    }
}
