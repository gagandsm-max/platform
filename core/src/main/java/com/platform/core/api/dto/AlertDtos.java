package com.platform.core.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AlertDtos {
    private AlertDtos() {
    }

    public record AlertResponse(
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
}
