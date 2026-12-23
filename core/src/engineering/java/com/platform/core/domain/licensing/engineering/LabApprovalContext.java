package com.platform.core.domain.licensing.engineering;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.DomainException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Digest-bound WO-L3 Spec v2 approval context for engineering builds only.
 * Integrity rests on canonical digest + Founder chat / STAGE B GO manifest pin equality;
 * recordedBy is informational only. Never fabricates proof_key_sha256.
 */
public final class LabApprovalContext {
    public static final String APPROVAL_SCHEMA = "POC_LAB_APPROVAL_CONTEXT_V1";
    public static final String TRUST_CLASS = "ENGINEERING_TRUST";
    public static final String CALIBRATION_CLASS = "PROVISIONAL_CALIBRATION";
    public static final List<String> LIMITATIONS = List.of("AL-LIC-01", "AL-CAL-01");
    public static final String WIRE_PROFILE = "amrudai.licence.wire.v0.1.0-s1-candidate";
    public static final Set<String> REQUIRED_PROFILES = Set.of("dev", "identity", "poc-engineering");
    public static final int MAX_ENTITIES = 10;
    public static final int MAX_PLAN_BINDINGS = 64;
    public static final long MAX_PINNED_JSON_BYTES = 262_144L;
    private static final String SAFE_ID_RE = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$";
    public static final Set<String> ALLOWED_ARTIFACT_KINDS = Set.of(
            "manifest", "screenshot", "pdf_export", "csv_export", "audit_json", "receipt",
            "formula_basis", "c4_artifact", "aggregate_fit_report"
    );
    public static final Set<String> REQUIRED_PINNED_JSON_KINDS = Set.of(
            "formula_basis", "c4_artifact", "aggregate_fit_report"
    );
    public static final Set<String> ALLOWED_CLOCK_SOURCES = Set.of(
            "postgres_clock_timestamp", "host_monotonic_ntp", "chrony_ntp"
    );
    public static final Duration MAX_WINDOW = Duration.ofDays(14);
    private static final BigInteger P256_ORDER = new BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    private static final ObjectMapper STRICT_JSON = new ObjectMapper(
            JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(16).maxStringLength(131072).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public record EvidenceRef(String filename, long byteSize, String sha256, String artifactKind) {}
    public record TrustKeyBinding(String kid, String issuerId, String purpose, String spkiSha256,
                                  long trustRevision, boolean synthetic, Instant validFrom, Instant validUntil) {}
    public record CatalogueBinding(String moduleId, String meterKey, String unit, String accountingBasis,
                                   long revision, String approvalReference) {}
    public record ProfileBinding(UUID tenantId, UUID profileId, long profileVersion) {}
    public record PlanBinding(String bindingId, UUID entityId, String sensorId, UUID profileId,
                              long profileVersion, String profileDigestSha256, String planSha256,
                              String desiredControlChecksum, String desiredRecurringChecksum,
                              int multiplicity, String exclusivityGroup, String coexistenceGroup) {}
    public record AlternativeGroup(String group, List<String> bindingIds) {}
    public record ClockEvidence(Instant observedUtc, Instant clockVerifiedUntil, String source, String evidenceSha256) {}

    private final String approvalId;
    private final String recordedBy;
    private final String founderQuoteRef;
    private final String runId;
    private final String candidateCommit;
    private final String candidateTree;
    private final String engineeringBuildSha256;
    private final String sourceManifestSha256;
    private final List<EvidenceRef> evidenceRefs;
    private final UUID deploymentId;
    private final long deploymentEpoch;
    private final String proofKeySha256;
    private final String productVersion;
    private final String wireProfile;
    private final long trustRevision;
    private final UUID tenantId;
    private final String sensorId;
    private final List<UUID> entityIds;
    private final UUID scopeId;
    private final UUID deploymentScopeId;
    private final List<TrustKeyBinding> trustKeys;
    private final List<CatalogueBinding> catalogueBindings;
    private final List<ProfileBinding> profileBindings;
    private final List<PlanBinding> planBindings;
    private final List<AlternativeGroup> exclusiveAlternatives;
    private final List<AlternativeGroup> coexistingAlternatives;
    private final ClockEvidence clockEvidence;
    private final Instant issuedUtc;
    private final Instant expiresUtc;
    private final String approvalDigestSha256;

    private LabApprovalContext(
            String approvalId, String recordedBy, String founderQuoteRef, String runId,
            String candidateCommit, String candidateTree, String engineeringBuildSha256,
            String sourceManifestSha256, List<EvidenceRef> evidenceRefs, UUID deploymentId,
            long deploymentEpoch, String proofKeySha256, String productVersion, String wireProfile,
            long trustRevision, UUID tenantId, String sensorId, List<UUID> entityIds,
            UUID scopeId, UUID deploymentScopeId,
            List<TrustKeyBinding> trustKeys, List<CatalogueBinding> catalogueBindings,
            List<ProfileBinding> profileBindings, List<PlanBinding> planBindings,
            List<AlternativeGroup> exclusiveAlternatives, List<AlternativeGroup> coexistingAlternatives,
            ClockEvidence clockEvidence, Instant issuedUtc, Instant expiresUtc, String approvalDigestSha256
    ) {
        this.approvalId = approvalId;
        this.recordedBy = recordedBy;
        this.founderQuoteRef = founderQuoteRef;
        this.runId = runId;
        this.candidateCommit = candidateCommit;
        this.candidateTree = candidateTree;
        this.engineeringBuildSha256 = engineeringBuildSha256;
        this.sourceManifestSha256 = sourceManifestSha256;
        this.evidenceRefs = List.copyOf(evidenceRefs);
        this.deploymentId = deploymentId;
        this.deploymentEpoch = deploymentEpoch;
        this.proofKeySha256 = proofKeySha256;
        this.productVersion = productVersion;
        this.wireProfile = wireProfile;
        this.trustRevision = trustRevision;
        this.tenantId = tenantId;
        this.sensorId = sensorId;
        this.entityIds = List.copyOf(entityIds);
        this.scopeId = scopeId;
        this.deploymentScopeId = deploymentScopeId;
        this.trustKeys = List.copyOf(trustKeys);
        this.catalogueBindings = List.copyOf(catalogueBindings);
        this.profileBindings = List.copyOf(profileBindings);
        this.planBindings = List.copyOf(planBindings);
        this.exclusiveAlternatives = List.copyOf(exclusiveAlternatives);
        this.coexistingAlternatives = List.copyOf(coexistingAlternatives);
        this.clockEvidence = clockEvidence;
        this.issuedUtc = issuedUtc;
        this.expiresUtc = expiresUtc;
        this.approvalDigestSha256 = approvalDigestSha256;
    }

    public String approvalId() { return approvalId; }
    public String recordedBy() { return recordedBy; }
    public String founderQuoteRef() { return founderQuoteRef; }
    public String runId() { return runId; }
    public String candidateCommit() { return candidateCommit; }
    public String candidateTree() { return candidateTree; }
    public String engineeringBuildSha256() { return engineeringBuildSha256; }
    public String sourceManifestSha256() { return sourceManifestSha256; }
    public List<EvidenceRef> evidenceRefs() { return evidenceRefs; }
    public UUID deploymentId() { return deploymentId; }
    public long deploymentEpoch() { return deploymentEpoch; }
    public String proofKeySha256() { return proofKeySha256; }
    public String productVersion() { return productVersion; }
    public String wireProfile() { return wireProfile; }
    public long trustRevision() { return trustRevision; }
    public UUID tenantId() { return tenantId; }
    public String sensorId() { return sensorId; }
    public List<UUID> entityIds() { return entityIds; }
    public UUID scopeId() { return scopeId; }
    public UUID deploymentScopeId() { return deploymentScopeId; }
    public List<TrustKeyBinding> trustKeys() { return trustKeys; }
    public List<CatalogueBinding> catalogueBindings() { return catalogueBindings; }
    public List<ProfileBinding> profileBindings() { return profileBindings; }
    public List<PlanBinding> planBindings() { return planBindings; }
    public List<AlternativeGroup> exclusiveAlternatives() { return exclusiveAlternatives; }
    public List<AlternativeGroup> coexistingAlternatives() { return coexistingAlternatives; }
    public ClockEvidence clockEvidence() { return clockEvidence; }
    public Instant issuedUtc() { return issuedUtc; }
    public Instant expiresUtc() { return expiresUtc; }
    public String approvalDigestSha256() { return approvalDigestSha256; }

    /** Parse and fail-closed validate canonical Spec v2 approval context JSON. */
    public static LabApprovalContext parseAndValidate(
            byte[] jsonBytes,
            String expectedApprovalDigestSha256,
            String expectedManifestSha256,
            Instant nowUtc
    ) {
        if (jsonBytes == null || jsonBytes.length == 0 || jsonBytes.length > 262144) {
            throw denied("LICENCE_APPROVAL_INVALID", "Bounded non-empty approval JSON required");
        }
        JsonNode root = decodeStrictUtf8Json(jsonBytes);
        requireObjectKeys(root, Set.of(
                "schema_version", "approval_id", "recorded_by", "founder_quote_ref", "run_id",
                "candidate_commit", "candidate_tree", "engineering_build_sha256", "source_manifest_sha256",
                "evidence_refs", "deployment_id", "deployment_epoch", "proof_key_sha256", "product_version",
                "wire_profile", "trust_revision", "tenant_id", "sensor_id", "entity_ids",
                "scope_id", "deployment_scope_id",
                "trust_keys", "required_profiles", "catalogue_bindings", "profile_bindings",
                "plan_bindings", "exclusive_alternatives", "coexisting_alternatives",
                "clock_evidence", "issued_utc", "expires_utc", "trust_class", "calibration_class",
                "limitations", "approval_digest_sha256"
        ));

        if (!APPROVAL_SCHEMA.equals(reqText(root, "schema_version", 64))) {
            throw denied("LICENCE_APPROVAL_INVALID", "Unsupported approval schema_version");
        }
        String approvalId = reqText(root, "approval_id", 128);
        // Informational only: GitHub account identity cannot authenticate approval (L3-1).
        String recordedBy = reqText(root, "recorded_by", 64);
        String founderQuoteRef = reqText(root, "founder_quote_ref", 128);
        String runId = reqText(root, "run_id", 32);
        if (!runId.matches("^[a-z0-9][a-z0-9-]{0,31}$")) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid run_id");
        }
        String candCommit = reqHex(root.path("candidate_commit"), 40, "LICENCE_APPROVAL_INVALID", "candidate_commit");
        String candTree = reqHex(root.path("candidate_tree"), 40, "LICENCE_APPROVAL_INVALID", "candidate_tree");
        String engBuild = requireNonFabricatedHex64(root.path("engineering_build_sha256").asText(null), "LICENCE_APPROVAL_INVALID", "engineering_build_sha256");
        String manifestSha = requireNonFabricatedHex64(root.path("source_manifest_sha256").asText(null), "LICENCE_APPROVAL_INVALID", "source_manifest_sha256");
        // R484-01: external manifest pin is mandatory; null or mismatch refuses unconditionally.
        String pinnedManifest = requireNonFabricatedHex64(expectedManifestSha256, "LICENCE_APPROVAL_INVALID", "expected_manifest_sha256");
        if (!manifestSha.equals(pinnedManifest)) {
            throw denied("LICENCE_APPROVAL_INVALID", "source_manifest_sha256 does not match Founder/STAGE B GO pin");
        }

        List<EvidenceRef> evidence = parseEvidenceRefs(root.get("evidence_refs"));
        UUID deploymentId = reqUuid(root, "deployment_id");
        long epoch = reqLong(root, "deployment_epoch", 0L, Long.MAX_VALUE);
        String proofKeySha = requireNonFabricatedHex64(
                root.path("proof_key_sha256").asText(null),
                "LICENCE_DEPLOYMENT_PROOF_KEY_MISSING",
                "proof_key_sha256"
        );
        String productVersion = reqText(root, "product_version", 64);
        if (!productVersion.matches("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$")) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid product_version");
        }
        String wireProfile = reqText(root, "wire_profile", 128);
        if (!WIRE_PROFILE.equals(wireProfile)) {
            throw denied("LICENCE_APPROVAL_INVALID", "Unsupported wire_profile");
        }
        long trustRevision = reqLong(root, "trust_revision", 1L, Long.MAX_VALUE);
        UUID tenantId = reqUuid(root, "tenant_id");
        String sensorId = reqSensorId(root);
        List<UUID> entityIds = parseSortedUniqueEntityIds(root.get("entity_ids"));
        UUID scopeId = reqUuid(root, "scope_id");
        UUID deploymentScopeId = reqUuid(root, "deployment_scope_id");

