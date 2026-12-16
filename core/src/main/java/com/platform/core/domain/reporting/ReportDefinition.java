package com.platform.core.domain.reporting;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record ReportDefinition(
        UUID reportDefId,
        UUID tenantId,
        String name,
        String type,
        Map<String, Object> scope,
        Map<String, Object> periodSpec,
        String format,
        String brandingRef,
        int currentVersionNo,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
}
