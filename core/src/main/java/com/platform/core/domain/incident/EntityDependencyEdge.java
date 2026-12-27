package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.UUID;

public record EntityDependencyEdge(
        UUID edgeId,
        UUID tenantId,
        UUID srcEntityId,
        UUID dstEntityId,
        String relationship,
        String provenance,
        String confidence,
        Instant observedAt,
        int freshnessTtlSeconds,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
    public boolean isFreshAt(Instant asOf) {
        return active
                && observedAt != null
                && !observedAt.isAfter(asOf)
                && !observedAt.plusSeconds(freshnessTtlSeconds).isBefore(asOf);
    }
}
