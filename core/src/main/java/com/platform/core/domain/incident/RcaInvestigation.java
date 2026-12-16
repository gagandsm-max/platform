package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.UUID;

public record RcaInvestigation(
        UUID rcaId,
        UUID tenantId,
        UUID incidentId,
        String state,
        Integer currentRevisionNo,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
