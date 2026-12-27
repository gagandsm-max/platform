package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record AlertCurrent(
        UUID alertId,
        UUID tenantId,
        String alertKey,
        UUID entityId,
        UUID policyId,
        int policyVersionNo,
        String semanticState,
        String severity,
        String confidence,
        String lifecycleState,
        String assigneeRef,
        String ackedBy,
        Instant ackedAt,
        List<String> overlayFlags,
        int occurrenceCount,
        Instant firstFiredAt,
        Instant lastEvaluatedAt,
        String evidenceRef,
        UUID incidentId
) {
}
