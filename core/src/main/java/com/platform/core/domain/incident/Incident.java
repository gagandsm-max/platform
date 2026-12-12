package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record Incident(
        UUID incidentId,
        UUID tenantId,
        String correlationKey,
        String title,
        String state,
        String priority,
        String ownerRef,
        Map<String, Object> rootScope,
        String rcaStatus,
        String itsmSyncState,
        Instant openedAt,
        Instant resolvedAt,
        Instant closedAt,
        UUID reopenOf,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
