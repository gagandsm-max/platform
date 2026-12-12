package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record SuppressionRule(
        UUID ruleId,
        UUID tenantId,
        String name,
        String type,
        Map<String, Object> scope,
        Map<String, Object> definition,
        boolean enabled,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
