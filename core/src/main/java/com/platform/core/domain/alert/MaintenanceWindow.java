package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record MaintenanceWindow(
        UUID windowId,
        UUID tenantId,
        Map<String, Object> scope,
        String timezone,
        String recurrence,
        Instant startsAt,
        Instant endsAt,
        String effect,
        String state,
        String reason,
        String ticketRef,
        Instant endedEarlyAt,
        long version,
        Instant createdAt,
        Instant updatedAt,
        String createdBy
) {
}
