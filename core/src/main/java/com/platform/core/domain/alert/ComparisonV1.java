package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ComparisonV1(
        String operator,
        Double threshold,
        @JsonProperty("threshold_high") Double thresholdHigh,
        @JsonProperty("lower_inclusive") Boolean lowerInclusive,
        @JsonProperty("upper_inclusive") Boolean upperInclusive,
        String unit
) {
    public static ComparisonV1 simple(String operator, double threshold, String unit) {
        return new ComparisonV1(operator, threshold, null, null, null, unit);
    }

    public static ComparisonV1 range(
            String operator,
            double low,
            double high,
            boolean lowerInclusive,
            boolean upperInclusive,
            String unit
    ) {
        return new ComparisonV1(operator, low, high, lowerInclusive, upperInclusive, unit);
    }
}
