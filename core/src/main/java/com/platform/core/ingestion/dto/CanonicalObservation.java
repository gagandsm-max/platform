package com.platform.core.ingestion.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical observation record matching ClickHouse metric_numeric schema
 * and Kafka telemetry.numeric.v1 contract.
 * Additive optional Agent provenance fields are Kafka-JSON only (NON_NULL).
 * Approved multi-instance dimension labels are persisted (DEF-LNX-016).
 * Multi-key labels are stored as an unmodifiable TreeMap so canonical digests
 * are independent of insertion order and JVM Map.copyOf salt.
 * Authoritative producer unit when present; null for historical/unknown. Never invent.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CanonicalObservation(
        String tenantId,
        String entityId,
        String metricId,
        String sensorId,
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        Instant timestamp,
        double value,
        int quality,
        int flags,
        String sequenceId,
        String sourceProtocol,
        String sourceType,
        String agentId,
        Long assignmentGeneration,
        String agentObservationId,
        Long agentSourceSequence,
        String agentSourceRecordId,
        String correlationId,
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        Instant ingestTime,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, String> labels,
        String unit
) {
    public CanonicalObservation {
        if (labels == null || labels.isEmpty()) {
            labels = Map.of();
        } else {
            labels = Collections.unmodifiableMap(new TreeMap<>(labels));
        }
    }

    /** Backward-compatible constructor for Sensor telemetry path (no Agent provenance). */
    public CanonicalObservation(
            String tenantId,
            String entityId,
            String metricId,
            String sensorId,
            Instant timestamp,
            double value,
            int quality,
            int flags,
            String sequenceId,
            String sourceProtocol
    ) {
        this(tenantId, entityId, metricId, sensorId, timestamp, value, quality, flags,
                sequenceId, sourceProtocol, null, null, null, null, null, null, null, null, Map.of(), null);
    }

    /** Sensor/Agent path with explicit approved labels and no Agent Kafka provenance. */
    public CanonicalObservation(
            String tenantId,
            String entityId,
            String metricId,
            String sensorId,
            Instant timestamp,
            double value,
            int quality,
            int flags,
            String sequenceId,
            String sourceProtocol,
            Map<String, String> labels
    ) {
        this(tenantId, entityId, metricId, sensorId, timestamp, value, quality, flags,
                sequenceId, sourceProtocol, null, null, null, null, null, null, null, null, labels, null);
    }

    /** Sensor path with optional unit (additive A1) and no labels. */
    public CanonicalObservation(
            String tenantId,
            String entityId,
            String metricId,
            String sensorId,
            Instant timestamp,
            double value,
            int quality,
            int flags,
            String sequenceId,
            String sourceProtocol,
            String unit
    ) {
        this(tenantId, entityId, metricId, sensorId, timestamp, value, quality, flags,
                sequenceId, sourceProtocol, null, null, null, null, null, null, null, null, Map.of(), unit);
    }

    /** Labels + unit without Agent Kafka provenance. */
    public CanonicalObservation(
            String tenantId,
            String entityId,
            String metricId,
            String sensorId,
            Instant timestamp,
            double value,
            int quality,
            int flags,
            String sequenceId,
            String sourceProtocol,
            Map<String, String> labels,
            String unit
    ) {
        this(tenantId, entityId, metricId, sensorId, timestamp, value, quality, flags,
                sequenceId, sourceProtocol, null, null, null, null, null, null, null, null, labels, unit);
    }
}
