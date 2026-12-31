package com.platform.core.domain.alert;

import java.util.UUID;

public record ThresholdRule(
        UUID ruleId,
        String title,
        String metricId,
        String operator,
        double limitValue,
        int consecutiveSamples,
        String severity,
        String unknownBehavior
) {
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
