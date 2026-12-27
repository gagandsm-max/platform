package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EffectiveGrantVerifier;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PostgreSQL persistence, complete evidence capture, producer-bound freshness,
 * changed-approval supersession, issued->bound binding_id identity, O1/O2 concurrency,
 * beforeCommit expiry/fault controls, and export suite for #484 Push 3.
 * Variant-safe under both {@code -Prelease} and {@code -Pengineering}.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EngineeringContextPostgresIntegrationTest {
    private static final String PREFIX = "com.platform.core.domain.licensing.engineering.";

    private PostgresTestSupport pg;
    private NamedParameterJdbcTemplate jdbc;
    private TransactionTemplate tx;

    private UUID tenantId;
    private UUID depId;
    private UUID entityId;
    private UUID entityId2;
    private UUID endpointId;
    private UUID endpointId2;
    private UUID profileId;
    private UUID credProfileId;
    private UUID incId;
    private String sensorId;
    private byte[] spki;
    private String spkiSha;
    private String proofSha;
    private String realPlanSha;
    private String profileDigest;
    private String realDesiredChecksum;

    private UUID cidRev1;
    private UUID cidRev2;
    private UUID cidRev3;
    private String digestRev1;
    private String digestRev2;
    private String digestRev3;
    private Instant trustValidFrom;
    private FixtureBundle fixtureRev1;
    private final Set<Integer> executedEngineeringOrders = ConcurrentHashMap.newKeySet();

    private static boolean isEngineeringBuild() {
        return EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");
    }

    @BeforeAll
    void setup() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        jdbc = pg.namedJdbc();
        tx = pg.tx();

        jdbc.update("UPDATE platform.licence_deployment SET active = FALSE WHERE active", Map.of());
        Class.forName(PREFIX + "EngineeringContextSchema")
                .getMethod("ensureSchema", NamedParameterJdbcTemplate.class)
                .invoke(null, jdbc);

        tenantId = UUID.randomUUID();
        depId = UUID.randomUUID();
        entityId = UUID.randomUUID();
        entityId2 = UUID.randomUUID();
        profileId = UUID.randomUUID();
        credProfileId = UUID.randomUUID();
        sensorId = "sensor-pg-" + tenantId.toString().substring(0, 8);
        trustValidFrom = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600);
        spki = p256Spki();
        spkiSha = sha256(spki);
        proofSha = sha256("pg-proof".getBytes(StandardCharsets.UTF_8));

        seedBaseTopology();
        endpointId = seedEndpoint(entityId, "10.0.0.1");
        endpointId2 = seedEndpoint(entityId2, "10.0.0.2");
        incId = seedIncarnation();
        seedProfileCredentialAndTamperedRecurringAssignment();
    }

    @AfterAll
    void teardown() {
        try {
            if (isEngineeringBuild()) {
                assertEquals(7, executedEngineeringOrders.size(),
                        "All 7 engineering PostgreSQL test methods must execute, observed=" + executedEngineeringOrders);
                System.out.println("ENGINEERING_POSTGRES_EXECUTION_VERIFIED methods=" + executedEngineeringOrders.size());
            }
        } finally {
            if (pg != null) {
                try {
                    pg.jdbc().execute("DROP TRIGGER IF EXISTS trg_eng_require_grant_context ON platform.sensor_poll_grant");
                    pg.jdbc().execute("""
                            DROP TABLE IF EXISTS
                                platform.eng_lab_poll_lease_context,
                                platform.eng_lab_poll_grant_binding_context,
                                platform.eng_lab_poll_grant_context,
                                platform.eng_lab_context_revocation,
                                platform.eng_lab_context_artifact,
                                platform.eng_lab_context_alternative_group,
                                platform.eng_lab_context_plan_binding,
                                platform.eng_lab_context_entity,
                                platform.eng_lab_context_head,
                                platform.eng_lab_context_revision
                            CASCADE
                            """);
                    pg.jdbc().update("UPDATE platform.licence_deployment SET active = FALSE WHERE deployment_id = ?", depId);
                } catch (Exception ignored) {
                    // ignore if ephemeral container already stopping
                }
                pg.stop();
            }
        }
    }

    @Test
    @Order(1)
    void completeEvidenceCaptureAndProducerBoundFreshnessEnforcedBeforeWrites() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> ctxCls = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");
        Method install = svcCls.getMethod("installOrSupersede", ctxCls, Map.class, Collection.class,
                boolean.class, boolean.class, String.class, Map.class, metaCls);
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant c4ValidUntil = now.plusSeconds(86_400);
        // R484-19-01: missing required evidence (only c4_artifact) MUST fail BEFORE any JDBC mutation
        FixtureBundle valid = createFixture("r1", 1L, now, now.plusSeconds(4 * 86_400),
                now.plusSeconds(3 * 86_400), c4ValidUntil, null, false, C4Mode.NORMAL);
        Map<String, Object> incompleteMap = Map.of("c4_artifact", valid.captured().get("c4_artifact"));
        DomainException missingEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, incompleteMap,
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("LICENCE_APPROVAL_INVALID", missingEx.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // Extra unpinned artifact key MUST fail BEFORE writes
        Map<String, Object> extraMap = new LinkedHashMap<>(valid.captured());
        extraMap.put("manifest", valid.captured().get("formula_basis"));
        DomainException extraEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, extraMap,
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("LICENCE_APPROVAL_INVALID", extraEx.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // Mislabelled artifact key MUST fail BEFORE writes
        Map<String, Object> swappedMap = new LinkedHashMap<>(valid.captured());
        swappedMap.put("formula_basis", valid.captured().get("c4_artifact"));
        DomainException swappedEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, swappedMap,
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("LICENCE_APPROVAL_INVALID", swappedEx.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // Tampered bytes (ref matches but bytes altered) MUST fail BEFORE writes
        Map<String, Object> tamperedMap = new LinkedHashMap<>(valid.captured());
        Object basisRef = tamperedMap.get("formula_basis").getClass().getMethod("ref").invoke(tamperedMap.get("formula_basis"));
        Object tamperedCap = Class.forName(PREFIX + "BoundedEvidenceReader$CapturedEvidence")
                .getConstructor(Class.forName(PREFIX + "LabApprovalContext$EvidenceRef"), byte[].class)
                .newInstance(basisRef, "{\"tampered\":true}".getBytes(StandardCharsets.UTF_8));
        tamperedMap.put("formula_basis", tamperedCap);
        DomainException tamperedEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, tamperedMap,
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("LICENCE_APPROVAL_INVALID", tamperedEx.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // R484-19-02: absent C4 validUntil + metadata override MUST fail
        FixtureBundle noC4Valid = createFixture("r1-noc4", 1L, now, now.plusSeconds(4 * 86_400),
                now.plusSeconds(3 * 86_400), c4ValidUntil, null, false, C4Mode.OMIT_VALID_UNTIL);
        DomainException noC4Ex = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, noC4Valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, noC4Valid.captured(),
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), c4ValidUntil, null, false))));
        assertEquals("ENG_CONTEXT_INVALID", noC4Ex.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // R484-19-02: absent C4 observation bound + metadata override MUST fail
        DomainException obsOverrideEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, valid.captured(),
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), null, now.plusSeconds(600), false))));
        assertEquals("ENG_CONTEXT_INVALID", obsOverrideEx.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // R484-19-02: contradictory snake/camel aliases in C4 MUST fail
        FixtureBundle dualC4 = createFixture("r1-dual", 1L, now, now.plusSeconds(4 * 86_400),
                now.plusSeconds(3 * 86_400), c4ValidUntil, null, false, C4Mode.DUAL_VALID_UNTIL_ALIASES);
        DomainException dualEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, dualC4.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, dualC4.captured(),
                newMeta(UUID.randomUUID(), null, 0L, sha256("d".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("ENG_CONTEXT_INVALID", dualEx.getCode());
        assertNoDeploymentOrContextRowsWritten();

        // Valid rev 1 install with ALL 3 captured artifacts and ABSENT observation bound (remains null)
        cidRev1 = UUID.randomUUID();
        fixtureRev1 = valid;
        digestRev1 = valid.digest();
        Object meta1 = newMeta(cidRev1, null, 0L, sha256("desired-1".getBytes(StandardCharsets.UTF_8)), null, null, false);
        Object res1 = tx.execute(st -> invokeUnchecked(install, svc, valid.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, valid.captured(), meta1));
        assertEquals(1L, res1.getClass().getMethod("contextRevision").invoke(res1));
        Object bounds1 = res1.getClass().getMethod("clockBounds").invoke(res1);
        assertNull(bounds1.getClass().getMethod("resourceObservationValidUntil").invoke(bounds1));
        assertEquals(3, jdbc.queryForObject(
                "SELECT count(*) FROM platform.eng_lab_context_artifact WHERE context_uuid=:cid",
                Map.of("cid", cidRev1), Integer.class));
        assertNull(jdbc.queryForObject(
                "SELECT resource_observation_valid_until FROM platform.eng_lab_context_revision WHERE context_uuid=:cid",
                Map.of("cid", cidRev1), java.sql.Timestamp.class));

        Object loaded = tx.execute(st -> invokeUnchecked(lookupMut, svc, tenantId));
        Object loadedBounds = loaded.getClass().getMethod("clockBounds").invoke(loaded);
        assertNull(loadedBounds.getClass().getMethod("resourceObservationValidUntil").invoke(loadedBounds));
        executedEngineeringOrders.add(1);
    }

    @Test
    @Order(2)
    void genuineChangedApprovalSupersessionRevokeAndReadonlyStaleHandleControls() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> ctxCls = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> handleCls = Class.forName(PREFIX + "ContextHandle");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");
        Method install = svcCls.getMethod("installOrSupersede", ctxCls, Map.class, Collection.class,
                boolean.class, boolean.class, String.class, Map.class, metaCls);
        Method revoke = svcCls.getMethod("revokeContext", UUID.class, UUID.class, long.class, String.class, String.class);
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);
        Method lookupRo = svcCls.getMethod("currentContextForReadOnly", UUID.class, UUID.class);
        Method recGrant = svcCls.getMethod("recordIssuedGrantContext",
                handleCls, UUID.class, String.class, UUID.class, String.class, String.class, long.class, String.class);
        Method recBound = svcCls.getMethod("recordBoundGrantContext",
                handleCls, UUID.class, String.class, String.class, long.class, String.class);
        Method recLease = svcCls.getMethod("recordLeaseContextAssociation", handleCls, UUID.class, UUID.class);
        Method reqCurrent = svcCls.getMethod("requireGrantLeaseContextCurrent", handleCls, UUID.class, UUID.class, String.class);

        // Idempotent replay on rev 1
        Object replay1 = tx.execute(st -> invokeUnchecked(install, svc,
                fixtureRev1.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fixtureRev1.captured(),
                newMeta(cidRev1, null, 0L, sha256("desired-1".getBytes(StandardCharsets.UTF_8)), null, null, false)));
        assertTrue((Boolean) replay1.getClass().getMethod("idempotentReplay").invoke(replay1));

        // Issue grant, bind, lease on rev 1 with realDesiredChecksum (distinct from realPlanSha!) and capture mutating + read-only handles
        UUID grantR1 = UUID.randomUUID();
        UUID leaseR1 = UUID.randomUUID();
        Object handleRev1Mut = tx.execute(st -> {
            Object h = invokeUnchecked(lookupMut, svc, tenantId);
            insertPollGrant(grantR1, entityId, 1L, "mon-snmp-if-in-octets", realDesiredChecksum);
            invokeUnchecked(recGrant, svc, h, grantR1, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 1L, realDesiredChecksum);
            insertExecutionBinding(grantR1, "assign-r1", 1L, realDesiredChecksum);
            invokeUnchecked(recBound, svc, h, grantR1, "bind-e1-01", "assign-r1", 1L, realDesiredChecksum);
            insertLease(leaseR1, entityId, grantR1, "mon-snmp-if-in-octets", 1L);
            invokeUnchecked(recLease, svc, h, leaseR1, grantR1);
            return h;
        });
        Object handleRev1Ro = tx.execute(st -> invokeUnchecked(lookupRo, svc, depId, tenantId));

        // Read-only handle MUST be refused at mutating association entrypoints
        UUID unusedGrant = UUID.randomUUID();
        DomainException roGrant = assertThrows(DomainException.class, () -> tx.execute(st ->
                invokeUnchecked(recGrant, svc, handleRev1Ro, unusedGrant, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 2L, realPlanSha)));
        assertEquals("ENG_CONTEXT_READONLY_HANDLE", roGrant.getCode());
        DomainException roBound = assertThrows(DomainException.class, () -> tx.execute(st ->
                invokeUnchecked(recBound, svc, handleRev1Ro, grantR1, "bind-e1-01", "assign-r1", 1L, realPlanSha)));
        assertEquals("ENG_CONTEXT_READONLY_HANDLE", roBound.getCode());
        DomainException roLease = assertThrows(DomainException.class, () -> tx.execute(st ->
                invokeUnchecked(recLease, svc, handleRev1Ro, leaseR1, grantR1)));
        assertEquals("ENG_CONTEXT_READONLY_HANDLE", roLease.getCode());

        // R484-19-03 & R484-21-01: changing trust key valid_from on supersession MUST fail LICENCE_TRUST_KEY_CONFLICT (identity preserved)
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        FixtureBundle badTrustValidFromFx = createFixture("r2-bad-vf", 2L, now, now.plusSeconds(5 * 86_400),
                now.plusSeconds(2 * 86_400), now.plusSeconds(36_000), now.plusSeconds(18_000),
                false, C4Mode.NORMAL, trustValidFrom.plusSeconds(60));
        DomainException badVfEx = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, badTrustValidFromFx.ctx(), Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, badTrustValidFromFx.captured(),
                newMeta(UUID.randomUUID(), 1L, 1L, sha256("desired-bad-vf".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("LICENCE_TRUST_KEY_CONFLICT", badVfEx.getCode());
        assertEquals(digestRev1, jdbc.queryForObject(
                "SELECT authority_evidence FROM platform.licence_deployment WHERE deployment_id=:d",
                Map.of("d", depId), String.class));

        // R484-19-03: genuine CHANGED approval with preserved frozen trust valid_from supersedes active rev 1 -> rev 2
        FixtureBundle fxRev2 = createFixture("r2-changed", 2L, now, now.plusSeconds(5 * 86_400),
                now.plusSeconds(2 * 86_400), now.plusSeconds(36_000), now.plusSeconds(18_000), false, C4Mode.NORMAL);
        cidRev2 = UUID.randomUUID();
        digestRev2 = fxRev2.digest();
        assertNotEquals(digestRev1, digestRev2);

        // Wrong expectedCurrentRevision on changed approval rolls back without mutating licence_deployment
        DomainException badLineage = assertThrows(DomainException.class, () -> tx.execute(st -> invokeUnchecked(
                install, svc, fxRev2.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fxRev2.captured(),
                newMeta(cidRev2, 99L, 1L, sha256("desired-2".getBytes(StandardCharsets.UTF_8)), null, null, false))));
        assertEquals("ENG_CONTEXT_LINEAGE_CONFLICT", badLineage.getCode());
        assertEquals(digestRev1, jdbc.queryForObject(
                "SELECT authority_evidence FROM platform.licence_deployment WHERE deployment_id=:d",
                Map.of("d", depId), String.class));

        // Genuine changed-approval supersession succeeds rev 1 -> rev 2
        Object res2 = tx.execute(st -> invokeUnchecked(install, svc,
                fxRev2.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fxRev2.captured(),
                newMeta(cidRev2, 1L, 1L, sha256("desired-2".getBytes(StandardCharsets.UTF_8)), null, null, false)));
        assertEquals(2L, res2.getClass().getMethod("contextRevision").invoke(res2));
        assertEquals(digestRev2, jdbc.queryForObject(
                "SELECT authority_evidence FROM platform.licence_deployment WHERE deployment_id=:d",
                Map.of("d", depId), String.class));
        assertEquals(digestRev1, jdbc.queryForObject(
                "SELECT context_sha256 FROM platform.eng_lab_context_revision WHERE context_uuid=:cid",
                Map.of("cid", cidRev1), String.class));
        assertEquals(cidRev1, jdbc.queryForObject(
                "SELECT predecessor_context_uuid FROM platform.eng_lab_context_revision WHERE context_uuid=:cid",
                Map.of("cid", cidRev2), UUID.class));

        // Active rev 2 handle denies old rev 1 grant+lease
        Object handleRev2 = tx.execute(st -> invokeUnchecked(lookupMut, svc, tenantId));
        DomainException oldGrantDenied = assertThrows(DomainException.class, () -> tx.execute(st -> {
            invokeUnchecked(reqCurrent, svc, handleRev2, grantR1, leaseR1, sensorId);
            return null;
        }));
        assertEquals("ENG_CONTEXT_STALE_REVISION", oldGrantDenied.getCode());

        // Stale rev 1 handle refused at ALL entrypoints
        assertEquals("ENG_CONTEXT_STALE_REVISION", assertThrows(DomainException.class, () -> tx.execute(st ->
                invokeUnchecked(recGrant, svc, handleRev1Mut, unusedGrant, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 2L, realPlanSha))).getCode());
        assertEquals("ENG_CONTEXT_STALE_REVISION", assertThrows(DomainException.class, () -> tx.execute(st ->
                invokeUnchecked(recBound, svc, handleRev1Mut, grantR1, "bind-e1-01", "assign-r1", 1L, realPlanSha))).getCode());
        assertEquals("ENG_CONTEXT_STALE_REVISION", assertThrows(DomainException.class, () -> tx.execute(st ->
                invokeUnchecked(recLease, svc, handleRev1Mut, leaseR1, grantR1))).getCode());
        assertEquals("ENG_CONTEXT_STALE_REVISION", assertThrows(DomainException.class, () -> tx.execute(st -> {
            invokeUnchecked(reqCurrent, svc, handleRev1Mut, grantR1, leaseR1, sensorId);
            return null;
        })).getCode());

        // Revoke rev 2 -> supersede rev 2 -> rev 3 (with two same-plan bindings for R484-19-04!)
        tx.execute(st -> invokeUnchecked(revoke, svc, depId, tenantId, 2L, "lab-rotate", "tester"));
        assertEquals("ENG_CONTEXT_REVOKED", assertThrows(DomainException.class,
                () -> tx.execute(st -> invokeUnchecked(lookupMut, svc, tenantId))).getCode());
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE platform.eng_lab_context_head SET head_state='ACTIVE' WHERE deployment_id=:dep AND tenant_id=:ten",
                Map.of("dep", depId, "ten", tenantId)));

        FixtureBundle fxRev3 = createFixture("r3-two-entity", 3L, now, now.plusSeconds(6 * 86_400),
                now.plusSeconds(3 * 86_400), now.plusSeconds(72_000), null, true, C4Mode.NORMAL);
        cidRev3 = UUID.randomUUID();
        digestRev3 = fxRev3.digest();
        Object res3 = tx.execute(st -> invokeUnchecked(install, svc,
                fxRev3.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fxRev3.captured(),
                newMeta(cidRev3, 2L, 2L, sha256("desired-3".getBytes(StandardCharsets.UTF_8)), null, null, true)));
        assertEquals(3L, res3.getClass().getMethod("contextRevision").invoke(res3));
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM platform.eng_lab_context_revocation WHERE context_uuid=:cid",
                Map.of("cid", cidRev2), Integer.class));
        executedEngineeringOrders.add(2);
    }

    @Test
    @Order(3)
    void samePlanBindingIdMismatchCompositeFkAndOrphanGrantEnforced() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> handleCls = Class.forName(PREFIX + "ContextHandle");
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);
        Method recGrant = svcCls.getMethod("recordIssuedGrantContext",
                handleCls, UUID.class, String.class, UUID.class, String.class, String.class, long.class, String.class);
        Method recBound = svcCls.getMethod("recordBoundGrantContext",
                handleCls, UUID.class, String.class, String.class, long.class, String.class);
        Method recLease = svcCls.getMethod("recordLeaseContextAssociation", handleCls, UUID.class, UUID.class);
        Method reqCurrent = svcCls.getMethod("requireGrantLeaseContextCurrent", handleCls, UUID.class, UUID.class, String.class);

        // 1. Standalone grant without eng_lab_poll_grant_context fails at COMMIT
        UUID orphanGrant = UUID.randomUUID();
        assertThrows(Exception.class, () -> tx.execute(st -> {
            insertPollGrant(orphanGrant, entityId, 10L, "mon-snmp-if-in-octets", realDesiredChecksum);
            return null;
        }));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform.sensor_poll_grant WHERE grant_id=:g",
                Map.of("g", orphanGrant), Integer.class));

        // 2. Active context rev 3 has bind-e1-01 (entityId) and bind-e2-01 (entityId2) sharing realPlanSha and realDesiredChecksum!
        UUID grantA = UUID.randomUUID();
        UUID grantB = UUID.randomUUID();
        UUID leaseA = UUID.randomUUID();
        tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            insertPollGrant(grantA, entityId, 11L, "mon-snmp-if-in-octets", realDesiredChecksum);
            invokeUnchecked(recGrant, svc, handle, grantA, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 11L, realDesiredChecksum);
            insertExecutionBinding(grantA, "assign-e1", 11L, realDesiredChecksum);
            invokeUnchecked(recBound, svc, handle, grantA, "bind-e1-01", "assign-e1", 11L, realDesiredChecksum);
            insertLease(leaseA, entityId, grantA, "mon-snmp-if-in-octets", 2L);
            invokeUnchecked(recLease, svc, handle, leaseA, grantA);
            invokeUnchecked(reqCurrent, svc, handle, grantA, leaseA, sensorId);

            insertPollGrant(grantB, entityId, 12L, "mon-snmp-if-in-octets", realDesiredChecksum);
            invokeUnchecked(recGrant, svc, handle, grantB, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 12L, realDesiredChecksum);
            insertExecutionBinding(grantB, "assign-e1-b", 12L, realDesiredChecksum);
            return null;
        });

        // R484-19-04: binding grantB (issued with bind-e1-01) as bind-e2-01 (SAME planSha and desiredChecksum!) MUST refuse
        DomainException samePlanDiverge = assertThrows(DomainException.class, () -> tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            invokeUnchecked(recBound, svc, handle, grantB, "bind-e2-01", "assign-e1-b", 12L, realDesiredChecksum);
            return null;
        }));
        assertEquals("ENG_CONTEXT_ASSOCIATION_CONFLICT", samePlanDiverge.getCode());

        // Direct SQL attempting mismatched binding_id fails composite FK fk_eng_pgbc_grant_ctx
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO platform.eng_lab_poll_grant_binding_context(
                    grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision,
                    binding_id, assignment_id, assignment_generation, plan_checksum
                ) VALUES (:gid, :t, :s, :dep, :cid, 3, 'bind-e2-01', 'assign-e1-b', 12, :chk)
                """, Map.of("gid", grantB, "t", tenantId, "s", sensorId, "dep", depId, "cid", cidRev3, "chk", realDesiredChecksum)));
        executedEngineeringOrders.add(3);
    }

    @Test
    @Order(4)
    void approvedPlanSetExportSourcesProfileC4AndIgnoresLiveRecurringAssignments() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Object svc = newService();
        Method exportFn = svc.getClass().getMethod("exportApprovedPlanSet", UUID.class, UUID.class);
        Object exported = tx.execute(st -> invokeUnchecked(exportFn, svc, depId, tenantId));
        assertNotNull(exported);

        @SuppressWarnings("unchecked")
        List<Object> bindings = (List<Object>) exported.getClass().getMethod("bindings").invoke(exported);
        assertEquals(2, bindings.size());
        Object b = bindings.get(0);
        assertEquals(30000L, b.getClass().getMethod("cadenceMs").invoke(b));
        assertEquals(credProfileId.toString(), b.getClass().getMethod("credentialProfileRef").invoke(b));
        Object snmp = b.getClass().getMethod("snmp").invoke(b);
        assertEquals(List.of(".1.3.6.1.2.1.2.2.1.10"), snmp.getClass().getMethod("oids").invoke(snmp));
        executedEngineeringOrders.add(4);
    }

    @Test
    @Order(5)
    void installOrSupersedeBeforeCommitExpiryRollsBackAtomically() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> ctxCls = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");
        Method install = svcCls.getMethod("installOrSupersede", ctxCls, Map.class, Collection.class,
                boolean.class, boolean.class, String.class, Map.class, metaCls);

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant shortC4ValidUntil = now.plusSeconds(5);
        FixtureBundle shortFx = createFixture("r4-short-exp", 4L, now, now.plusSeconds(86_400),
                now.plusSeconds(86_400), shortC4ValidUntil, null, false, C4Mode.NORMAL);
        UUID shortCid = UUID.randomUUID();
        java.util.concurrent.atomic.AtomicBoolean installReturned = new java.util.concurrent.atomic.AtomicBoolean(false);
        DomainException expCommit = assertThrows(DomainException.class, () -> tx.execute(st -> {
            invokeUnchecked(install, svc, shortFx.ctx(), Map.of("lab-key-01", spki),
                    List.of("dev", "identity", "poc-engineering"), true, false, proofSha, shortFx.captured(),
                    newMeta(shortCid, 3L, 3L, sha256("desired-short".getBytes(StandardCharsets.UTF_8)), null, null, false));
            installReturned.set(true);
            try {
                Instant target = shortC4ValidUntil.plusMillis(200);
                while (Instant.now().isBefore(target)) {
                    Thread.sleep(50);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        assertTrue(installReturned.get(), "CC484-01: installOrSupersede must return before beforeCommit expiry fires");
        assertEquals("ENG_CONTEXT_EXPIRED", expCommit.getCode());
        assertTrue(expCommit.getMessage() != null && expCommit.getMessage().contains("prior to commit"),
                "CC484-01: expected beforeCommit expiry message, got: " + expCommit.getMessage());
        assertEquals(3L, jdbc.queryForObject(
                "SELECT active_revision FROM platform.eng_lab_context_head WHERE deployment_id=:d AND tenant_id=:t",
                Map.of("d", depId, "t", tenantId), Long.class));
        assertEquals(digestRev3, jdbc.queryForObject(
                "SELECT authority_evidence FROM platform.licence_deployment WHERE deployment_id=:d",
                Map.of("d", depId), String.class));
        executedEngineeringOrders.add(5);
    }

    @Test
    @Order(6)
    void concurrentChangedApprovalO1O2SerializationAndSameTxFault() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> ctxCls = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");
        Method install = svcCls.getMethod("installOrSupersede", ctxCls, Map.class, Collection.class,
                boolean.class, boolean.class, String.class, Map.class, metaCls);
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);
        Method revoke = svcCls.getMethod("revokeContext", UUID.class, UUID.class, long.class, String.class, String.class);

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        FixtureBundle fxRev4 = createFixture("r4-o1", 4L, now, now.plusSeconds(6 * 86_400),
                now.plusSeconds(4 * 86_400), now.plusSeconds(90_000), null, false, C4Mode.NORMAL);
        UUID cid4 = UUID.randomUUID();
        FixtureBundle fxRev5 = createFixture("r5-o2", 5L, now, now.plusSeconds(6 * 86_400),
                now.plusSeconds(4 * 86_400), now.plusSeconds(95_000), null, false, C4Mode.NORMAL);
        UUID cid5 = UUID.randomUUID();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // O1: lookup TX1 acquires rev 3 locks, holds latch; TX2 changed-approval supersede (rev 3 -> 4) blocks until TX1 commits
            CountDownLatch o1Locked = new CountDownLatch(1);
            CountDownLatch o1Release = new CountDownLatch(1);
            Future<Object> o1Lookup = pool.submit(() -> tx.execute(st -> {
                Object h = invokeUnchecked(lookupMut, svc, tenantId);
                o1Locked.countDown();
                awaitLatch(o1Release);
                return h;
            }));
            assertTrue(o1Locked.await(10, TimeUnit.SECONDS));
            Future<Object> o1Supersede = pool.submit(() -> tx.execute(st -> invokeUnchecked(
                    install, svc, fxRev4.ctx(), Map.of("lab-key-01", spki),
                    List.of("dev", "identity", "poc-engineering"), true, false, proofSha, fxRev4.captured(),
                    newMeta(cid4, 3L, 3L, sha256("desired-4".getBytes(StandardCharsets.UTF_8)), null, null, false))));
            Thread.sleep(150);
            assertFalse(o1Supersede.isDone(), "O1: changed-approval supersede must serialize behind active TX1 lock");
            o1Release.countDown();
            Object h3 = o1Lookup.get(10, TimeUnit.SECONDS);
            Object r4 = o1Supersede.get(10, TimeUnit.SECONDS);
            assertEquals(3L, h3.getClass().getMethod("contextRevision").invoke(h3));
            assertEquals(4L, r4.getClass().getMethod("contextRevision").invoke(r4));

            // O2: changed-approval supersede TX1 (rev 4 -> 5) holds locks before commit; TX2 lookup blocks until TX1 commits and reads rev 5!
            CountDownLatch o2Locked = new CountDownLatch(1);
            CountDownLatch o2Release = new CountDownLatch(1);
            Future<Object> o2Supersede = pool.submit(() -> tx.execute(st -> {
                Object r5 = invokeUnchecked(install, svc, fxRev5.ctx(), Map.of("lab-key-01", spki),
                        List.of("dev", "identity", "poc-engineering"), true, false, proofSha, fxRev5.captured(),
                        newMeta(cid5, 4L, 4L, sha256("desired-5".getBytes(StandardCharsets.UTF_8)), null, null, false));
                o2Locked.countDown();
                awaitLatch(o2Release);
                return r5;
            }));
            assertTrue(o2Locked.await(10, TimeUnit.SECONDS));
            Future<Object> o2Lookup = pool.submit(() -> tx.execute(st -> invokeUnchecked(lookupMut, svc, tenantId)));
            Thread.sleep(150);
            assertFalse(o2Lookup.isDone(), "O2: lookup must serialize behind TX1 changed-approval supersede lock");
            o2Release.countDown();
            assertEquals(5L, o2Supersede.get(10, TimeUnit.SECONDS).getClass().getMethod("contextRevision").invoke(
                    o2Supersede.get()));
            Object h5 = o2Lookup.get(10, TimeUnit.SECONDS);
            assertEquals(5L, h5.getClass().getMethod("contextRevision").invoke(h5));
            assertEquals(fxRev5.digest(), h5.getClass().getMethod("contextSha256").invoke(h5));
        } finally {
            pool.shutdownNow();
        }

        // Same-tx fault on rev 5 rolls back revoke cleanly
        DomainException faultEx = assertThrows(DomainException.class, () -> tx.execute(st -> {
            invokeUnchecked(lookupMut, svc, tenantId);
            invokeUnchecked(revoke, svc, depId, tenantId, 5L, "same-tx-fault", "tester");
            return null;
        }));
        assertEquals("ENG_CONTEXT_CHANGED_CONCURRENTLY", faultEx.getCode());
        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT head_state FROM platform.eng_lab_context_head WHERE deployment_id=:d AND tenant_id=:t",
                Map.of("d", depId, "t", tenantId), String.class));
        executedEngineeringOrders.add(6);
    }

    @Test
    @Order(7)
    void cc48408BindsRealDesiredChecksumSeparatelyFromPlanShaAndRefusesPlanShaAsChecksum() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        assertNotEquals(realPlanSha, realDesiredChecksum);
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> handleCls = Class.forName(PREFIX + "ContextHandle");
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);
        Method recGrant = svcCls.getMethod("recordIssuedGrantContext",
                handleCls, UUID.class, String.class, UUID.class, String.class, String.class, long.class, String.class);
        Method recBound = svcCls.getMethod("recordBoundGrantContext",
                handleCls, UUID.class, String.class, String.class, long.class, String.class);
        Method recLease = svcCls.getMethod("recordLeaseContextAssociation", handleCls, UUID.class, UUID.class);
        Method reqCurrent = svcCls.getMethod("requireGrantLeaseContextCurrent", handleCls, UUID.class, UUID.class, String.class);

        UUID grantValid = UUID.randomUUID();
        UUID leaseValid = UUID.randomUUID();
        tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            insertPollGrant(grantValid, entityId, 20L, "mon-snmp-if-in-octets", realDesiredChecksum);
            invokeUnchecked(recGrant, svc, handle, grantValid, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 20L, realDesiredChecksum);
            insertExecutionBinding(grantValid, "assign-cc48408-ok", 20L, realDesiredChecksum);
            invokeUnchecked(recBound, svc, handle, grantValid, "bind-e1-01", "assign-cc48408-ok", 20L, realDesiredChecksum);
            insertLease(leaseValid, entityId, grantValid, "mon-snmp-if-in-octets", 20L);
            invokeUnchecked(recLease, svc, handle, leaseValid, grantValid);
            invokeUnchecked(reqCurrent, svc, handle, grantValid, leaseValid, sensorId);
            return null;
        });

        Map<String, Object> stored = jdbc.queryForMap("""
                SELECT pb.plan_sha256, pb.desired_recurring_checksum, pgc.binding_id,
                       pgc.plan_checksum AS grant_chk, pgbc.plan_checksum AS binding_chk
                FROM platform.eng_lab_poll_grant_context pgc
                JOIN platform.eng_lab_context_plan_binding pb
                  ON pb.context_uuid = pgc.context_uuid AND pb.binding_id = pgc.binding_id
                JOIN platform.eng_lab_poll_grant_binding_context pgbc
                  ON pgbc.grant_id = pgc.grant_id
                WHERE pgc.grant_id = :g
                """, Map.of("g", grantValid));
        assertEquals(realPlanSha, stored.get("plan_sha256"));
        assertEquals(realDesiredChecksum, stored.get("desired_recurring_checksum"));
        assertEquals("bind-e1-01", stored.get("binding_id"));
        assertEquals(realDesiredChecksum, stored.get("grant_chk"));
        assertEquals(realDesiredChecksum, stored.get("binding_chk"));

        // Negative: using plan_sha256 as the claim/grant/binding checksum when it differs from desired_recurring_checksum MUST fail
        UUID grantWrongIssue = UUID.randomUUID();
        DomainException wrongIssueEx = assertThrows(DomainException.class, () -> tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            insertPollGrant(grantWrongIssue, entityId, 21L, "mon-snmp-if-in-octets", realPlanSha);
            invokeUnchecked(recGrant, svc, handle, grantWrongIssue, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 21L, realPlanSha);
            return null;
        }));
        assertEquals("ENG_CONTEXT_ASSOCIATION_CONFLICT", wrongIssueEx.getCode());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform.sensor_poll_grant WHERE grant_id=:g",
                Map.of("g", grantWrongIssue), Integer.class));

        UUID grantWrongBind = UUID.randomUUID();
        tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            insertPollGrant(grantWrongBind, entityId, 22L, "mon-snmp-if-in-octets", realDesiredChecksum);
            invokeUnchecked(recGrant, svc, handle, grantWrongBind, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 22L, realDesiredChecksum);
            return null;
        });
        DomainException wrongBindEx = assertThrows(DomainException.class, () -> tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            insertExecutionBinding(grantWrongBind, "assign-cc48408-bad", 22L, realPlanSha);
            invokeUnchecked(recBound, svc, handle, grantWrongBind, "bind-e1-01", "assign-cc48408-bad", 22L, realPlanSha);
            return null;
        }));
        assertEquals("ENG_CONTEXT_ASSOCIATION_CONFLICT", wrongBindEx.getCode());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform.eng_lab_poll_grant_binding_context WHERE grant_id=:g",
                Map.of("g", grantWrongBind), Integer.class));

        executedEngineeringOrders.add(7);
    }

    private void assertNoDeploymentOrContextRowsWritten() {
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM platform.licence_deployment WHERE deployment_id=:d",
                Map.of("d", depId), Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM platform.eng_lab_context_head WHERE deployment_id=:d AND tenant_id=:t",
                Map.of("d", depId, "t", tenantId), Integer.class));
    }

    private Object newService() throws Exception {
        return Class.forName(PREFIX + "PostgresEngineeringContextService")
                .getConstructor(NamedParameterJdbcTemplate.class)
                .newInstance(jdbc);
    }

    private Object newMeta(
            UUID cid, Long expectedCurrentRev, long gen, String desired,
            Instant c4Override, Instant obsOverride, boolean includeEntity2Pin
    ) {
        try {
            Constructor<?> ctor = Class.forName(PREFIX + "ContextInstallMetadata").getConstructors()[0];
            Constructor<?> pinCtor = Class.forName(PREFIX + "ContextInstallMetadata$BindingPinOverride")
                    .getConstructor(String.class, String.class);
            Map<String, Object> pins = new LinkedHashMap<>();
            pins.put("bind-e1-01", pinCtor.newInstance(credProfileId.toString(), null));
            if (includeEntity2Pin) {
                pins.put("bind-e2-01", pinCtor.newInstance(credProfileId.toString(), null));
            }
            return ctor.newInstance(cid, expectedCurrentRev, gen, desired, c4Override, obsOverride, pins);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ie);
        }
    }

    private static Object invokeUnchecked(Method m, Object target, Object... args) {
        try {
            return m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(ex.getCause());
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static byte[] p256Spki() throws Exception {
        var kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        return kpg.generateKeyPair().getPublic().getEncoded();
    }

    private enum C4Mode { NORMAL, OMIT_VALID_UNTIL, DUAL_VALID_UNTIL_ALIASES }

    private record FixtureBundle(Object ctx, Map<String, Object> captured, String digest) {}

    private FixtureBundle createFixture(
            String suffix, long trustRev, Instant nowInput, Instant expiresInput, Instant clockVerifiedInput,
            Instant c4ValidInput, Instant obsValidInput, boolean includeEntity2, C4Mode c4Mode
    ) throws Exception {
        return createFixture(suffix, trustRev, nowInput, expiresInput, clockVerifiedInput,
                c4ValidInput, obsValidInput, includeEntity2, c4Mode, trustValidFrom);
    }

    @SuppressWarnings("unchecked")
    private FixtureBundle createFixture(
            String suffix, long trustRev, Instant nowInput, Instant expiresInput, Instant clockVerifiedInput,
            Instant c4ValidInput, Instant obsValidInput, boolean includeEntity2, C4Mode c4Mode,
            Instant keyValidFromInput
    ) throws Exception {
        Instant now = nowInput.truncatedTo(ChronoUnit.SECONDS);
        Instant expiresUtc = expiresInput.truncatedTo(ChronoUnit.SECONDS);
        Instant clockVerifiedUntil = clockVerifiedInput.truncatedTo(ChronoUnit.SECONDS);
        Instant c4ValidUntil = c4ValidInput.truncatedTo(ChronoUnit.SECONDS);
        Instant obsValidUntil = obsValidInput == null ? null : obsValidInput.truncatedTo(ChronoUnit.SECONDS);
        Instant keyValidFrom = keyValidFromInput.truncatedTo(ChronoUnit.SECONDS);
        var om = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules()
                .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var def = om.readValue(profileJson(), com.platform.core.domain.provisioningprofile.MonitoringProfileService.ProfileDefinition.class);

        Map<String, Object> c4Map = new TreeMap<>();
        c4Map.put("modelVersion", "v1");
        c4Map.put("controlConfiguration", com.platform.core.domain.provisioningprofile.QualifiedWorkloadFixtures.control());
        c4Map.put("executionCapacity", 100);
        c4Map.put("baselineUnits", 1);
        c4Map.put("activeJobUnits", 1);
        c4Map.put("queuedJobUnits", 1);
        c4Map.put("trackedAssignmentUnits", 1);
        c4Map.put("plans", List.of(Map.of(
                "planSha256", realPlanSha,
                "coreBytes", 1024,
                "sensorBytes", 2048,
                "sensorUnits", 1.0,
                "evidence", Map.of(),
                "monitors", def.monitors(),
                "coreResourceId", "core-vol",
                "sensorStorageResourceId", "sensor-vol"
        )));
        if (c4Mode == C4Mode.NORMAL) {
            c4Map.put("validUntil", c4ValidUntil.toString());
        } else if (c4Mode == C4Mode.DUAL_VALID_UNTIL_ALIASES) {
            c4Map.put("valid_until", c4ValidUntil.toString());
            c4Map.put("validUntil", c4ValidUntil.plusSeconds(60).toString());
        }
        if (obsValidUntil != null) {
            c4Map.put("resourceObservationValidUntil", obsValidUntil.toString());
        }
        c4Map.put("synthetic", true);
        byte[] c4Bytes = om.writeValueAsBytes(c4Map);
        byte[] basisBytes = ("{\"basis\":\"" + suffix + "\"}").getBytes(StandardCharsets.UTF_8);
        byte[] aggBytes = ("{\"aggregate\":\"" + suffix + "\"}").getBytes(StandardCharsets.UTF_8);

        var helper = Class.forName(PREFIX + "EngineeringInstallerTest");
        var validMap = helper.getDeclaredMethod("validContextMap", String.class, String.class);
        validMap.setAccessible(true);
        var canon = helper.getDeclaredMethod("canonicalBytes", Map.class);
        canon.setAccessible(true);

        String approvalId = "lead-note-pg-" + suffix;
        Map<String, Object> m = (Map<String, Object>) validMap.invoke(null, proofSha, spkiSha);
        m.put("approval_id", approvalId);
        m.put("deployment_id", depId.toString());
        m.put("tenant_id", tenantId.toString());
        m.put("sensor_id", sensorId);
        m.put("trust_revision", trustRev);
        m.put("issued_utc", now.minusSeconds(60).toString());
        m.put("expires_utc", expiresUtc.toString());
        m.put("clock_evidence", Map.of(
                "observed_utc", now.minusSeconds(10).toString(),
                "clock_verified_until", clockVerifiedUntil.toString(),
                "source", "postgres_clock_timestamp",
                "evidence_sha256", sha256(("clk-" + suffix).getBytes(StandardCharsets.UTF_8))
        ));
        m.put("trust_keys", List.of(Map.of(
                "kid", "lab-key-01",
                "issuer_id", "lab-issuer",
                "purpose", "issuer.grant",
                "spki_sha256", spkiSha,
                "trust_revision", trustRev,
                "synthetic", true,
                "valid_from", keyValidFrom.toString(),
                "valid_until", expiresUtc.plusSeconds(86_400).toString()
        )));
        m.put("catalogue_bindings", List.of(Map.of(
                "module_id", "mod-net",
                "meter_key", "devices",
                "unit", "COUNT",
                "accounting_basis", "CANONICAL_ENTITY_COUNT",
                "revision", 1L,
                "approval_reference", approvalId
        )));
        List<String> entityIds = includeEntity2
                ? List.of(entityId.toString(), entityId2.toString()).stream().sorted().toList()
                : List.of(entityId.toString());
        m.put("entity_ids", entityIds);
        m.put("profile_bindings", List.of(Map.of(
                "tenant_id", tenantId.toString(),
                "profile_id", profileId.toString(),
                "profile_version", 1L
        )));

        var pb1 = new TreeMap<>(((List<Map<String, Object>>) m.get("plan_bindings")).get(0));
        pb1.put("binding_id", "bind-e1-01");
        pb1.put("entity_id", entityId.toString());
        pb1.put("sensor_id", sensorId);
        pb1.put("profile_id", profileId.toString());
        pb1.put("profile_digest_sha256", profileDigest);
        pb1.put("plan_sha256", realPlanSha);
        pb1.put("desired_recurring_checksum", realDesiredChecksum);
        List<Map<String, Object>> planBindings = new java.util.ArrayList<>();
        planBindings.add(pb1);
        if (includeEntity2) {
            var pb2 = new TreeMap<>(pb1);
            pb2.put("binding_id", "bind-e2-01");
            pb2.put("entity_id", entityId2.toString());
            planBindings.add(pb2);
        }
        m.put("plan_bindings", planBindings);

        m.put("evidence_refs", List.of(
                Map.of("filename", "c4_artifact.json", "byte_size", c4Bytes.length,
                        "sha256", sha256(c4Bytes), "artifact_kind", "c4_artifact"),
                Map.of("filename", "formula_basis.json", "byte_size", basisBytes.length,
                        "sha256", sha256(basisBytes), "artifact_kind", "formula_basis"),
                Map.of("filename", "aggregate_fit_report.json", "byte_size", aggBytes.length,
                        "sha256", sha256(aggBytes), "artifact_kind", "aggregate_fit_report")
        ));
        byte[] rawWithoutDigest = (byte[]) canon.invoke(null, m);
        String dig = sha256(rawWithoutDigest);
        m.put("approval_digest_sha256", dig);
        byte[] raw = (byte[]) canon.invoke(null, m);
        Object ctx = Class.forName(PREFIX + "LabApprovalContext")
                .getMethod("parseAndValidate", byte[].class, String.class, String.class, Instant.class)
                .invoke(null, raw, dig, m.get("source_manifest_sha256"), now);
        @SuppressWarnings("rawtypes")
        List refs = (List) ctx.getClass().getMethod("evidenceRefs").invoke(ctx);
        Constructor<?> capCtor = Class.forName(PREFIX + "BoundedEvidenceReader$CapturedEvidence")
                .getConstructor(Class.forName(PREFIX + "LabApprovalContext$EvidenceRef"), byte[].class);
        Map<String, Object> cap = new LinkedHashMap<>();
        cap.put("c4_artifact", capCtor.newInstance(refs.get(0), c4Bytes));
        cap.put("formula_basis", capCtor.newInstance(refs.get(1), basisBytes));
        cap.put("aggregate_fit_report", capCtor.newInstance(refs.get(2), aggBytes));
        return new FixtureBundle(ctx, cap, dig);
    }

    private String profileJson() {
        return """
                {"monitors":[{"monitorDefinitionId":"mon-snmp-if-in-octets","schedulingClass":"OPERATIONAL_CRITICAL","executionClass":"NETWORK_POLL","cadenceMs":30000,"freshnessMs":60000,"phaseVersion":1,"executionTimeoutMs":5000,"protocol":"SNMP","snmp":{"port":161,"version":"2c","operation":"BULKWALK","oids":[".1.3.6.1.2.1.2.2.1.10"],"timeoutMs":3000,"limits":{"maxOids":1,"maxWalkEntries":48,"maxBulkRepetitions":10,"maxResults":48,"maxResultBytes":65536}},"icmp":null}],"demand":{"coreResourceId":"core-vol","coreBytes":1024,"sensorStorageResourceId":"sensor-vol","sensorBytes":2048,"sensorUnits":1.0,"costModelVersion":"v1","uncertaintyMultiplier":1.2},"maximumPreflightAgeMs":60000}
                """.strip();
    }

    private void seedProfileCredentialAndTamperedRecurringAssignment() throws Exception {
        var om = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules()
                .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var def = om.readValue(profileJson(), com.platform.core.domain.provisioningprofile.MonitoringProfileService.ProfileDefinition.class);
        realPlanSha = sha256(om.writeValueAsBytes(new TreeMap<>(Map.of(
                "coreResourceId", def.demand().coreResourceId(),
                "monitors", def.monitors(),
                "schema", 1,
                "sensorStorageResourceId", def.demand().sensorStorageResourceId()
        ))));
        profileDigest = sha256(profileJson().getBytes(StandardCharsets.UTF_8));
        realDesiredChecksum = sha256("real-desired-recurring-checksum-v1".getBytes(StandardCharsets.UTF_8));
        assertNotEquals(realPlanSha, realDesiredChecksum);
        UUID credSecretId = UUID.randomUUID();
        tx.execute(st -> {
            jdbc.update("""
                    INSERT INTO platform.monitoring_profile_revision(
                        tenant_id, profile_id, version, definition, content_sha256, created_by, reason, created_at
                    ) VALUES (:t, :p, 1, CAST(:d AS jsonb), :s, 'test', 'eng-fixture', clock_timestamp())
                    """, Map.of("t", tenantId, "p", profileId, "d", profileJson(), "s", profileDigest));
            jdbc.update("""
                    INSERT INTO platform.credential_profile(
                        tenant_id, profile_id, type, display_name, status, revision,
                        encrypted_secret_ref, allowed_sensor_ids, nonsecret_parameters, created_by, updated_at
                    ) VALUES (
                        :t, :cp, 'SNMP', 'lab-cred', 'ACTIVE', 1,
                        :sec, CAST(:sids AS jsonb), CAST('{}' AS jsonb), 'test', clock_timestamp()
                    )
                    """, Map.of("t", tenantId, "cp", credProfileId, "sec", credSecretId,
                    "sids", "[\"" + sensorId + "\"]"));
            jdbc.update("""
                    INSERT INTO platform.credential_secret(
                        tenant_id, profile_id, secret_id, secret_revision, key_id, nonce, ciphertext
                    ) VALUES (
                        :t, :cp, :sec, 1, :kid, :nonce, :ct
                    )
                    """, Map.of(
                    "t", tenantId,
                    "cp", credProfileId,
                    "sec", credSecretId,
                    "kid", "a".repeat(64),
                    "nonce", new byte[12],
                    "ct", new byte[17]));
            jdbc.update("""
                    INSERT INTO platform.sensor_recurring_state(
                        tenant_id, sensor_id, desired_generation, desired_checksum,
                        applied_generation, updated_by, updated_at
                    ) VALUES (:t, :s, 1, :chk, 0, 'test', clock_timestamp()) ON CONFLICT DO NOTHING
                    """, Map.of("t", tenantId, "s", sensorId, "chk", realDesiredChecksum));
            jdbc.update("""
                    INSERT INTO platform.sensor_recurring_assignment(
                        tenant_id, sensor_id, assignment_id, entity_id, monitor_definition_id,
                        scheduling_class, execution_class, cadence_ms, freshness_ms, phase_version,
                        execution_timeout_ms, credential_profile_ref, protocol, protocol_params_json,
                        assigned_by, assigned_at
                    ) VALUES (
                        :t, :s, 'tampered-live-60s', :e, 'mon-snmp-if-in-octets',
                        'OPERATIONAL_CRITICAL', 'NETWORK_POLL', 60000, 120000, 1,
                        5000, :cp, 'SNMP', '{"operation":"GET","oids":[".1.3.6.1.2.1.1.3.0"]}',
                        'test', clock_timestamp()
                    )
                    """, Map.of("t", tenantId, "s", sensorId, "e", entityId.toString(), "cp", credProfileId.toString()));
            return null;
        });
    }

    private void seedBaseTopology() {
        tx.execute(st -> {
            jdbc.update("""
                    INSERT INTO platform.tenant(tenant_id, name, mode, status, timezone, created_at, updated_at)
                    VALUES (:t, 'eng-test', 'SINGLE', 'ACTIVE', 'UTC', clock_timestamp(), clock_timestamp())
                    ON CONFLICT DO NOTHING
                    """, Map.of("t", tenantId));
            for (UUID eid : List.of(entityId, entityId2)) {
                jdbc.update("""
                        INSERT INTO platform.entity(
                            entity_id, tenant_id, entity_type, display_name, lifecycle_state,
                            first_seen_at, last_seen_at, created_at, updated_at
                        ) VALUES (
                            :e, :t, 'ROUTER', :n, 'ACTIVE',
                            now(), now(), now(), now()
                        )
                        ON CONFLICT DO NOTHING
                        """, Map.of("e", eid, "t", tenantId, "n", "ent-" + eid));
            }
            jdbc.update("""
                    INSERT INTO platform.sensor(
                        sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at
                    ) VALUES (:s, :t, 'NETWORK', 'ACTIVE', FALSE, clock_timestamp(), clock_timestamp())
                    ON CONFLICT DO NOTHING
                    """, Map.of("s", sensorId, "t", tenantId));
            return null;
        });
    }

    private UUID seedEndpoint(UUID eid, String addr) {
        UUID epId = UUID.randomUUID();
        tx.execute(st -> {
            jdbc.update("""
                    INSERT INTO platform.entity_management_endpoint(
                        endpoint_id, tenant_id, entity_id, address_type, address, state, source, is_primary,
                        created_by, created_at, updated_by, updated_at
                    ) VALUES (:id, :t, :e, 'IPV4', :a, 'ACTIVE', 'MANUAL', TRUE, 'test', clock_timestamp(), 'test', clock_timestamp())
                    """, Map.of("id", epId, "t", tenantId, "e", eid, "a", addr));
            return null;
        });
        return epId;
    }

    private UUID seedIncarnation() {
        UUID id = UUID.randomUUID();
        tx.execute(st -> {
            jdbc.update("""
                    INSERT INTO platform.sensor_execution_incarnation(
                        incarnation_id, tenant_id, sensor_id, incarnation_generation, status, activated_at, created_at, updated_at
                    ) VALUES (:id, :t, :s, 1, 'ACTIVE', clock_timestamp(), clock_timestamp(), clock_timestamp())
                    """, Map.of("id", id, "t", tenantId, "s", sensorId));
            return null;
        });
        return id;
    }

    private void insertPollGrant(UUID gid, UUID eid, long gen, String mon, String chk) {
        UUID ep = eid.equals(entityId2) ? endpointId2 : endpointId;
        String addr = eid.equals(entityId2) ? "10.0.0.2" : "10.0.0.1";
        jdbc.update("""
                INSERT INTO platform.sensor_poll_grant(
                    grant_id, tenant_id, sensor_id, entity_id, endpoint_id, grant_generation, assignment_generation,
                    protocol, issued_address_type, issued_address, profile_plan_id, profile_plan_version,
                    issued_at, window_start, window_end, issued_by, status, updated_at
                ) VALUES (
                    :g, :t, :s, :e, :ep, :gen, :gen,
                    'SNMP', 'IPV4', :addr, :mon, :chk,
                    now(), now(), now() + interval '5 minutes',
                    'test', 'ISSUED', now()
                )
                """, Map.of("g", gid, "t", tenantId, "s", sensorId, "e", eid, "ep", ep,
                "addr", addr, "gen", gen, "mon", mon, "chk", chk));
    }

    private void insertExecutionBinding(UUID gid, String aid, long gen, String chk) {
        jdbc.update("""
                INSERT INTO platform.sensor_poll_grant_execution_binding(
                    grant_id, tenant_id, sensor_id, incarnation_id, incarnation_generation,
                    assignment_id, assignment_generation, plan_checksum
                ) VALUES (:g, :t, :s, :inc, 1, :aid, :gen, :chk)
                """, Map.of("g", gid, "t", tenantId, "s", sensorId, "inc", incId, "aid", aid, "gen", gen, "chk", chk));
    }

    private void insertLease(UUID lid, UUID eid, UUID gid, String mon, long fence) {
        jdbc.update("""
                INSERT INTO platform.sensor_poll_execution_lease(
                    lease_id, tenant_id, sensor_id, entity_id, monitor_id, protocol,
                    grant_id, owner_id, owner_token, fence, slot_due, expires_at, status
                ) VALUES (
                    :l, :t, :s, :e, :m, 'SNMP',
                    :g, :o, :ot, :f,
                    (SELECT window_start FROM platform.sensor_poll_grant WHERE grant_id = :g),
                    (SELECT window_end FROM platform.sensor_poll_grant WHERE grant_id = :g),
                    'HELD'
                )
                """, Map.of("l", lid, "t", tenantId, "s", sensorId, "e", eid, "m", mon, "g", gid,
                "o", UUID.randomUUID(), "ot", UUID.randomUUID(), "f", fence));
    }
}
