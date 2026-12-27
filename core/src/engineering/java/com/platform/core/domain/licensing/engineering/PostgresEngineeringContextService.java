package com.platform.core.domain.licensing.engineering;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.domain.provisioningprofile.MonitoringProfileService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadModelService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * PostgreSQL-backed {@link EngineeringContextService} implementing R2/R3 locking,
 * immutable context revisions, monotonic head/revocation custody, full-tuple
 * grant/lease associations, and C4/profile cross-checked immutable exports.
 */
@Service
public class PostgresEngineeringContextService implements EngineeringContextService {
    private static final String C4_KIND = "c4_artifact";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final GovernedEngineeringInstaller installer;

    public PostgresEngineeringContextService(NamedParameterJdbcTemplate jdbc) {
        this(jdbc, createDefaultMapper());
    }

    @Autowired
    public PostgresEngineeringContextService(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc required");
        this.json = Objects.requireNonNull(objectMapper, "objectMapper required").copy()
                .findAndRegisterModules()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.installer = new GovernedEngineeringInstaller(jdbc);
    }

    private static ObjectMapper createDefaultMapper() {
        return new ObjectMapper()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ContextHandle currentContextForActiveDeploymentForMutation(UUID tenantId) {
        requireActiveSynchronization();
        Objects.requireNonNull(tenantId, "tenantId required");
        return loadContext(null, tenantId, true);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ContextHandle currentContextForMutation(UUID deploymentId, UUID tenantId) {
        requireActiveSynchronization();
        Objects.requireNonNull(deploymentId, "deploymentId required");
        Objects.requireNonNull(tenantId, "tenantId required");
        return loadContext(deploymentId, tenantId, true);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public ContextHandle currentContextForReadOnly(UUID deploymentId, UUID tenantId) {
        requireActiveSynchronization();
        Objects.requireNonNull(deploymentId, "deploymentId required");
        Objects.requireNonNull(tenantId, "tenantId required");
        return loadContext(deploymentId, tenantId, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void assertRevisionStillActive(ContextHandle expectedHandle, Instant now) {
        requireActiveSynchronization();
        Objects.requireNonNull(expectedHandle, "expectedHandle required");
        Instant dbTime = dbNow();
        Instant pgNow = (now != null && now.isAfter(dbTime)) ? now : dbTime;
        if (!pgNow.isBefore(expectedHandle.clockBounds().effectiveValidUntil())) {
            throw new DomainException("ENG_CONTEXT_EXPIRED", "Engineering context expired");
        }
        var heads = jdbc.query(
                "SELECT active_context_uuid, active_revision, head_state FROM platform.eng_lab_context_head WHERE deployment_id=:dep AND tenant_id=:tenant FOR SHARE",
                Map.of("dep", expectedHandle.deploymentId(), "tenant", expectedHandle.tenantId()),
                (rs, n) -> new HeadRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3))
        );
        if (heads.isEmpty()) {
            throw new DomainException("ENG_CONTEXT_MISSING", "Context head missing");
        }
        HeadRow head = heads.get(0);
        if (!"ACTIVE".equals(head.headState())) {
            throw new DomainException("ENG_CONTEXT_REVOKED", "Context has been revoked");
        }
        if (!head.activeContextUuid().equals(expectedHandle.contextUuid())
                || head.activeRevision() != expectedHandle.contextRevision()) {
            throw new DomainException("ENG_CONTEXT_STALE_REVISION",
                    "Context head superseded: expected " + expectedHandle.contextRevision() + ", active " + head.activeRevision());
        }
        Integer revokedCount = jdbc.queryForObject(
                "SELECT count(*) FROM platform.eng_lab_context_revocation WHERE context_uuid=:cid",
                Map.of("cid", expectedHandle.contextUuid()),
                Integer.class
        );
        if (revokedCount != null && revokedCount > 0) {
            throw new DomainException("ENG_CONTEXT_REVOKED", "Context revocation record exists");
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ContextInstallResult installOrSupersede(
            LabApprovalContext context,
            Map<String, byte[]> trustSpkiByKid,
            Collection<String> activeProfiles,
            boolean engineeringStartupEnabled,
            boolean runtimeHotReloadAttempt,
            String externalProofKeySha256,
            Map<String, BoundedEvidenceReader.CapturedEvidence> capturedEvidence,
            ContextInstallMetadata metadata
    ) {
        requireActiveSynchronization();
        Objects.requireNonNull(context, "context required");
        Objects.requireNonNull(capturedEvidence, "capturedEvidence required");
        Objects.requireNonNull(metadata, "metadata required");

        verifyCompleteCapturedEvidence(context, capturedEvidence);
        BoundedEvidenceReader.CapturedEvidence c4Ev = capturedEvidence.get(C4_KIND);
        C4Bounds c4Bounds = extractC4ValidityBounds(c4Ev.bytesCopy(), metadata);

        boolean allowSupersession = metadata.expectedCurrentRevision() != null && metadata.expectedCurrentRevision() > 0L;
        // Lock order steps 1..3 (deployment U -> sorted trust keys U -> tenant U) happen inside installer.
        Instant effectiveClockUntil = allowSupersession
                ? installer.installForSupersession(
                        context, trustSpkiByKid, activeProfiles,
                        engineeringStartupEnabled, runtimeHotReloadAttempt, externalProofKeySha256
                )
                : installer.install(
                        context, trustSpkiByKid, activeProfiles,
                        engineeringStartupEnabled, runtimeHotReloadAttempt, externalProofKeySha256
                );
        Instant pgNow = dbNow();

        // Compute activeTrustKeysValidUntil directly from locked/persisted keys bounded by context.expiresUtc.
        Instant activeTrustMin = context.trustKeys().stream()
                .map(tk -> tk.validUntil().isBefore(context.expiresUtc()) ? tk.validUntil() : context.expiresUtc())
                .min(Instant::compareTo)
                .orElseThrow(() -> new DomainException("LICENCE_TRUST_INVALID", "At least one active trust key required"));

        ContextClockBounds bounds = ContextClockBounds.of(
                context.issuedUtc(),
                context.expiresUtc(),
                effectiveClockUntil,
                activeTrustMin,
                c4Bounds.c4ValidUntil(),
                c4Bounds.resourceObservationValidUntil()
        );
        if (!pgNow.isBefore(bounds.effectiveValidUntil())) {
            throw new DomainException("ENG_CONTEXT_EXPIRED", "Context bounds already expired at " + bounds.effectiveValidUntil());
        }

        // Global lock order §4: eng_lab_context_head FOR UPDATE.
        var headRows = jdbc.query(
                "SELECT active_context_uuid, active_revision, head_state FROM platform.eng_lab_context_head WHERE deployment_id=:dep AND tenant_id=:tenant FOR UPDATE",
                Map.of("dep", context.deploymentId(), "tenant", context.tenantId()),
                (rs, n) -> new HeadRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3))
        );

        long nextRevision;
        UUID predecessorUuid = null;
        Long predecessorRev = null;
        if (headRows.isEmpty()) {
            if (metadata.expectedCurrentRevision() != null && metadata.expectedCurrentRevision() != 0L) {
                throw new DomainException("ENG_CONTEXT_LINEAGE_CONFLICT",
                        "Expected existing revision " + metadata.expectedCurrentRevision() + " but no context installed");
            }
            nextRevision = 1L;
        } else {
            HeadRow head = headRows.get(0);
            // Check exact idempotent replay ONLY when ACTIVE and metadata.contextUuid equals activeContextUuid.
            if ("ACTIVE".equals(head.headState()) && metadata.contextUuid().equals(head.activeContextUuid())) {
                if (metadata.expectedCurrentRevision() != null && metadata.expectedCurrentRevision() != head.activeRevision()) {
                    throw new DomainException("ENG_CONTEXT_LINEAGE_CONFLICT", "expectedCurrentRevision mismatch on replay");
                }
                var revRows = jdbc.query(
                        """
                        SELECT context_sha256, approved_generation, approved_desired_checksum,
                               effective_valid_until, source_manifest_sha256, approval_id, sensor_id
                        FROM platform.eng_lab_context_revision
                        WHERE context_uuid=:cid
                        FOR SHARE
                        """,
                        Map.of("cid", head.activeContextUuid()),
                        (rs, n) -> Map.of(
                                "sha", rs.getString(1),
                                "gen", rs.getLong(2),
                                "desired", rs.getString(3),
                                "eff", rs.getTimestamp(4).toInstant(),
                                "manifest", rs.getString(5),
                                "approval", rs.getString(6),
                                "sensor", rs.getString(7)
                        )
                );
                var r = revRows.get(0);
                if (!context.approvalDigestSha256().equals(r.get("sha"))
                        || !Long.valueOf(metadata.approvedGeneration()).equals(r.get("gen"))
                        || !metadata.approvedDesiredChecksum().equals(r.get("desired"))
                        || !bounds.effectiveValidUntil().equals(r.get("eff"))
                        || !context.sourceManifestSha256().equals(r.get("manifest"))
                        || !context.approvalId().equals(r.get("approval"))
                        || !context.sensorId().equals(r.get("sensor"))) {
                    throw new DomainException("ENG_CONTEXT_LINEAGE_CONFLICT", "Conflicting install payload for active context_uuid");
                }
                ContextHandle replayHandle = new ContextHandle(
                        head.activeContextUuid(), context.deploymentId(), context.tenantId(), head.activeRevision(),
                        "ACTIVE", context.approvalDigestSha256(), context.approvalId(), context.sensorId(),
                        metadata.approvedGeneration(), metadata.approvedDesiredChecksum(), bounds,
                        context.entityIds(),
                        context.planBindings().stream()
                                .map(pb -> {
                                    var pin = metadata.pinFor(pb.bindingId());
                                    return new PlanBindingSpec(
                                            pb.bindingId(), pb.entityId(), pb.sensorId(), pb.profileId(), pb.profileVersion(),
                                            pb.profileDigestSha256(), pb.planSha256(), pb.desiredControlChecksum(),
                                            pb.desiredRecurringChecksum(), pb.multiplicity(), pb.exclusivityGroup(),
                                            pb.coexistenceGroup(), pin.credentialProfileRef(), pin.assignmentIdPin()
                                    );
                                })
                                .toList(),
                        buildAltSpecs(context),
                        true
                );
                registerBeforeCommitValidityCheck(replayHandle);
                return new ContextInstallResult(
                        head.activeContextUuid(), head.activeRevision(), "ACTIVE", context.approvalDigestSha256(), bounds, true
                );
            }
            if (metadata.expectedCurrentRevision() == null || metadata.expectedCurrentRevision() != head.activeRevision()) {
                throw new DomainException("ENG_CONTEXT_LINEAGE_CONFLICT",
                        "Expected revision " + metadata.expectedCurrentRevision() + " does not match active head " + head.activeRevision());
            }
            nextRevision = head.activeRevision() + 1L;
            predecessorUuid = head.activeContextUuid();
            predecessorRev = head.activeRevision();
        }

        // Insert immutable context revision + children.
        var rp = new MapSqlParameterSource("cid", metadata.contextUuid())
                .addValue("dep", context.deploymentId())
                .addValue("tenant", context.tenantId())
                .addValue("rev", nextRevision)
                .addValue("pcid", predecessorUuid)
                .addValue("prev", predecessorRev)
                .addValue("sha", context.approvalDigestSha256())
                .addValue("appid", context.approvalId())
                .addValue("msha", context.sourceManifestSha256())
                .addValue("sensor", context.sensorId())
                .addValue("gen", metadata.approvedGeneration())
                .addValue("desired", metadata.approvedDesiredChecksum())
                .addValue("issued", Timestamp.from(bounds.issuedUtc()))
                .addValue("exp", Timestamp.from(bounds.expiresUtc()))
                .addValue("clk", Timestamp.from(bounds.clockVerifiedUntil()))
                .addValue("tkv", Timestamp.from(bounds.activeTrustKeysValidUntil()))
                .addValue("c4v", Timestamp.from(bounds.c4ValidUntil()))
                .addValue("robs", bounds.resourceObservationValidUntil() == null ? null : Timestamp.from(bounds.resourceObservationValidUntil()), java.sql.Types.TIMESTAMP)
                .addValue("eff", Timestamp.from(bounds.effectiveValidUntil()));
        jdbc.update("""
                INSERT INTO platform.eng_lab_context_revision(
                    context_uuid, deployment_id, tenant_id, context_revision,
                    predecessor_context_uuid, predecessor_revision, context_sha256,
                    approval_id, source_manifest_sha256, sensor_id,
                    approved_generation, approved_desired_checksum,
                    issued_utc, expires_utc, clock_verified_until, active_trust_keys_valid_until,
                    c4_valid_until, resource_observation_valid_until, effective_valid_until
                ) VALUES (
                    :cid, :dep, :tenant, :rev,
                    :pcid, :prev, :sha,
                    :appid, :msha, :sensor,
                    :gen, :desired,
                    :issued, :exp, :clk, :tkv,
                    :c4v, :robs, :eff
                )
                """, rp);

        List<UUID> entities = context.entityIds();
        for (int i = 0; i < entities.size(); i++) {
            jdbc.update("""
                    INSERT INTO platform.eng_lab_context_entity(context_uuid, entity_id, entity_ordinal)
                    VALUES (:cid, :eid, :ord)
                    """,
                    new MapSqlParameterSource("cid", metadata.contextUuid())
                            .addValue("eid", entities.get(i))
                            .addValue("ord", (short) i)
            );
        }

        for (var pb : context.planBindings()) {
            var pin = metadata.pinFor(pb.bindingId());
            jdbc.update("""
                    INSERT INTO platform.eng_lab_context_plan_binding(
                        context_uuid, binding_id, entity_id, sensor_id, profile_id, profile_version,
                        profile_digest_sha256, plan_sha256, desired_control_checksum, desired_recurring_checksum,
                        multiplicity, exclusivity_group, coexistence_group, credential_profile_ref, assignment_id_pin
                    ) VALUES (
                        :cid, :bid, :eid, :sensor, :pid, :pver,
                        :pdig, :psha, :ctrl, :rec,
                        :mult, :exg, :cog, :cred, :aid
                    )
                    """,
                    new MapSqlParameterSource("cid", metadata.contextUuid())
                            .addValue("bid", pb.bindingId())
                            .addValue("eid", pb.entityId())
                            .addValue("sensor", pb.sensorId())
                            .addValue("pid", pb.profileId())
                            .addValue("pver", pb.profileVersion())
                            .addValue("pdig", pb.profileDigestSha256())
                            .addValue("psha", pb.planSha256())
                            .addValue("ctrl", pb.desiredControlChecksum())
                            .addValue("rec", pb.desiredRecurringChecksum())
                            .addValue("mult", pb.multiplicity())
                            .addValue("exg", pb.exclusivityGroup())
                            .addValue("cog", pb.coexistenceGroup())
                            .addValue("cred", pin.credentialProfileRef())
                            .addValue("aid", pin.assignmentIdPin())
            );
        }

        insertAlternativeGroups(metadata.contextUuid(), "EXCLUSIVE", context.exclusiveAlternatives());
        insertAlternativeGroups(metadata.contextUuid(), "COEXISTING", context.coexistingAlternatives());

        for (var ref : context.evidenceRefs()) {
            var ev = capturedEvidence.get(ref.artifactKind());
            if (ev == null || !ref.equals(ev.ref())) {
                throw new DomainException("LICENCE_APPROVAL_INVALID", "Missing or mismatched captured evidence for " + ref.artifactKind());
            }
            byte[] bytes = ev.bytesCopy();
            if (!sha256Hex(bytes).equals(ref.sha256()) || bytes.length != ref.byteSize()) {
                throw new DomainException("LICENCE_APPROVAL_INVALID", "Captured artifact mismatch during persist: " + ref.artifactKind());
            }
            jdbc.update("""
                    INSERT INTO platform.eng_lab_context_artifact(
                        context_uuid, artifact_kind, filename, byte_size, sha256, captured_bytes
                    ) VALUES (:cid, :kind, :fn, :sz, :sha, :bytes)
                    """,
                    new MapSqlParameterSource("cid", metadata.contextUuid())
                            .addValue("kind", ref.artifactKind())
                            .addValue("fn", ref.filename())
                            .addValue("sz", ref.byteSize())
                            .addValue("sha", ref.sha256())
                            .addValue("bytes", bytes)
            );
        }

        if (headRows.isEmpty()) {
            jdbc.update("""
                    INSERT INTO platform.eng_lab_context_head(
                        deployment_id, tenant_id, active_context_uuid, active_revision, head_state
                    ) VALUES (:dep, :tenant, :cid, :rev, 'ACTIVE')
                    """,
                    new MapSqlParameterSource("dep", context.deploymentId())
                            .addValue("tenant", context.tenantId())
                            .addValue("cid", metadata.contextUuid())
                            .addValue("rev", nextRevision)
            );
        } else {
            jdbc.update("""
                    UPDATE platform.eng_lab_context_head
                    SET active_context_uuid=:cid, active_revision=:rev, head_state='ACTIVE', updated_at=clock_timestamp()
                    WHERE deployment_id=:dep AND tenant_id=:tenant
                    """,
                    new MapSqlParameterSource("dep", context.deploymentId())
                            .addValue("tenant", context.tenantId())
                            .addValue("cid", metadata.contextUuid())
                            .addValue("rev", nextRevision)
            );
        }
        ContextHandle installedHandle = new ContextHandle(
                metadata.contextUuid(), context.deploymentId(), context.tenantId(), nextRevision, "ACTIVE",
                context.approvalDigestSha256(), context.approvalId(), context.sensorId(),
                metadata.approvedGeneration(), metadata.approvedDesiredChecksum(), bounds,
                context.entityIds(),
                context.planBindings().stream()
                        .map(pb -> {
                            var pin = metadata.pinFor(pb.bindingId());
                            return new PlanBindingSpec(
                                    pb.bindingId(), pb.entityId(), pb.sensorId(), pb.profileId(), pb.profileVersion(),
                                    pb.profileDigestSha256(), pb.planSha256(), pb.desiredControlChecksum(),
                                    pb.desiredRecurringChecksum(), pb.multiplicity(), pb.exclusivityGroup(),
                                    pb.coexistenceGroup(), pin.credentialProfileRef(), pin.assignmentIdPin()
                            );
                        })
                        .toList(),
                buildAltSpecs(context),
                true
        );
        registerBeforeCommitValidityCheck(installedHandle);
        return new ContextInstallResult(metadata.contextUuid(), nextRevision, "ACTIVE", context.approvalDigestSha256(), bounds, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ContextRevocationReceipt revokeContext(
            UUID deploymentId,
            UUID tenantId,
            long expectedRevision,
            String reason,
            String revokedBy
    ) {
        requireActiveSynchronization();
        Objects.requireNonNull(deploymentId, "deploymentId required");
        Objects.requireNonNull(tenantId, "tenantId required");
        if (expectedRevision < 1) {
            throw new DomainException("ENG_CONTEXT_LINEAGE_CONFLICT", "expectedRevision must be >= 1");
        }
        if (reason == null || reason.isBlank() || revokedBy == null || revokedBy.isBlank()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "reason and revokedBy required");
        }

        // Global lock order 1..4 on mutating path.
        lockDeploymentAndTrustAndTenant(deploymentId, tenantId, true);
        var heads = jdbc.query(
                "SELECT active_context_uuid, active_revision, head_state FROM platform.eng_lab_context_head WHERE deployment_id=:dep AND tenant_id=:tenant FOR UPDATE",
                Map.of("dep", deploymentId, "tenant", tenantId),
                (rs, n) -> new HeadRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3))
        );
        if (heads.isEmpty()) {
            throw new DomainException("ENG_CONTEXT_MISSING", "No context head found to revoke");
        }
        HeadRow head = heads.get(0);
        if (head.activeRevision() != expectedRevision) {
            throw new DomainException("ENG_CONTEXT_STALE_REVISION",
                    "Expected revision " + expectedRevision + ", actual " + head.activeRevision());
        }
        if ("REVOKED".equals(head.headState())) {
            var existingRev = jdbc.query(
                    "SELECT revocation_id, revoked_at FROM platform.eng_lab_context_revocation WHERE context_uuid=:cid",
                    Map.of("cid", head.activeContextUuid()),
                    (rs, n) -> new ContextRevocationReceipt(
                            rs.getObject(1, UUID.class), head.activeContextUuid(), deploymentId, tenantId,
                            expectedRevision, rs.getTimestamp(2).toInstant(), true
                    )
            );
            if (!existingRev.isEmpty()) {
                return existingRev.get(0);
            }
        }
        UUID revocationId = UUID.randomUUID();
        jdbc.update("""
                UPDATE platform.eng_lab_context_head
                SET head_state='REVOKED', updated_at=clock_timestamp()
                WHERE deployment_id=:dep AND tenant_id=:tenant
                """,
                Map.of("dep", deploymentId, "tenant", tenantId)
        );
        Instant revokedAt = dbNow();
        jdbc.update("""
                INSERT INTO platform.eng_lab_context_revocation(
                    revocation_id, context_uuid, deployment_id, tenant_id, context_revision, reason, revoked_by, revoked_at
                ) VALUES (:rid, :cid, :dep, :tenant, :rev, :rsn, :by, :ts)
                """,
                new MapSqlParameterSource("rid", revocationId)
                        .addValue("cid", head.activeContextUuid())
                        .addValue("dep", deploymentId)
                        .addValue("tenant", tenantId)
                        .addValue("rev", expectedRevision)
                        .addValue("rsn", reason)
                        .addValue("by", revokedBy)
                        .addValue("ts", Timestamp.from(revokedAt))
        );
        return new ContextRevocationReceipt(revocationId, head.activeContextUuid(), deploymentId, tenantId, expectedRevision, revokedAt, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordIssuedGrantContext(
            ContextHandle activeContext,
            UUID grantId,
            String bindingId,
            UUID entityId,
            String protocol,
            String monitorDefinitionId,
            long assignmentGeneration,
            String planChecksum
    ) {
        requireActiveSynchronization();
        Objects.requireNonNull(activeContext, "activeContext required");
        Objects.requireNonNull(grantId, "grantId required");
        Objects.requireNonNull(entityId, "entityId required");
        requireMutatingActiveContext(activeContext);
        PlanBindingSpec binding = activeContext.requirePlanBinding(bindingId);
        if (!binding.entityId().equals(entityId) || !binding.desiredRecurringChecksum().equals(planChecksum)) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Issued grant entity/checksum does not match context binding " + bindingId);
        }

        // Verify persisted platform.sensor_poll_grant tuple equality.
        var grants = jdbc.query(
                """
                SELECT tenant_id, sensor_id, entity_id, protocol, assignment_generation, profile_plan_id, profile_plan_version
                FROM platform.sensor_poll_grant WHERE grant_id=:gid FOR SHARE
                """,
                Map.of("gid", grantId),
                (rs, n) -> Map.<String, Object>of(
                        "tenant", rs.getObject(1, UUID.class),
                        "sensor", rs.getString(2),
                        "entity", rs.getObject(3, UUID.class),
                        "proto", rs.getString(4),
                        "gen", rs.getLong(5),
                        "plan_id", rs.getString(6),
                        "plan_ver", rs.getString(7)
                )
        );
        if (grants.size() != 1) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Persisted sensor_poll_grant missing: " + grantId);
        }
        var g = grants.get(0);
        if (!activeContext.tenantId().equals(g.get("tenant"))
                || !activeContext.sensorId().equals(g.get("sensor"))
                || !entityId.equals(g.get("entity"))
                || !protocol.equals(g.get("proto"))
                || !Long.valueOf(assignmentGeneration).equals(g.get("gen"))
                || !monitorDefinitionId.equals(g.get("plan_id"))
                || !planChecksum.equals(g.get("plan_ver"))) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Persisted sensor_poll_grant tuple diverges from caller/ContextHandle");
        }

        var existing = jdbc.query(
                """
                SELECT tenant_id, sensor_id, deployment_id, context_uuid, context_revision, binding_id,
                       entity_id, protocol, monitor_definition_id, assignment_generation, plan_checksum, effective_valid_until
                FROM platform.eng_lab_poll_grant_context WHERE grant_id=:gid FOR SHARE
                """,
                Map.of("gid", grantId),
                (rs, n) -> new LinkedHashMap<>(Map.<String, Object>ofEntries(
                        Map.entry("tenant", rs.getObject(1, UUID.class)),
                        Map.entry("sensor", rs.getString(2)),
                        Map.entry("dep", rs.getObject(3, UUID.class)),
                        Map.entry("cid", rs.getObject(4, UUID.class)),
                        Map.entry("crev", rs.getLong(5)),
                        Map.entry("bid", rs.getString(6)),
                        Map.entry("entity", rs.getObject(7, UUID.class)),
                        Map.entry("proto", rs.getString(8)),
                        Map.entry("mon", rs.getString(9)),
                        Map.entry("gen", rs.getLong(10)),
                        Map.entry("chk", rs.getString(11)),
                        Map.entry("eff", rs.getTimestamp(12).toInstant())
                ))
        );
        if (!existing.isEmpty()) {
            var e = existing.get(0);
            if (activeContext.tenantId().equals(e.get("tenant"))
                    && activeContext.sensorId().equals(e.get("sensor"))
                    && activeContext.deploymentId().equals(e.get("dep"))
                    && activeContext.contextUuid().equals(e.get("cid"))
                    && activeContext.contextRevision() == (Long) e.get("crev")
                    && bindingId.equals(e.get("bid"))
                    && entityId.equals(e.get("entity"))
                    && protocol.equals(e.get("proto"))
                    && monitorDefinitionId.equals(e.get("mon"))
                    && assignmentGeneration == (Long) e.get("gen")
                    && planChecksum.equals(e.get("chk"))
                    && activeContext.clockBounds().effectiveValidUntil().equals(e.get("eff"))) {
                return;
            }
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Conflicting eng_lab_poll_grant_context row already exists for grant " + grantId);
        }

        jdbc.update("""
                INSERT INTO platform.eng_lab_poll_grant_context(
                    grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision,
                    binding_id, entity_id, protocol, monitor_definition_id, assignment_generation,
                    plan_checksum, effective_valid_until
                ) VALUES (
                    :gid, :tenant, :sensor, :dep, :cid, :crev,
                    :bid, :entity, :proto, :mon, :gen,
                    :chk, :eff
                )
                """,
                new MapSqlParameterSource("gid", grantId)
                        .addValue("tenant", activeContext.tenantId())
                        .addValue("sensor", activeContext.sensorId())
                        .addValue("dep", activeContext.deploymentId())
                        .addValue("cid", activeContext.contextUuid())
                        .addValue("crev", activeContext.contextRevision())
                        .addValue("bid", bindingId)
                        .addValue("entity", entityId)
                        .addValue("proto", protocol)
                        .addValue("mon", monitorDefinitionId)
                        .addValue("gen", assignmentGeneration)
                        .addValue("chk", planChecksum)
                        .addValue("eff", Timestamp.from(activeContext.clockBounds().effectiveValidUntil()))
        );
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordBoundGrantContext(
            ContextHandle activeContext,
            UUID grantId,
            String bindingId,
            String assignmentId,
            long assignmentGeneration,
            String planChecksum
    ) {
        requireActiveSynchronization();
        Objects.requireNonNull(activeContext, "activeContext required");
        Objects.requireNonNull(grantId, "grantId required");
        requireMutatingActiveContext(activeContext);
        PlanBindingSpec binding = activeContext.requirePlanBinding(bindingId);
        if (!binding.desiredRecurringChecksum().equals(planChecksum)) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Binding checksum differs from active context");
        }
        if (binding.assignmentIdPin() != null && !binding.assignmentIdPin().equals(assignmentId)) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Pinned assignmentId mismatch on binding " + bindingId);
        }

        // Verify exact issued grant context identity, including binding_id!
        var issuedRows = jdbc.query(
                """
                SELECT tenant_id, sensor_id, deployment_id, context_uuid, context_revision,
                       binding_id, entity_id, plan_checksum
                FROM platform.eng_lab_poll_grant_context WHERE grant_id=:gid FOR SHARE
                """,
                Map.of("gid", grantId),
                (rs, n) -> Map.<String, Object>of(
                        "tenant", rs.getObject(1, UUID.class),
                        "sensor", rs.getString(2),
                        "dep", rs.getObject(3, UUID.class),
                        "cid", rs.getObject(4, UUID.class),
                        "crev", rs.getLong(5),
                        "bid", rs.getString(6),
                        "entity", rs.getObject(7, UUID.class),
                        "chk", rs.getString(8)
                )
        );
        if (issuedRows.size() != 1) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Issued grant context missing for grant " + grantId);
        }
        var ir = issuedRows.get(0);
        if (!activeContext.tenantId().equals(ir.get("tenant"))
                || !activeContext.sensorId().equals(ir.get("sensor"))
                || !activeContext.deploymentId().equals(ir.get("dep"))
                || !activeContext.contextUuid().equals(ir.get("cid"))
                || activeContext.contextRevision() != (Long) ir.get("crev")
                || !bindingId.equals(ir.get("bid"))
                || !binding.entityId().equals(ir.get("entity"))
                || !binding.desiredRecurringChecksum().equals(ir.get("chk"))) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Bound binding_id/context/entity diverges from issued grant context for grant " + grantId);
        }

        // Verify persisted sensor_poll_grant_execution_binding full tuple equality.
        var rows = jdbc.query(
                """
                SELECT tenant_id, sensor_id, assignment_id, assignment_generation, plan_checksum
                FROM platform.sensor_poll_grant_execution_binding WHERE grant_id=:gid FOR SHARE
                """,
                Map.of("gid", grantId),
                (rs, n) -> Map.<String, Object>of(
                        "tenant", rs.getObject(1, UUID.class),
                        "sensor", rs.getString(2),
                        "aid", rs.getString(3),
                        "gen", rs.getLong(4),
                        "chk", rs.getString(5)
                )
        );
        if (rows.size() != 1) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Persisted sensor_poll_grant_execution_binding missing: " + grantId);
        }
        var r = rows.get(0);
        if (!activeContext.tenantId().equals(r.get("tenant"))
                || !activeContext.sensorId().equals(r.get("sensor"))
                || !assignmentId.equals(r.get("aid"))
                || !Long.valueOf(assignmentGeneration).equals(r.get("gen"))
                || !planChecksum.equals(r.get("chk"))) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Persisted execution binding tuple diverges from caller/ContextHandle");
        }

        var existing = jdbc.query(
                """
                SELECT tenant_id, sensor_id, deployment_id, context_uuid, context_revision,
                       binding_id, assignment_id, assignment_generation, plan_checksum
                FROM platform.eng_lab_poll_grant_binding_context WHERE grant_id=:gid FOR SHARE
                """,
                Map.of("gid", grantId),
                (rs, n) -> Map.<String, Object>of(
                        "tenant", rs.getObject(1, UUID.class),
                        "sensor", rs.getString(2),
                        "dep", rs.getObject(3, UUID.class),
                        "cid", rs.getObject(4, UUID.class),
                        "crev", rs.getLong(5),
                        "bid", rs.getString(6),
                        "aid", rs.getString(7),
                        "gen", rs.getLong(8),
                        "chk", rs.getString(9)
                )
        );
        if (!existing.isEmpty()) {
            var e = existing.get(0);
            if (activeContext.tenantId().equals(e.get("tenant"))
                    && activeContext.sensorId().equals(e.get("sensor"))
                    && activeContext.deploymentId().equals(e.get("dep"))
                    && activeContext.contextUuid().equals(e.get("cid"))
                    && activeContext.contextRevision() == (Long) e.get("crev")
                    && bindingId.equals(e.get("bid"))
                    && assignmentId.equals(e.get("aid"))
                    && assignmentGeneration == (Long) e.get("gen")
                    && planChecksum.equals(e.get("chk"))) {
                return;
            }
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Conflicting eng_lab_poll_grant_binding_context row for grant " + grantId);
        }

        jdbc.update("""
                INSERT INTO platform.eng_lab_poll_grant_binding_context(
                    grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision,
                    binding_id, assignment_id, assignment_generation, plan_checksum
                ) VALUES (
                    :gid, :tenant, :sensor, :dep, :cid, :crev,
                    :bid, :aid, :gen, :chk
                )
                """,
                new MapSqlParameterSource("gid", grantId)
                        .addValue("tenant", activeContext.tenantId())
                        .addValue("sensor", activeContext.sensorId())
                        .addValue("dep", activeContext.deploymentId())
                        .addValue("cid", activeContext.contextUuid())
                        .addValue("crev", activeContext.contextRevision())
                        .addValue("bid", bindingId)
                        .addValue("aid", assignmentId)
                        .addValue("gen", assignmentGeneration)
                        .addValue("chk", planChecksum)
        );
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordLeaseContextAssociation(ContextHandle activeContext, UUID leaseId, UUID grantId) {
        requireActiveSynchronization();
        Objects.requireNonNull(activeContext, "activeContext required");
        Objects.requireNonNull(leaseId, "leaseId required");
        Objects.requireNonNull(grantId, "grantId required");
        requireMutatingActiveContext(activeContext);

        // Verify lease belongs to the exact persisted grant, tenant, and sensor.
        var leases = jdbc.query(
                "SELECT grant_id, tenant_id, sensor_id FROM platform.sensor_poll_execution_lease WHERE lease_id=:lid FOR SHARE",
                Map.of("lid", leaseId),
                (rs, n) -> Map.<String, Object>of(
                        "gid", rs.getObject(1, UUID.class),
                        "tenant", rs.getObject(2, UUID.class),
                        "sensor", rs.getString(3)
                )
        );
        if (leases.size() != 1) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Persisted sensor_poll_execution_lease missing: " + leaseId);
        }
        var l = leases.get(0);
        if (!grantId.equals(l.get("gid"))
                || !activeContext.tenantId().equals(l.get("tenant"))
                || !activeContext.sensorId().equals(l.get("sensor"))) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Lease " + leaseId + " does not belong to grant " + grantId + " / tenant / sensor");
        }

        // Verify grant context exists and matches activeContext.
        requireGrantRowMatchesContext(activeContext, grantId, activeContext.sensorId());

        var existing = jdbc.query(
                """
                SELECT grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision, effective_valid_until
                FROM platform.eng_lab_poll_lease_context WHERE lease_id=:lid FOR SHARE
                """,
                Map.of("lid", leaseId),
                (rs, n) -> Map.<String, Object>of(
                        "gid", rs.getObject(1, UUID.class),
                        "tenant", rs.getObject(2, UUID.class),
                        "sensor", rs.getString(3),
                        "dep", rs.getObject(4, UUID.class),
                        "cid", rs.getObject(5, UUID.class),
                        "crev", rs.getLong(6),
                        "eff", rs.getTimestamp(7).toInstant()
                )
        );
        if (!existing.isEmpty()) {
            var e = existing.get(0);
            if (grantId.equals(e.get("gid"))
                    && activeContext.tenantId().equals(e.get("tenant"))
                    && activeContext.sensorId().equals(e.get("sensor"))
                    && activeContext.deploymentId().equals(e.get("dep"))
                    && activeContext.contextUuid().equals(e.get("cid"))
                    && activeContext.contextRevision() == (Long) e.get("crev")
                    && activeContext.clockBounds().effectiveValidUntil().equals(e.get("eff"))) {
                return;
            }
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                    "Conflicting eng_lab_poll_lease_context row for lease " + leaseId);
        }

        jdbc.update("""
                INSERT INTO platform.eng_lab_poll_lease_context(
                    lease_id, grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision, effective_valid_until
                ) VALUES (:lid, :gid, :tenant, :sensor, :dep, :cid, :crev, :eff)
                """,
                new MapSqlParameterSource("lid", leaseId)
                        .addValue("gid", grantId)
                        .addValue("tenant", activeContext.tenantId())
                        .addValue("sensor", activeContext.sensorId())
                        .addValue("dep", activeContext.deploymentId())
                        .addValue("cid", activeContext.contextUuid())
                        .addValue("crev", activeContext.contextRevision())
                        .addValue("eff", Timestamp.from(activeContext.clockBounds().effectiveValidUntil()))
        );
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireGrantLeaseContextCurrent(ContextHandle activeContext, UUID grantId, UUID leaseId, String sensorId) {
        requireActiveSynchronization();
        Objects.requireNonNull(activeContext, "activeContext required");
        Objects.requireNonNull(grantId, "grantId required");
        if (sensorId == null || !activeContext.sensorId().equals(sensorId)) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Sensor mismatch against active ContextHandle");
        }
        assertRevisionStillActive(activeContext, dbNow());
        requireGrantRowMatchesContext(activeContext, grantId, sensorId);

        if (leaseId != null) {
            var leaseRows = jdbc.query(
                    """
                    SELECT l.grant_id, l.tenant_id, l.sensor_id, lc.deployment_id, lc.context_uuid, lc.context_revision
                    FROM platform.sensor_poll_execution_lease l
                    LEFT JOIN platform.eng_lab_poll_lease_context lc ON lc.lease_id = l.lease_id
                    WHERE l.lease_id = :lid
                    FOR SHARE OF l
                    """,
                    Map.of("lid", leaseId),
                    (rs, n) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("gid", rs.getObject(1, UUID.class));
                        m.put("tenant", rs.getObject(2, UUID.class));
                        m.put("sensor", rs.getString(3));
                        m.put("dep", rs.getObject(4, UUID.class));
                        m.put("cid", rs.getObject(5, UUID.class));
                        Object crev = rs.getObject(6);
                        m.put("crev", crev == null ? null : ((Number) crev).longValue());
                        return m;
                    }
            );
            if (leaseRows.size() != 1 || leaseRows.get(0).get("cid") == null) {
                throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Unassociated or missing lease context for " + leaseId);
            }
            var lr = leaseRows.get(0);
            if (!grantId.equals(lr.get("gid"))
                    || !activeContext.tenantId().equals(lr.get("tenant"))
                    || !sensorId.equals(lr.get("sensor"))) {
                throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Lease scope mismatch on " + leaseId);
            }
            if (!activeContext.deploymentId().equals(lr.get("dep"))
                    || !activeContext.contextUuid().equals(lr.get("cid"))
                    || !Long.valueOf(activeContext.contextRevision()).equals(lr.get("crev"))) {
                throw new DomainException("ENG_CONTEXT_STALE_REVISION", "Lease belongs to stale or other context revision");
            }
            var boundRows = jdbc.query(
                    """
                    SELECT eb.assignment_id, eb.assignment_generation, eb.plan_checksum,
                           gbc.deployment_id, gbc.context_uuid, gbc.context_revision, gbc.binding_id,
                           pgc.binding_id AS issued_binding_id
                    FROM platform.sensor_poll_grant_execution_binding eb
                    LEFT JOIN platform.eng_lab_poll_grant_binding_context gbc ON gbc.grant_id = eb.grant_id
                    LEFT JOIN platform.eng_lab_poll_grant_context pgc ON pgc.grant_id = eb.grant_id
                    WHERE eb.grant_id = :gid
                    FOR SHARE OF eb
                    """,
                    Map.of("gid", grantId),
                    (rs, n) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("aid", rs.getString(1));
                        m.put("gen", rs.getLong(2));
                        m.put("chk", rs.getString(3));
                        m.put("dep", rs.getObject(4, UUID.class));
                        m.put("cid", rs.getObject(5, UUID.class));
                        Object crev = rs.getObject(6);
                        m.put("crev", crev == null ? null : ((Number) crev).longValue());
                        m.put("bid", rs.getString(7));
                        m.put("issued_bid", rs.getString(8));
                        return m;
                    }
            );
            if (boundRows.size() != 1 || boundRows.get(0).get("cid") == null || boundRows.get(0).get("bid") == null) {
                throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Bound grant context missing for grant " + grantId);
            }
            var br = boundRows.get(0);
            if (!activeContext.deploymentId().equals(br.get("dep"))
                    || !activeContext.contextUuid().equals(br.get("cid"))
                    || !Long.valueOf(activeContext.contextRevision()).equals(br.get("crev"))) {
                throw new DomainException("ENG_CONTEXT_STALE_REVISION", "Bound grant belongs to stale or other context revision");
            }
            String boundBid = (String) br.get("bid");
            String issuedBid = (String) br.get("issued_bid");
            if (issuedBid == null || !issuedBid.equals(boundBid)) {
                throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT",
                        "Bound grant binding_id diverges from issued grant binding_id on grant " + grantId);
            }
            activeContext.requirePlanBinding(boundBid);
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public ApprovedPlanSetExport exportApprovedPlanSet(UUID deploymentId, UUID tenantId) {
        requireActiveSynchronization();
        Objects.requireNonNull(deploymentId, "deploymentId required");
        Objects.requireNonNull(tenantId, "tenantId required");

        // Pure READ_ONLY lock prefix (FOR SHARE), never reading sensor_recurring_assignment.
        ContextHandle handle = loadContext(deploymentId, tenantId, false);

        // Load captured c4_artifact bytes FOR SHARE.
        var c4Rows = jdbc.query(
                "SELECT captured_bytes FROM platform.eng_lab_context_artifact WHERE context_uuid=:cid AND artifact_kind=:kind FOR SHARE",
                Map.of("cid", handle.contextUuid(), "kind", C4_KIND),
                (rs, n) -> rs.getBytes(1)
        );
        if (c4Rows.size() != 1) {
            throw new DomainException("ENG_EXPORT_INVALID", "Captured c4_artifact missing for export");
        }
        Map<String, QualifiedWorkloadModelService.PlanCalibration> c4PlansBySha = parseC4Plans(c4Rows.get(0));

        List<PlanBindingSpec> sortedBindings = handle.planBindings().stream()
                .sorted(Comparator.comparing(PlanBindingSpec::bindingId))
                .toList();

        List<ExportedBinding> exportedBindings = new ArrayList<>(sortedBindings.size());
        for (PlanBindingSpec pb : sortedBindings) {
            // 1. Read verified monitoring_profile_revision FOR SHARE.
            var profRows = jdbc.query(
                    """
                    SELECT content_sha256, definition::text
                    FROM platform.monitoring_profile_revision
                    WHERE tenant_id=:tenant AND profile_id=:pid AND version=:pver
                    FOR SHARE
                    """,
                    Map.of("tenant", tenantId, "pid", pb.profileId(), "pver", pb.profileVersion()),
                    (rs, n) -> Map.of("sha", rs.getString(1), "def", rs.getString(2))
            );
            if (profRows.size() != 1) {
                throw new DomainException("ENG_EXPORT_INVALID", "Missing monitoring_profile_revision for binding " + pb.bindingId());
            }
            String profSha = profRows.get(0).get("sha");
            if (!pb.profileDigestSha256().equals(profSha)) {
                throw new DomainException("ENG_EXPORT_INVALID", "Profile digest mismatch on binding " + pb.bindingId());
            }
            MonitoringProfileService.ProfileDefinition definition = readProfileDefinition(profRows.get(0).get("def"));
            String computedPlanSha = computePlanSha256(definition);
            if (!pb.planSha256().equals(computedPlanSha)) {
                throw new DomainException("ENG_EXPORT_INVALID", "Computed plan_sha256 mismatch on binding " + pb.bindingId());
            }

            // 2. Cross-check against captured c4_artifact plan entry.
            QualifiedWorkloadModelService.PlanCalibration c4Plan = c4PlansBySha.get(pb.planSha256());
            if (c4Plan == null || !c4Plan.monitors().equals(definition.monitors())) {
                throw new DomainException("ENG_EXPORT_INVALID", "C4 plan calibration mismatch on binding " + pb.bindingId());
            }
            if (definition.monitors().size() != 1) {
                throw new DomainException("ENG_EXPORT_INVALID", "Exported binding must map 1:1 to a single MonitorTemplate");
            }
            MonitoringProfileService.MonitorTemplate monitor = definition.monitors().get(0);

            // 3. Bind target exclusively from active primary entity_management_endpoint FOR SHARE.
            var epRows = jdbc.query(
                    """
                    SELECT address
                    FROM platform.entity_management_endpoint
                    WHERE tenant_id=:tenant AND entity_id=:eid AND state='ACTIVE' AND is_primary=TRUE
                    FOR SHARE
                    """,
                    Map.of("tenant", tenantId, "eid", pb.entityId()),
                    (rs, n) -> rs.getString(1)
            );
            if (epRows.size() != 1) {
                throw new DomainException("ENG_EXPORT_INVALID", "Unique active primary endpoint missing for entity " + pb.entityId());
            }
            String targetAddress = epRows.get(0);

            String credentialRef = "";
            SnmpParamsExport snmp = null;
            IcmpParamsExport icmp = null;
            if ("SNMP".equals(monitor.protocol())) {
                if (pb.credentialProfileRef().isEmpty()) {
                    throw new DomainException("ENG_EXPORT_INVALID", "SNMP binding requires non-empty credentialProfileRef");
                }
                UUID credProfileId = CredentialProfileService.parseReference(pb.credentialProfileRef());
                verifyActiveCredentialProfile(tenantId, credProfileId, handle.sensorId());
                credentialRef = credProfileId.toString();
                var st = monitor.snmp();
                snmp = new SnmpParamsExport(
                        targetAddress, st.port(), st.version(), st.operation(), st.oids(), st.timeoutMs(),
                        new SnmpLimitsExport(
                                st.limits().maxOids(), st.limits().maxWalkEntries(), st.limits().maxBulkRepetitions(),
                                st.limits().maxResults(), st.limits().maxResultBytes()
                        )
                );
            } else if ("ICMP".equals(monitor.protocol())) {
                if (!pb.credentialProfileRef().isEmpty()) {
                    throw new DomainException("ENG_EXPORT_INVALID", "ICMP binding requires empty credentialProfileRef");
                }
                var it = monitor.icmp();
                icmp = new IcmpParamsExport(targetAddress, it.ipVersion(), it.samples(), it.timeoutMs());
            } else {
                throw new DomainException("ENG_EXPORT_INVALID", "Unsupported protocol in export: " + monitor.protocol());
            }

            exportedBindings.add(new ExportedBinding(
                    pb.bindingId(),
                    pb.assignmentIdPin(),
                    new AssignmentKey(pb.entityId(), monitor.monitorDefinitionId(), monitor.protocol()),
                    pb.profileId(),
                    pb.profileVersion(),
                    pb.profileDigestSha256(),
                    pb.planSha256(),
                    pb.desiredControlChecksum(),
                    pb.desiredRecurringChecksum(),
                    monitor.schedulingClass(),
                    monitor.executionClass(),
                    monitor.cadenceMs(),
                    monitor.freshnessMs(),
                    monitor.phaseVersion(),
                    monitor.executionTimeoutMs(),
                    credentialRef,
                    snmp,
                    icmp,
                    pb.multiplicity(),
                    pb.exclusivityGroup(),
                    pb.coexistenceGroup()
            ));
        }

        List<ExportedAlternativeGroup> exGroups = handle.alternativeGroups().stream()
                .filter(g -> "EXCLUSIVE".equals(g.groupKind()))
                .sorted(Comparator.comparing(AlternativeGroupSpec::groupId))
                .map(g -> new ExportedAlternativeGroup(g.groupId(), g.bindingIds()))
                .toList();
        List<ExportedAlternativeGroup> coGroups = handle.alternativeGroups().stream()
                .filter(g -> "COEXISTING".equals(g.groupKind()))
                .sorted(Comparator.comparing(AlternativeGroupSpec::groupId))
                .map(g -> new ExportedAlternativeGroup(g.groupId(), g.bindingIds()))
                .toList();

        return new ApprovedPlanSetExport(
                ApprovedPlanSetExport.SCHEMA,
                handle.approvalId(),
                handle.deploymentId(),
                handle.contextRevision(),
                handle.contextSha256(),
                handle.clockBounds().effectiveValidUntil(),
                handle.tenantId(),
                handle.sensorId(),
                handle.approvedGeneration(),
                handle.approvedDesiredChecksum(),
                exportedBindings,
                exGroups,
                coGroups
        );
    }

    private ContextHandle loadContext(UUID requestedDeploymentId, UUID tenantId, boolean forMutation) {
        UUID depId = lockDeploymentAndTrustAndTenant(requestedDeploymentId, tenantId, forMutation);
        Instant pgNow = dbNow();
        String headSql = "SELECT active_context_uuid, active_revision, head_state FROM platform.eng_lab_context_head WHERE deployment_id=:dep AND tenant_id=:tenant "
                + (forMutation ? "FOR SHARE" : "FOR SHARE");
        var heads = jdbc.query(headSql, Map.of("dep", depId, "tenant", tenantId),
                (rs, n) -> new HeadRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3)));
        if (heads.isEmpty()) {
            throw new DomainException("ENG_CONTEXT_MISSING", "No active engineering context head");
        }
        HeadRow head = heads.get(0);
        if (!"ACTIVE".equals(head.headState())) {
            throw new DomainException("ENG_CONTEXT_REVOKED", "Engineering context is REVOKED");
        }

        var revRows = jdbc.query(
                """
                SELECT context_sha256, approval_id, sensor_id, approved_generation, approved_desired_checksum,
                       issued_utc, expires_utc, clock_verified_until, active_trust_keys_valid_until,
                       c4_valid_until, resource_observation_valid_until, effective_valid_until
                FROM platform.eng_lab_context_revision
                WHERE context_uuid=:cid AND deployment_id=:dep AND tenant_id=:tenant AND context_revision=:rev
                FOR SHARE
                """,
                Map.of("cid", head.activeContextUuid(), "dep", depId, "tenant", tenantId, "rev", head.activeRevision()),
                (rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sha", rs.getString(1));
                    m.put("appid", rs.getString(2));
                    m.put("sensor", rs.getString(3));
                    m.put("gen", rs.getLong(4));
                    m.put("desired", rs.getString(5));
                    m.put("issued", rs.getTimestamp(6).toInstant());
                    m.put("exp", rs.getTimestamp(7).toInstant());
                    m.put("clk", rs.getTimestamp(8).toInstant());
                    m.put("tkv", rs.getTimestamp(9).toInstant());
                    m.put("c4v", rs.getTimestamp(10).toInstant());
                    Timestamp robsTs = rs.getTimestamp(11);
                    m.put("robs", robsTs == null ? null : robsTs.toInstant());
                    m.put("eff", rs.getTimestamp(12).toInstant());
                    return m;
                }
        );
        if (revRows.size() != 1) {
            throw new DomainException("ENG_CONTEXT_MISSING", "Context revision row missing for active head");
        }
        var r = revRows.get(0);
        ContextClockBounds bounds = new ContextClockBounds(
                (Instant) r.get("issued"),
                (Instant) r.get("exp"),
                (Instant) r.get("clk"),
                (Instant) r.get("tkv"),
                (Instant) r.get("c4v"),
                (Instant) r.get("robs"),
                (Instant) r.get("eff")
        );
        if (!pgNow.isBefore(bounds.effectiveValidUntil())) {
            throw new DomainException("ENG_CONTEXT_EXPIRED", "Engineering context expired at " + bounds.effectiveValidUntil());
        }

        List<UUID> entities = jdbc.query(
                "SELECT entity_id FROM platform.eng_lab_context_entity WHERE context_uuid=:cid ORDER BY entity_ordinal ASC FOR SHARE",
                Map.of("cid", head.activeContextUuid()),
                (rs, n) -> rs.getObject(1, UUID.class)
        );
        List<PlanBindingSpec> bindings = jdbc.query(
                """
                SELECT binding_id, entity_id, sensor_id, profile_id, profile_version,
                       profile_digest_sha256, plan_sha256, desired_control_checksum, desired_recurring_checksum,
                       multiplicity, exclusivity_group, coexistence_group, credential_profile_ref, assignment_id_pin
                FROM platform.eng_lab_context_plan_binding
                WHERE context_uuid=:cid
                ORDER BY binding_id ASC
                FOR SHARE
                """,
                Map.of("cid", head.activeContextUuid()),
                (rs, n) -> new PlanBindingSpec(
                        rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getLong(5), rs.getString(6),
                        rs.getString(7), rs.getString(8), rs.getString(9), rs.getInt(10),
                        rs.getString(11), rs.getString(12), rs.getString(13), rs.getString(14)
                )
        );
        List<AlternativeGroupSpec> groups = jdbc.query(
                """
                SELECT group_kind, group_id, binding_ids::text
                FROM platform.eng_lab_context_alternative_group
                WHERE context_uuid=:cid
                ORDER BY group_kind ASC, group_id ASC
                FOR SHARE
                """,
                Map.of("cid", head.activeContextUuid()),
                (rs, n) -> new AlternativeGroupSpec(rs.getString(1), rs.getString(2), readStringList(rs.getString(3)))
        );

        ContextHandle handle = new ContextHandle(
                head.activeContextUuid(), depId, tenantId, head.activeRevision(), head.headState(),
                (String) r.get("sha"), (String) r.get("appid"), (String) r.get("sensor"),
                (Long) r.get("gen"), (String) r.get("desired"), bounds, entities, bindings, groups, forMutation
        );
        if (forMutation) {
            registerBeforeCommitValidityCheck(handle);
        }
        return handle;
    }

    private UUID lockDeploymentAndTrustAndTenant(UUID requestedDeploymentId, UUID tenantId, boolean forMutation) {
        String lockClause = forMutation ? "FOR UPDATE" : "FOR SHARE";
        String depSql = requestedDeploymentId == null
                ? "SELECT deployment_id, clock_verified_until FROM platform.licence_deployment WHERE active " + lockClause
                : "SELECT deployment_id, clock_verified_until FROM platform.licence_deployment WHERE deployment_id=:dep AND active " + lockClause;
        Map<String, Object> depParams = requestedDeploymentId == null ? Map.of() : Map.of("dep", requestedDeploymentId);
        var deps = jdbc.query(depSql, depParams, (rs, n) -> Map.<String, Object>of(
                "dep", rs.getObject(1, UUID.class),
                "clk", rs.getTimestamp(2).toInstant()
        ));
        if (deps.size() != 1) {
            throw new DomainException("LICENCE_DEPLOYMENT_MISSING", "Active or matching deployment missing");
        }
        UUID depId = (UUID) deps.get(0).get("dep");
        Instant depClk = (Instant) deps.get(0).get("clk");

        // Global lock order §2: licence_trust_key sorted ascending by (deployment_id, kid).
        var trustKeys = jdbc.query(
                """
                SELECT kid, valid_until
                FROM platform.licence_trust_key
                WHERE deployment_id=:dep AND NOT revoked
                ORDER BY deployment_id ASC, kid ASC
                FOR SHARE
                """,
                Map.of("dep", depId),
                (rs, n) -> rs.getTimestamp(2).toInstant()
        );
        if (trustKeys.isEmpty()) {
            throw new DomainException("LICENCE_TRUST_INVALID", "No active non-revoked trust keys bound to deployment");
        }

        // Global lock order §3: lock tenant with explicit strength (FOR UPDATE on mutation, FOR SHARE on read-only).
        var tenants = jdbc.query(
                "SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant " + lockClause,
                Map.of("tenant", tenantId),
                (rs, n) -> rs.getObject(1, UUID.class)
        );
        if (tenants.size() != 1) {
            throw new DomainException("ENG_CONTEXT_INVALID", "Target tenant missing");
        }

        Instant pgNow = dbNow();
        if (!pgNow.isBefore(depClk)) {
            throw new DomainException("LICENCE_CLOCK_UNVERIFIED", "Deployment clock_verified_until expired");
        }
        for (Instant keyUntil : trustKeys) {
            if (!pgNow.isBefore(keyUntil)) {
                throw new DomainException("LICENCE_TRUST_INVALID", "Active deployment trust key expired");
            }
        }
        return depId;
    }

    private void registerBeforeCommitValidityCheck(ContextHandle handle) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                Instant beforeCommitNow = dbNow();
                if (!beforeCommitNow.isBefore(handle.clockBounds().effectiveValidUntil())) {
                    throw new DomainException("ENG_CONTEXT_EXPIRED",
                            "Context expired prior to commit at " + handle.clockBounds().effectiveValidUntil());
                }
                var deps = jdbc.query(
                        "SELECT clock_verified_until FROM platform.licence_deployment WHERE deployment_id=:dep AND active FOR SHARE",
                        Map.of("dep", handle.deploymentId()),
                        (rs, n) -> rs.getTimestamp(1).toInstant()
                );
                if (deps.size() != 1 || !beforeCommitNow.isBefore(deps.get(0))) {
                    throw new DomainException("LICENCE_CLOCK_UNVERIFIED",
                            "Deployment missing or clock_verified_until expired before commit");
                }
                var keyUntils = jdbc.query(
                        "SELECT valid_until FROM platform.licence_trust_key WHERE deployment_id=:dep AND NOT revoked ORDER BY deployment_id ASC, kid ASC FOR SHARE",
                        Map.of("dep", handle.deploymentId()),
                        (rs, n) -> rs.getTimestamp(1).toInstant()
                );
                if (keyUntils.isEmpty() || keyUntils.stream().anyMatch(ku -> !beforeCommitNow.isBefore(ku))) {
                    throw new DomainException("LICENCE_TRUST_INVALID",
                            "Active trust key missing or expired before commit");
                }
                var heads = jdbc.query(
                        "SELECT active_context_uuid, active_revision, head_state FROM platform.eng_lab_context_head WHERE deployment_id=:dep AND tenant_id=:tenant FOR SHARE",
                        Map.of("dep", handle.deploymentId(), "tenant", handle.tenantId()),
                        (rs, n) -> new HeadRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3))
                );
                if (heads.size() != 1
                        || !"ACTIVE".equals(heads.get(0).headState())
                        || !handle.contextUuid().equals(heads.get(0).activeContextUuid())
                        || handle.contextRevision() != heads.get(0).activeRevision()) {
                    throw new DomainException("ENG_CONTEXT_CHANGED_CONCURRENTLY",
                            "Engineering context head mutated or revoked before commit");
                }
                Integer revoked = jdbc.queryForObject(
                        "SELECT count(*) FROM platform.eng_lab_context_revocation WHERE context_uuid=:cid",
                        Map.of("cid", handle.contextUuid()),
                        Integer.class
                );
                if (revoked != null && revoked > 0) {
                    throw new DomainException("ENG_CONTEXT_CHANGED_CONCURRENTLY",
                            "Engineering context revocation detected before commit");
                }
            }
        });
    }

    private void requireGrantRowMatchesContext(ContextHandle activeContext, UUID grantId, String sensorId) {
        var grantRows = jdbc.query(
                """
                SELECT g.tenant_id, g.sensor_id, pgc.deployment_id, pgc.context_uuid, pgc.context_revision,
                       pgc.entity_id, g.entity_id, pgc.protocol, g.protocol, pgc.monitor_definition_id, g.profile_plan_id,
                       pgc.assignment_generation, g.assignment_generation, pgc.plan_checksum, g.profile_plan_version,
                       pgc.binding_id
                FROM platform.sensor_poll_grant g
                LEFT JOIN platform.eng_lab_poll_grant_context pgc ON pgc.grant_id = g.grant_id
                WHERE g.grant_id = :gid
                FOR SHARE OF g
                """,
                Map.of("gid", grantId),
                (rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("g_tenant", rs.getObject(1, UUID.class));
                    m.put("g_sensor", rs.getString(2));
                    m.put("dep", rs.getObject(3, UUID.class));
                    m.put("cid", rs.getObject(4, UUID.class));
                    Object crev = rs.getObject(5);
                    m.put("crev", crev == null ? null : ((Number) crev).longValue());
                    m.put("c_entity", rs.getObject(6, UUID.class));
                    m.put("g_entity", rs.getObject(7, UUID.class));
                    m.put("c_proto", rs.getString(8));
                    m.put("g_proto", rs.getString(9));
                    m.put("c_mon", rs.getString(10));
                    m.put("g_mon", rs.getString(11));
                    Object cgen = rs.getObject(12);
                    m.put("c_gen", cgen == null ? null : ((Number) cgen).longValue());
                    m.put("g_gen", rs.getLong(13));
                    m.put("c_chk", rs.getString(14));
                    m.put("g_chk", rs.getString(15));
                    m.put("bid", rs.getString(16));
                    return m;
                }
        );
        if (grantRows.size() != 1 || grantRows.get(0).get("cid") == null || grantRows.get(0).get("bid") == null) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_MISSING", "Unassociated or missing grant context for " + grantId);
        }
        var r = grantRows.get(0);
        if (!activeContext.tenantId().equals(r.get("g_tenant")) || !sensorId.equals(r.get("g_sensor"))) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Grant scope mismatch on " + grantId);
        }
        PlanBindingSpec issuedBinding = activeContext.requirePlanBinding((String) r.get("bid"));
        if (!Objects.equals(r.get("c_entity"), r.get("g_entity"))
                || !issuedBinding.entityId().equals(r.get("c_entity"))
                || !Objects.equals(r.get("c_proto"), r.get("g_proto"))
                || !Objects.equals(r.get("c_mon"), r.get("g_mon"))
                || !Objects.equals(r.get("c_gen"), r.get("g_gen"))
                || !Objects.equals(r.get("c_chk"), r.get("g_chk"))
                || !issuedBinding.desiredRecurringChecksum().equals(r.get("c_chk"))) {
            throw new DomainException("ENG_CONTEXT_ASSOCIATION_CONFLICT", "Grant context tuple mismatch on " + grantId);
        }
        if (!activeContext.deploymentId().equals(r.get("dep"))
                || !activeContext.contextUuid().equals(r.get("cid"))
                || !Long.valueOf(activeContext.contextRevision()).equals(r.get("crev"))) {
            throw new DomainException("ENG_CONTEXT_STALE_REVISION", "Grant belongs to stale or other context revision");
        }
    }

    private void requireMutatingActiveContext(ContextHandle activeContext) {
        if (!activeContext.mutationMode()) {
            throw new DomainException("ENG_CONTEXT_READONLY_HANDLE",
                    "Read-only ContextHandle cannot authorize association mutations");
        }
        assertRevisionStillActive(activeContext, dbNow());
    }

    private void verifyActiveCredentialProfile(UUID tenantId, UUID credProfileId, String sensorId) {
        var rows = jdbc.query(
                """
                SELECT type, status, allowed_sensor_ids::text
                FROM platform.credential_profile
                WHERE tenant_id=:tenant AND profile_id=:pid
                FOR SHARE
                """,
                Map.of("tenant", tenantId, "pid", credProfileId),
                (rs, n) -> Map.of("type", rs.getString(1), "status", rs.getString(2), "sensors", rs.getString(3))
        );
        if (rows.size() != 1) {
            throw new DomainException("ENG_EXPORT_INVALID", "Credential profile missing: " + credProfileId);
        }
        var row = rows.get(0);
        if (!"SNMP".equals(row.get("type")) || !"ACTIVE".equals(row.get("status"))) {
            throw new DomainException("ENG_EXPORT_INVALID", "Credential profile must be ACTIVE SNMP: " + credProfileId);
        }
        List<String> allowed = readStringList(row.get("sensors"));
        if (!allowed.contains(sensorId)) {
            throw new DomainException("ENG_EXPORT_INVALID", "Sensor not in credential_profile.allowed_sensor_ids");
        }
    }

    private void insertAlternativeGroups(UUID contextUuid, String kind, List<LabApprovalContext.AlternativeGroup> groups) {
        for (var g : groups) {
            try {
                String jsonIds = json.writeValueAsString(g.bindingIds());
                jdbc.update("""
                        INSERT INTO platform.eng_lab_context_alternative_group(
                            context_uuid, group_kind, group_id, binding_ids
                        ) VALUES (:cid, :kind, :gid, CAST(:bids AS jsonb))
                        """,
                        new MapSqlParameterSource("cid", contextUuid)
                                .addValue("kind", kind)
                                .addValue("gid", g.group())
                                .addValue("bids", jsonIds)
                );
            } catch (Exception ex) {
                throw new DomainException("ENG_CONTEXT_INVALID", "Failed serializing alternative group binding_ids");
            }
        }
    }

    private Map<String, QualifiedWorkloadModelService.PlanCalibration> parseC4Plans(byte[] c4Bytes) {
        try {
            JsonNode root = json.readTree(c4Bytes);
            if (!(root instanceof com.fasterxml.jackson.databind.node.ObjectNode obj)) {
                throw new DomainException("ENG_EXPORT_INVALID", "Captured c4_artifact must be a JSON object");
            }
            var normalized = obj.deepCopy();
            if (normalized.has("valid_until") && !normalized.has("validUntil")) {
                normalized.set("validUntil", normalized.remove("valid_until"));
            }
            normalized.remove("resource_observation_valid_until");
            normalized.remove("resourceObservationValidUntil");
            QualifiedWorkloadModelService.Calibration cal =
                    json.treeToValue(normalized, QualifiedWorkloadModelService.Calibration.class);
            Map<String, QualifiedWorkloadModelService.PlanCalibration> map = new LinkedHashMap<>();
            for (var p : cal.plans()) {
                map.put(p.planSha256(), p);
            }
            return map;
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DomainException("ENG_EXPORT_INVALID", "Captured c4_artifact is not valid Calibration JSON: " + ex.getMessage());
        }
    }

    private MonitoringProfileService.ProfileDefinition readProfileDefinition(String rawJson) {
        try {
            return json.readValue(rawJson, MonitoringProfileService.ProfileDefinition.class);
        } catch (Exception ex) {
            throw new DomainException("ENG_EXPORT_INVALID", "Invalid monitoring_profile_revision definition: " + ex.getMessage());
        }
    }

    private String computePlanSha256(MonitoringProfileService.ProfileDefinition definition) {
        try {
            Map<String, Object> canonical = new TreeMap<>();
            canonical.put("coreResourceId", definition.demand().coreResourceId());
            canonical.put("monitors", definition.monitors());
            canonical.put("schema", 1);
            canonical.put("sensorStorageResourceId", definition.demand().sensorStorageResourceId());
            return sha256Hex(json.writeValueAsBytes(canonical));
        } catch (Exception ex) {
            throw new DomainException("ENG_EXPORT_INVALID", "Failed computing plan_sha256: " + ex.getMessage());
        }
    }

    private List<String> readStringList(String rawJson) {
        try {
            return json.readValue(rawJson, json.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception ex) {
            throw new DomainException("ENG_CONTEXT_INVALID", "Invalid JSON string array: " + ex.getMessage());
        }
    }

    private void verifyCompleteCapturedEvidence(
            LabApprovalContext context,
            Map<String, BoundedEvidenceReader.CapturedEvidence> capturedEvidence
    ) {
        Map<String, LabApprovalContext.EvidenceRef> refByKind = new LinkedHashMap<>();
        for (var ref : context.evidenceRefs()) {
            if (refByKind.put(ref.artifactKind(), ref) != null) {
                throw new DomainException("LICENCE_APPROVAL_INVALID", "Duplicate artifact_kind in evidence_refs: " + ref.artifactKind());
            }
        }
        if (!refByKind.keySet().containsAll(LabApprovalContext.REQUIRED_PINNED_JSON_KINDS)) {
            throw new DomainException("LICENCE_APPROVAL_INVALID",
                    "Context evidence_refs missing required kinds " + LabApprovalContext.REQUIRED_PINNED_JSON_KINDS);
        }
        if (!capturedEvidence.keySet().equals(refByKind.keySet())) {
            throw new DomainException("LICENCE_APPROVAL_INVALID",
                    "Captured evidence kinds must exactly match pinned evidence_refs kinds");
        }
        for (var ref : context.evidenceRefs()) {
            var ev = capturedEvidence.get(ref.artifactKind());
            if (ev == null || !ref.equals(ev.ref())) {
                throw new DomainException("LICENCE_APPROVAL_INVALID",
                        "Captured EvidenceRef identity mismatch for " + ref.artifactKind());
            }
            byte[] bytes = ev.bytesCopy();
            long limit = LabApprovalContext.REQUIRED_PINNED_JSON_KINDS.contains(ref.artifactKind())
                    ? LabApprovalContext.MAX_PINNED_JSON_BYTES
                    : BoundedEvidenceReader.HARD_MAX_BYTES;
            if (bytes.length == 0 || bytes.length != ref.byteSize() || bytes.length > limit) {
                throw new DomainException("LICENCE_APPROVAL_INVALID",
                        "Captured evidence byte length invalid for " + ref.artifactKind());
            }
            if (!sha256Hex(bytes).equals(ref.sha256())) {
                throw new DomainException("LICENCE_APPROVAL_INVALID",
                        "Captured evidence SHA-256 mismatch for " + ref.artifactKind());
            }
        }
    }

    private List<AlternativeGroupSpec> buildAltSpecs(LabApprovalContext context) {
        List<AlternativeGroupSpec> out = new ArrayList<>();
        context.exclusiveAlternatives().forEach(g -> out.add(new AlternativeGroupSpec("EXCLUSIVE", g.group(), g.bindingIds())));
        context.coexistingAlternatives().forEach(g -> out.add(new AlternativeGroupSpec("COEXISTING", g.group(), g.bindingIds())));
        return out;
    }

    private C4Bounds extractC4ValidityBounds(byte[] c4Bytes, ContextInstallMetadata metadata) {
        try {
            JsonNode root = json.readTree(c4Bytes);
            Instant parsedC4 = readDualKeyInstant(root, "valid_until", "validUntil");
            if (parsedC4 == null) {
                throw new DomainException("ENG_CONTEXT_INVALID", "Captured c4_artifact lacks producer valid_until");
            }
            if (metadata.c4ValidUntilOverride() != null && !parsedC4.truncatedTo(ChronoUnit.MICROS)
                    .equals(metadata.c4ValidUntilOverride().truncatedTo(ChronoUnit.MICROS))) {
                throw new DomainException("ENG_CONTEXT_INVALID", "c4_artifact valid_until mismatches metadata override");
            }
            Instant parsedObs = readDualKeyInstant(root, "resource_observation_valid_until", "resourceObservationValidUntil");
            if (parsedObs == null && metadata.resourceObservationValidUntilOverride() != null) {
                throw new DomainException("ENG_CONTEXT_INVALID",
                        "Metadata resourceObservationValidUntilOverride cannot manufacture absent producer observation bound");
            }
            if (parsedObs != null && metadata.resourceObservationValidUntilOverride() != null
                    && !parsedObs.truncatedTo(ChronoUnit.MICROS)
                    .equals(metadata.resourceObservationValidUntilOverride().truncatedTo(ChronoUnit.MICROS))) {
                throw new DomainException("ENG_CONTEXT_INVALID",
                        "c4_artifact resource_observation_valid_until mismatches metadata override");
            }
            return new C4Bounds(parsedC4, parsedObs);
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DomainException("LICENCE_APPROVAL_INVALID", "Invalid captured c4_artifact JSON: " + ex.getMessage());
        }
    }

    private static Instant readDualKeyInstant(JsonNode root, String snake, String camel) {
        boolean hasSnake = root.has(snake);
        boolean hasCamel = root.has(camel);
        if (hasSnake && hasCamel) {
            throw new DomainException("ENG_CONTEXT_INVALID",
                    "Contradictory dual aliases present in captured c4_artifact: " + snake + " and " + camel);
        }
        JsonNode n = hasSnake ? root.get(snake) : (hasCamel ? root.get(camel) : null);
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isTextual()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "Timestamp field must be ISO-8601 string");
        }
        return Instant.parse(n.textValue());
    }

    private Instant dbNow() {
        Timestamp ts = jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), Timestamp.class);
        if (ts == null) {
            throw new DomainException("ENG_CONTEXT_INVALID", "PostgreSQL clock_timestamp() returned null");
        }
        return ts.toInstant().truncatedTo(ChronoUnit.MICROS);
    }

    private static void requireActiveSynchronization() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new DomainException("ENG_CONTEXT_LOCK_REQUIRED", "Active Spring transaction synchronization required");
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record HeadRow(UUID activeContextUuid, long activeRevision, String headState) {}
    private record C4Bounds(Instant c4ValidUntil, Instant resourceObservationValidUntil) {}
}
