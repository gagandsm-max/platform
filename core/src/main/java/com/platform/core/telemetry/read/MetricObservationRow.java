package com.platform.core.telemetry.read;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * One canonical observation row from {@code platform.metric_numeric} or
 * {@code platform.metric_counter}. Counter64 values are decimal strings only.
 * Approved DEF-LNX-016 dimension labels are returned when present; label-scoped
 * query selectors remain CORE-X-024 HOLD.
 * Producer unit when present; null for historical/unknown. Never invent.
 */
public record MetricObservationRow(
        Instant timestamp,
        Double numericValue,
        String counterValue,
        int quality,
        long flags,
        String sensorId,
        String sequenceId,
        String sourceProtocol,
        Map<String, String> labels,
        String unit
) {
    public MetricObservationRow {
        if (labels == null || labels.isEmpty()) {
            labels = Map.of();
        } else {
            labels = Collections.unmodifiableMap(new TreeMap<>(labels));
        }
    }

    /** Backward-compatible constructor when labels/unit are absent. */
    public MetricObservationRow(
            Instant timestamp,
            Double numericValue,
            String counterValue,
            int quality,
            long flags,
            String sensorId,
            String sequenceId,
            String sourceProtocol
    ) {
        this(timestamp, numericValue, counterValue, quality, flags, sensorId, sequenceId, sourceProtocol, Map.of(), null);
    }

    /** Labels without unit. */
    public MetricObservationRow(
            Instant timestamp,
            Double numericValue,
            String counterValue,
            int quality,
            long flags,
            String sensorId,
            String sequenceId,
            String sourceProtocol,
            Map<String, String> labels
    ) {
        this(timestamp, numericValue, counterValue, quality, flags, sensorId, sequenceId, sourceProtocol, labels, null);
    }
}
