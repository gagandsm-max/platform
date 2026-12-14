package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.UUID;

/**
 * Authoritative sample evaluated by the threshold engine (preserving exact Counter64 text
 * and optional source/vantage/scope provenance for corroborated availability qualification).
 */
public record MetricSample(
        String metricId,
        Double numericValue,
        String counterValue,
        int quality,
        Instant observedAt,
        String unit,
        String sourceId,
        String vantageId,
        String failureDomain,
        UUID tenantId,
        UUID entityId,
        String assignmentState
) {
    public MetricSample(
            String metricId,
            Double numericValue,
            String counterValue,
            int quality,
            Instant observedAt,
            String unit
    ) {
        this(metricId, numericValue, counterValue, quality, observedAt, unit,
                null, null, null, null, null, null);
    }

    public MetricSample withProvenance(
            String sourceId,
            String vantageId,
            String failureDomain,
            UUID tenantId,
            UUID entityId,
            String assignmentState
    ) {
        return new MetricSample(
                metricId, numericValue, counterValue, quality, observedAt, unit,
                sourceId, vantageId, failureDomain, tenantId, entityId, assignmentState
        );
    }
}
