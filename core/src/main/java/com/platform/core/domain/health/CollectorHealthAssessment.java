package com.platform.core.domain.health;

import java.time.Instant;

/**
 * Assessed collector (Sensor or Agent) health for a monitored entity, evaluated prior to
 * asserting target failure per Platform_22 §5.
 */
public record CollectorHealthAssessment(
        String status,
        String reason,
        String collectorId,
        Instant lastTelemetryAt
) {
    public static final String HEALTHY = "HEALTHY";
    public static final String DEGRADED = "DEGRADED";
    public static final String OFFLINE = "OFFLINE";
    public static final String UNKNOWN = "UNKNOWN";

    public static CollectorHealthAssessment unknown(String reason) {
        return new CollectorHealthAssessment(UNKNOWN, reason, null, null);
    }
}
