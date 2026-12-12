package com.platform.core.domain.reporting;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record ReportRun(
        UUID runId,
        UUID tenantId,
        UUID reportDefId,
        int definitionVersionNo,
        UUID obligationId,
        Instant plannedAt,
        String requestedBy,
        String state,
        Map<String, Object> quality,
        String failureCode,
        Instant leaseExpiresAt,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
