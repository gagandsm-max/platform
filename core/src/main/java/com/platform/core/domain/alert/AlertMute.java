package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.UUID;

public record AlertMute(
        UUID muteId,
        UUID tenantId,
        String principalId,
        String teamRef,
        String targetType,
        String targetRef,
        Instant mutedUntil,
        String reason,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
