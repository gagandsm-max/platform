package com.platform.core.domain.licensing.engineering;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EffectiveGrantVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Failing-first Stage A unit controls for WO-L3 Spec v2 engineering installer classes.
 * Variant-safe: in -Prelease builds, asserts all 3 engineering classes are absent;
 * in -Pengineering builds, exercises full Spec v2 contracts via reflective invocation.
 * Zero signers, private keys, signed grants, or database trust rows persisted.
 */
class EngineeringInstallerTest {
    private static final String PREFIX = "com.platform.core.domain.licensing.engineering.";
    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");

    private static boolean isEngineeringBuild() {
        return EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");
    }

    private static String hex64(String tag) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(tag.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(d);
    }

    private static String hex40(String tag) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-1").digest(tag.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(d);
    }

    private static byte[] p256Spki() throws Exception {
        var kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        return kpg.generateKeyPair().getPublic().getEncoded();
    }

    private static Map<String, Object> validContextMap(String proofKeySha, String spkiSha) throws Exception {
        var m = new TreeMap<String, Object>();
        m.put("schema_version", "POC_LAB_APPROVAL_CONTEXT_V1");
        m.put("approval_id", "lead-note-7733454234");
        m.put("recorded_by", "gagandsm-max");
        m.put("founder_quote_ref", "founder-chat-pin-01");
        m.put("run_id", "wo-l3-local-01");
        m.put("candidate_commit", hex40("cand-commit"));
        m.put("candidate_tree", hex40("cand-tree"));
        m.put("engineering_build_sha256", hex64("eng-jar"));
        m.put("source_manifest_sha256", hex64("source-manifest"));
        m.put("evidence_refs", List.of(
                Map.of("filename", "manifest.json", "byte_size", 512, "sha256", hex64("ev-manifest"), "artifact_kind", "manifest"),
                Map.of("filename", "formula_basis.json", "byte_size", 1024, "sha256", hex64("ev-basis"), "artifact_kind", "formula_basis"),
                Map.of("filename", "c4_artifact.json", "byte_size", 2048, "sha256", hex64("ev-c4"), "artifact_kind", "c4_artifact"),
                Map.of("filename", "aggregate_fit_report.json", "byte_size", 1536, "sha256", hex64("ev-agg-fit"), "artifact_kind", "aggregate_fit_report")
        ));
        m.put("deployment_id", "01940000-0000-7000-8000-000000000010");
        m.put("deployment_epoch", 1L);
        m.put("proof_key_sha256", proofKeySha);
        m.put("product_version", "1.0.0");
        m.put("wire_profile", "amrudai.licence.wire.v0.1.0-s1-candidate");
        m.put("trust_revision", 1L);
        m.put("tenant_id", "018f0e0a-0000-7000-8000-000000000001");
        m.put("sensor_id", "sensor-lab-01");
        m.put("entity_ids", List.of("01940000-0000-7000-8000-000000000101"));
        m.put("scope_id", "01940000-0000-7000-8000-000000000020");
        m.put("deployment_scope_id", "01940000-0000-7000-8000-000000000030");
        m.put("trust_keys", List.of(Map.of(
                "kid", "lab-key-01",
                "issuer_id", "lab-issuer",
                "purpose", "issuer.grant",
                "spki_sha256", spkiSha,
                "trust_revision", 1L,
                "synthetic", true,
                "valid_from", "2026-12-15T00:00:00Z",
                "valid_until", "2026-12-28T00:00:00Z"
        )));
        m.put("required_profiles", List.of("dev", "identity", "poc-engineering"));
        m.put("catalogue_bindings", List.of(Map.of(
                "module_id", "mod-net",
                "meter_key", "devices",
                "unit", "COUNT",
                "accounting_basis", "CANONICAL_ENTITY_COUNT",
                "revision", 1L,
                "approval_reference", "lead-note-7733454234"
        )));
        m.put("profile_bindings", List.of(Map.of(
                "tenant_id", "018f0e0a-0000-7000-8000-000000000001",
                "profile_id", "01940000-0000-7000-8000-000000000040",
                "profile_version", 1L
        )));
        var binding = new TreeMap<String, Object>();
        binding.put("binding_id", "bind-e1-01");
        binding.put("entity_id", "01940000-0000-7000-8000-000000000101");
        binding.put("sensor_id", "sensor-lab-01");
        binding.put("profile_id", "01940000-0000-7000-8000-000000000040");
        binding.put("profile_version", 1L);
        binding.put("profile_digest_sha256", hex64("profile-digest-01"));
        binding.put("plan_sha256", hex64("plan-digest-01"));
        binding.put("desired_control_checksum", hex64("control-checksum-01"));
        binding.put("desired_recurring_checksum", hex64("recurring-checksum-01"));
        binding.put("multiplicity", 1);
        binding.put("exclusivity_group", "NONE");
        binding.put("coexistence_group", "NONE");
        m.put("plan_bindings", List.of(binding));
        m.put("exclusive_alternatives", List.of());
        m.put("coexisting_alternatives", List.of());
        m.put("clock_evidence", Map.of(
                "observed_utc", "2026-12-15T11:55:00Z",
                "clock_verified_until", "2026-12-20T00:00:00Z",
                "source", "postgres_clock_timestamp",
                "evidence_sha256", hex64("clock-ev")
        ));
        m.put("issued_utc", "2026-12-15T10:00:00Z");
        m.put("expires_utc", "2026-12-29T09:59:59Z");
        m.put("trust_class", "ENGINEERING_TRUST");
        m.put("calibration_class", "PROVISIONAL_CALIBRATION");
        m.put("limitations", List.of("AL-LIC-01", "AL-CAL-01"));
        return m;
    }

    private static byte[] canonicalBytes(Map<String, Object> m) throws Exception {
        var json = new ObjectMapper().configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        return json.writeValueAsBytes(m);
    }

    private static DomainException invokeDomain(Method method, Object target, Object... args) throws Exception {
        try {
            method.invoke(target, args);
            fail("Expected DomainException from " + method.getName());
            return null;
        } catch (InvocationTargetException ex) {
            assertInstanceOf(DomainException.class, ex.getCause());
            return (DomainException) ex.getCause();
        }
    }

    @Test
    void reservedInstallerClassesExistOnlyInEngineeringVariant() throws Exception {
        List<String> names = List.of(
                "LabApprovalContext",
                "EngineeringInstallerStartupGate",
                "GovernedEngineeringInstaller",
                "BoundedEvidenceReader"
        );
        if (!isEngineeringBuild()) {
            for (String n : names) {
                assertThrows(ClassNotFoundException.class, () -> Class.forName(PREFIX + n),
                        "Release build must never include " + n);
            }
            return;
        }
        for (String n : names) {
            assertNotNull(Class.forName(PREFIX + n));
        }
    }

    @Test
    void labApprovalContextPinsBasisAndC4AndRefusesMissingOrFabricatedProofKey() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> ctxClass = Class.forName(PREFIX + "LabApprovalContext");
        Method parse = ctxClass.getMethod("parseAndValidate", byte[].class, String.class, String.class, Instant.class);

        byte[] spki = p256Spki();
        String spkiSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki));
        String proofSha = hex64("genuine-external-lab-proof-key");
        var base = validContextMap(proofSha, spkiSha);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes(base)));
        base.put("approval_digest_sha256", digest);

        // Positive bind including formula_basis + c4_artifact + aggregate_fit_report + informational recorded_by
        Object ctx = parse.invoke(null, canonicalBytes(base), digest, base.get("source_manifest_sha256"), NOW);
        assertEquals("gagandsm-max", ctxClass.getMethod("recordedBy").invoke(ctx));
        assertEquals(proofSha, ctxClass.getMethod("proofKeySha256").invoke(ctx));

        // 0. Missing any required pin (formula_basis, c4_artifact, aggregate_fit_report) refuses with LICENCE_APPROVAL_INVALID
        for (String missingKind : List.of("formula_basis", "c4_artifact", "aggregate_fit_report")) {
            var missingPin = validContextMap(proofSha, spkiSha);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> refs = (List<Map<String, Object>>) missingPin.get("evidence_refs");
            missingPin.put("evidence_refs", refs.stream().filter(r -> !missingKind.equals(r.get("artifact_kind"))).toList());
            String md = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes(missingPin)));
            missingPin.put("approval_digest_sha256", md);
            DomainException pinEx = invokeDomain(parse, null, canonicalBytes(missingPin), md, missingPin.get("source_manifest_sha256"), NOW);
            assertEquals("LICENCE_APPROVAL_INVALID", pinEx.getCode());
        }

        // 1. Missing or fabricated constant proof_key_sha256 refuses with LICENCE_DEPLOYMENT_PROOF_KEY_MISSING
        for (String fake : List.of("", "0".repeat(64), "a".repeat(64))) {
            var badProof = validContextMap(fake, spkiSha);
            String bd = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes(badProof)));
            badProof.put("approval_digest_sha256", bd);
            DomainException ex = invokeDomain(parse, null, canonicalBytes(badProof), bd, badProof.get("source_manifest_sha256"), NOW);
            assertEquals("LICENCE_DEPLOYMENT_PROOF_KEY_MISSING", ex.getCode());
        }

        // 2. Founder/Lead manifest pin mismatch refuses with LICENCE_APPROVAL_INVALID
        DomainException manEx = invokeDomain(parse, null, canonicalBytes(base), digest, hex64("different-manifest"), NOW);
        assertEquals("LICENCE_APPROVAL_INVALID", manEx.getCode());

        // 3. Window > 14 days or expired with 0 grace refuses
        var over14 = validContextMap(proofSha, spkiSha);
        over14.put("expires_utc", "2026-12-30T10:00:00Z");
        String od = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes(over14)));
        over14.put("approval_digest_sha256", od);
        DomainException winEx = invokeDomain(parse, null, canonicalBytes(over14), od, over14.get("source_manifest_sha256"), NOW);
        assertEquals("LICENCE_APPROVAL_INVALID", winEx.getCode());

        Instant expiredNow = Instant.parse("2026-12-29T10:00:00Z");
        DomainException expEx = invokeDomain(parse, null, canonicalBytes(base), digest, base.get("source_manifest_sha256"), expiredNow);
        assertEquals("LICENCE_CONTEXT_EXPIRED", expEx.getCode());
    }

    @Test
    void startupGateAndInstallerRefuseWithoutGenuineProofKeyWriter() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> gateClass = Class.forName(PREFIX + "EngineeringInstallerStartupGate");
        Class<?> ctxClass = Class.forName(PREFIX + "LabApprovalContext");
        Class<?> installerClass = Class.forName(PREFIX + "GovernedEngineeringInstaller");

        Method requireReady = gateClass.getMethod("requireReady", Collection.class, boolean.class, boolean.class);
        assertDoesNotThrow(() -> {
            try {
                requireReady.invoke(null, List.of("dev", "identity", "poc-engineering"), true, false);
            } catch (InvocationTargetException e) {
                throw new RuntimeException(e.getCause());
            }
        });
        for (List<String> badProfiles : List.of(List.of("dev", "identity"), List.of("dev", "poc-engineering"), List.of("dev", "identity", "poc-engineering", "prod"))) {
            DomainException ex = invokeDomain(requireReady, null, badProfiles, true, false);
            assertEquals("LICENCE_PROFILE_DENIED", ex.getCode());
        }
        assertEquals("LICENCE_PROFILE_DENIED", invokeDomain(requireReady, null, List.of("dev", "identity", "poc-engineering"), true, true).getCode());

        // Instantiate GovernedEngineeringInstaller and prove missing external proof-key writer refuses
        byte[] spki = p256Spki();
        String spkiSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki));
        String proofSha = hex64("expected-lab-proof-key");
        var base = validContextMap(proofSha, spkiSha);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes(base)));
        base.put("approval_digest_sha256", digest);
        Object ctx = ctxClass.getMethod("parseAndValidate", byte[].class, String.class, String.class, Instant.class)
                .invoke(null, canonicalBytes(base), digest, base.get("source_manifest_sha256"), NOW);

        Object installer = installerClass.getConstructor(NamedParameterJdbcTemplate.class).newInstance(mock(NamedParameterJdbcTemplate.class));
        Method install = installerClass.getMethod("install", ctxClass, Map.class, Collection.class, boolean.class, boolean.class, String.class);
        DomainException noProofWriter = invokeDomain(install, installer, ctx, Map.of("lab-key-01", spki),
                List.of("dev", "identity", "poc-engineering"), true, false, null);
        assertEquals("LICENCE_DEPLOYMENT_PROOF_KEY_MISSING", noProofWriter.getCode());
    }
}
