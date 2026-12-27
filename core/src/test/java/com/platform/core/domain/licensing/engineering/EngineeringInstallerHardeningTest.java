package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EffectiveGrantVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Stage A hardening controls for WO-L3 installer (#484 R484-01..04 + Push 1).
 * Independent equivalent of review484-r1-probes-20261215/InstallerIndependentTest,
 * plus finite plan_bindings, sorted unique entity_ids, complete row verification,
 * global lock order, and bounded single-read evidence capture. Variant-safe for -Prelease.
 */
class EngineeringInstallerHardeningTest {
    private static final String PREFIX = "com.platform.core.domain.licensing.engineering.";
    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");

    private static boolean isEngineeringBuild() {
        return EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");
    }

    private static String hex(String s) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private static byte[] p256Spki() throws Exception {
        var kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        return kpg.generateKeyPair().getPublic().getEncoded();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fixtureWithSpki(String proofSha, String spkiSha) throws Exception {
        var helper = Class.forName(PREFIX + "EngineeringInstallerTest");
        var method = helper.getDeclaredMethod("validContextMap", String.class, String.class);
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(null, proofSha, spkiSha);
    }

    private static Map<String, Object> fixture() throws Exception {
        return fixtureWithSpki(hex("ag-unit-proof-digest"), hex("ag-unit-spki-placeholder"));
    }

    private static byte[] canonical(Map<String, Object> map) throws Exception {
        var helper = Class.forName(PREFIX + "EngineeringInstallerTest");
        var method = helper.getDeclaredMethod("canonicalBytes", Map.class);
        method.setAccessible(true);
        return (byte[]) method.invoke(null, map);
    }

    private static Object parse(Map<String, Object> m, boolean includeApprovalPin, boolean includeManifestPin) throws Exception {
        String digest = sha256(canonical(m));
        m.put("approval_digest_sha256", digest);
        return Class.forName(PREFIX + "LabApprovalContext")
                .getMethod("parseAndValidate", byte[].class, String.class, String.class, Instant.class)
                .invoke(null, canonical(m),
                        includeApprovalPin ? digest : null,
                        includeManifestPin ? m.get("source_manifest_sha256") : null,
                        NOW);
    }

    private static DomainException expectRefusal(ExecutableParse call) {
        InvocationTargetException ex = assertThrows(InvocationTargetException.class, call::run);
        assertInstanceOf(DomainException.class, ex.getCause());
        return (DomainException) ex.getCause();
    }

    @FunctionalInterface
    private interface ExecutableParse {
        void run() throws Exception;
    }

    @Test
    void matchedPinsAreAcceptedByParser() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        assertNotNull(parse(fixture(), true, true));
    }

    // R484-01
    @Test
    void missingExternalApprovalOrManifestPinsMustRefuse() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        assertAll(
                () -> expectRefusal(() -> parse(fixture(), false, true)),
                () -> expectRefusal(() -> parse(fixture(), true, false)),
                () -> expectRefusal(() -> parse(fixture(), false, false)),
                () -> {
                    var m = fixture();
                    String d = sha256(canonical(m));
                    m.put("approval_digest_sha256", d);
                    Method p = Class.forName(PREFIX + "LabApprovalContext")
                            .getMethod("parseAndValidate", byte[].class, String.class, String.class, Instant.class);
                    expectRefusal(() -> p.invoke(null, canonical(m), "", m.get("source_manifest_sha256"), NOW));
                    expectRefusal(() -> p.invoke(null, canonical(m), d, "0".repeat(64), NOW));
                }
        );
    }

    // R484-03: integer below / equal / above signed 64-bit & 32-bit bounds
    @Test
    void oversizedEpochCannotWrapToOneAndIntegerBoundsEnforced() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        assertAll(
                () -> {
                    var m = fixture();
                    m.put("deployment_epoch", BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE));
                    expectRefusal(() -> parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    m.put("deployment_epoch", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE));
                    expectRefusal(() -> parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    m.put("deployment_epoch", -1L);
                    expectRefusal(() -> parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    m.put("deployment_epoch", 0L);
                    assertNotNull(parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    m.put("deployment_epoch", Long.MAX_VALUE);
                    assertNotNull(parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    m.put("trust_revision", 0L);
                    expectRefusal(() -> parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    m.put("trust_revision", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE));
                    m.put("trust_keys", List.of(Map.of(
                            "kid", "lab-key-01", "issuer_id", "lab-issuer", "purpose", "issuer.grant",
                            "spki_sha256", hex("ag-unit-spki-placeholder"),
                            "trust_revision", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
                            "synthetic", true,
                            "valid_from", "2026-12-15T00:00:00Z", "valid_until", "2026-12-28T00:00:00Z"
                    )));
                    expectRefusal(() -> parse(m, true, true));
                },
                () -> {
                    var m = fixture();
                    @SuppressWarnings("unchecked")
                    var refs = new ArrayList<>((List<Map<String, Object>>) m.get("evidence_refs"));
                    refs.set(1, Map.of("filename", "formula_basis.json", "byte_size", 262145L,
                            "sha256", hex("ev-basis"), "artifact_kind", "formula_basis"));
                    m.put("evidence_refs", refs);
                    expectRefusal(() -> parse(m, true, true));
                }
        );
    }

    // R484-02
    @Test
    void installerDomainRefusalMustRollBackAuthorityWrites() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> installerClass = Class.forName(PREFIX + "GovernedEngineeringInstaller");
        Class<?> ctxClass = Class.forName(PREFIX + "LabApprovalContext");
        Method install = installerClass.getMethod(
                "install", ctxClass, Map.class, Collection.class, boolean.class, boolean.class, String.class);
        var tx = new AnnotationTransactionAttributeSource().getTransactionAttribute(install, installerClass);
        assertNotNull(tx);
        assertTrue(tx.rollbackOn(new DomainException("LICENCE_TRUST_KEY_CONFLICT", "fixture refusal")),
                "DomainException must trigger transaction rollback, never partial commit");
        assertTrue(tx.rollbackOn(new DomainException("LICENCE_CONTEXT_EXPIRED", "expired")),
                "Expired context refusal must also roll back transaction");

        // Expired clock_timestamp() must refuse WITHOUT writing any history/deployment row
        byte[] spki = p256Spki();
        String spkiSha = sha256(spki);
        String proofSha = hex("proof-expired-check");
        var ctx = parse(fixtureWithSpki(proofSha, spkiSha), true, true);
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(eq("SELECT clock_timestamp()"), eq(Map.of()), eq(Timestamp.class)))
                .thenReturn(Timestamp.from(Instant.parse("2026-12-29T09:59:59Z")));
        Object installer = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(jdbc);
        DomainException ex = expectRefusal(() -> install.invoke(
                installer, ctx, Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha));
        assertEquals("LICENCE_CONTEXT_EXPIRED", ex.getCode());
        verify(jdbc, never()).update(anyString(), any(MapSqlParameterSource.class));
    }

    // R484-04 + Lock order
    @SuppressWarnings("unchecked")
    @Test
    void installerVerifiesCompleteExistingDeploymentAndTrustKeyBindingsInLockOrder() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> installerClass = Class.forName(PREFIX + "GovernedEngineeringInstaller");
        Class<?> ctxClass = Class.forName(PREFIX + "LabApprovalContext");
        Method install = installerClass.getMethod(
                "install", ctxClass, Map.class, Collection.class, boolean.class, boolean.class, String.class);

        byte[] spki = p256Spki();
        String spkiSha = sha256(spki);
        String proofSha = hex("proof-r484-04");
        var baseMap = fixtureWithSpki(proofSha, spkiSha);
        Object ctx = parse(baseMap, true, true);
        String approvalDigest = (String) ctxClass.getMethod("approvalDigestSha256").invoke(ctx);

        Map<String, Object> matchingDeployment = new HashMap<>();
        matchingDeployment.put("deployment_id", UUID.fromString("01940000-0000-7000-8000-000000000010"));
        matchingDeployment.put("epoch", 1L);
        matchingDeployment.put("proof_key_sha256", proofSha);
        matchingDeployment.put("product_version", "1.0.0");
        matchingDeployment.put("wire_profile", "amrudai.licence.wire.v0.1.0-s1-candidate");
        matchingDeployment.put("trust_revision", 1L);
        matchingDeployment.put("clock_verified_until", Instant.parse("2026-12-20T00:00:00Z"));
        matchingDeployment.put("authority_evidence", approvalDigest);

        Map<String, Object> matchingKey = new HashMap<>();
        matchingKey.put("issuer_id", "lab-issuer");
        matchingKey.put("purpose", "issuer.grant");
        matchingKey.put("spki", spki);
        matchingKey.put("rev", 1L);
        matchingKey.put("syn", true);
        matchingKey.put("valid_from", Instant.parse("2026-12-15T00:00:00Z"));
        matchingKey.put("valid_until", Instant.parse("2026-12-28T00:00:00Z"));
        matchingKey.put("revoked", false);
        matchingKey.put("qref", "lead-note-7733454234");

        // 1. Positive matching existing binding succeeds and follows R3 single lock order:
        //    licence_deployment FOR UPDATE -> licence_trust_key FOR UPDATE (sorted by kid) -> tenant FOR UPDATE
        NamedParameterJdbcTemplate okJdbc = mockJdbc(matchingDeployment, matchingKey);
        Object okInstaller = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(okJdbc);
        Instant effective = (Instant) install.invoke(
                okInstaller, ctx, Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha);
        assertEquals(Instant.parse("2026-12-20T00:00:00Z"), effective);
        InOrder lockOrder = inOrder(okJdbc);
        lockOrder.verify(okJdbc).query(contains("FROM platform.licence_deployment WHERE active FOR UPDATE"), anyMap(), any(RowMapper.class));
        lockOrder.verify(okJdbc).query(contains("FROM platform.licence_trust_key WHERE deployment_id=:dep AND kid=:kid FOR UPDATE"), any(MapSqlParameterSource.class), any(RowMapper.class));
        lockOrder.verify(okJdbc).query(contains("FROM platform.tenant WHERE tenant_id=:tenant FOR UPDATE"), anyMap(), any(RowMapper.class));

        // 1b. Multiple trust keys lock in ascending kid order regardless of input list order
        byte[] spki2 = p256Spki();
        var multiMap = fixtureWithSpki(proofSha, spkiSha);
        multiMap.put("trust_keys", List.of(
                Map.of("kid", "lab-key-z", "issuer_id", "lab-issuer", "purpose", "issuer.grant",
                        "spki_sha256", sha256(spki2), "trust_revision", 1L, "synthetic", true,
                        "valid_from", "2026-12-15T00:00:00Z", "valid_until", "2026-12-28T00:00:00Z"),
                Map.of("kid", "lab-key-a", "issuer_id", "lab-issuer", "purpose", "issuer.grant",
                        "spki_sha256", spkiSha, "trust_revision", 1L, "synthetic", true,
                        "valid_from", "2026-12-15T00:00:00Z", "valid_until", "2026-12-28T00:00:00Z")
        ));
        Object multiCtx = parse(multiMap, true, true);
        Map<String, Object> multiDep = new HashMap<>(matchingDeployment);
        multiDep.put("authority_evidence", ctxClass.getMethod("approvalDigestSha256").invoke(multiCtx));
        NamedParameterJdbcTemplate multiJdbc = mockJdbc(multiDep, matchingKey);
        when(multiJdbc.query(contains("FROM platform.licence_trust_key"), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of());
        Object multiInstaller = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(multiJdbc);
        install.invoke(multiInstaller, multiCtx, Map.of("lab-key-a", spki, "lab-key-z", spki2),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha);
        InOrder multiOrder = inOrder(multiJdbc);
        multiOrder.verify(multiJdbc).query(contains("FROM platform.licence_deployment WHERE active FOR UPDATE"), anyMap(), any(RowMapper.class));
        multiOrder.verify(multiJdbc).query(contains("FROM platform.licence_trust_key"),
                argThat((MapSqlParameterSource p) -> "lab-key-a".equals(p.getValue("kid"))), any(RowMapper.class));
        multiOrder.verify(multiJdbc).query(contains("FROM platform.licence_trust_key"),
                argThat((MapSqlParameterSource p) -> "lab-key-z".equals(p.getValue("kid"))), any(RowMapper.class));
        multiOrder.verify(multiJdbc).query(contains("FROM platform.tenant WHERE tenant_id=:tenant FOR UPDATE"), anyMap(), any(RowMapper.class));

        // 2. Looser or mismatched existing deployment (product_version / clock_verified_until / authority_evidence) refuses
        for (var overrideEntry : List.of(
                Map.entry("product_version", "0.9.0"),
                Map.entry("wire_profile", "other.wire.profile"),
                Map.entry("authority_evidence", hex("older-digest")),
                Map.entry("clock_verified_until", Instant.parse("2026-12-25T00:00:00Z"))
        )) {
            Map<String, Object> badDep = new HashMap<>(matchingDeployment);
            badDep.put(overrideEntry.getKey(), overrideEntry.getValue());
            NamedParameterJdbcTemplate badJdbc = mockJdbc(badDep, matchingKey);
            Object badInstaller = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(badJdbc);
            DomainException ex = expectRefusal(() -> install.invoke(
                    badInstaller, ctx, Map.of("lab-key-01", spki),
                    List.of("dev", "identity", "poc-engineering"), true, false, proofSha));
            assertEquals("LICENCE_DEPLOYMENT_CONFLICT", ex.getCode());
        }

        // 3. Revoked trust key refuses without un-revoking; looser valid_until / mismatched valid_from / qref refuses
        for (var tkOverride : List.of(
                Map.entry("revoked", true),
                Map.entry("valid_until", Instant.parse("2026-12-30T00:00:00Z")),
                Map.entry("valid_from", Instant.parse("2026-12-14T00:00:00Z")),
                Map.entry("qref", "other-approval")
        )) {
            Map<String, Object> badTk = new HashMap<>(matchingKey);
            badTk.put(tkOverride.getKey(), tkOverride.getValue());
            NamedParameterJdbcTemplate badJdbc = mockJdbc(matchingDeployment, badTk);
            Object badInstaller = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(badJdbc);
            DomainException ex = expectRefusal(() -> install.invoke(
                    badInstaller, ctx, Map.of("lab-key-01", spki),
                    List.of("dev", "identity", "poc-engineering"), true, false, proofSha));
            assertEquals("LICENCE_TRUST_KEY_CONFLICT", ex.getCode());
        }
    }

    @SuppressWarnings("unchecked")
    private static NamedParameterJdbcTemplate mockJdbc(Map<String, Object> deploymentRow, Map<String, Object> trustKeyRow) {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(eq("SELECT clock_timestamp()"), eq(Map.of()), eq(Timestamp.class)))
                .thenReturn(Timestamp.from(NOW));
        when(jdbc.query(contains("FROM platform.licence_deployment"), anyMap(), any(RowMapper.class)))
                .thenReturn(List.of(deploymentRow));
        when(jdbc.query(contains("FROM platform.tenant"), anyMap(), any(RowMapper.class)))
                .thenReturn(List.of(UUID.fromString("018f0e0a-0000-7000-8000-000000000001")));
        when(jdbc.query(contains("FROM platform.licence_trust_key"), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(trustKeyRow));
        return jdbc;
    }

    // Push 1: sensor_id, sorted unique entity_ids (<=10), plan_bindings, multiplicity, exclusive/coexisting alternatives
    @SuppressWarnings("unchecked")
    @Test
    void finitePlanBindingsSortedEntitiesAndAlternativeRulesAreEnforced() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        // 10 entities + exclusive alternative + coexisting alternative passes
        var m10 = fixture();
        List<String> tenIds = new ArrayList<>();
        List<Map<String, Object>> bindings10 = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            String eid = String.format("01940000-0000-7000-8000-0000000001%02d", i);
            tenIds.add(eid);
            var b = new TreeMap<String, Object>();
            b.put("binding_id", String.format("bind-%02d", i));
            b.put("entity_id", eid);
            b.put("sensor_id", "sensor-lab-01");
            b.put("profile_id", "01940000-0000-7000-8000-000000000040");
            b.put("profile_version", 1L);
            b.put("profile_digest_sha256", hex("prof-" + i));
            b.put("plan_sha256", hex("plan-" + i));
            b.put("desired_control_checksum", hex("ctrl-" + i));
            b.put("desired_recurring_checksum", hex("rec-" + i));
            b.put("multiplicity", 1);
            b.put("exclusivity_group", i <= 2 ? "ex-pair-1" : "NONE");
            b.put("coexistence_group", i == 3 ? "coex-1" : "NONE");
            bindings10.add(b);
        }
        m10.put("entity_ids", tenIds);
        m10.put("plan_bindings", bindings10);
        m10.put("exclusive_alternatives", List.of(Map.of(
                "group", "ex-pair-1",
                "exactly_one_of_binding_ids", List.of("bind-01", "bind-02")
        )));
        m10.put("coexisting_alternatives", List.of(Map.of(
                "group", "coex-1",
                "all_of_binding_ids", List.of("bind-03")
        )));
        assertNotNull(parse(m10, true, true));

        // 11 entities exceeds cap (10)
        var m11 = fixture();
        List<String> eleven = new ArrayList<>(tenIds);
        eleven.add("01940000-0000-7000-8000-000000000111");
        m11.put("entity_ids", eleven);
        m11.put("plan_bindings", bindings10);
        m11.put("exclusive_alternatives", m10.get("exclusive_alternatives"));
        m11.put("coexisting_alternatives", m10.get("coexisting_alternatives"));
        expectRefusal(() -> parse(m11, true, true));

        // Unsorted entity_ids refuses
        var mUnsorted = fixture();
        mUnsorted.put("entity_ids", List.of(
                "01940000-0000-7000-8000-000000000102",
                "01940000-0000-7000-8000-000000000101"
        ));
        expectRefusal(() -> parse(mUnsorted, true, true));

        // Duplicate entity_ids refuses
        var mDup = fixture();
        mDup.put("entity_ids", List.of(
                "01940000-0000-7000-8000-000000000101",
                "01940000-0000-7000-8000-000000000101"
        ));
        expectRefusal(() -> parse(mDup, true, true));

        // Multiplicity != 1 refuses (0, 2)
        for (int badMult : List.of(0, 2)) {
            var mMult = fixture();
            var b = new TreeMap<>(((List<Map<String, Object>>) mMult.get("plan_bindings")).get(0));
            b.put("multiplicity", badMult);
            mMult.put("plan_bindings", List.of(b));
            expectRefusal(() -> parse(mMult, true, true));
        }

        // Sensor mismatch on binding & blank sensor_id refuse
        var mSensorBad = fixture();
        mSensorBad.put("sensor_id", " sensor-lab-01");
        expectRefusal(() -> parse(mSensorBad, true, true));

        var mBindingSensor = fixture();
        var bs = new TreeMap<>(((List<Map<String, Object>>) mBindingSensor.get("plan_bindings")).get(0));
        bs.put("sensor_id", "sensor-other");
        mBindingSensor.put("plan_bindings", List.of(bs));
        expectRefusal(() -> parse(mBindingSensor, true, true));

        // Exclusivity group without matching exclusive_alternatives refuses
        var mMissingEx = fixture();
        var be = new TreeMap<>(((List<Map<String, Object>>) mMissingEx.get("plan_bindings")).get(0));
        be.put("exclusivity_group", "ex-missing");
        mMissingEx.put("plan_bindings", List.of(be));
        expectRefusal(() -> parse(mMissingEx, true, true));

        // R484-05: Exact per-group member-set equality for BOTH exclusive and coexisting groups
        // (positive 3-member groups + missing-first, missing-middle, missing-last negatives)
        var completeGroups = buildSixBindingGroupFixture();
        assertNotNull(parse(completeGroups, true, true));

        for (List<String> partialMembers : List.of(
                List.of("gbind-02", "gbind-03"), // missing-first
                List.of("gbind-01", "gbind-03"), // missing-middle
                List.of("gbind-01", "gbind-02")  // missing-last
        )) {
            var badEx = buildSixBindingGroupFixture();
            badEx.put("exclusive_alternatives", List.of(Map.of(
                    "group", "ex-three",
                    "exactly_one_of_binding_ids", partialMembers
            )));
            DomainException ex = expectRefusal(() -> parse(badEx, true, true));
            assertEquals("LICENCE_APPROVAL_INVALID", ex.getCode());
        }
        for (List<String> partialMembers : List.of(
                List.of("gbind-05", "gbind-06"), // missing-first
                List.of("gbind-04", "gbind-06"), // missing-middle
                List.of("gbind-04", "gbind-05")  // missing-last
        )) {
            var badCo = buildSixBindingGroupFixture();
            badCo.put("coexisting_alternatives", List.of(Map.of(
                    "group", "co-three",
                    "all_of_binding_ids", partialMembers
            )));
            DomainException ex = expectRefusal(() -> parse(badCo, true, true));
            assertEquals("LICENCE_APPROVAL_INVALID", ex.getCode());
        }
    }

    private static Map<String, Object> buildSixBindingGroupFixture() throws Exception {
        var m = fixture();
        List<String> eids = new ArrayList<>();
        List<Map<String, Object>> bindings = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            String eid = String.format("01940000-0000-7000-8000-0000000002%02d", i);
            eids.add(eid);
            var b = new TreeMap<String, Object>();
            b.put("binding_id", String.format("gbind-%02d", i));
            b.put("entity_id", eid);
            b.put("sensor_id", "sensor-lab-01");
            b.put("profile_id", "01940000-0000-7000-8000-000000000040");
            b.put("profile_version", 1L);
            b.put("profile_digest_sha256", hex("gprof-" + i));
            b.put("plan_sha256", hex("gplan-" + i));
            b.put("desired_control_checksum", hex("gctrl-" + i));
            b.put("desired_recurring_checksum", hex("grec-" + i));
            b.put("multiplicity", 1);
            b.put("exclusivity_group", i <= 3 ? "ex-three" : "NONE");
            b.put("coexistence_group", i >= 4 ? "co-three" : "NONE");
            bindings.add(b);
        }
        m.put("entity_ids", eids);
        m.put("plan_bindings", bindings);
        m.put("exclusive_alternatives", List.of(Map.of(
                "group", "ex-three",
                "exactly_one_of_binding_ids", List.of("gbind-01", "gbind-02", "gbind-03")
        )));
        m.put("coexisting_alternatives", List.of(Map.of(
                "group", "co-three",
                "all_of_binding_ids", List.of("gbind-04", "gbind-05", "gbind-06")
        )));
        return m;
    }

    // Push 1: Bounded single-read capture (valid, symlink, traversal, oversize, changed bytes/size)
    @SuppressWarnings("unchecked")
    @Test
    void boundedEvidenceReaderEnforcesSingleReadNoSymlinkNoTraversalNoOversize(@TempDir Path dir) throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> ctxClass = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> readerClass = Class.forName(PREFIX + "BoundedEvidenceReader");
        Class<?> refClass = Class.forName(PREFIX + "LabApprovalContext$EvidenceRef");
        Class<?> installerClass = Class.forName(PREFIX + "GovernedEngineeringInstaller");

        byte[] basisBytes = "{\"schema\":\"POC_PROVISIONAL_FORMULA_BASIS_V1\"}\n".getBytes(StandardCharsets.UTF_8);
        byte[] c4Bytes = "{\"schema\":\"POC_PROVISIONAL_CAPACITY_V1\"}\n".getBytes(StandardCharsets.UTF_8);
        byte[] aggBytes = "{\"schema\":\"POC_PROVISIONAL_AGGREGATE_FIT_V1\"}\n".getBytes(StandardCharsets.UTF_8);
        Path artDir = dir.resolve("evidence");
        Files.createDirectories(artDir);
        Files.write(artDir.resolve("formula_basis.json"), basisBytes);
        Files.write(artDir.resolve("c4_artifact.json"), c4Bytes);
        Files.write(artDir.resolve("aggregate_fit_report.json"), aggBytes);

        // Capture-then-tamper refusal: capturePinnedSet succeeds on un-tampered pinned files,
        // and modified evidence then causes installWithEvidenceCapture to refuse before reaching JDBC
        // (does not claim an end-to-end DB install under capture; see positive capture install check below).
        byte[] spki = p256Spki();
        String spkiSha = sha256(spki);
        String proofSha = hex("proof-capture-positive");
        var m = fixtureWithSpki(proofSha, spkiSha);
        m.put("evidence_refs", List.of(
                Map.of("filename", "formula_basis.json", "byte_size", basisBytes.length, "sha256", sha256(basisBytes), "artifact_kind", "formula_basis"),
                Map.of("filename", "c4_artifact.json", "byte_size", c4Bytes.length, "sha256", sha256(c4Bytes), "artifact_kind", "c4_artifact"),
                Map.of("filename", "aggregate_fit_report.json", "byte_size", aggBytes.length, "sha256", sha256(aggBytes), "artifact_kind", "aggregate_fit_report")
        ));
        Object ctx = parse(m, true, true);
        @SuppressWarnings("rawtypes")
        List refs = (List) ctxClass.getMethod("evidenceRefs").invoke(ctx);
        Method captureSet = readerClass.getMethod("capturePinnedSet", Path.class, List.class, Set.class, long.class);
        Map<?, ?> captured = (Map<?, ?>) captureSet.invoke(null, artDir, refs,
                Set.of("formula_basis", "c4_artifact", "aggregate_fit_report"), 262_144L);
        assertEquals(3, captured.size());

        // True un-tampered capture proceeds cleanly into installWithEvidenceCapture DB path
        NamedParameterJdbcTemplate okCapJdbc = mock(NamedParameterJdbcTemplate.class);
        when(okCapJdbc.queryForObject(eq("SELECT clock_timestamp()"), eq(Map.of()), eq(Timestamp.class)))
                .thenReturn(Timestamp.from(NOW));
        when(okCapJdbc.query(contains("FROM platform.tenant"), anyMap(), any(RowMapper.class)))
                .thenReturn(List.of(UUID.fromString("018f0e0a-0000-7000-8000-000000000001")));
        Object okCapInstaller = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(okCapJdbc);
        Method installWithEv = installerClass.getMethod("installWithEvidenceCapture",
                ctxClass, Map.class, Collection.class, boolean.class, boolean.class, String.class, Path.class);
        Instant capEffective = (Instant) installWithEv.invoke(okCapInstaller, ctx, Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha, artDir);
        assertEquals(Instant.parse("2026-12-20T00:00:00Z"), capEffective);
        verify(okCapJdbc, atLeastOnce()).update(anyString(), any(MapSqlParameterSource.class));

        // Traversal & backslash refuse
        Method captureOnce = readerClass.getMethod("captureOnce", Path.class, refClass, long.class);
        for (String badName : List.of("../secret.json", "sub/file.json", "a\\b.json")) {
            Object badRef = refClass.getConstructor(String.class, long.class, String.class, String.class)
                    .newInstance(badName, (long) basisBytes.length, sha256(basisBytes), "formula_basis");
            DomainException ex = expectRefusal(() -> captureOnce.invoke(null, artDir, badRef, 262_144L));
            assertEquals("LICENCE_APPROVAL_INVALID", ex.getCode());
        }

        // Symlink file & symlink base directory refuse
        Path linkTarget = Files.writeString(dir.resolve("outside.json"), "{}");
        Path symFile = artDir.resolve("sym_basis.json");
        Files.createSymbolicLink(symFile, linkTarget);
        byte[] outsideBytes = "{}".getBytes(StandardCharsets.UTF_8);
        Object symRef = refClass.getConstructor(String.class, long.class, String.class, String.class)
                .newInstance("sym_basis.json", (long) outsideBytes.length, sha256(outsideBytes), "formula_basis");
        expectRefusal(() -> captureOnce.invoke(null, artDir, symRef, 262_144L));

        Path symDir = dir.resolve("sym_dir");
        Files.createSymbolicLink(symDir, artDir);
        Object dirRef = refClass.getConstructor(String.class, long.class, String.class, String.class)
                .newInstance("formula_basis.json", (long) basisBytes.length, sha256(basisBytes), "formula_basis");
        expectRefusal(() -> captureOnce.invoke(null, symDir, dirRef, 262_144L));

        // Oversize & changed digest refuse
        byte[] overBytes = new byte[262_145];
        Arrays.fill(overBytes, (byte) 'a');
        Files.write(artDir.resolve("oversize.json"), overBytes);
        Object overRef = refClass.getConstructor(String.class, long.class, String.class, String.class)
                .newInstance("oversize.json", (long) overBytes.length, sha256(overBytes), "formula_basis");
        expectRefusal(() -> captureOnce.invoke(null, artDir, overRef, 262_144L));

        byte[] tampered = basisBytes.clone();
        tampered[0] = '[';
        Files.write(artDir.resolve("formula_basis.json"), tampered);
        expectRefusal(() -> captureOnce.invoke(null, artDir, dirRef, 262_144L));

        // installWithEvidenceCapture refuses modified evidence before reaching DB clock
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        Object installer = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(jdbc);
        DomainException tamperEx = expectRefusal(() -> installWithEv.invoke(
                installer, ctx, Map.of(), List.of("dev", "identity", "poc-engineering"),
                true, false, proofSha, artDir));
        assertEquals("LICENCE_APPROVAL_INVALID", tamperEx.getCode());
        verifyNoInteractions(jdbc);
    }

    @SuppressWarnings("unchecked")
    @Test
    void installForSupersessionPreservesTrustValidFromIdentityAndParseC4AcceptsObservationBound() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> ctxClass = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> installerClass = Class.forName(PREFIX + "GovernedEngineeringInstaller");
        Class<?> svcClass = Class.forName(PREFIX + "PostgresEngineeringContextService");

        byte[] spki = p256Spki();
        String spkiSha = sha256(spki);
        String proofSha = hex("proof-r484-21-01");
        var mGood = fixtureWithSpki(proofSha, spkiSha);
        mGood.put("trust_revision", 2L);
        mGood.put("approval_id", "lead-note-r2");
        mGood.put("catalogue_bindings", List.of(Map.of(
                "module_id", "mod-net",
                "meter_key", "devices",
                "unit", "COUNT",
                "accounting_basis", "CANONICAL_ENTITY_COUNT",
                "revision", 1L,
                "approval_reference", "lead-note-r2"
        )));
        mGood.put("trust_keys", List.of(Map.of(
                "kid", "lab-key-01",
                "issuer_id", "lab-issuer",
                "purpose", "issuer.grant",
                "spki_sha256", spkiSha,
                "trust_revision", 2L,
                "synthetic", true,
                "valid_from", "2026-12-15T00:00:00Z",
                "valid_until", "2026-12-29T00:00:00Z"
        )));
        Object ctxGood = parse(mGood, true, true);

        var mBadVf = fixtureWithSpki(proofSha, spkiSha);
        mBadVf.put("trust_revision", 2L);
        mBadVf.put("approval_id", "lead-note-r2-badvf");
        mBadVf.put("catalogue_bindings", List.of(Map.of(
                "module_id", "mod-net",
                "meter_key", "devices",
                "unit", "COUNT",
                "accounting_basis", "CANONICAL_ENTITY_COUNT",
                "revision", 1L,
                "approval_reference", "lead-note-r2-badvf"
        )));
        mBadVf.put("trust_keys", List.of(Map.of(
                "kid", "lab-key-01",
                "issuer_id", "lab-issuer",
                "purpose", "issuer.grant",
                "spki_sha256", spkiSha,
                "trust_revision", 2L,
                "synthetic", true,
                "valid_from", "2026-12-15T00:01:00Z",
                "valid_until", "2026-12-29T00:00:00Z"
        )));
        Object ctxBadVf = parse(mBadVf, true, true);

        Map<String, Object> existingDep = Map.of(
                "deployment_id", UUID.fromString("01940000-0000-7000-8000-000000000010"),
                "epoch", 1L,
                "proof_key_sha256", proofSha,
                "product_version", "1.0.0",
                "wire_profile", "amrudai.licence.wire.v0.1.0-s1-candidate",
                "trust_revision", 1L,
                "clock_verified_until", Instant.parse("2026-12-20T00:00:00Z"),
                "authority_evidence", hex("old-digest")
        );
        Map<String, Object> existingKey = new HashMap<>();
        existingKey.put("issuer_id", "lab-issuer");
        existingKey.put("purpose", "issuer.grant");
        existingKey.put("spki", spki);
        existingKey.put("rev", 1L);
        existingKey.put("syn", true);
        existingKey.put("valid_from", Instant.parse("2026-12-15T00:00:00Z"));
        existingKey.put("valid_until", Instant.parse("2026-12-28T00:00:00Z"));
        existingKey.put("revoked", false);
        existingKey.put("qref", "lead-note-7733454234");

        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(eq("SELECT clock_timestamp()"), eq(Map.of()), eq(Timestamp.class)))
                .thenReturn(Timestamp.from(NOW));
        when(jdbc.query(contains("FROM platform.licence_deployment"), anyMap(), any(RowMapper.class)))
                .thenReturn(List.of(existingDep));
        when(jdbc.query(contains("FROM platform.licence_trust_key"), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(existingKey));
        when(jdbc.query(contains("FROM platform.tenant"), anyMap(), any(RowMapper.class)))
                .thenReturn(List.of(UUID.fromString("018f0e0a-0000-7000-8000-000000000001")));

        Object installer = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(jdbc);
        Method supersede = installerClass.getDeclaredMethod("installForSupersession",
                ctxClass, Map.class, Collection.class, boolean.class, boolean.class, String.class);
        supersede.setAccessible(true);

        DomainException conflictEx = expectRefusal(() -> supersede.invoke(
                installer, ctxBadVf, Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha));
        assertEquals("LICENCE_TRUST_KEY_CONFLICT", conflictEx.getCode());
        verify(jdbc, never()).update(contains("UPDATE platform.licence_trust_key"), any(MapSqlParameterSource.class));

        Instant supersededUntil = (Instant) supersede.invoke(
                installer, ctxGood, Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, proofSha);
        assertEquals(Instant.parse("2026-12-20T00:00:00Z"), supersededUntil);
        verify(jdbc, times(2)).update(contains("UPDATE platform.licence_deployment"), any(MapSqlParameterSource.class));
        verify(jdbc, times(1)).update(contains("UPDATE platform.licence_trust_key"), any(MapSqlParameterSource.class));

        Object svc = svcClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(mock(NamedParameterJdbcTemplate.class));
        Method parseC4 = svcClass.getDeclaredMethod("parseC4Plans", byte[].class);
        parseC4.setAccessible(true);
        String c4WithObs = """
                {
                  "modelVersion": "v1",
                  "controlConfiguration": {
                    "logLevel": "INFO",
                    "scheduler": {
                      "maxWorkers": 4,
                      "maxQueueDepth": 16,
                      "maxTrackedAssignments": 32,
                      "maxTrackedJobs": 64,
                      "maxPayloadBytes": 1048576,
                      "defaultExecutionTimeoutMs": 5000,
                      "shutdownGracePeriodMs": 10000,
                      "retryMaxAttempts": 3,
                      "retryInitialBackoffMs": 100,
                      "retryMaxBackoffMs": 1000,
                      "retryJitterBasisPoints": 500,
                      "pools": {"NETWORK_POLL": {"workers": 2, "queueDepth": 8}}
                    },
                    "transport": {
                      "requestTimeoutMs": 10000,
                      "maxRequestBytes": 1048576,
                      "maxResponseBytes": 1048576,
                      "uploadBatchRecords": 100,
                      "uploadBatchBytes": 524288
                    }
                  },
                  "executionCapacity": 100,
                  "baselineUnits": 1,
                  "activeJobUnits": 1,
                  "queuedJobUnits": 1,
                  "trackedAssignmentUnits": 1,
                  "plans": [],
                  "valid_until": "2026-12-22T00:00:00Z",
                  "resourceObservationValidUntil": "2026-12-21T00:00:00Z",
                  "synthetic": true
                }
                """;
        Map<?, ?> plans = (Map<?, ?>) parseC4.invoke(svc, c4WithObs.getBytes(StandardCharsets.UTF_8));
        assertTrue(plans.isEmpty());

        String c4Unknown = c4WithObs.replace("\"synthetic\": true", "\"synthetic\": true, \"rogue\": 1");
        DomainException badC4 = expectRefusal(() -> parseC4.invoke(svc, c4Unknown.getBytes(StandardCharsets.UTF_8)));
        assertEquals("ENG_EXPORT_INVALID", badC4.getCode());
    }
}
