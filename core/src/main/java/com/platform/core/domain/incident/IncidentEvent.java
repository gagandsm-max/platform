package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record IncidentEvent(
        UUID eventId,
        UUID tenantId,
        UUID incidentId,
        long seq,
        String type,
        String actor,
        String reason,
        Map<String, Object> detail,
        Instant occurredAt
) {
}
