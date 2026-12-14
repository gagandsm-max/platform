package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record AlertLifecycleEvent(
        UUID eventId,
        UUID tenantId,
        UUID alertId,
        long seq,
        String fromState,
        String toState,
        String actorType,
        String actorId,
        String reason,
        Map<String, Object> detail,
        Instant occurredAt
) {
}
