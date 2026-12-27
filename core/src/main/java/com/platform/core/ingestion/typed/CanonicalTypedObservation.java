package com.platform.core.ingestion.typed;

import java.time.Instant;
import java.util.Objects;

/** Lossless protocol evidence. payloadJson is never projected into a numeric metric. */
public record CanonicalTypedObservation(
        String observationKind, int schemaVersion, String tenantId, String sensorId,
        String entityId, String sequenceId, Instant timestamp, String recordType,
        String sourceProtocol, String quality, String status, String payloadJson) {
    public static final String KIND = "TYPED_EVIDENCE";
    public CanonicalTypedObservation {
        if (!KIND.equals(observationKind) || schemaVersion != 1) throw new IllegalArgumentException("Unsupported typed evidence version");
        for (String value : new String[]{tenantId,sensorId,entityId,sequenceId,recordType,sourceProtocol,quality,status,payloadJson})
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Typed evidence identity and payload are required");
        Objects.requireNonNull(timestamp, "timestamp");
    }
    public String topic() {
        return switch (recordType) {
            case "icmp_observation_v1" -> "telemetry.event.v1";
            case "NETFLOW_V5_PACKET", "NETFLOW_V9_PACKET", "IPFIX_PACKET", "SFLOW_V5_PACKET" -> "telemetry.flow.v1";
            case "SYSLOG_EVENT" -> "telemetry.log.v1";
            default -> throw new IllegalArgumentException("Unsupported typed record");
        };
    }
}
