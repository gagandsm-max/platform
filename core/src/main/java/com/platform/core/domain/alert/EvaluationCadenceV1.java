package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonProperty;

public record EvaluationCadenceV1(
        String mode,
        @JsonProperty("interval_seconds") Integer intervalSeconds,
        @JsonProperty("max_staleness_seconds") Integer maxStalenessSeconds
) {
}
