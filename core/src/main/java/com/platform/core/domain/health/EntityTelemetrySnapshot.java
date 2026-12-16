package com.platform.core.domain.health;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Latest per-entity telemetry evidence summarized from canonical ClickHouse views.
 * {@code worstQuality} follows Platform quality vocabulary (0=UNKNOWN, 1=GOOD, 2=DEGRADED).
 * {@code counterMetrics} preserves exact decimal Counter64 values as strings to avoid IEEE-754 precision loss.
 */
public record EntityTelemetrySnapshot(
        UUID entityId,
        int sampleCount,
        Instant latestTimestamp,
        int worstQuality,
        String latestSensorId,
        String sourceProtocol,
        Map<String, Double> numericMetrics,
        Map<String, Integer> metricQualities,
        Map<String, String> counterMetrics,
        Map<String, Instant> metricTimestamps,
        Map<String, String> metricSensors
) {
    public EntityTelemetrySnapshot(
            UUID entityId,
            int sampleCount,
            Instant latestTimestamp,
            int worstQuality,
            String latestSensorId,
            String sourceProtocol,
            Map<String, Double> numericMetrics,
            Map<String, Integer> metricQualities
    ) {
        this(entityId, sampleCount, latestTimestamp, worstQuality, latestSensorId, sourceProtocol,
                numericMetrics, metricQualities, Map.of(), Map.of(), Map.of());
    }

    public EntityTelemetrySnapshot(
            UUID entityId,
            int sampleCount,
            Instant latestTimestamp,
            int worstQuality,
            String latestSensorId,
            String sourceProtocol,
            Map<String, Double> numericMetrics,
            Map<String, Integer> metricQualities,
            Map<String, String> counterMetrics
    ) {
        this(entityId, sampleCount, latestTimestamp, worstQuality, latestSensorId, sourceProtocol,
                numericMetrics, metricQualities, counterMetrics, Map.of(), Map.of());
    }

    public EntityTelemetrySnapshot {
        numericMetrics = numericMetrics == null ? Map.of() : Map.copyOf(numericMetrics);
        metricQualities = metricQualities == null ? Map.of() : Map.copyOf(metricQualities);
        counterMetrics = counterMetrics == null ? Map.of() : Map.copyOf(counterMetrics);
        metricTimestamps = metricTimestamps == null ? Map.of() : Map.copyOf(metricTimestamps);
        metricSensors = metricSensors == null ? Map.of() : Map.copyOf(metricSensors);
    }
}
