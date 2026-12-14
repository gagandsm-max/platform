package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record AlertPolicy(
        UUID policyId,
        UUID tenantId,
        String name,
        String evidenceClass,
        Map<String, Object> scope,
        String lifecycleState,
        Integer currentVersionNo,
        long version,
        Instant createdAt,
        Instant updatedAt,
        String createdBy
) {
}
