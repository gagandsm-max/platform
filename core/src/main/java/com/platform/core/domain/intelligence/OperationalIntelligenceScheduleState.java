package com.platform.core.domain.intelligence;

import java.time.Instant;
import java.util.UUID;

public record OperationalIntelligenceScheduleState(
        UUID tenantId,
        Instant lastRunAt,
        Instant lastTelemetryAt,
        String lastStatus,
        String lastErrorCode,
        int policiesEvaluated,
        int alertsTouched,
        int incidentsTouched,
        int rcaEvaluated,
        int reportsExecuted,
        String leaseOwner,
        Instant leaseExpiresAt,
        long version,
        Instant updatedAt
) {
    public static OperationalIntelligenceScheduleState idle(UUID tenantId) {
        return new OperationalIntelligenceScheduleState(
                tenantId, null, null, "IDLE", null, 0, 0, 0, 0, 0, null, null, 0L, null);
    }
}