        List<TrustKeyBinding> trustKeys = parseTrustKeys(root.get("trust_keys"), trustRevision);
        Set<String> reqProfiles = parseRequiredProfiles(root.get("required_profiles"));
        if (!REQUIRED_PROFILES.equals(reqProfiles)) {
            throw denied("LICENCE_PROFILE_DENIED", "required_profiles must equal {dev, identity, poc-engineering}");
        }
        List<CatalogueBinding> catalogue = parseCatalogue(root.get("catalogue_bindings"), approvalId);
        List<ProfileBinding> profiles = parseProfiles(root.get("profile_bindings"), tenantId);
        List<PlanBinding> planBindings = parsePlanBindings(root.get("plan_bindings"), sensorId, entityIds, profiles);
        List<AlternativeGroup> exclusiveAlternatives = parseAlternativeGroups(
                root.get("exclusive_alternatives"), "exactly_one_of_binding_ids", 2, planBindings, true);
        List<AlternativeGroup> coexistingAlternatives = parseAlternativeGroups(
                root.get("coexisting_alternatives"), "all_of_binding_ids", 1, planBindings, false);
        ClockEvidence clock = parseClock(root.get("clock_evidence"));

        Instant issued = reqInstant(root, "issued_utc", "LICENCE_APPROVAL_INVALID");
        Instant expires = reqInstant(root, "expires_utc", "LICENCE_APPROVAL_INVALID");
        if (!expires.isAfter(issued) || Duration.between(issued, expires).compareTo(MAX_WINDOW) > 0) {
            throw denied("LICENCE_APPROVAL_INVALID", "Approval window must be positive and <= 14 days");
        }
        Instant effectiveNow = Objects.requireNonNull(nowUtc, "nowUtc required");
        if (effectiveNow.isBefore(issued)) {
            throw denied("LICENCE_APPROVAL_INVALID", "Approval context is not yet valid");
        }
        if (!effectiveNow.isBefore(expires)) {
            throw denied("LICENCE_CONTEXT_EXPIRED", "Lab approval context expired (zero 15-day grace)");
        }
        if (!effectiveNow.isBefore(clock.clockVerifiedUntil())) {
            throw denied("LICENCE_CLOCK_UNVERIFIED", "Real clock verification deadline expired");
        }

