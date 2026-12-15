package com.platform.core.domain.licensing.engineering;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * Governed WO-L3 Spec v2 engineering installer (Stage A local preparation only).
 * Strict execution order:
 * 1. Startup gate ({dev, identity, poc-engineering}, explicit startup switch).
 * 2. Real external proof_key_sha256 check -> refuses LICENCE_DEPLOYMENT_PROOF_KEY_MISSING
 *    when no genuine proof-key writer exists; never fabricates/zeros.
 * 3. P-256 SPKI verification + real DB clock_timestamp() expiry (zero 15-day grace).
 * 4. Establish platform.licence_deployment BEFORE platform.licence_trust_key or grants.
 * 5. Bind platform.licence_trust_key (synthetic=TRUE, <= context.expiresUtc), tenant,
 *    catalogue, profile bindings, and append-only platform.licence_state_history ledger.
 */
@Service
@Transactional(value = "transactionManager", propagation = Propagation.MANDATORY, noRollbackFor = DomainException.class)
public class GovernedEngineeringInstaller {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final NamedParameterJdbcTemplate jdbc;

    public GovernedEngineeringInstaller(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc required");
    }

    public Instant install(
            LabApprovalContext context,
            Map<String, byte[]> trustSpkiByKid,
            Collection<String> activeProfiles,
            boolean engineeringStartupEnabled,
            boolean runtimeHotReloadAttempt,
            String externalProofKeySha256
    ) {
        Objects.requireNonNull(context, "approval context required");
        EngineeringInstallerStartupGate.requireReady(activeProfiles, engineeringStartupEnabled, runtimeHotReloadAttempt);

        // L3-2: No genuine proof-key writer exists in a86e6693/df581702; refuse fail-closed when missing or constant.
        String verifiedProofKey = LabApprovalContext.requireNonFabricatedHex64(
                externalProofKeySha256,
                "LICENCE_DEPLOYMENT_PROOF_KEY_MISSING",
                "external_proof_key_sha256"
        );
        if (!verifiedProofKey.equals(context.proofKeySha256())) {
            throw new DomainException("LICENCE_DEPLOYMENT_PROOF_KEY_MISSING",
                    "External proof_key_sha256 does not match approval deployment binding");
        }

        if (trustSpkiByKid == null) {
            throw new DomainException("LICENCE_TRUST_INVALID", "Trust key SPKI map required");
        }
        for (var tk : context.trustKeys()) {
            LabApprovalContext.verifyP256Spki(tk, trustSpkiByKid.get(tk.kid()));
            if (!context.expiresUtc().isAfter(tk.validFrom())) {
                throw new DomainException("LICENCE_TRUST_INVALID", "Trust key valid_from exceeds context expiry");
            }
        }

        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), Timestamp.class).toInstant();
        if (!dbNow.isBefore(context.expiresUtc())) {
            recordHistory(context, "CONTEXT_EXPIRED", "LICENCE_CONTEXT_EXPIRED", dbNow);
            throw new DomainException("LICENCE_CONTEXT_EXPIRED", "Approval context expired at PostgreSQL clock");
        }
        if (!dbNow.isBefore(context.clockEvidence().clockVerifiedUntil())) {
            throw new DomainException("LICENCE_CLOCK_UNVERIFIED", "Clock evidence expired at PostgreSQL clock");
        }
        if (jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant FOR SHARE",
                Map.of("tenant", context.tenantId()), (rs, n) -> rs.getObject(1)).size() != 1) {
            throw new DomainException("LICENCE_APPROVAL_INVALID", "Target tenant missing in platform.tenant");
        }

        Instant effectiveClockUntil = context.clockEvidence().clockVerifiedUntil().isBefore(context.expiresUtc())
                ? context.clockEvidence().clockVerifiedUntil()
                : context.expiresUtc();

        // Step 3 (MUST precede trust key & grant verification): establish platform.licence_deployment.
        var activeRows = jdbc.query(
                "SELECT deployment_id, epoch, proof_key_sha256, trust_revision FROM platform.licence_deployment WHERE active FOR UPDATE",
                Map.of(),
                (rs, n) -> Map.of(
                        "deployment_id", rs.getObject(1, UUID.class),
                        "epoch", rs.getLong(2),
                        "proof_key_sha256", rs.getString(3),
                        "trust_revision", rs.getLong(4)
                )
        );
        if (!activeRows.isEmpty()) {
            var row = activeRows.get(0);
            if (!context.deploymentId().equals(row.get("deployment_id"))
                    || !Long.valueOf(context.deploymentEpoch()).equals(row.get("epoch"))
                    || !verifiedProofKey.equals(row.get("proof_key_sha256"))
                    || !Long.valueOf(context.trustRevision()).equals(row.get("trust_revision"))) {
                throw new DomainException("LICENCE_DEPLOYMENT_CONFLICT", "Active deployment differs from approval binding");
            }
        } else {
            var dp = new MapSqlParameterSource("id", context.deploymentId())
                    .addValue("epoch", context.deploymentEpoch())
                    .addValue("proof", verifiedProofKey)
                    .addValue("ver", context.productVersion())
                    .addValue("prof", context.wireProfile())
                    .addValue("rev", context.trustRevision())
                    .addValue("until", Timestamp.from(effectiveClockUntil))
                    .addValue("ev", context.approvalDigestSha256());
            jdbc.update("""
                    INSERT INTO platform.licence_deployment(
                        deployment_id, epoch, proof_key_sha256, product_version,
                        wire_profile, trust_revision, clock_verified_until, authority_evidence, active
                    ) VALUES (:id, :epoch, :proof, :ver, :prof, :rev, :until, :ev, TRUE)
                    """, dp);
            recordHistory(context, "DEPLOYMENT_BOUND", "INSTALLED", dbNow);
        }

        // Step 4: bind platform.licence_trust_key (synthetic=TRUE, bounded <= context.expiresUtc).
        for (var tk : context.trustKeys()) {
            Instant keyUntil = tk.validUntil().isBefore(context.expiresUtc()) ? tk.validUntil() : context.expiresUtc();
            byte[] spkiDer = trustSpkiByKid.get(tk.kid());
            var kp = new MapSqlParameterSource("dep", context.deploymentId()).addValue("kid", tk.kid());
            var existing = jdbc.query(
                    "SELECT issuer_id, purpose, spki, trust_revision, synthetic FROM platform.licence_trust_key WHERE deployment_id=:dep AND kid=:kid FOR UPDATE",
                    kp,
                    (rs, n) -> Map.of(
                            "issuer_id", rs.getString(1),
                            "purpose", rs.getString(2),
                            "spki", rs.getBytes(3),
                            "rev", rs.getLong(4),
                            "syn", rs.getBoolean(5)
                    )
            );
            if (!existing.isEmpty()) {
                var row = existing.get(0);
                if (!tk.issuerId().equals(row.get("issuer_id"))
                        || !tk.purpose().equals(row.get("purpose"))
                        || !Arrays.equals(spkiDer, (byte[]) row.get("spki"))
                        || !Long.valueOf(tk.trustRevision()).equals(row.get("rev"))
                        || !Boolean.TRUE.equals(row.get("syn"))) {
                    throw new DomainException("LICENCE_TRUST_KEY_CONFLICT", "Trust key kid collides with different binding: " + tk.kid());
                }
            } else {
                kp.addValue("issuer", tk.issuerId())
                        .addValue("purpose", tk.purpose())
                        .addValue("spki", spkiDer)
                        .addValue("rev", tk.trustRevision())
                        .addValue("vf", Timestamp.from(tk.validFrom()))
                        .addValue("vu", Timestamp.from(keyUntil))
                        .addValue("qref", context.approvalId());
                jdbc.update("""
                        INSERT INTO platform.licence_trust_key(
                            deployment_id, kid, issuer_id, purpose, spki, trust_revision,
                            synthetic, valid_from, valid_until, revoked, qualification_reference
                        ) VALUES (:dep, :kid, :issuer, :purpose, :spki, :rev, TRUE, :vf, :vu, FALSE, :qref)
                        """, kp);
                recordHistory(context, "TRUST_KEY_INSTALLED", tk.kid(), dbNow);
            }
        }

        // Step 5: bind catalogue and profile mappings.
        for (var cat : context.catalogueBindings()) {
            var cp = new MapSqlParameterSource("mod", cat.moduleId())
                    .addValue("meter", cat.meterKey())
                    .addValue("unit", cat.unit())
                    .addValue("basis", cat.accountingBasis())
                    .addValue("rev", cat.revision())
                    .addValue("ref", cat.approvalReference());
            jdbc.update("""
                    INSERT INTO platform.licence_catalogue(module_id, meter_key, unit, accounting_basis, revision, active, approval_reference)
                    VALUES (:mod, :meter, :unit, :basis, :rev, TRUE, :ref)
                    ON CONFLICT (module_id, meter_key) DO UPDATE
                    SET unit=EXCLUDED.unit, accounting_basis=EXCLUDED.accounting_basis,
                        revision=EXCLUDED.revision, active=TRUE, approval_reference=EXCLUDED.approval_reference
                    """, cp);
            recordHistory(context, "CATALOGUE_BOUND", cat.moduleId() + ":" + cat.meterKey(), dbNow);
        }
        var defaultCat = context.catalogueBindings().get(0);
        for (var pb : context.profileBindings()) {
            var pp = new MapSqlParameterSource("tenant", pb.tenantId())
                    .addValue("pid", pb.profileId())
                    .addValue("pver", pb.profileVersion())
                    .addValue("mod", defaultCat.moduleId())
                    .addValue("meter", defaultCat.meterKey())
                    .addValue("ref", context.approvalId());
            jdbc.update("""
                    INSERT INTO platform.licence_profile_binding(tenant_id, profile_id, profile_version, module_id, meter_key, approval_reference)
                    VALUES (:tenant, :pid, :pver, :mod, :meter, :ref)
                    ON CONFLICT (tenant_id, profile_id, profile_version) DO UPDATE
                    SET module_id=EXCLUDED.module_id, meter_key=EXCLUDED.meter_key, approval_reference=EXCLUDED.approval_reference
                    """, pp);
            recordHistory(context, "PROFILE_BOUND", pb.profileId() + ":" + pb.profileVersion(), dbNow);
        }
        return effectiveClockUntil;
    }

    private void recordHistory(LabApprovalContext ctx, String action, String detail, Instant occurredAt) {
        try {
            String evJson = JSON.writeValueAsString(Map.of(
                    "approval_id", ctx.approvalId(),
                    "recorded_by", ctx.recordedBy(),
                    "approval_digest_sha256", ctx.approvalDigestSha256(),
                    "source_manifest_sha256", ctx.sourceManifestSha256(),
                    "proof_key_sha256", ctx.proofKeySha256(),
                    "trust_class", LabApprovalContext.TRUST_CLASS,
                    "calibration_class", LabApprovalContext.CALIBRATION_CLASS,
                    "limitations", LabApprovalContext.LIMITATIONS,
                    "detail", detail
            ));
            var hp = new MapSqlParameterSource("evid", UUID.randomUUID())
                    .addValue("dep", ctx.deploymentId())
                    .addValue("tenant", ctx.tenantId())
                    .addValue("scope", ctx.scopeId())
                    .addValue("action", action)
                    .addValue("hash", ctx.approvalDigestSha256())
                    .addValue("actor", ctx.recordedBy())
                    .addValue("ts", Timestamp.from(occurredAt))
                    .addValue("ev", evJson);
            jdbc.update("""
                    INSERT INTO platform.licence_state_history(
                        event_id, deployment_id, tenant_id, scope_id, entity_id,
                        action, artifact_hash, actor_id, occurred_at, evidence
                    ) VALUES (:evid, :dep, :tenant, :scope, NULL, :action, :hash, :actor, :ts, CAST(:ev AS jsonb))
                    """, hp);
        } catch (Exception ex) {
            throw new DomainException("LICENCE_APPROVAL_INVALID", "Failed recording append-only licence_state_history");
        }
    }
}
