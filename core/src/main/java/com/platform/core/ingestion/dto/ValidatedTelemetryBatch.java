package com.platform.core.ingestion.dto;

import java.util.List;

/**
 * Typed extraction result preserving numeric/counter telemetry observations
 * alongside canonical flow records extracted from a validated batch.
 */
public record ValidatedTelemetryBatch(
        TelemetryObservationBatch metrics,
        List<CanonicalFlowRecord> flows
) {
    public ValidatedTelemetryBatch {
        flows = flows == null ? List.of() : List.copyOf(flows);
    }

    public boolean isEmpty() {
        return (metrics == null || metrics.isEmpty()) && flows.isEmpty();
    }
}
