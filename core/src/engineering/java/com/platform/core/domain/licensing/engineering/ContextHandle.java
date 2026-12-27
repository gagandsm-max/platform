package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Authoritative runtime handle for a locked active engineering approval context revision.
 * Carries only context expiry/clock bounds; consumers intersect their own domain bounds
 * via {@link #clampDeadline(Instant, Instant)}.
 */
public record ContextHandle(
        UUID contextUuid,
        UUID deploymentId,
        UUID tenantId,
        long contextRevision,
        String headState,
        String contextSha256,
        String approvalId,
        String sensorId,
        long approvedGeneration,
        String approvedDesiredChecksum,
        ContextClockBounds clockBounds,
        List<UUID> entityIds,
        List<PlanBindingSpec> planBindings,
        List<AlternativeGroupSpec> alternativeGroups,
        boolean mutationMode
) {
    public ContextHandle {
        Objects.requireNonNull(contextUuid, "contextUuid required");
        Objects.requireNonNull(deploymentId, "deploymentId required");
        Objects.requireNonNull(tenantId, "tenantId required");
        if (contextRevision < 1) {
            throw new DomainException("ENG_CONTEXT_INVALID", "contextRevision must be >= 1");
        }
        if (!"ACTIVE".equals(headState)) {
            throw new DomainException("ENG_CONTEXT_REVOKED", "ContextHandle requires ACTIVE state, got: " + headState);
        }
        if (contextSha256 == null || !contextSha256.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_CONTEXT_INVALID", "contextSha256 invalid");
        }
        if (approvalId == null || approvalId.isBlank()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "approvalId invalid");
        }
        if (sensorId == null || sensorId.isBlank()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "sensorId invalid");
        }
        if (approvedGeneration < 0) {
            throw new DomainException("ENG_CONTEXT_INVALID", "approvedGeneration must be nonnegative");
        }
        if (approvedDesiredChecksum == null || !approvedDesiredChecksum.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_CONTEXT_INVALID", "approvedDesiredChecksum invalid");
        }
        Objects.requireNonNull(clockBounds, "clockBounds required");
        if (entityIds == null || entityIds.isEmpty() || entityIds.size() > LabApprovalContext.MAX_ENTITIES) {
            throw new DomainException("ENG_CONTEXT_INVALID", "entityIds must contain 1..10 entities");
        }
        if (planBindings == null || planBindings.isEmpty()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "planBindings must be non-empty");
        }
        entityIds = List.copyOf(entityIds);
        planBindings = List.copyOf(planBindings);
        alternativeGroups = alternativeGroups == null ? List.of() : List.copyOf(alternativeGroups);
    }

    /**
     * Clamps {@code candidateDeadline} against {@code clockBounds.effectiveValidUntil()} with zero grace.
     * Never extends a deadline, rejects {@code pgNow >= effectiveValidUntil} (exclusive upper bound),
     * and rejects {@code candidateDeadline <= pgNow}.
     */
    public Instant clampDeadline(Instant candidateDeadline, Instant pgNow) {
        if (candidateDeadline == null || pgNow == null) {
            throw new DomainException("ENG_CONTEXT_EXPIRED", "candidateDeadline and pgNow required");
        }
        Instant limit = clockBounds.effectiveValidUntil();
        if (!pgNow.isBefore(limit)) {
            throw new DomainException("ENG_CONTEXT_EXPIRED", "Engineering context expired at " + limit);
        }
        if (!candidateDeadline.isAfter(pgNow)) {
            throw new DomainException("ENG_CONTEXT_EXPIRED", "Candidate deadline is not after DB now");
        }
        return candidateDeadline.isBefore(limit) ? candidateDeadline : limit;
    }

    public PlanBindingSpec requirePlanBinding(String bindingId) {
        return planBindings.stream()
                .filter(b -> b.bindingId().equals(bindingId))
                .findFirst()
                .orElseThrow(() -> new DomainException("ENG_CONTEXT_PLAN_MISMATCH",
                        "Binding absent from active context: " + bindingId));
    }
}
