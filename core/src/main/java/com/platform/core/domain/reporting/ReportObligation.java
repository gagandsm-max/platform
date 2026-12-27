package com.platform.core.domain.reporting;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReportObligation(
        UUID obligationId,
        UUID tenantId,
        UUID reportDefId,
        String rrule,
        String timezone,
        List<String> recipients,
        String delivery,
        String state,
        String ownerPrincipal,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
