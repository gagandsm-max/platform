package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Evaluation cadence. {@code recoveryStabilityCount} (POC WP-F1, Founder decision 12 Dec 2026) is an optional
 * count of consecutive qualified clear observations required before an open alert may auto-resolve
 * (Platform_02 s20, REQ-ALT-010). Absent or 1 keeps the previous single-clear behaviour. Omitted from JSON when absent.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EvaluationCadenceV1(
        String mode,
        @JsonProperty("interval_seconds") Integer intervalSeconds,
        @JsonProperty("max_staleness_seconds") Integer maxStalenessSeconds,
        @JsonProperty("recovery_stability_count") Integer recoveryStabilityCount
) {
    public static final int MAX_RECOVERY_STABILITY_COUNT = 100;

    public EvaluationCadenceV1(String mode, Integer intervalSeconds, Integer maxStalenessSeconds) {
        this(mode, intervalSeconds, maxStalenessSeconds, null);
    }

    /** Effective stability count: absent, null or non-positive means 1 (single qualified clear). */
    public int effectiveRecoveryStabilityCount() {
        return recoveryStabilityCount == null || recoveryStabilityCount < 1 ? 1 : recoveryStabilityCount;
    }
}
