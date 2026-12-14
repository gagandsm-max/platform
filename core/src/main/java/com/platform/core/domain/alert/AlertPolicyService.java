package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertPolicyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * OP-POLICY-* lifecycle service enforcing immutable versions and Platform_22 §6 promotion gates
 * (DRAFT → BACKTEST → SHADOW → ACTIVE → RETIRED; no bypass to ACTIVE without backtest & shadow evidence).
 */
@Service
public class AlertPolicyService {

    private static final Set<String> VALID_STATES = Set.of("DRAFT", "BACKTEST", "SHADOW", "ACTIVE", "RETIRED");

    private final TenantService tenants;
    private final AlertPolicyRepository policies;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public AlertPolicyService(
            TenantService tenants,
            AlertPolicyRepository policies,
            ObjectMapper mapper
    ) {
        this(tenants, policies, mapper, Clock.systemUTC());
    }

    AlertPolicyService(
            TenantService tenants,
            AlertPolicyRepository policies,
            ObjectMapper mapper,
            Clock clock
    ) {
        this.tenants = tenants;
        this.policies = policies;
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional("transactionManager")
    public PolicyCreateResult create(
            UUID tenantId,
            String name,
            String evidenceClass,
            Map<String, Object> scope,
            AlertPolicyDefinitionV1 definition,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        if (name == null || name.isBlank() || name.trim().length() > 160) {
            throw new DomainException("VALIDATION_FAILED", "Policy name must be 1..160 characters");
        }
        AlertPolicyValidator.validateOrThrow(tenantId, definition);

        Instant now = Instant.now(clock);
        UUID policyId = UuidV7.generate();
        byte[] contentHash = hashDefinition(definition);

        AlertPolicy policy = new AlertPolicy(
                policyId,
                tenantId,
                name.trim(),
                definition.evidenceClass(),
                scope == null ? Map.of() : Map.copyOf(scope),
                "DRAFT",
                1,
                1L,
                now,
                now,
                actorId
        );
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId,
                tenantId,
                1,
                definition,
                definition.evidenceContractRef(),
                contentHash,
                "DRAFT",
                null,
                null,
                null,
                null,
                now
        );
        policies.insertPolicy(policy);
        try {
            policies.insertVersion(version);
        } catch (DuplicateKeyException dup) {
            throw new DomainException("RESOURCE_CONFLICT", "Policy definition is identical to an existing version");
        }
        return new PolicyCreateResult(policy, version);
    }

    public PolicyCreateResult get(UUID tenantId, UUID policyId) {
        tenants.requireExists(tenantId);
        AlertPolicy policy = policies.findPolicy(tenantId, policyId)
                .orElseThrow(() -> new DomainException("POLICY_NOT_FOUND", "Alert policy not found"));
        int verNo = policy.currentVersionNo() == null ? 1 : policy.currentVersionNo();
        AlertPolicyVersion version = policies.findVersion(tenantId, policyId, verNo)
                .orElseThrow(() -> new DomainException("VERSION_NOT_FOUND", "Alert policy version not found"));
        return new PolicyCreateResult(policy, version);
    }

    public List<AlertPolicy> list(UUID tenantId, String lifecycleState, Integer limit, Integer page) {
        tenants.requireExists(tenantId);
        String normalized = null;
        if (lifecycleState != null && !lifecycleState.isBlank()) {
            normalized = lifecycleState.trim().toUpperCase(Locale.ROOT);
            if (!VALID_STATES.contains(normalized)) {
                throw new DomainException("VALIDATION_FAILED", "Unsupported lifecycle state");
            }
        }
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        return policies.listPolicies(tenantId, normalized, normLimit, PageResult.offset(normPage, normLimit));
    }