        if (!TRUST_CLASS.equals(reqText(root, "trust_class", 64))
                || !CALIBRATION_CLASS.equals(reqText(root, "calibration_class", 64))) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid trust_class or calibration_class");
        }
        List<String> lims = parseStringList(root.get("limitations"), "LICENCE_APPROVAL_INVALID");
        if (!LIMITATIONS.equals(lims)) {
            throw denied("LICENCE_APPROVAL_INVALID", "limitations must match [AL-LIC-01, AL-CAL-01]");
        }

        String declaredDigest = requireNonFabricatedHex64(
                root.path("approval_digest_sha256").asText(null),
                "LICENCE_APPROVAL_INVALID",
                "approval_digest_sha256"
        );
        String actualDigest = computeCanonicalApprovalDigest(root);
        if (!actualDigest.equals(declaredDigest)) {
            throw denied("LICENCE_APPROVAL_INVALID", "approval_digest_sha256 mismatch against canonical body");
        }
        // R484-01: external approval_digest_sha256 pin is mandatory; null or mismatch refuses unconditionally.
        String pinned = requireNonFabricatedHex64(expectedApprovalDigestSha256, "LICENCE_APPROVAL_INVALID", "expected_approval_digest_sha256");
        if (!actualDigest.equals(pinned)) {
            throw denied("LICENCE_APPROVAL_INVALID", "approval_digest_sha256 does not match Founder/STAGE B GO pin");
        }

        return new LabApprovalContext(
                approvalId, recordedBy, founderQuoteRef, runId,
                candCommit, candTree, engBuild, manifestSha, evidence,
                deploymentId, epoch, proofKeySha, productVersion, wireProfile, trustRevision,
                tenantId, sensorId, entityIds, scopeId, deploymentScopeId,
                trustKeys, catalogue, profiles, planBindings,
                exclusiveAlternatives, coexistingAlternatives,
                clock, issued, expires, actualDigest
        );
    }

    /** Enforce genuine external non-fabricated deployment proof-key SPKI digest (L3-2). */
    public static String requireNonFabricatedHex64(String value, String errorCode, String label) {
        if (value == null || !value.matches("^[0-9a-f]{64}$") || value.chars().distinct().count() <= 1) {
            throw denied(errorCode, label + " missing or fabricated/constant hex");
        }
        return value;
    }

    /** Verify externally supplied P-256 SPKI DER bytes match a TrustKeyBinding's spki_sha256. */
    public static ECPublicKey verifyP256Spki(TrustKeyBinding binding, byte[] spkiDer) {
        if (binding == null || spkiDer == null || spkiDer.length == 0 || spkiDer.length > 4096) {
            throw denied("LICENCE_TRUST_INVALID", "Missing trust key SPKI bytes");
        }
        String actualSha = sha256Hex(spkiDer);
        if (!actualSha.equals(binding.spkiSha256())) {
            throw denied("LICENCE_TRUST_INVALID", "Trust key SPKI SHA-256 mismatch for kid=" + binding.kid());
        }
        try {
            var kf = KeyFactory.getInstance("EC");
            var pub = kf.generatePublic(new X509EncodedKeySpec(spkiDer));
            if (!(pub instanceof ECPublicKey ecPub)) {
                throw denied("LICENCE_TRUST_INVALID", "Non-EC public key");
            }
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec expected = params.getParameterSpec(ECParameterSpec.class);
            ECParameterSpec actual = ecPub.getParams();
            if (!actual.getOrder().equals(P256_ORDER)
                    || !actual.getCurve().equals(expected.getCurve())
                    || !actual.getGenerator().equals(expected.getGenerator())
                    || actual.getCofactor() != 1) {
                throw denied("LICENCE_TRUST_INVALID", "Trust key must use P-256 (secp256r1)");
            }
            return ecPub;
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw denied("LICENCE_TRUST_INVALID", "Invalid P-256 X.509 SPKI encoding");
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String computeCanonicalApprovalDigest(JsonNode root) {
        try {
            var map = STRICT_JSON.convertValue(root, TreeMap.class);
            map.remove("approval_digest_sha256");
            byte[] canonical = STRICT_JSON.writeValueAsBytes(map);
            return sha256Hex(canonical);
        } catch (Exception ex) {
            throw denied("LICENCE_APPROVAL_INVALID", "Failed computing canonical approval digest");
        }
    }

    private static JsonNode decodeStrictUtf8Json(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            JsonNode n = STRICT_JSON.readTree(bytes);
            if (n == null || !n.isObject()) {
                throw denied("LICENCE_APPROVAL_INVALID", "Approval JSON must be an object");
            }
            return n;
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw denied("LICENCE_APPROVAL_INVALID", "Malformed approval context JSON");
        }
    }

    private static List<EvidenceRef> parseEvidenceRefs(JsonNode arr) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > 256) {
            throw denied("LICENCE_APPROVAL_INVALID", "Non-empty bounded evidence_refs required");
        }
        Set<String> seen = new HashSet<>();
        Set<String> pinnedJsonKinds = new HashSet<>();
        List<EvidenceRef> out = new ArrayList<>();
        for (JsonNode item : arr) {
            requireObjectKeys(item, Set.of("filename", "byte_size", "sha256", "artifact_kind"));
            String fname = reqText(item, "filename", 256);
            if (fname.startsWith("/") || fname.contains("..") || fname.contains("\\") || !seen.add(fname)) {
                throw denied("LICENCE_APPROVAL_INVALID", "Unsafe or duplicate evidence filename");
            }
            long sz = reqLong(item, "byte_size", 1L, BoundedEvidenceReader.HARD_MAX_BYTES);
            String sha = requireNonFabricatedHex64(item.path("sha256").asText(null), "LICENCE_APPROVAL_INVALID", "evidence_ref.sha256");
            String kind = reqText(item, "artifact_kind", 32);
            if (!ALLOWED_ARTIFACT_KINDS.contains(kind)) {
                throw denied("LICENCE_APPROVAL_INVALID", "Unsupported evidence artifact_kind: " + kind);
            }
            if (REQUIRED_PINNED_JSON_KINDS.contains(kind)) {
                if (sz > MAX_PINNED_JSON_BYTES) {
                    throw denied("LICENCE_APPROVAL_INVALID", kind + " byte_size exceeds 262144 bytes");
                }
                if (!fname.toLowerCase(Locale.ROOT).endsWith(".json")) {
                    throw denied("LICENCE_APPROVAL_INVALID", kind + " evidence_ref must be a .json file");
                }
                if (!pinnedJsonKinds.add(kind)) {
                    throw denied("LICENCE_APPROVAL_INVALID", "Duplicate required evidence_ref kind: " + kind);
                }
            }
            out.add(new EvidenceRef(fname, sz, sha, kind));
        }
        if (!pinnedJsonKinds.equals(REQUIRED_PINNED_JSON_KINDS)) {
            throw denied("LICENCE_APPROVAL_INVALID",
                    "evidence_refs must pin formula_basis, c4_artifact, and aggregate_fit_report");
        }
        return out;
    }

    private static List<TrustKeyBinding> parseTrustKeys(JsonNode arr, long expectedRevision) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > 16) {
            throw denied("LICENCE_TRUST_INVALID", "Non-empty trust_keys required");
        }
        List<TrustKeyBinding> out = new ArrayList<>();
        Set<String> kids = new HashSet<>();
        for (JsonNode k : arr) {
            requireObjectKeys(k, Set.of("kid", "issuer_id", "purpose", "spki_sha256", "trust_revision", "synthetic", "valid_from", "valid_until"));
            String kid = reqText(k, "kid", 128);
            if (!kids.add(kid)) {
                throw denied("LICENCE_TRUST_INVALID", "Duplicate kid in approval context");
            }
            String issuerId = reqText(k, "issuer_id", 128);
            if (!"issuer.grant".equals(reqText(k, "purpose", 64))) {
                throw denied("LICENCE_TRUST_INVALID", "trust_key purpose must be issuer.grant");
            }
            String spkiSha = requireNonFabricatedHex64(k.path("spki_sha256").asText(null), "LICENCE_TRUST_INVALID", "spki_sha256");
            long rev = reqLong(k, "trust_revision", 1L, Long.MAX_VALUE);
            if (rev != expectedRevision) {
                throw denied("LICENCE_TRUST_INVALID", "trust_key revision mismatch");
            }
            JsonNode syn = k.get("synthetic");
            if (syn == null || !syn.isBoolean() || !syn.booleanValue()) {
                throw denied("LICENCE_TRUST_INVALID", "Engineering trust key must declare synthetic=true");
            }
            Instant vf = reqInstant(k, "valid_from", "LICENCE_TRUST_INVALID");
            Instant vu = reqInstant(k, "valid_until", "LICENCE_TRUST_INVALID");
            if (!vu.isAfter(vf)) {
                throw denied("LICENCE_TRUST_INVALID", "trust_key valid_until must exceed valid_from");
            }
            out.add(new TrustKeyBinding(kid, issuerId, "issuer.grant", spkiSha, rev, true, vf, vu));
        }
        return out;
    }

    private static Set<String> parseRequiredProfiles(JsonNode arr) {
        List<String> list = parseStringList(arr, "LICENCE_PROFILE_DENIED");
        Set<String> set = new HashSet<>(list);
        if (set.size() != list.size()) {
            throw denied("LICENCE_PROFILE_DENIED", "Duplicate entry in required_profiles");
        }
        return set;
    }

    private static List<CatalogueBinding> parseCatalogue(JsonNode arr, String expectedApprovalId) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > 64) {
            throw denied("LICENCE_APPROVAL_INVALID", "Non-empty catalogue_bindings required");
        }
        List<CatalogueBinding> out = new ArrayList<>();
        for (JsonNode c : arr) {
            requireObjectKeys(c, Set.of("module_id", "meter_key", "unit", "accounting_basis", "revision", "approval_reference"));
            String mod = reqText(c, "module_id", 64);
            String meter = reqText(c, "meter_key", 64);
            String unit = reqText(c, "unit", 16);
            String basis = reqText(c, "accounting_basis", 64);
            long rev = reqLong(c, "revision", 1L, Long.MAX_VALUE);
            String ref = reqText(c, "approval_reference", 256);
            if (!"COUNT".equals(unit) || !"CANONICAL_ENTITY_COUNT".equals(basis) || !expectedApprovalId.equals(ref)) {
                throw denied("LICENCE_APPROVAL_INVALID", "Invalid catalogue binding contract");
            }
            out.add(new CatalogueBinding(mod, meter, unit, basis, rev, ref));
        }
        return out;
    }

    private static List<ProfileBinding> parseProfiles(JsonNode arr, UUID expectedTenant) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > 64) {
            throw denied("LICENCE_APPROVAL_INVALID", "Non-empty profile_bindings required");
        }
        List<ProfileBinding> out = new ArrayList<>();
        for (JsonNode p : arr) {
            requireObjectKeys(p, Set.of("tenant_id", "profile_id", "profile_version"));
            UUID t = reqUuid(p, "tenant_id");
            if (!t.equals(expectedTenant)) {
                throw denied("LICENCE_APPROVAL_INVALID", "profile_binding tenant_id mismatch");
            }
            out.add(new ProfileBinding(t, reqUuid(p, "profile_id"), reqLong(p, "profile_version", 1L, Long.MAX_VALUE)));
        }
        return out;
    }

    private static String reqSensorId(JsonNode root) {
        JsonNode v = root.get("sensor_id");
        if (v == null || !v.isTextual()) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid sensor_id");
        }
        String s = v.textValue();
        if (s.isBlank() || !s.equals(s.strip()) || s.length() > 128
                || !s.chars().allMatch(c -> c >= 0x20 && c <= 0x7E)) {
            throw denied("LICENCE_APPROVAL_INVALID", "sensor_id must be 1..128 trimmed printable ASCII characters");
        }
        return s;
    }

    private static List<UUID> parseSortedUniqueEntityIds(JsonNode arr) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > MAX_ENTITIES) {
            throw denied("LICENCE_APPROVAL_INVALID", "entity_ids must contain 1.." + MAX_ENTITIES + " UUIDs");
        }
        List<UUID> out = new ArrayList<>(arr.size());
        String prevCanonical = null;
        for (JsonNode item : arr) {
            if (item == null || !item.isTextual()) {
                throw denied("LICENCE_APPROVAL_INVALID", "entity_ids elements must be canonical UUID strings");
            }
            String raw = item.textValue();
            UUID id;
            try {
                id = UUID.fromString(raw);
            } catch (IllegalArgumentException ex) {
                throw denied("LICENCE_APPROVAL_INVALID", "Invalid UUID in entity_ids: " + raw);
            }
            String canonical = id.toString();
            if (!canonical.equals(raw)) {
                throw denied("LICENCE_APPROVAL_INVALID", "entity_ids must use lowercase canonical UUID format");
            }
            if (prevCanonical != null && canonical.compareTo(prevCanonical) <= 0) {
                throw denied("LICENCE_APPROVAL_INVALID", "entity_ids must be strictly sorted unique lexicographically");
            }
            prevCanonical = canonical;
            out.add(id);
        }
        return out;
    }

    private static List<PlanBinding> parsePlanBindings(
            JsonNode arr,
            String expectedSensorId,
            List<UUID> allowedEntities,
            List<ProfileBinding> declaredProfiles
    ) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > MAX_PLAN_BINDINGS) {
            throw denied("LICENCE_APPROVAL_INVALID", "plan_bindings must contain 1.." + MAX_PLAN_BINDINGS + " entries");
        }
        Set<UUID> entitySet = new HashSet<>(allowedEntities);
        Set<UUID> coveredEntities = new HashSet<>();
        Set<String> profileKeys = new HashSet<>();
        for (ProfileBinding pb : declaredProfiles) {
            profileKeys.add(pb.profileId() + ":" + pb.profileVersion());
        }
        Set<String> coveredProfileKeys = new HashSet<>();
        Set<String> ungroupedKeys = new HashSet<>();
        List<PlanBinding> out = new ArrayList<>(arr.size());
        String prevBindingId = null;

        for (JsonNode b : arr) {
            requireObjectKeys(b, Set.of(
                    "binding_id", "entity_id", "sensor_id", "profile_id", "profile_version",
                    "profile_digest_sha256", "plan_sha256", "desired_control_checksum",
                    "desired_recurring_checksum", "multiplicity", "exclusivity_group", "coexistence_group"
            ));
            String bindingId = reqText(b, "binding_id", 128);
            if (!bindingId.matches(SAFE_ID_RE)) {
                throw denied("LICENCE_APPROVAL_INVALID", "Invalid binding_id: " + bindingId);
            }
            if (prevBindingId != null && bindingId.compareTo(prevBindingId) <= 0) {
                throw denied("LICENCE_APPROVAL_INVALID", "plan_bindings must be sorted unique by binding_id");
            }
            prevBindingId = bindingId;

            UUID entityId = reqUuid(b, "entity_id");
            if (!entitySet.contains(entityId)) {
                throw denied("LICENCE_APPROVAL_INVALID", "plan_binding entity_id absent from entity_ids: " + entityId);
            }
            coveredEntities.add(entityId);

            String sensorId = reqText(b, "sensor_id", 128);
            if (!expectedSensorId.equals(sensorId)) {
                throw denied("LICENCE_APPROVAL_INVALID", "plan_binding sensor_id mismatch for binding " + bindingId);
            }

            UUID profileId = reqUuid(b, "profile_id");
            long profileVersion = reqLong(b, "profile_version", 1L, Long.MAX_VALUE);
            String pKey = profileId + ":" + profileVersion;
            if (!profileKeys.contains(pKey)) {
                throw denied("LICENCE_APPROVAL_INVALID", "plan_binding profile not declared in profile_bindings: " + pKey);
            }
            coveredProfileKeys.add(pKey);

            String profileDigest = requireNonFabricatedHex64(b.path("profile_digest_sha256").asText(null),
                    "LICENCE_APPROVAL_INVALID", "plan_binding.profile_digest_sha256");
            String planSha = requireNonFabricatedHex64(b.path("plan_sha256").asText(null),
                    "LICENCE_APPROVAL_INVALID", "plan_binding.plan_sha256");
            String controlChecksum = requireNonFabricatedHex64(b.path("desired_control_checksum").asText(null),
                    "LICENCE_APPROVAL_INVALID", "plan_binding.desired_control_checksum");
            String recurringChecksum = requireNonFabricatedHex64(b.path("desired_recurring_checksum").asText(null),
                    "LICENCE_APPROVAL_INVALID", "plan_binding.desired_recurring_checksum");

            int multiplicity = reqInt(b, "multiplicity", 1, 1);
            String exGroup = reqGroupRef(b, "exclusivity_group");
            String coGroup = reqGroupRef(b, "coexistence_group");
            if ("NONE".equals(exGroup) && "NONE".equals(coGroup)) {
                String uniqueKey = entityId + "|" + pKey + "|" + planSha;
                if (!ungroupedKeys.add(uniqueKey)) {
                    throw denied("LICENCE_APPROVAL_INVALID",
                            "Duplicate entity/profile/plan binding without explicit alternative group: " + bindingId);
                }
            }
            out.add(new PlanBinding(
                    bindingId, entityId, sensorId, profileId, profileVersion,
                    profileDigest, planSha, controlChecksum, recurringChecksum,
                    multiplicity, exGroup, coGroup
            ));
        }

        if (!coveredEntities.equals(entitySet)) {
            throw denied("LICENCE_APPROVAL_INVALID", "Every entity in entity_ids must have at least one plan_binding");
        }
        if (!coveredProfileKeys.equals(profileKeys)) {
            throw denied("LICENCE_APPROVAL_INVALID", "Every profile_binding must be referenced in plan_bindings");
        }
        return out;
    }

    private static List<AlternativeGroup> parseAlternativeGroups(
            JsonNode arr,
            String listField,
            int minMembers,
            List<PlanBinding> bindings,
            boolean exclusive
    ) {
        if (arr == null || !arr.isArray() || arr.size() > MAX_PLAN_BINDINGS) {
            throw denied("LICENCE_APPROVAL_INVALID", "Alternative groups must be a bounded JSON array");
        }
        Map<String, PlanBinding> byId = new HashMap<>();
        Map<String, Set<String>> declaredMembersByGroup = new TreeMap<>();
        for (PlanBinding b : bindings) {
            byId.put(b.bindingId(), b);
            String g = exclusive ? b.exclusivityGroup() : b.coexistenceGroup();
            if (!"NONE".equals(g)) {
                declaredMembersByGroup.computeIfAbsent(g, ignored -> new LinkedHashSet<>()).add(b.bindingId());
            }
        }

        List<AlternativeGroup> out = new ArrayList<>(arr.size());
        Set<String> seenGroups = new HashSet<>();
        Set<String> groupedBindings = new HashSet<>();
        String prevGroup = null;
        for (JsonNode node : arr) {
            requireObjectKeys(node, Set.of("group", listField));
            String group = reqText(node, "group", 128);
            if ("NONE".equals(group) || !group.matches(SAFE_ID_RE)) {
                throw denied("LICENCE_APPROVAL_INVALID", "Invalid alternative group name: " + group);
            }
            if (prevGroup != null && group.compareTo(prevGroup) <= 0) {
                throw denied("LICENCE_APPROVAL_INVALID", "Alternative groups must be sorted unique by group");
            }
            prevGroup = group;
            seenGroups.add(group);

            JsonNode membersNode = node.get(listField);
            if (membersNode == null || !membersNode.isArray() || membersNode.size() < minMembers || membersNode.size() > MAX_PLAN_BINDINGS) {
                throw denied("LICENCE_APPROVAL_INVALID",
                        "Alternative group " + group + " requires at least " + minMembers + " binding IDs");
            }
            List<String> memberIds = new ArrayList<>(membersNode.size());
            String prevId = null;
            for (JsonNode idNode : membersNode) {
                if (idNode == null || !idNode.isTextual()) {
                    throw denied("LICENCE_APPROVAL_INVALID", "Binding ID in alternative group must be a string");
                }
                String bid = idNode.textValue();
                if (prevId != null && bid.compareTo(prevId) <= 0) {
                    throw denied("LICENCE_APPROVAL_INVALID", "Binding IDs in group " + group + " must be sorted unique");
                }
                prevId = bid;
                PlanBinding target = byId.get(bid);
                if (target == null) {
                    throw denied("LICENCE_APPROVAL_INVALID", "Unknown binding_id in alternative group: " + bid);
                }
                String bindingGroup = exclusive ? target.exclusivityGroup() : target.coexistenceGroup();
                if (!group.equals(bindingGroup)) {
                    throw denied("LICENCE_APPROVAL_INVALID",
                            "plan_binding " + bid + " group mismatch against " + group);
                }
                if (!groupedBindings.add(bid)) {
                    throw denied("LICENCE_APPROVAL_INVALID", "Binding belongs to multiple groups: " + bid);
                }
                memberIds.add(bid);
            }
            Set<String> declaredMembers = declaredMembersByGroup.getOrDefault(group, Set.of());
            if (!Set.copyOf(memberIds).equals(declaredMembers)) {
                throw denied("LICENCE_APPROVAL_INVALID",
                        "Alternative group " + group + " members must equal exact declared plan_bindings member set");
            }
            out.add(new AlternativeGroup(group, List.copyOf(memberIds)));
        }

        if (!seenGroups.equals(declaredMembersByGroup.keySet())) {
            throw denied("LICENCE_APPROVAL_INVALID",
                    "Every non-NONE group on plan_bindings must match an alternative group rule");
        }
        return out;
    }

    private static String reqGroupRef(JsonNode n, String field) {
        String g = reqText(n, field, 128);
        if (!"NONE".equals(g) && !g.matches(SAFE_ID_RE)) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid group identifier in " + field + ": " + g);
        }
        return g;
    }

    private static ClockEvidence parseClock(JsonNode n) {
        requireObjectKeys(n, Set.of("observed_utc", "clock_verified_until", "source", "evidence_sha256"));
        Instant obs = reqInstant(n, "observed_utc", "LICENCE_CLOCK_UNVERIFIED");
        Instant until = reqInstant(n, "clock_verified_until", "LICENCE_CLOCK_UNVERIFIED");
        String src = reqText(n, "source", 64);
        if (!ALLOWED_CLOCK_SOURCES.contains(src) || !until.isAfter(obs)) {
            throw denied("LICENCE_CLOCK_UNVERIFIED", "Invalid real clock source or window");
        }
        String ev = requireNonFabricatedHex64(n.path("evidence_sha256").asText(null), "LICENCE_CLOCK_UNVERIFIED", "clock_evidence.evidence_sha256");
        return new ClockEvidence(obs, until, src, ev);
    }

    private static List<String> parseStringList(JsonNode arr, String code) {
        if (arr == null || !arr.isArray() || arr.isEmpty() || arr.size() > 64) {
            throw denied(code, "Non-empty array required");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : arr) {
            if (item == null || !item.isTextual() || item.textValue().isBlank()) {
                throw denied(code, "Non-blank string element required");
            }
            out.add(item.textValue());
        }
        return out;
    }

    private static void requireObjectKeys(JsonNode n, Set<String> required) {
        if (n == null || !n.isObject()) {
            throw denied("LICENCE_APPROVAL_INVALID", "Expected JSON object");
        }
        Set<String> keys = new HashSet<>();
        n.fieldNames().forEachRemaining(keys::add);
        if (!keys.equals(required)) {
            throw denied("LICENCE_APPROVAL_INVALID", "Unexpected or missing approval JSON fields");
        }
    }

    private static String reqText(JsonNode n, String field, int maxLen) {
        JsonNode v = n.get(field);
        if (v == null || !v.isTextual() || v.textValue().isBlank() || v.textValue().length() > maxLen) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid text field: " + field);
        }
        return v.textValue();
    }

    private static String reqHex(JsonNode n, int len, String code, String field) {
        String v = n == null ? null : n.asText(null);
        if (v == null || !v.matches("^[0-9a-f]{" + len + "}$")) {
            throw denied(code, "Invalid hex field: " + field);
        }
        return v;
    }

    private static UUID reqUuid(JsonNode n, String field) {
        try {
            return UUID.fromString(reqText(n, field, 36));
        } catch (IllegalArgumentException ex) {
            throw denied("LICENCE_APPROVAL_INVALID", "Invalid UUID: " + field);
        }
    }

    private static long reqLong(JsonNode n, String field, long min, long max) {
        JsonNode v = n.get(field);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong()) {
            throw denied("LICENCE_APPROVAL_INVALID", "Out-of-range or non-integral integer field: " + field);
        }
        long val = v.longValue();
        if (val < min || val > max) {
            throw denied("LICENCE_APPROVAL_INVALID", "Integer field out of bounds: " + field);
        }
        return val;
    }

    private static int reqInt(JsonNode n, String field, int min, int max) {
        JsonNode v = n.get(field);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToInt()) {
            throw denied("LICENCE_APPROVAL_INVALID", "Out-of-range or non-integral 32-bit integer field: " + field);
        }
        int val = v.intValue();
        if (val < min || val > max) {
            throw denied("LICENCE_APPROVAL_INVALID", "Integer field out of bounds: " + field);
        }
        return val;
    }

    private static Instant reqInstant(JsonNode n, String field, String code) {
        String raw = reqText(n, field, 32);
        if (!raw.matches("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")) {
            throw denied(code, "Invalid ISO-8601 UTC instant: " + field);
        }
        return Instant.parse(raw);
    }

    static DomainException denied(String code, String msg) {
        return new DomainException(code, msg);
    }
}
