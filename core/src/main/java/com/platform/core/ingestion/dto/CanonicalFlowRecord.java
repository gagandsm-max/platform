package com.platform.core.ingestion.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Objects;

/**
 * Canonical flow record matching Kafka telemetry.flow.v1 and ClickHouse flow_record_raw.
 * Keeps observed counters strictly separate from sampling-extrapolated estimated counters.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CanonicalFlowRecord(
        String tenantId,
        String exporterId,
        long observationDomain,
        String ingressContextId,
        String sensorId,
        String sequenceId,
        String protocol,
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        Instant eventTime,
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        Instant ingestTime,
        String srcIp,
        String dstIp,
        int srcPort,
        int dstPort,
        int proto,
        long inIf,
        long outIf,
        long observedBytes,
        long observedPackets,
        long flowCount,
        int tcpFlags,
        String samplingState,
        long samplingRate,
        String samplingCohortId,
        String direction,
        Long estimatedBytes,
        Long estimatedPackets,
        int templateId,
        int quality
) {
    public static final String KIND = "FLOW_RECORD";
    public static final String SAMPLING_UNSAMPLED = "UNSAMPLED";
    public static final String SAMPLING_KNOWN = "SAMPLED_KNOWN";
    public static final String SAMPLING_UNKNOWN = "SAMPLED_UNKNOWN";
    public static final String DIRECTION_UNKNOWN = "UNKNOWN";
    public static final String DIRECTION_INGRESS = "INGRESS";
    public static final String DIRECTION_EGRESS = "EGRESS";

    public CanonicalFlowRecord {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (exporterId == null || exporterId.isBlank()) {
            throw new IllegalArgumentException("exporterId must not be blank");
        }
        if (sensorId == null || sensorId.isBlank()) {
            throw new IllegalArgumentException("sensorId must not be blank");
        }
        if (sequenceId == null || sequenceId.isBlank()) {
            throw new IllegalArgumentException("sequenceId must not be blank");
        }
        if (protocol == null || protocol.isBlank()) {
            throw new IllegalArgumentException("protocol must not be blank");
        }
        Objects.requireNonNull(eventTime, "eventTime must not be null");
        Objects.requireNonNull(ingestTime, "ingestTime must not be null");
        if (srcIp == null || srcIp.isBlank() || dstIp == null || dstIp.isBlank()) {
            throw new IllegalArgumentException("srcIp and dstIp must not be blank");
        }
        if (observedBytes < 0 || observedPackets < 0) {
            throw new IllegalArgumentException("observed counters must be non-negative");
        }
        if (flowCount <= 0) {
            flowCount = 1L;
        }
        if (ingressContextId == null || ingressContextId.isBlank()) {
            ingressContextId = "default";
        }
        if (samplingState == null || samplingState.isBlank()) {
            samplingState = SAMPLING_UNKNOWN;
        }
        if (samplingCohortId == null) {
            samplingCohortId = "";
        }
        if (direction == null || direction.isBlank()) {
            direction = DIRECTION_UNKNOWN;
        }
        if (!SAMPLING_KNOWN.equals(samplingState)) {
            estimatedBytes = null;
            estimatedPackets = null;
        }
    }
}
