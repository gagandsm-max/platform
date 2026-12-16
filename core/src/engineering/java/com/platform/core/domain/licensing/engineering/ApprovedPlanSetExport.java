package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Concrete immutable approved plan-set export from {@code POC_APPROVED_PLAN_SET_V1}.
 * Sourced exclusively from locked approved context/profile/C4/endpoint/credential tables,
 * never copied unchecked from mutable {@code sensor_recurring_assignment}.
 */
public record ApprovedPlanSetExport(
        String schema,
        String approvalId,
        UUID deploymentId,
        long contextRevision,
        String contextSha256,
        Instant effectiveValidUntil,
        UUID tenantId,
        String sensorId,
        long approvedGeneration,
        String approvedDesiredChecksum,
        List<ExportedBinding> bindings,
        List<ExportedAlternativeGroup> exclusiveAlternatives,
        List<ExportedAlternativeGroup> coexistingAlternatives
) {
    public static final String SCHEMA = "POC_APPROVED_PLAN_SET_V1";

    public ApprovedPlanSetExport {
        if (!SCHEMA.equals(schema)) {
            throw new DomainException("ENG_EXPORT_INVALID", "schema must equal " + SCHEMA);
        }
        if (approvalId == null || approvalId.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "approvalId required");
        }
        Objects.requireNonNull(deploymentId, "deploymentId required");
        if (contextRevision < 1) {
            throw new DomainException("ENG_EXPORT_INVALID", "contextRevision must be positive int64");
        }
        if (contextSha256 == null || !contextSha256.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_EXPORT_INVALID", "contextSha256 invalid");
        }
        effectiveValidUntil = Objects.requireNonNull(effectiveValidUntil, "effectiveValidUntil required")
                .truncatedTo(ChronoUnit.MICROS);
        Objects.requireNonNull(tenantId, "tenantId required");
        if (sensorId == null || sensorId.isBlank() || sensorId.length() > 128) {
            throw new DomainException("ENG_EXPORT_INVALID", "sensorId invalid");
        }
        if (approvedGeneration < 0) {
            throw new DomainException("ENG_EXPORT_INVALID", "approvedGeneration must be nonnegative int64");
        }
        if (approvedDesiredChecksum == null || !approvedDesiredChecksum.matches("^[0-9a-f]{64}$")) {
            throw new DomainException("ENG_EXPORT_INVALID", "approvedDesiredChecksum invalid");
        }
        if (bindings == null || bindings.isEmpty()) {
            throw new DomainException("ENG_EXPORT_INVALID", "bindings must be non-empty");
        }

        // Enforce sorted unique (bindingId, monitorDefinitionId) and group membership parity.
        String prevBindingKey = null;
        Set<String> seenBindingIds = new HashSet<>();
        Map<String, Set<String>> declaredEx = new TreeMap<>();
        Map<String, Set<String>> declaredCo = new TreeMap<>();
        for (ExportedBinding b : bindings) {
            if (!seenBindingIds.add(b.bindingId())) {
                throw new DomainException("ENG_EXPORT_INVALID", "Duplicate binding_id: " + b.bindingId());
            }
            String sortKey = b.bindingId() + "\u0000" + b.assignmentKey().monitorDefinitionId();
            if (prevBindingKey != null && sortKey.compareTo(prevBindingKey) <= 0) {
                throw new DomainException("ENG_EXPORT_INVALID", "bindings must be sorted unique by (binding_id, monitor_definition_id)");
            }
            prevBindingKey = sortKey;
            if (!"NONE".equals(b.exclusivityGroup())) {
                declaredEx.computeIfAbsent(b.exclusivityGroup(), k -> new TreeSet<>()).add(b.bindingId());
            }
            if (!"NONE".equals(b.coexistenceGroup())) {
                declaredCo.computeIfAbsent(b.coexistenceGroup(), k -> new TreeSet<>()).add(b.bindingId());
            }
        }

        exclusiveAlternatives = exclusiveAlternatives == null ? List.of() : List.copyOf(exclusiveAlternatives);
        coexistingAlternatives = coexistingAlternatives == null ? List.of() : List.copyOf(coexistingAlternatives);
        validateGroups(exclusiveAlternatives, declaredEx, true);
        validateGroups(coexistingAlternatives, declaredCo, false);
        bindings = List.copyOf(bindings);
    }

    private static void validateGroups(
            List<ExportedAlternativeGroup> groups,
            Map<String, Set<String>> declared,
            boolean exclusive
    ) {
        Map<String, ExportedAlternativeGroup> byGroup = new HashMap<>();
        String prev = null;
        for (ExportedAlternativeGroup g : groups) {
            if (prev != null && g.groupId().compareTo(prev) <= 0) {
                throw new DomainException("ENG_EXPORT_INVALID", "Alternative groups must be sorted unique by group_id");
            }
            prev = g.groupId();
            if (exclusive && g.bindingIds().size() < 2) {
                throw new DomainException("ENG_EXPORT_INVALID", "Exclusive group requires >= 2 bindings: " + g.groupId());
            }
            byGroup.put(g.groupId(), g);
            Set<String> expected = declared.get(g.groupId());
            if (expected == null || !expected.equals(Set.copyOf(g.bindingIds()))) {
                throw new DomainException("ENG_EXPORT_INVALID", "Group members mismatch bindings for group " + g.groupId());
            }
        }
        if (!byGroup.keySet().equals(declared.keySet())) {
            throw new DomainException("ENG_EXPORT_INVALID", "Alternative groups must cover every declared non-NONE group");
        }
    }

    public byte[] canonicalBytes() {
        return ApprovedPlanSetCanonicalCodec.toCanonicalUtf8Bytes(this);
    }

    public String canonicalSha256() {
        return ApprovedPlanSetCanonicalCodec.sha256Hex(canonicalBytes());
    }
}
