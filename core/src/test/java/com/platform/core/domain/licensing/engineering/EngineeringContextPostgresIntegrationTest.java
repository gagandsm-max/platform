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
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PostgreSQL persistence, revocation, composite-FK association, O1/O2 concurrency,
 * beforeCommit fault, rollback atomicity, and C4/profile cross-checked export suite
 * for #484 Push 2 (L-ENG-DDL engineering lab overlay; variant-safe for -Prelease).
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
    private UUID endpointId;
    private UUID profileId;
    private UUID credProfileId;
    private UUID incId;
    private String sensorId;
    private byte[] spki;
    private String spkiSha;
    private String proofSha;
    private String realPlanSha;
    private byte[] realC4Bytes;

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

        // Deactivate any prior active test fixture deployment row in shared CI DB, then apply L-ENG-DDL overlay.
        jdbc.update("UPDATE platform.licence_deployment SET active = FALSE WHERE active", Map.of());
        Class.forName(PREFIX + "EngineeringContextSchema")
                .getMethod("ensureSchema", NamedParameterJdbcTemplate.class)
                .invoke(null, jdbc);

        tenantId = UUID.randomUUID();
        depId = UUID.randomUUID();
        entityId = UUID.randomUUID();
        profileId = UUID.randomUUID();
        credProfileId = UUID.randomUUID();
        sensorId = "sensor-pg-" + tenantId.toString().substring(0, 8);
        spki = p256Spki();
        spkiSha = sha256(spki);
        proofSha = sha256("pg-proof".getBytes(StandardCharsets.UTF_8));

        seedBaseTopology();
        endpointId = seedEndpoint("10.0.0.1");
        incId = seedIncarnation();
        seedProfileCredentialAndTamperedRecurringAssignment();
    }

    @AfterAll
    void teardown() {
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

    @Test
    @Order(1)
    void contextInstallReplayRevokeAndSupersedeEndToEnd() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        var fixture = createValidFixture();
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> ctxCls = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");
        Method install = svcCls.getMethod("installOrSupersede", ctxCls, Map.class, Collection.class,
                boolean.class, boolean.class, String.class, Map.class, metaCls);
        Method revoke = svcCls.getMethod("revokeContext", UUID.class, UUID.class, long.class, String.class, String.class);

        UUID cid1 = UUID.randomUUID();
        Object meta1 = newMeta(cid1, null, 0L, sha256("desired-1".getBytes(StandardCharsets.UTF_8)));
        Object res1 = tx.execute(st -> invokeUnchecked(install, svc,
                fixture.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fixture.captured(), meta1));
        assertEquals(1L, res1.getClass().getMethod("contextRevision").invoke(res1));
        assertFalse((Boolean) res1.getClass().getMethod("idempotentReplay").invoke(res1));

        // Exact idempotent replay succeeds
        Object replay1 = tx.execute(st -> invokeUnchecked(install, svc,
                fixture.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fixture.captured(), meta1));
        assertTrue((Boolean) replay1.getClass().getMethod("idempotentReplay").invoke(replay1));

        // Immutable artifact & revision rows reject UPDATE/DELETE
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE platform.eng_lab_context_artifact SET filename='tampered.json' WHERE context_uuid=:cid",
                Map.of("cid", cid1)));

        // Revoke rev 1 -> head=REVOKED, revocation row persisted, REVOKED->ACTIVE at same rev blocked
        Object receipt = tx.execute(st -> invokeUnchecked(revoke, svc, depId, tenantId, 1L, "lab-stop", "tester"));
        assertEquals(1L, receipt.getClass().getMethod("contextRevision").invoke(receipt));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE platform.eng_lab_context_head SET head_state='ACTIVE' WHERE deployment_id=:dep AND tenant_id=:ten",
                Map.of("dep", depId, "ten", tenantId)));

        // Mutating lookup against REVOKED throws ENG_CONTEXT_REVOKED
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);
        DomainException revEx = assertThrows(DomainException.class,
                () -> tx.execute(st -> invokeUnchecked(lookupMut, svc, tenantId)));
        assertEquals("ENG_CONTEXT_REVOKED", revEx.getCode());

        // Supersede rev 1 -> rev 2 installs cleanly and preserves historical rev 1 + revocation rows
        UUID cid2 = UUID.randomUUID();
        Object meta2 = newMeta(cid2, 1L, 1L, sha256("desired-2".getBytes(StandardCharsets.UTF_8)));
        Object res2 = tx.execute(st -> invokeUnchecked(install, svc,
                fixture.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fixture.captured(), meta2));
        assertEquals(2L, res2.getClass().getMethod("contextRevision").invoke(res2));
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM platform.eng_lab_context_revocation WHERE context_uuid=:cid",
                Map.of("cid", cid1), Integer.class));
    }

    @Test
    @Order(2)
    void deferredGrantTriggerAndCrossScopeAssociationNegativesEnforced() throws Exception {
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

        // 1. Standalone sensor_poll_grant insert WITHOUT eng_lab_poll_grant_context fails at COMMIT
        UUID orphanGrant = UUID.randomUUID();
        assertThrows(Exception.class, () -> tx.execute(st -> {
            insertPollGrant(orphanGrant, 1L, "mon-snmp-if-in-octets", realPlanSha);
            return null;
        }));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform.sensor_poll_grant WHERE grant_id=:g",
                Map.of("g", orphanGrant), Integer.class));

        // 2. Associated grant A + boundA + leaseA + unleased grant B -> positive verification & negative cross-link
        UUID grantA = UUID.randomUUID();
        UUID grantB = UUID.randomUUID();
        UUID leaseA = UUID.randomUUID();
        tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            insertPollGrant(grantA, 1L, "mon-snmp-if-in-octets", realPlanSha);
            invokeUnchecked(recGrant, svc, handle, grantA, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 1L, realPlanSha);
            insertExecutionBinding(grantA, "assign-a", 1L, realPlanSha);
            invokeUnchecked(recBound, svc, handle, grantA, "bind-e1-01", "assign-a", 1L, realPlanSha);
            insertLease(leaseA, grantA, "mon-snmp-if-in-octets", 1L);
            invokeUnchecked(recLease, svc, handle, leaseA, grantA);
            invokeUnchecked(reqCurrent, svc, handle, grantA, leaseA, sensorId);

            insertPollGrant(grantB, 2L, "mon-snmp-if-in-octets", realPlanSha);
            invokeUnchecked(recGrant, svc, handle, grantB, "bind-e1-01", entityId, "SNMP", "mon-snmp-if-in-octets", 2L, realPlanSha);
            return null;
        });

        // Negative: linking leaseA to grantB in the SAME context refuses
        DomainException crossEx = assertThrows(DomainException.class, () -> tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            invokeUnchecked(recLease, svc, handle, leaseA, grantB);
            return null;
        }));
        assertEquals("ENG_CONTEXT_ASSOCIATION_CONFLICT", crossEx.getCode());

        // Negative: conflicting retry on recordIssuedGrantContext refuses
        DomainException retryConflict = assertThrows(DomainException.class, () -> tx.execute(st -> {
            Object handle = invokeUnchecked(lookupMut, svc, tenantId);
            invokeUnchecked(recGrant, svc, handle, grantA, "bind-e1-01", entityId, "SNMP", "mon-other", 1L, realPlanSha);
            return null;
        }));
        assertEquals("ENG_CONTEXT_ASSOCIATION_CONFLICT", retryConflict.getCode());
    }

    @Test
    @Order(3)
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
        assertEquals(1, bindings.size());
        Object b = bindings.get(0);
        // Verified monitoring_profile_revision cadence is 30000 ms (not the tampered 60000 ms live recurring assignment!)
        assertEquals(30000L, b.getClass().getMethod("cadenceMs").invoke(b));
        assertEquals(credProfileId.toString(), b.getClass().getMethod("credentialProfileRef").invoke(b));
        Object snmp = b.getClass().getMethod("snmp").invoke(b);
        assertEquals(List.of(".1.3.6.1.2.1.2.2.1.10"), snmp.getClass().getMethod("oids").invoke(snmp));
    }

    @Test
    @Order(4)
    void concurrentO1O2SerializationAndBeforeCommitFaultAndRollback() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        var fixture = createValidFixture();
        Object svc = newService();
        Class<?> svcCls = svc.getClass();
        Class<?> ctxCls = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");
        Method install = svcCls.getMethod("installOrSupersede", ctxCls, Map.class, Collection.class,
                boolean.class, boolean.class, String.class, Map.class, metaCls);
        Method lookupMut = svcCls.getMethod("currentContextForActiveDeploymentForMutation", UUID.class);
        Method revoke = svcCls.getMethod("revokeContext", UUID.class, UUID.class, long.class, String.class, String.class);

        // O1 serialization: TX1 locks deployment+head FOR SHARE on rev 2, holds via latch, TX2 revoke blocks until TX1 commits
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch tx1Locked = new CountDownLatch(1);
            CountDownLatch allowTx1Commit = new CountDownLatch(1);
            Future<Object> f1 = pool.submit(() -> tx.execute(st -> {
                Object h = invokeUnchecked(lookupMut, svc, tenantId);
                tx1Locked.countDown();
                try {
                    assertTrue(allowTx1Commit.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                return h;
            }));
            assertTrue(tx1Locked.await(10, TimeUnit.SECONDS));
            AtomicReference<Throwable> revokeErr = new AtomicReference<>();
            Future<Object> f2 = pool.submit(() -> {
                try {
                    return tx.execute(st -> invokeUnchecked(revoke, svc, depId, tenantId, 2L, "o1-revoke", "tester"));
                } catch (Throwable t) {
                    revokeErr.set(t);
                    return null;
                }
            });
            Thread.sleep(150);
            assertFalse(f2.isDone(), "O1: revokeContext must serialize behind TX1 lock, not deadlock or race");
            allowTx1Commit.countDown();
            assertNotNull(f1.get(10, TimeUnit.SECONDS));
            assertNotNull(f2.get(10, TimeUnit.SECONDS));
            assertNull(revokeErr.get());
        } finally {
            pool.shutdownNow();
        }

        // Deliberate same-transaction fault before commit on rev 3 -> ENG_CONTEXT_CHANGED_CONCURRENTLY + full rollback
        UUID cid3 = UUID.randomUUID();
        Object metaC3 = newMeta(cid3, 2L, 2L, sha256("desired-c3".getBytes(StandardCharsets.UTF_8)));
        tx.execute(st -> invokeUnchecked(install, svc,
                fixture.ctx(), Map.of("lab-key-01", spki), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, fixture.captured(), metaC3));
        DomainException faultEx = assertThrows(DomainException.class, () -> tx.execute(st -> {
            invokeUnchecked(lookupMut, svc, tenantId);
            invokeUnchecked(revoke, svc, depId, tenantId, 3L, "deliberate-same-tx-fault", "tester");
            return null;
        }));
        assertEquals("ENG_CONTEXT_CHANGED_CONCURRENTLY", faultEx.getCode());
        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT head_state FROM platform.eng_lab_context_head WHERE deployment_id=:d AND tenant_id=:t",
                Map.of("d", depId, "t", tenantId), String.class));
    }

    private Object newService() throws Exception {
        return Class.forName(PREFIX + "PostgresEngineeringContextService")
                .getConstructor(NamedParameterJdbcTemplate.class)
                .newInstance(jdbc);
    }

    private Object newMeta(UUID cid, Long expectedCurrentRev, long gen, String desired) throws Exception {
        Constructor<?> ctor = Class.forName(PREFIX + "ContextInstallMetadata").getConstructors()[0];
        Map<?, ?> pins = Map.of("bind-e1-01", Class.forName(PREFIX + "ContextInstallMetadata$BindingPinOverride")
                .getConstructor(String.class, String.class)
                .newInstance(credProfileId.toString(), null));
        return ctor.newInstance(cid, expectedCurrentRev, gen, desired, null, null, pins);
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

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] p256Spki() throws Exception {
        var kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        return kpg.generateKeyPair().getPublic().getEncoded();
    }

    private record FixtureBundle(Object ctx, Map<String, ?> captured) {}

    @SuppressWarnings("unchecked")
    private FixtureBundle createValidFixture() throws Exception {
        var helper = Class.forName(PREFIX + "EngineeringInstallerTest");
        var validMap = helper.getDeclaredMethod("validContextMap", String.class, String.class);
        validMap.setAccessible(true);
        var canon = helper.getDeclaredMethod("canonicalBytes", Map.class);
        canon.setAccessible(true);

        Map<String, Object> m = (Map<String, Object>) validMap.invoke(null, proofSha, spkiSha);
        m.put("deployment_id", depId.toString());
        m.put("tenant_id", tenantId.toString());
        m.put("sensor_id", sensorId);
        m.put("entity_ids", List.of(entityId.toString()));
        m.put("profile_bindings", List.of(Map.of(
                "tenant_id", tenantId.toString(),
                "profile_id", profileId.toString(),
                "profile_version", 1L
        )));
        var pb = new java.util.TreeMap<>(((List<Map<String, Object>>) m.get("plan_bindings")).get(0));
        pb.put("binding_id", "bind-e1-01");
        pb.put("entity_id", entityId.toString());
        pb.put("sensor_id", sensorId);
        pb.put("profile_id", profileId.toString());
        pb.put("profile_digest_sha256", sha256(profileJson().getBytes(StandardCharsets.UTF_8)));
        pb.put("plan_sha256", realPlanSha);
        m.put("plan_bindings", List.of(pb));
        m.put("evidence_refs", List.of(
                Map.of("filename", "c4_artifact.json", "byte_size", realC4Bytes.length,
                        "sha256", sha256(realC4Bytes), "artifact_kind", "c4_artifact"),
                Map.of("filename", "formula_basis.json", "byte_size", 512,
                        "sha256", sha256("fb".getBytes(StandardCharsets.UTF_8)), "artifact_kind", "formula_basis"),
                Map.of("filename", "aggregate_fit_report.json", "byte_size", 512,
                        "sha256", sha256("agg".getBytes(StandardCharsets.UTF_8)), "artifact_kind", "aggregate_fit_report")
        ));
        byte[] rawWithoutDigest = (byte[]) canon.invoke(null, m);
        String dig = sha256(rawWithoutDigest);
        m.put("approval_digest_sha256", dig);
        byte[] raw = (byte[]) canon.invoke(null, m);
        Object ctx = Class.forName(PREFIX + "LabApprovalContext")
                .getMethod("parseAndValidate", byte[].class, String.class, String.class, Instant.class)
                .invoke(null, raw, dig, m.get("source_manifest_sha256"), Instant.parse("2026-12-15T12:00:00Z"));
        @SuppressWarnings("rawtypes")
        List refs = (List) ctx.getClass().getMethod("evidenceRefs").invoke(ctx);
        Object c4Ref = refs.get(0);
        Object capC4 = Class.forName(PREFIX + "BoundedEvidenceReader$CapturedEvidence")
                .getConstructor(Class.forName(PREFIX + "LabApprovalContext$EvidenceRef"), byte[].class)
                .newInstance(c4Ref, realC4Bytes);
        return new FixtureBundle(ctx, Map.of("c4_artifact", capC4));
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
        realPlanSha = sha256(om.writeValueAsBytes(new java.util.TreeMap<>(Map.of(
                "coreResourceId", def.demand().coreResourceId(),
                "monitors", def.monitors(),
                "schema", 1,
                "sensorStorageResourceId", def.demand().sensorStorageResourceId()
        ))));
        var calJson = om.writeValueAsBytes(Map.of(
                "modelVersion", "v1",
                "controlConfiguration", Map.of(
                        "schemaVersion", 1,
                        "sensorId", sensorId,
                        "bootEpoch", "b1",
                        "scheduler", Map.of(
                                "maxTrackedAssignments", 128,
                                "maxTrackedJobs", 256,
                                "pools", Map.of("NETWORK_POLL", Map.of("workers", 2, "queueDepth", 16))
                        )
                ),
                "executionCapacity", 100,
                "baselineUnits", 1,
                "activeJobUnits", 1,
                "queuedJobUnits", 1,
                "trackedAssignmentUnits", 1,
                "plans", List.of(Map.of(
                        "planSha256", realPlanSha,
                        "coreBytes", 1024,
                        "sensorBytes", 2048,
                        "sensorUnits", 1.0,
                        "evidence", Map.of(),
                        "monitors", def.monitors(),
                        "coreResourceId", "core-vol",
                        "sensorStorageResourceId", "sensor-vol"
                )),
                "validUntil", "2026-12-20T12:34:56.789120Z",
                "synthetic", true
        ));
        realC4Bytes = calJson;
        String profSha = sha256(profileJson().getBytes(StandardCharsets.UTF_8));
        tx.execute(st -> {
            jdbc.update("""
                    INSERT INTO platform.monitoring_profile_revision(
                        tenant_id, profile_id, version, definition, content_sha256, created_by, reason, created_at
                    ) VALUES (:t, :p, 1, CAST(:d AS jsonb), :s, 'test', 'eng-fixture', clock_timestamp())
                    """, Map.of("t", tenantId, "p", profileId, "d", profileJson(), "s", profSha));
            jdbc.update("""
                    INSERT INTO platform.credential_profile(
                        tenant_id, profile_id, type, display_name, status, revision,
                        encrypted_secret_ref, allowed_sensor_ids, nonsecret_parameters, created_by, updated_at
                    ) VALUES (
                        :t, :cp, 'SNMP', 'lab-cred', 'ACTIVE', 1,
                        :sec, CAST(:sids AS jsonb), CAST('{}' AS jsonb), 'test', clock_timestamp()
                    )
                    """, Map.of("t", tenantId, "cp", credProfileId, "sec", UUID.randomUUID(),
                    "sids", "[\"" + sensorId + "\"]"));
            // Seed a divergent live recurring assignment to prove exportApprovedPlanSet never reads it
            jdbc.update("""
                    INSERT INTO platform.sensor_recurring_state(
                        tenant_id, sensor_id, desired_generation, desired_checksum, updated_at
                    ) VALUES (:t, :s, 1, :chk, clock_timestamp()) ON CONFLICT DO NOTHING
                    """, Map.of("t", tenantId, "s", sensorId, "chk", "a".repeat(64)));
            jdbc.update("""
                    INSERT INTO platform.sensor_recurring_assignment(
                        tenant_id, sensor_id, assignment_id, entity_id, monitor_definition_id,
                        scheduling_class, execution_class, cadence_ms, freshness_ms, phase_version,
                        execution_timeout_ms, credential_profile_ref, protocol, protocol_params_json,
                        assigned_by, assigned_at
                    ) VALUES (
                        :t, :s, 'tampered-live-60s', :e, 'mon-snmp-if-in-octets',
                        'OPERATIONAL_CRITICAL', 'NETWORK_POLL', 60000, 120000, 1,
                        5000, :cp, 'SNMP', CAST('{"operation":"GET","oids":[".1.3.6.1.2.1.1.3.0"]}' AS jsonb),
                        'test', clock_timestamp()
                    )
                    """, Map.of("t", tenantId, "s", sensorId, "e", entityId, "cp", credProfileId.toString()));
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
            jdbc.update("""
                    INSERT INTO platform.entity(
                        entity_id, tenant_id, entity_type, display_name, lifecycle_state, first_seen_at, last_seen_at
                    ) VALUES (:e, :t, 'ROUTER', :n, 'MONITORED', clock_timestamp(), clock_timestamp())
                    ON CONFLICT DO NOTHING
                    """, Map.of("e", entityId, "t", tenantId, "n", "ent-" + entityId));
            jdbc.update("""
                    INSERT INTO platform.sensor(
                        sensor_id, tenant_id, role, status, allow_all_tenant_entities, created_at, updated_at
                    ) VALUES (:s, :t, 'NETWORK', 'ACTIVE', FALSE, clock_timestamp(), clock_timestamp())
                    ON CONFLICT DO NOTHING
                    """, Map.of("s", sensorId, "t", tenantId));
            return null;
        });
    }

    private UUID seedEndpoint(String addr) {
        UUID epId = UUID.randomUUID();
        tx.execute(st -> {
            jdbc.update("""
                    INSERT INTO platform.entity_management_endpoint(
                        endpoint_id, tenant_id, entity_id, address_type, address, state, source, is_primary,
                        created_by, created_at, updated_by, updated_at
                    ) VALUES (:id, :t, :e, 'IPV4', :a, 'ACTIVE', 'MANUAL', TRUE, 'test', clock_timestamp(), 'test', clock_timestamp())
                    """, Map.of("id", epId, "t", tenantId, "e", entityId, "a", addr));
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

    private void insertPollGrant(UUID gid, long gen, String mon, String chk) {
        jdbc.update("""
                INSERT INTO platform.sensor_poll_grant(
                    grant_id, tenant_id, sensor_id, entity_id, endpoint_id, grant_generation, assignment_generation,
                    protocol, issued_address_type, issued_address, profile_plan_id, profile_plan_version,
                    issued_at, window_start, window_end, issued_by, status, updated_at
                ) VALUES (
                    :g, :t, :s, :e, :ep, :gen, :gen,
                    'SNMP', 'IPV4', '10.0.0.1', :mon, :chk,
                    clock_timestamp(), clock_timestamp(), clock_timestamp() + interval '5 minutes',
                    'test', 'ISSUED', clock_timestamp()
                )
                """, Map.of("g", gid, "t", tenantId, "s", sensorId, "e", entityId, "ep", endpointId,
                "gen", gen, "mon", mon, "chk", chk));
    }

    private void insertExecutionBinding(UUID gid, String aid, long gen, String chk) {
        jdbc.update("""
                INSERT INTO platform.sensor_poll_grant_execution_binding(
                    grant_id, tenant_id, sensor_id, incarnation_id, incarnation_generation,
                    assignment_id, assignment_generation, plan_checksum
                ) VALUES (:g, :t, :s, :inc, 1, :aid, :gen, :chk)
                """, Map.of("g", gid, "t", tenantId, "s", sensorId, "inc", incId, "aid", aid, "gen", gen, "chk", chk));
    }

    private void insertLease(UUID lid, UUID gid, String mon, long fence) {
        jdbc.update("""
                INSERT INTO platform.sensor_poll_execution_lease(
                    lease_id, tenant_id, sensor_id, entity_id, monitor_id, protocol,
                    grant_id, owner_id, owner_token, fence, slot_due, expires_at, status
                ) VALUES (
                    :l, :t, :s, :e, :m, 'SNMP',
                    :g, :o, :ot, :f, clock_timestamp(), clock_timestamp() + interval '5 minutes', 'HELD'
                )
                """, Map.of("l", lid, "t", tenantId, "s", sensorId, "e", entityId, "m", mon, "g", gid,
                "o", UUID.randomUUID(), "ot", UUID.randomUUID(), "f", fence));
    }
}
