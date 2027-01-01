package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.UUID;

public record ThresholdRule(
        UUID ruleId,
        UUID tenantId,
        String title,
        String metricId,
        String operator,
        double limitValue,
        int consecutiveSamples,
        String severity,
        String unknownBehavior,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt
) {
    /** Shared-default constructor retained for compatibility with V025 evaluation tests. */
    public ThresholdRule(
            UUID ruleId,
            String title,
            String metricId,
            String operator,
            double limitValue,
            int consecutiveSamples,
            String severity,
            String unknownBehavior
    ) {
        this(ruleId, null, title, metricId, operator, limitValue, consecutiveSamples, severity, unknownBehavior,
                true, null, null);
    }

    public boolean sharedDefault() {
        return tenantId == null;
    }

    public boolean breaches(double value) {
        return switch (operator) {
            case "GT" -> value > limitValue;
            case "GE" -> value >= limitValue;
            case "LT" -> value < limitValue;
            case "LE" -> value <= limitValue;
            case "EQ" -> value == limitValue;
            case "NE" -> value != limitValue;
            default -> false;
        };
    }
}
