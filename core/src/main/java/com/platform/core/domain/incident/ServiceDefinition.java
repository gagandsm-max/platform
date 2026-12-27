package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.UUID;

public record ServiceDefinition(
        UUID serviceId,
        UUID tenantId,
        String name,
        String criticality,
        int minHealthyMembers,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
