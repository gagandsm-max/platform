package com.platform.core.sensorcontrol.pollgrant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EntitlementAdmissionService;
import com.platform.core.domain.licensing.engineering.BoundedEvidenceReader;
import com.platform.core.domain.licensing.engineering.ContextInstallMetadata;
import com.platform.core.domain.licensing.engineering.ContextInstallResult;
import com.platform.core.domain.licensing.engineering.EngineeringContextSchema;
import com.platform.core.domain.licensing.engineering.EngineeringContextService;
import com.platform.core.domain.licensing.engineering.LabApprovalContext;
import com.platform.core.domain.licensing.engineering.PostgresEngineeringContextService;
import com.platform.core.domain.provisioningprofile.MonitoringProfileService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadFixtures;
import com.platform.core.domain.recurring.RecurringAssignment;
import com.platform.core.ingestion.authority.ResolvedSensorAuthority;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A1b hooks on issue, bind and lease against real PostgreSQL, through the selected Spring
 * configurations with real transaction proxies and the real #484 store.
 *
 * <p>TEST_ONLY. Signed commercial licensing is NOT exercised: EntitlementAdmissionService is a
 * stand-in. Keys are thrown away in memory. The Sensor desired-state checksum and the plan digest are
 * two different values, as a real Sensor sends them (CC484-08, fixed by #484 push 7).
 */
@Tag("postgres")
class A1bGrantLeaseAssociationPostgresTest extends A1bPostgresFixture {
    // ---- API-R2-02 ----

    @Test
    void standaloneIssueRecordsItsAssociationInTheSameTransaction() throws Exception {
        install(1L, null, desired, null);
        SensorPollGrant grant = tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint)));

        var row = one("SELECT * FROM platform.eng_lab_poll_grant_context WHERE grant_id=:g", grant.grantId());
        assertEquals(tenant, row.get("tenant_id"));
        assertEquals(sensor, row.get("sensor_id"));
        assertEquals(deployment, row.get("deployment_id"));
        assertEquals(contextUuid, row.get("context_uuid"));
        assertEquals(1L, row.get("context_revision"));
        assertEquals(BINDING, row.get("binding_id"));
        assertEquals(entity, row.get("entity_id"));
        assertEquals("SNMP", row.get("protocol"));
        assertEquals(MONITOR, row.get("monitor_definition_id"));
        assertEquals(1L, row.get("assignment_generation"));
        assertEquals(desired, row.get("plan_checksum"));
    }

    // ---- API-R2-01 ----

    @Test
    void claimRecordsIssuedBoundAndLeaseTuplesAndTheLeaseStaysUsable() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);

        var issued = one("SELECT * FROM platform.eng_lab_poll_grant_context WHERE grant_id=:g", lease.grantId());
        var binding = one("SELECT * FROM platform.eng_lab_poll_grant_binding_context WHERE grant_id=:g", lease.grantId());
        var leased = one("SELECT * FROM platform.eng_lab_poll_lease_context WHERE grant_id=:g", lease.grantId());
        for (var row : List.of(issued, binding, leased)) {
            assertEquals(tenant, row.get("tenant_id"));
            assertEquals(sensor, row.get("sensor_id"));
            assertEquals(contextUuid, row.get("context_uuid"));
            assertEquals(1L, row.get("context_revision"));
        }
        assertEquals(BINDING, issued.get("binding_id"));
        assertEquals(BINDING, binding.get("binding_id"));
        assertEquals(ASSIGNMENT, binding.get("assignment_id"));
        assertEquals(desired, binding.get("plan_checksum"));
        assertEquals(lease.leaseId(), leased.get("lease_id"));

        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());
        assertEquals(lease.grantId(), execution.authorize(authority(), lease.grantId(), lease.leaseId(), proof).lease().grantId());
        assertEquals(lease.leaseId(), execution.renew(authority(), lease.leaseId(), proof).leaseId());
        assertEquals(lease.grantId(), execution.view(authority(), lease.leaseId(), proof).grantId());
        assertEquals(lease.grantId(), bound.requireBoundGrant(authority(), lease.grantId()).grant().grantId());
    }

    @Test
    void supersededContextRefusesEveryLiveUseAndStillAllowsCancel() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);
        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());
        install(2L, 1L, desired, null);

        assertCode("ENG_CONTEXT_STALE_REVISION", () -> bound.requireBoundGrant(authority(), lease.grantId()));
        assertCode("ENG_CONTEXT_STALE_REVISION",
                () -> execution.authorize(authority(), lease.grantId(), lease.leaseId(), proof));
        assertCode("ENG_CONTEXT_STALE_REVISION", () -> execution.renew(authority(), lease.leaseId(), proof));
        assertCode("ENG_CONTEXT_STALE_REVISION", () -> execution.view(authority(), lease.leaseId(), proof));
        // Disposal path: no live context required.
        assertEquals("CANCELLED", execution.cancel(authority(), lease.leaseId(), proof).status());
    }

    @Test
    void aLeaseWithoutItsOwnAssociationIsRefused() throws Exception {
        install(1L, null, desired, null);
        sql("INSERT INTO platform.sensor_execution_incarnation(incarnation_id,tenant_id,sensor_id,incarnation_generation,"
                + "status,activated_at,created_at,updated_at) VALUES (:i,:t,:s,1,'ACTIVE',clock_timestamp(),"
                + "clock_timestamp(),clock_timestamp())", Map.of("i", UUID.randomUUID(), "t", tenant, "s", sensor));
        SensorPollGrant grant = tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint)));
        bound.bindIssuedGrant(authority(), grant.grantId(), ASSIGNMENT, desired);
        var lease = new SensorPollLease(UUID.randomUUID(), tenant, sensor, entity, MONITOR, "SNMP", grant.grantId(),
                UUID.randomUUID(), UUID.randomUUID(), 1, grant.windowStart(), grant.windowEnd(), "HELD");
        var leases = spring.getBean(SensorPollLeaseRepository.class);
        tx.executeWithoutResult(status -> {
            leases.lockTenant(tenant);
            leases.insert(lease);
        });

        assertCode("ENG_CONTEXT_ASSOCIATION_MISSING", () -> execution.authorize(authority(), grant.grantId(),
                lease.leaseId(), new SensorPollExecutionService.Proof(lease.ownerId(), lease.token())));
    }

    @Test
    void revokedContextRefusesIssueAndClaimAndLeavesNoRows() throws Exception {
        install(1L, null, desired, null);
        tx.executeWithoutResult(status -> contexts.revokeContext(deployment, tenant, 1L, "a1b", "tester"));

        assertCode("ENG_CONTEXT_REVOKED",
                () -> tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint))));
        assertCode("ENG_CONTEXT_REVOKED", () -> claim(desired));
        assertNoGrantOrLease();
    }

    @Test
    void anotherSensorOfTheSameTenantIsRefused() throws Exception {
        install(1L, null, desired, null);
        String other = sensor + "-x";
        seedSensor(other, UUID.randomUUID(), sha256(other.getBytes(StandardCharsets.UTF_8)));

        assertCode("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                () -> tx.execute(status -> issuer.issue(issueRequest(other, entity, endpoint))));
        assertNoGrantOrLease();
    }

    @Test
    void anEntityOutsideTheApprovalIsRefused() throws Exception {
        install(1L, null, desired, null);
        UUID outside = UUID.randomUUID();
        UUID outsideEndpoint = seedEntity(outside, "192.0.2.2");

        assertCode("ENG_CONTEXT_PLAN_MISMATCH",
                () -> tx.execute(status -> issuer.issue(issueRequest(sensor, outside, outsideEndpoint))));
        assertNoGrantOrLease();
    }

    /** CC484-05: a replay does not compare binding pins. The consumer must keep using the stored pin. */
    @Test
    void cc48405ReplayWithADifferentPinIsReportedAsReplayAndTheStoredPinStillGoverns() throws Exception {
        Fixture approved = fixture(1L, desired);
        ContextInstallResult first = install(approved, null, desired, "assign-other");
        assertFalse(first.idempotentReplay());
        ContextInstallResult replay = install(approved, null, desired, ASSIGNMENT);
        assertTrue(replay.idempotentReplay());

        assertCode("ENG_CONTEXT_ASSOCIATION_CONFLICT", () -> claim(desired));
        assertNoGrantOrLease();
    }

    /** CC484-08: a claim carries the Sensor's desired-state checksum, never the plan digest. */
    @Test
    void cc48408ClaimCarriesTheDesiredStateChecksumAndThePlanDigestStaysPinned() throws Exception {
        assertNotEquals(planSha, desired);
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);

        var stored = one("SELECT pb.plan_sha256, pb.desired_recurring_checksum, pgc.plan_checksum "
                + "FROM platform.eng_lab_poll_grant_context pgc JOIN platform.eng_lab_context_plan_binding pb "
                + "ON pb.context_uuid=pgc.context_uuid AND pb.binding_id=pgc.binding_id WHERE pgc.grant_id=:g",
                lease.grantId());
        assertEquals(planSha, stored.get("plan_sha256"));
        assertEquals(desired, stored.get("desired_recurring_checksum"));
        assertEquals(desired, stored.get("plan_checksum"));
    }

    @Test
    void cc48408ADesiredStateTheContextDidNotApproveIsRefused() throws Exception {
        install(1L, null, desired, null);
        String changed = sha256("changed-recurring-state".getBytes(StandardCharsets.UTF_8));
        desiredChecksum(changed);

        assertCode("ENG_CONTEXT_ASSOCIATION_CONFLICT", () -> claim(changed));
        assertNoGrantOrLease();
    }

    // ---- API-R2-03: the context bound is an earlier cutoff with no grace ----

    @Test
    void claimAndRenewNeverSetADeadlinePastTheContext() throws Exception {
        contextLifetimeSeconds = 45;
        install(1L, null, desired, null);
        Instant limit = contextLimit();

        SensorPollLease lease = claim(desired);
        var grant = bound.requireBoundGrant(authority(), lease.grantId()).grant();
        assertEquals(limit, grant.windowEnd());
        assertEquals(limit, lease.expiresAt(), "the 60 s execution timeout must be cut to the context limit");
        var renewed = execution.renew(authority(), lease.leaseId(),
                new SensorPollExecutionService.Proof(lease.ownerId(), lease.token()));
        assertEquals(limit, renewed.expiresAt());
    }

    @Test
    void aStandaloneGrantWindowThatOutlivesTheContextIsRefused() throws Exception {
        contextLifetimeSeconds = 45;
        install(1L, null, desired, null);

        assertCode("ENG_CONTEXT_EXPIRED",
                () -> tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint))));
        assertNoGrantOrLease();
    }

    @Test
    void renewalNeverPassesTheCommercialBoundThatAppliesNow() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);
        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());

        commercialLimit = lease.expiresAt();
        assertEquals(lease.expiresAt(), execution.renew(authority(), lease.leaseId(), proof).expiresAt(),
                "renewal must not extend past the current commercial bound");

        commercialLimit = lease.expiresAt().minusSeconds(10);
        var refused = assertThrows(com.platform.core.sensorcontrol.SensorControlException.class,
                () -> execution.renew(authority(), lease.leaseId(), proof));
        assertEquals("ERR_POLL_LEASE_UNAVAILABLE", refused.getCode());
    }

    // ---- API-R2-05: the context boundary comes before any tenant or Sensor lock ----

    @Test
    void noEntrypointHoldsATenantOrSensorLockWhileWaitingForTheDeployment() throws Exception {
        install(1L, null, desired, null);
        SensorPollLease lease = claim(desired);
        var proof = new SensorPollExecutionService.Proof(lease.ownerId(), lease.token());
        Map<String, org.junit.jupiter.api.function.Executable> entrypoints = new LinkedHashMap<>();
        entrypoints.put("issue", () -> tx.execute(status -> issuer.issue(issueRequest(sensor, entity, endpoint))));
        entrypoints.put("bind", () -> bound.bindIssuedGrant(authority(), lease.grantId(), ASSIGNMENT, desired));
        entrypoints.put("requireBoundGrant", () -> bound.requireBoundGrant(authority(), lease.grantId()));
        entrypoints.put("claim", () -> claim(desired));
        entrypoints.put("authorize", () -> execution.authorize(authority(), lease.grantId(), lease.leaseId(), proof));
        entrypoints.put("renew", () -> execution.renew(authority(), lease.leaseId(), proof));
        entrypoints.put("view", () -> execution.view(authority(), lease.leaseId(), proof));

        var broken = new ArrayList<String>();
        for (var entrypoint : entrypoints.entrySet()) {
            var pool = Executors.newSingleThreadExecutor();
            try (var holder = pg.dataSource().getConnection()) {
                holder.setAutoCommit(false);
                lockRow(holder, "SELECT 1 FROM platform.licence_deployment WHERE deployment_id=? FOR UPDATE", deployment);
                Future<?> call = pool.submit(() -> {
                    try {
                        entrypoint.getValue().execute();
                    } catch (Throwable ignored) {
                        // The outcome is not under test (bind and claim refuse duplicates); lock order is.
                    }
                });
                awaitLockWaiter();
                if (!free("SELECT 1 FROM platform.tenant WHERE tenant_id=? FOR UPDATE NOWAIT", tenant)) {
                    broken.add(entrypoint.getKey() + " holds the tenant row");
                }
                if (!free("SELECT 1 FROM platform.sensor WHERE sensor_id=? FOR UPDATE NOWAIT", sensor)) {
                    broken.add(entrypoint.getKey() + " holds the Sensor row");
                }
                holder.rollback();
                call.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals(List.of(), broken);
    }

    // ---- O1 / O2 ----

    @Test
    void aClaimWaitingBehindARevokeIsRefusedAndWritesNothing() throws Exception {
        install(1L, null, desired, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<SensorPollLease> claiming = tx.execute(status -> {
                contexts.revokeContext(deployment, tenant, 1L, "a1b-o2", "tester");
                Future<SensorPollLease> waiting = pool.submit(() -> claim(desired));
                awaitLockWaiter();
                return waiting;
            });
            var failure = assertThrows(ExecutionException.class, () -> claiming.get(20, TimeUnit.SECONDS));
            assertEquals("ENG_CONTEXT_REVOKED", ((DomainException) failure.getCause()).getCode());
            assertNoGrantOrLease();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aClaimWaitingBehindASupersedeRunsUnderTheNewRevision() throws Exception {
        install(1L, null, desired, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<SensorPollLease> claiming = tx.execute(status -> {
                try {
                    install(2L, 1L, desired, null);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
                Future<SensorPollLease> waiting = pool.submit(() -> claim(desired));
                awaitLockWaiter();
                return waiting;
            });
            SensorPollLease lease = claiming.get(20, TimeUnit.SECONDS);
            var row = one("SELECT * FROM platform.eng_lab_poll_lease_context WHERE grant_id=:g", lease.grantId());
            assertEquals(2L, row.get("context_revision"));
            assertEquals(contextUuid, row.get("context_uuid"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRevokeWaitingBehindAnIssueDoesNotUndoItButStopsItsUse() throws Exception {
        install(1L, null, desired, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var revoke = new AtomicReference<Future<?>>();
            SensorPollGrant grant = tx.execute(status -> {
                SensorPollGrant issued = issuer.issue(issueRequest(sensor, entity, endpoint));
                revoke.set(pool.submit(() -> tx.execute(inner ->
                        contexts.revokeContext(deployment, tenant, 1L, "a1b-o1", "tester"))));
                awaitLockWaiter();
                return issued;
            });
            revoke.get().get(20, TimeUnit.SECONDS);
            assertNotNull(one("SELECT * FROM platform.eng_lab_poll_grant_context WHERE grant_id=:g", grant.grantId()));
            assertCode("ENG_CONTEXT_REVOKED", () -> bound.requireBoundGrant(authority(), grant.grantId()));
        } finally {
            pool.shutdownNow();
        }
    }
}
