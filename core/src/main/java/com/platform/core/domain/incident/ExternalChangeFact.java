package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Canonical external/platform change fact per Platform_19 §6.1 ({@code change_fact}).
 * Represents temporal change evidence (deployment, NCM config, cloud control plane, ITSM, maintenance,
 * policy); temporal proximity is supporting context only and never causal proof.
 */
// Preserve the historical serialized helper field, but reconstruct its value from result on read.
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(value = "failedOrRolledBack", allowGetters = true)
public record ExternalChangeFact(
        UUID changeId,
        UUID tenantId,
        String sourceType,
        String sourceInstanceId,
        Instant eventTime,
        Instant ingestTime,
        String actorOrServiceRef,
        Set<UUID> affectedEntityIds,
        Set<UUID> affectedServiceIds,
        String changeType,
        String revisionOrVersion,
        String result,
        String ticketOrReleaseRef,
        String provenance,
        String quality,
        String payloadRef,
        String correlationId
) {
    public static final Set<String> KNOWN_QUALITY = Set.of("GOOD", "PARTIAL", "LOW", "UNKNOWN");

    public ExternalChangeFact {
        affectedEntityIds = affectedEntityIds == null ? Set.of() : Set.copyOf(affectedEntityIds);
        affectedServiceIds = affectedServiceIds == null ? Set.of() : Set.copyOf(affectedServiceIds);
    }

    public boolean overlapsEntities(Set<UUID> candidateEntities) {
        if (candidateEntities == null || candidateEntities.isEmpty()) {
            return false;
        }
        return affectedEntityIds.stream().anyMatch(candidateEntities::contains);
    }

    public boolean isFailedOrRolledBack() {
        if (result == null) {
            return false;
        }
        return switch (result.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "FAILED", "ERROR", "ROLLED_BACK", "ABORTED" -> true;
            default -> false;
        };
    }

    public String normalizedEvidenceRef() {
        String prefix = sourceType == null || sourceType.isBlank() ? "EXTERNAL" : sourceType.trim();
        return "change:" + prefix + ":" + changeId;
    }

    public List<String> safeAuditFields() {
        return List.of(
                normalizedEvidenceRef(),
                "type=" + (changeType == null ? "UNKNOWN" : changeType),
                "result=" + (result == null ? "UNKNOWN" : result),
                "quality=" + (quality == null ? "UNKNOWN" : quality),
                "correlation=" + (correlationId == null ? "" : correlationId)
        );
    }
}
