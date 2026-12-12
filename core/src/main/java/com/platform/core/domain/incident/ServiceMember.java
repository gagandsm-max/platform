package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.UUID;

public record ServiceMember(
        UUID serviceId,
        UUID tenantId,
        UUID entityId,
        String role,
        int weight,
        Instant createdAt
) {
}
