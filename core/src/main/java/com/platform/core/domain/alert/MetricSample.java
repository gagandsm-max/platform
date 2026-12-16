package com.platform.core.domain.alert;

import java.time.Instant;

/**
 * Authoritative sample evaluated by the threshold engine (preserving exact Counter64 text).
 */
public record MetricSample(
        String metricId,
        Double numericValue,
        String counterValue,
        int quality,
        Instant observedAt,
        String unit
) {
}