    @Transactional("transactionManager")
    public AlertPolicyVersion createVersion(
            UUID tenantId,
            UUID policyId,
            long expectedVersion,
            AlertPolicyDefinitionV1 definition
    ) {
        tenants.requireExists(tenantId);
        AlertPolicy policy = policies.findPolicy(tenantId, policyId)
                .orElseThrow(() -> new DomainException("POLICY_NOT_FOUND", "Alert policy not found"));
        if (policy.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Policy version conflict");
        }
        AlertPolicyValidator.validateOrThrow(tenantId, definition);
        List<AlertPolicyVersion> existing = policies.listVersions(tenantId, policyId);
        int nextVer = existing.isEmpty() ? 1 : existing.get(0).versionNo() + 1;

        Instant now = Instant.now(clock);
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId,
                tenantId,
                nextVer,
                definition,
                definition.evidenceContractRef(),
                hashDefinition(definition),
                "DRAFT",
                null,
                null,
                null,
                null,
                now
        );
        try {
            policies.insertVersion(version);
        } catch (DuplicateKeyException dup) {
            throw new DomainException("RESOURCE_CONFLICT", "Policy definition is identical to an existing version");
        }
        // Preserve active pointer when policy is ACTIVE/SHADOW/BACKTEST so unvalidated versions cannot go live without promotion.
        int updatedVersionPointer = "DRAFT".equals(policy.lifecycleState())
                ? nextVer
                : (policy.currentVersionNo() == null ? 1 : policy.currentVersionNo());
        int updated = policies.updatePolicyLifecycleWithVersionCheck(
                tenantId, policyId, policy.lifecycleState(), updatedVersionPointer, expectedVersion, now);
        if (updated == 0) {
            throw new DomainException("STALE_VERSION", "Policy modified concurrently");
        }
        return version;
    }

    public List<AlertPolicyVersion> listVersions(UUID tenantId, UUID policyId) {
        tenants.requireExists(tenantId);
        policies.findPolicy(tenantId, policyId)
                .orElseThrow(() -> new DomainException("POLICY_NOT_FOUND", "Alert policy not found"));
        return policies.listVersions(tenantId, policyId);
    }

    public AlertPolicyVersion getVersion(UUID tenantId, UUID policyId, int versionNo) {
        tenants.requireExists(tenantId);
        return policies.findVersion(tenantId, policyId, versionNo)
                .orElseThrow(() -> new DomainException("VERSION_NOT_FOUND", "Policy version not found"));
    }

    public void validateVersion(UUID tenantId, UUID policyId, int versionNo) {
        AlertPolicyVersion version = getVersion(tenantId, policyId, versionNo);
        AlertPolicyValidator.validateOrThrow(tenantId, version.definition());
    }

    /**
     * Enforces governed lifecycle gate: DRAFT → BACKTEST → SHADOW → ACTIVE → RETIRED.
     * Direct promotion to ACTIVE without backtestRef + shadowRef fails with EVIDENCE_REQUIRED.
     */
    @Transactional
    public AlertPolicy advanceLifecycle(
            UUID tenantId,
            UUID policyId,
            int versionNo,
            String toState,
            String evidenceRef,
            long expectedVersion,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        String target = toState == null ? "" : toState.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATES.contains(target)) {
            throw new DomainException("VALIDATION_FAILED", "Unsupported target lifecycle state");
        }
        policies.lockPolicy(tenantId, policyId);
        AlertPolicy policy = policies.findPolicy(tenantId, policyId)
                .orElseThrow(() -> new DomainException("POLICY_NOT_FOUND", "Alert policy not found"));
        if (policy.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Policy version mismatch");
        }
        AlertPolicyVersion version = policies.findVersion(tenantId, policyId, versionNo)
                .orElseThrow(() -> new DomainException("VERSION_NOT_FOUND", "Policy version not found"));

        String current = policy.lifecycleState();
        boolean stagedVersionOnActivePolicy = "ACTIVE".equals(current)
                && policy.currentVersionNo() != null
                && versionNo != policy.currentVersionNo()
                && !"RETIRED".equals(target);
        String nextPolicyState = target;
        Integer nextCurrentVersionNo = versionNo;
        Instant now = Instant.now(clock);
        String backtestRef = version.backtestRef();
        String shadowRef = version.shadowRef();
        Instant activatedAt = version.activatedAt();
        String activatedBy = version.activatedBy();

        switch (target) {
            case "BACKTEST" -> {
                if (!stagedVersionOnActivePolicy && !"DRAFT".equals(current) && !"BACKTEST".equals(current)) {
                    throw new DomainException("INVALID_TRANSITION", "Cannot move " + current + " to BACKTEST");
                }
                if (evidenceRef == null || evidenceRef.isBlank()) {
                    throw new DomainException("EVIDENCE_REQUIRED", "Backtest evidence reference is required");
                }
                backtestRef = evidenceRef.trim();
                if (stagedVersionOnActivePolicy) {
                    nextPolicyState = current;
                    nextCurrentVersionNo = policy.currentVersionNo();
                }
            }
            case "SHADOW" -> {
                if (!stagedVersionOnActivePolicy && !"BACKTEST".equals(current) && !"SHADOW".equals(current)) {
                    throw new DomainException("INVALID_TRANSITION", "Must complete BACKTEST before SHADOW");
                }
                if ((backtestRef == null || backtestRef.isBlank()) || (evidenceRef == null || evidenceRef.isBlank())) {
                    throw new DomainException("EVIDENCE_REQUIRED", "Backtest and shadow evidence references are required");
                }
                shadowRef = evidenceRef.trim();
                if (stagedVersionOnActivePolicy) {
                    nextPolicyState = current;
                    nextCurrentVersionNo = policy.currentVersionNo();
                }
            }
            case "ACTIVE" -> {
                if (!"SHADOW".equals(current) && !"ACTIVE".equals(current)) {
                    throw new DomainException("EVIDENCE_REQUIRED",
                            "Policy must complete BACKTEST and SHADOW validation before ACTIVE promotion");
                }
                if (backtestRef == null || backtestRef.isBlank() || shadowRef == null || shadowRef.isBlank()) {
                    throw new DomainException("EVIDENCE_REQUIRED",
                            "Both backtest_ref and shadow_ref are required before ACTIVE activation");
                }
                AlertPolicyValidator.validateOrThrow(tenantId, version.definition());
                activatedAt = now;
                activatedBy = actorId == null ? "system" : actorId;
            }
            case "RETIRED" -> {
                if ("RETIRED".equals(current)) {
                    return policy;
                }
            }
            default -> throw new DomainException("INVALID_TRANSITION", "Unsupported transition to " + target);
        }

        policies.updateVersionRefs(tenantId, policyId, versionNo, backtestRef, shadowRef, activatedAt, activatedBy);
        int updated = policies.updatePolicyLifecycleWithVersionCheck(
                tenantId, policyId, nextPolicyState, nextCurrentVersionNo, expectedVersion, now);
        if (updated == 0) {
            throw new DomainException("STALE_VERSION", "Policy updated concurrently");
        }
        if ("ACTIVE".equals(target)) {
            // Same transaction/authority lock as evaluation; timestamp comparisons alone do not
            // prove which policy version produced a persisted FALSE result.
            policies.invalidateEvalStates(tenantId, policyId, now);
        }
        return policies.findPolicy(tenantId, policyId).orElseThrow();
    }

    private byte[] hashDefinition(AlertPolicyDefinitionV1 definition) {
        return hashDefinition(mapper, definition);
    }

    static byte[] hashDefinition(ObjectMapper mapper, AlertPolicyDefinitionV1 definition) {
        try {
            byte[] json = mapper.writeValueAsString(definition).getBytes(StandardCharsets.UTF_8);
            return MessageDigest.getInstance("SHA-256").digest(json);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash policy definition", e);
        }
    }

    public record PolicyCreateResult(AlertPolicy policy, AlertPolicyVersion version) {
    }
}
