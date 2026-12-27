package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record EvidenceRefRecord(
        UUID evidenceId,
        UUID tenantId,
        String kind,
        String sourceSystem,
        String sourceRef,
        UUID entityId,
        Instant observedFrom,
        Instant observedTo,
        String quality,
        byte[] contentHash,
        String retentionClass,
        Map<String, Object> summary,
        Instant createdAt
) {
}
