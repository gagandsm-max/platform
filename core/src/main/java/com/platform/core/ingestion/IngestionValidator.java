package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.dto.ValidatedTelemetryBatch;
import com.platform.core.ingestion.icmp.IcmpDecodeException;
import com.platform.core.ingestion.icmp.IcmpEvidence;
import com.platform.core.ingestion.icmp.IcmpObservationDecoder;
import com.platform.core.ingestion.icmp.IcmpObservationV1;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Component
public class IngestionValidator {
    private static final Logger log = LoggerFactory.getLogger(IngestionValidator.class);

    public static final int MAX_BATCH_BYTES = 2 * 1024 * 1024;
    public static final int MAX_RECORDS = 1000;
    public static final int MAX_RECORD_BYTES = 512 * 1024;

    private static final IcmpObservationDecoder ICMP_DECODER = new IcmpObservationDecoder();

    // Maximum safe integer representable without precision loss in IEEE 754 64-bit float (2^53 - 1)
    private static final String CPU_UTILIZATION = "system.cpu.utilization";
    private static final String MEMORY_UTILIZATION = "system.memory.utilization";

    private final ObjectMapper objectMapper;
    private final SensorAuthorityResolver authorityResolver;
    private final IngestionMetrics metrics;

    public IngestionValidator(ObjectMapper objectMapper, SensorAuthorityResolver authorityResolver) {
        this(objectMapper, authorityResolver, new IngestionMetrics());
    }

    @Autowired
    public IngestionValidator(
            ObjectMapper objectMapper,
            SensorAuthorityResolver authorityResolver,
            IngestionMetrics metrics
    ) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.authorityResolver = authorityResolver;
        this.metrics = metrics != null ? metrics : new IngestionMetrics();
    }

    public SensorScope resolveAuthority(X509Certificate clientCert) {
        if (authorityResolver == null) {
            metrics.recordBatchRejected("ERR_SENSOR_AUTHORITY_UNAVAILABLE");
            throw new IngestionException(
                    HttpStatus.FORBIDDEN,
                    "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                    "No Sensor authority resolver is configured; failing closed"
            );
        }
        return authorityResolver.resolve(clientCert);
    }

    public TelemetryObservationBatch validateAndExtract(
            byte[] rawBody,
            TelemetryBatchRequest batch,
            SensorScope scope
    ) {
        if (scope == null) {
            metrics.recordBatchRejected("ERR_SENSOR_AUTHORITY_UNAVAILABLE");
            throw new IngestionException(
                    HttpStatus.FORBIDDEN,
                    "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                    "Authoritative Sensor Scope is required; telemetry ingestion is fail-closed"
            );
        }

        try {
            validateBatchBounds(batch, rawBody, scope);
            TelemetryObservationBatch observations = extractCanonicalObservations(batch, scope);
            if (observations.isEmpty()) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_NO_CANONICAL_OBSERVATIONS",
                        "Batch contains zero supported canonical numeric observations"
                );
            }
            return observations;
        } catch (IngestionException e) {
            metrics.recordBatchRejected(e.getCode());
            throw e;
        }
    }

    /**
     * Validates the signed Sensor batch and extracts both numeric/counter telemetry
     * and typed ClassFlow records when enabled by the Sensor ingestion service.
     */
    public ValidatedTelemetryBatch validateAndExtractTyped(
            byte[] rawBody,
            TelemetryBatchRequest batch,
            SensorScope scope
    ) {
        if (scope == null) {
            metrics.recordBatchRejected("ERR_SENSOR_AUTHORITY_UNAVAILABLE");
            throw new IngestionException(
                    HttpStatus.FORBIDDEN,
                    "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                    "Authoritative Sensor Scope is required; telemetry ingestion is fail-closed"
            );
        }

        try {
            validateBatchBounds(batch, rawBody, scope);
            ValidatedTelemetryBatch observations = extractTypedObservations(batch, scope, FlowMode.FAIL_CLOSED);
            if (observations.isEmpty()) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_NO_CANONICAL_OBSERVATIONS",
                        "Batch contains zero supported canonical telemetry observations"
                );
            }
            return observations;
        } catch (IngestionException e) {
            metrics.recordBatchRejected(e.getCode());
            throw e;
        }
    }

    /**
     * Sensor upload path. Metric and counter records stay fail-closed. A rejected
     * flow record is dropped so it cannot stall later metric uploads from the same
     * Sensor. Accepted flow identity comes from the authenticated Sensor scope.
     */
    public ValidatedTelemetryBatch validateAndExtractSensorBatch(
            byte[] rawBody,
            TelemetryBatchRequest batch,
            SensorScope scope
    ) {
        if (scope == null) {
            metrics.recordBatchRejected("ERR_SENSOR_AUTHORITY_UNAVAILABLE");
            throw new IngestionException(
                    HttpStatus.FORBIDDEN,
                    "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                    "Authoritative Sensor Scope is required; telemetry ingestion is fail-closed"
            );
        }

        try {
            validateBatchBounds(batch, rawBody, scope, true);
            ValidatedTelemetryBatch observations = extractTypedObservations(batch, scope, FlowMode.DROP_REJECTED);
            if (observations.isEmpty() && !containsFlowRecord(batch)) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_NO_CANONICAL_OBSERVATIONS",
                        "Batch contains zero supported canonical telemetry observations"
                );
            }
            return observations;
        } catch (IngestionException e) {
            metrics.recordBatchRejected(e.getCode());
            throw e;
        }
    }

    private static boolean containsFlowRecord(TelemetryBatchRequest batch) {
        for (JsonNode recordNode : batch.records()) {
            if (isFlowRecord(recordNode)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFlowRecord(JsonNode recordNode) {
        String recordClass = recordNode.path("class").asText("").trim().toUpperCase();
        String recordType = recordNode.path("type").asText("").trim().toUpperCase();
        return "FLOW".equals(recordClass)
                || "FLOW".equals(recordType)
                || "NETFLOW_V5_PACKET".equals(recordType)
                || "NETFLOW_V9_PACKET".equals(recordType)
                || "IPFIX_PACKET".equals(recordType)
                || "SFLOW_V5_PACKET".equals(recordType)
                || "FLOW_QUARANTINE_UNBOUND".equals(recordType)
                || "FLOW_QUARANTINE_AMBIGUOUS".equals(recordType);
    }

    private enum FlowMode {
        NONE,
        FAIL_CLOSED,
        DROP_REJECTED
    }

    public void validateBatchBounds(TelemetryBatchRequest batch, byte[] rawBody, SensorScope scope) {
        validateBatchBounds(batch, rawBody, scope, false);
    }

    private void validateBatchBounds(
            TelemetryBatchRequest batch,
            byte[] rawBody,
            SensorScope scope,
            boolean allowOversizedFlowDrop
    ) {
        if (rawBody != null && rawBody.length > MAX_BATCH_BYTES) {
            throw new IngestionException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "ERR_BATCH_TOO_LARGE",
                    "Batch payload size exceeds maximum limit of " + MAX_BATCH_BYTES + " bytes"
            );
        }

        if (batch == null) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_EMPTY_BODY", "Request body is empty");
        }

        if (batch.schemaVersion() != 1) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_UNSUPPORTED_SCHEMA_VERSION",
                    "Unsupported schema version: " + batch.schemaVersion() + ", expected 1"
            );
        }

        if (batch.sensorId() == null || batch.sensorId().isBlank()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_SENSOR_ID_REQUIRED", "Sensor ID is required");
        }

        // Sensor identity verification against authoritative scope
        String claimedSensorId = batch.sensorId().trim();
        if (!claimedSensorId.equals(scope.sensorId().trim())) {
            throw new IngestionException(
                    HttpStatus.FORBIDDEN,
                    "ERR_AUTH_IDENTITY_MISMATCH",
                    "Sensor ID '" + claimedSensorId + "' does not match authoritative scope sensorId '" + scope.sensorId() + "'"
            );
        }

        if (batch.bootEpoch() == null || batch.bootEpoch().isBlank()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_BOOT_EPOCH_REQUIRED", "bootEpoch is required");
        }

        if (batch.batchId() == null || batch.batchId().isBlank()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_BATCH_ID_REQUIRED", "batchId is required");
        }

        if (batch.firstSequence() <= 0) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_BATCH_BOUNDS_INVALID", "firstSequence must be positive");
        }

        if (!TransportSequenceLimits.isValidWireSequence(batch.firstSequence())
                || !TransportSequenceLimits.isValidWireSequence(batch.lastSequence())) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_SEQUENCE_OUT_OF_BOUNDS",
                    "Batch sequences must be within 1..9007199254740991"
            );
        }

        if (batch.lastSequence() < batch.firstSequence()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_BATCH_BOUNDS_INVALID", "lastSequence cannot be less than firstSequence");
        }

        if (batch.records() == null || batch.records().isEmpty()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_EMPTY_RECORDS", "Batch contains no records");
        }

        if (batch.records().size() > MAX_RECORDS) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_RECORDS_LIMIT_EXCEEDED",
                    "Record count exceeds maximum of " + MAX_RECORDS
            );
        }

        long expectedCount = batch.lastSequence() - batch.firstSequence() + 1;
        if (batch.records().size() != expectedCount) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_SEQUENCE_DISCONTINUITY",
                    "Batch record count (" + batch.records().size() + ") does not match sequence range ["
                            + batch.firstSequence() + ".." + batch.lastSequence() + "] (expected " + expectedCount + ")"
            );
        }

        Set<Long> seenSequences = new HashSet<>();
        for (JsonNode recordNode : batch.records()) {
            if (!recordNode.hasNonNull("sequence") || !recordNode.path("sequence").isIntegralNumber()) {
                throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_INVALID_SEQUENCE", "Record missing valid integer sequence");
            }
            long seq = recordNode.path("sequence").asLong();
            if (seq < batch.firstSequence() || seq > batch.lastSequence()) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_SEQUENCE_OUT_OF_BOUNDS",
                        "Record sequence " + seq + " is outside batch bounds [" + batch.firstSequence() + ".." + batch.lastSequence() + "]"
                );
            }
            if (!seenSequences.add(seq)) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_DUPLICATE_SEQUENCE",
                        "Duplicate sequence " + seq + " detected in batch"
                );
            }

            try {
                byte[] recordBytes = objectMapper.writeValueAsBytes(recordNode);
                if (recordBytes.length > MAX_RECORD_BYTES && !(allowOversizedFlowDrop && isFlowRecord(recordNode))) {
                    throw new IngestionException(
                            HttpStatus.PAYLOAD_TOO_LARGE,
                            "ERR_RECORD_TOO_LARGE",
                            "Record sequence " + seq + " size (" + recordBytes.length + " bytes) exceeds maximum limit of " + MAX_RECORD_BYTES + " bytes"
                    );
                }
            } catch (IngestionException ie) {
                throw ie;
            } catch (Exception e) {
                throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD", "Failed to inspect record bounds");
            }
        }

        for (long s = batch.firstSequence(); s <= batch.lastSequence(); s++) {
            if (!seenSequences.contains(s)) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_MISSING_SEQUENCE",
                        "Missing sequence " + s + " in batch range [" + batch.firstSequence() + ".." + batch.lastSequence() + "]"
                );
            }
        }

        validateChecksum(batch, rawBody);
    }

    public void validateChecksum(TelemetryBatchRequest batch, byte[] rawBody) {
        if (batch.checksum() == null || batch.checksum().isBlank()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_CHECKSUM_REQUIRED", "Batch checksum is required");
        }

        String calculated = calculateRawRecordsChecksum(rawBody);
        if (calculated != null && calculated.equalsIgnoreCase(batch.checksum())) {
            return;
        }

        String nodeCalculated = calculateNodeChecksum(batch.records());
        if (nodeCalculated.equalsIgnoreCase(batch.checksum())) {
            return;
        }

        throw new IngestionException(
                HttpStatus.BAD_REQUEST,
                "ERR_CHECKSUM_MISMATCH",
                "Batch checksum mismatch: expected=" + batch.checksum() + ", calculated=" + (calculated != null ? calculated : nodeCalculated)
        );
    }

    private String calculateRawRecordsChecksum(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) return null;
        try {
            int recordsIdx = -1;
            byte[] pattern = "\"records\"".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i <= rawBody.length - pattern.length; i++) {
                boolean match = true;
                for (int j = 0; j < pattern.length; j++) {
                    if (rawBody[i + j] != pattern[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    recordsIdx = i + pattern.length;
                    break;
                }
            }
            if (recordsIdx == -1) return null;

            int arrayStart = -1;
            for (int i = recordsIdx; i < rawBody.length; i++) {
                if (rawBody[i] == '[') {
                    arrayStart = i + 1;
                    break;
                }
            }
            if (arrayStart == -1) return null;

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            int depth = 0;
            boolean inStr = false;
            boolean escape = false;
            int objStart = -1;
            int objCount = 0;

            for (int i = arrayStart; i < rawBody.length; i++) {
                byte b = rawBody[i];
                if (escape) {
                    escape = false;
                    continue;
                }
                if (b == '\\') {
                    escape = true;
                    continue;
                }
                if (b == '"') {
                    inStr = !inStr;
                    continue;
                }
                if (!inStr) {
                    if (b == '{') {
                        if (depth == 0) objStart = i;
                        depth++;
                    } else if (b == '}') {
                        depth--;
                        if (depth == 0 && objStart != -1) {
                            digest.update(rawBody, objStart, (i - objStart + 1));
                            objCount++;
                            objStart = -1;
                        }
                    } else if (b == ']' && depth == 0) {
                        break;
                    }
                }
            }
            if (objCount == 0) return null;
            byte[] hash = digest.digest();
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private String calculateNodeChecksum(List<JsonNode> records) {
        if (records == null || records.isEmpty()) return "";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (JsonNode node : records) {
                digest.update(objectMapper.writeValueAsBytes(node));
            }
            byte[] hash = digest.digest();
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public TelemetryObservationBatch extractCanonicalObservations(TelemetryBatchRequest batch, SensorScope scope) {
        return extractTypedObservations(batch, scope, FlowMode.NONE).metrics();
    }

    private ValidatedTelemetryBatch extractTypedObservations(
            TelemetryBatchRequest batch,
            SensorScope scope,
            FlowMode flowMode
    ) {
        List<CanonicalObservation> numericResults = new ArrayList<>();
        List<CanonicalCounterObservation> counterResults = new ArrayList<>();
        List<CanonicalFlowRecord> flowResults = new ArrayList<>();
        String authoritativeTenantId = scope.tenantId().toString();
        String authoritativeSensorId = scope.sensorId();

        // Process records deterministically in ascending sequence order
        List<JsonNode> sortedRecords = new ArrayList<>(batch.records());
        sortedRecords.sort(Comparator.comparingLong(r -> r.path("sequence").asLong(0)));

        for (JsonNode recordNode : sortedRecords) {
            int initialCount = numericResults.size() + counterResults.size() + flowResults.size();
            long sequence = recordNode.path("sequence").asLong(0);

            String recordClass = recordNode.path("class").asText("").trim().toUpperCase();
            String recordType = recordNode.path("type").asText("").trim().toUpperCase();
            if (flowMode != FlowMode.NONE && isFlowRecord(recordNode)) {
                try {
                    enforceFlowRecordBounds(recordNode, sequence);
                    if (!FlowPacketExtractor.isSupportedFlowRecord(recordClass, recordType)) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_UNSUPPORTED_RECORD_TYPE",
                                "Record sequence " + sequence + " contains unsupported flow record type"
                        );
                    }
                    JsonNode envelopeNode = parsePayloadEnvelope(recordNode.path("payload"), sequence);
                    flowResults.addAll(FlowPacketExtractor.extract(
                            envelopeNode,
                            recordType,
                            scope,
                            batch.bootEpoch(),
                            sequence
                    ));
                } catch (IngestionException flowFailure) {
                    if (flowMode != FlowMode.DROP_REJECTED) {
                        throw flowFailure;
                    }
                    metrics.recordFlowDropped(flowFailure.getCode());
                    log.warn(
                            "Dropped rejected flow record tenant={} sensor={} sequence={} error_code={}",
                            scope.tenantId(),
                            scope.sensorId(),
                            sequence,
                            flowFailure.getCode()
                    );
                } catch (RuntimeException unexpectedFlowFailure) {
                    if (flowMode != FlowMode.DROP_REJECTED) {
                        throw unexpectedFlowFailure;
                    }
                    metrics.recordFlowDropped("ERR_MALFORMED_RECORD_PAYLOAD");
                    log.warn(
                            "Dropped malformed flow record tenant={} sensor={} sequence={} error_code={}",
                            scope.tenantId(),
                            scope.sensorId(),
                            sequence,
                            "ERR_MALFORMED_RECORD_PAYLOAD"
                    );
                }
                continue;
            }

            // P0-3: Fail closed on non-numeric telemetry / unsupported record types.
            // Sensor ClassFlow/ClassSyslog durable records use spool class FLOW/SYSLOG with
            // protocol-specific type names (e.g. NETFLOW_V5_PACKET). Reject both the class
            // and known type discriminators until a typed event acceptance contract is admitted.
            if ("FLOW".equals(recordClass) || "SYSLOG".equals(recordClass)
                    || "STATE".equals(recordType) || "EVENT".equals(recordType) || "TRAP".equals(recordType)
                    || "SYSLOG".equals(recordType) || "FLOW".equals(recordType)
                    || "SYSLOG_EVENT".equals(recordType)
                    || "NETFLOW_V5_PACKET".equals(recordType) || "NETFLOW_V9_PACKET".equals(recordType)
                    || "IPFIX_PACKET".equals(recordType) || "SFLOW_V5_PACKET".equals(recordType)
                    || "FLOW_QUARANTINE_UNBOUND".equals(recordType)
                    || "FLOW_QUARANTINE_AMBIGUOUS".equals(recordType)
                    || "SNMP_V2C_TRAP".equals(recordType)
                    || "SNMP_TRAP_QUARANTINE_UNBOUND".equals(recordType)
                    || "SNMP_TRAP_QUARANTINE_AMBIGUOUS".equals(recordType)
                    || "SYSLOG_QUARANTINE_UNBOUND".equals(recordType)
                    || "SYSLOG_QUARANTINE_AMBIGUOUS".equals(recordType)
                    // RoleSynthetic durable observations remain fail-closed on the numeric path
                    // until Issue #208 typed contracts. Typed ICMP is decoded below.
                    || "SYNTHETIC_OBSERVATION_V1".equals(recordType)) {
                String rejected = !recordClass.isEmpty() ? recordClass + "/" + recordType : recordType;
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_UNSUPPORTED_RECORD_TYPE",
                        "Record sequence " + sequence + " contains unsupported record type: " + rejected
                );
            }

            JsonNode payloadNode = recordNode.path("payload");
            JsonNode envelopeNode = parsePayloadEnvelope(payloadNode, sequence);

            // Tenant verification: payload claim cannot override authoritative tenant
            if (envelopeNode.hasNonNull("tenantId")) {
                String claimedTenant = envelopeNode.path("tenantId").asText().trim();
                if (!claimedTenant.equalsIgnoreCase(authoritativeTenantId)) {
                    throw new IngestionException(
                            HttpStatus.FORBIDDEN,
                            "ERR_TENANT_SCOPE_MISMATCH",
                            "Record claimed tenant '" + claimedTenant + "' does not match authoritative scope tenant '" + authoritativeTenantId + "'"
                    );
                }
            }

            // Entity authorization check
            String claimedEntityId = envelopeNode.path("entityId").asText(null);
            if (claimedEntityId == null || claimedEntityId.isBlank()) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_ENTITY_ID_REQUIRED",
                        "Record entityId is required"
                );
            }
            if (!scope.isEntityAllowed(claimedEntityId)) {
                throw new IngestionException(
                        HttpStatus.FORBIDDEN,
                        "ERR_ENTITY_SCOPE_UNAUTHORIZED",
                        "Entity '" + claimedEntityId + "' is not authorized in sensor scope"
                );
            }

            // Timestamp verification: event time must not be fabricated
            String collectedAtStr = envelopeNode.path("collectedAt").asText(null);
            if (collectedAtStr == null || collectedAtStr.isBlank()) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_INVALID_TIMESTAMP",
                        "Record collectedAt timestamp is required; current time fabrication is prohibited"
                );
            }
            Instant ts;
            try {
                ts = Instant.parse(collectedAtStr);
            } catch (Exception ex) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_INVALID_TIMESTAMP",
                        "Invalid collectedAt ISO-8601 timestamp: " + collectedAtStr
                );
            }

            // Quality mapping: faithfully preserved, never fabricated
            String qualityStr = envelopeNode.path("quality").asText("UNKNOWN").toUpperCase();
            int qualityCode = switch (qualityStr) {
                case "GOOD" -> 1;
                case "DEGRADED" -> 2;
                default -> 0;
            };

            String protocol = envelopeNode.path("protocol").asText("").trim().toLowerCase();
            if (protocol.isBlank()) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_MISSING_PROTOCOL",
                        "Record sequence " + sequence + " is missing required source protocol"
                );
            }

            JsonNode protocolPayload = envelopeNode.path("protocolPayload");

            boolean typedIcmp = "ICMP_OBSERVATION_V1".equals(recordType)
                    || IcmpObservationV1.RECORD_TYPE.equals(envelopeNode.path("recordType").asText(""));
            if (typedIcmp) {
                if ((recordNode.has("type") && !"icmp_observation_v1".equals(recordNode.path("type").asText()))
                        || (recordNode.has("class") && !"METRIC".equals(recordNode.path("class").asText()))) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_UNSUPPORTED_RECORD_TYPE",
                            "Record sequence " + sequence + " has inconsistent ICMP spool type or class"
                    );
                }
                IcmpObservationV1 icmp;
                try {
                    if (payloadNode.isTextual()) {
                        byte[] raw;
                        try {
                            raw = Base64.getDecoder().decode(payloadNode.asText());
                        } catch (IllegalArgumentException ex) {
                            raw = payloadNode.asText().getBytes(StandardCharsets.UTF_8);
                        }
                        icmp = ICMP_DECODER.decode(raw);
                    } else {
                        icmp = ICMP_DECODER.decode(envelopeNode);
                    }
                } catch (IcmpDecodeException ex) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            ex.getCodeName(),
                            "Record sequence " + sequence + " contains invalid ICMP evidence",
                            ex
                    );
                }
                if (!icmp.sensorId().equals(authoritativeSensorId)) {
                    throw new IngestionException(
                            HttpStatus.FORBIDDEN,
                            "ERR_AUTH_IDENTITY_MISMATCH",
                            "Record sequence " + sequence + " ICMP Sensor does not match authoritative scope"
                    );
                }

                int icmpQuality = switch (icmp.quality()) {
                    case GOOD -> 1;
                    case PARTIAL -> 2;
                    case UNKNOWN -> 0;
                };
                IcmpEvidence evidence = icmp.evidence();
                java.util.Map<String, String> labels = new java.util.LinkedHashMap<>();
                labels.put("icmp.status", icmp.status());
                labels.put("icmp.quality", icmp.quality().name());
                if (evidence.errorCode() != null) {
                    labels.put("icmp.error_code", evidence.errorCode());
                }
                java.util.Map<String, String> evidenceLabels = new java.util.LinkedHashMap<>(labels);
                // Preserve the complete validated evidence, including collection failures.
                evidenceLabels.put("icmp.envelope", envelopeNode.toString());

                String prefix = authoritativeTenantId + ":" + authoritativeSensorId + ":"
                        + batch.bootEpoch() + ":" + sequence + ":";
                int icmpStart = numericResults.size();
                java.util.function.BiConsumer<String, Double> add = (metric, value) -> {
                    int ordinal = numericResults.size() - icmpStart;
                    numericResults.add(new CanonicalObservation(
                            authoritativeTenantId,
                            claimedEntityId,
                            metric,
                            authoritativeSensorId,
                            ts,
                            value,
                            icmpQuality,
                            0,
                            prefix + ordinal + ":" + metric,
                            "icmp",
                            "icmp.evidence".equals(metric) ? evidenceLabels : labels
                    ));
                };
                // One evidence record per source record. This value is not a device-state verdict.
                add.accept("icmp.evidence", 1.0);
                if (evidence.packetLossPct() != null) {
                    add.accept("icmp.packet_loss_pct", evidence.packetLossPct());
                }
                if (evidence.avgRttMicros() != null) {
                    add.accept("icmp.rtt_avg_micros", evidence.avgRttMicros().doubleValue());
                }
            // Check SNMP style observations array
            } else if (protocolPayload.has("observations")) {
                if (!protocolPayload.get("observations").isArray()) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_MALFORMED_RECORD_PAYLOAD",
                            "Record sequence " + sequence + " observations field must be a JSON array"
                    );
                }
                if (!"snmp".equals(protocol)) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_UNSUPPORTED_PROTOCOL",
                            "Protocol '" + protocol + "' at sequence " + sequence + " does not match SNMP observation schema"
                    );
                }

                JsonNode obsArray = protocolPayload.get("observations");
                if (obsArray.isEmpty()) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_NON_NUMERIC_RECORD",
                            "Record sequence " + sequence + " contains empty observations array"
                    );
                }

                int ordinal = 0;
                for (JsonNode obs : obsArray) {
                    if (!obs.isObject()) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_UNSUPPORTED_RECORD_TYPE",
                                "Observation at sequence " + sequence + " ordinal " + ordinal + " is not an object"
                        );
                    }

                    String metricHint = obs.path("oid").asText(obs.path("sourceOid").asText("")).trim();
                    if (skipOptionalHostResource(obs, metricHint) || skipInvalidNamedPercent(obs, metricHint)) {
                        continue;
                    }

                    String obsStatus = obs.path("status").asText("").trim();
                    if (!"VALUE".equalsIgnoreCase(obsStatus)) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_UNSUPPORTED_RECORD_TYPE",
                                "Observation at sequence " + sequence + " ordinal " + ordinal + " has non-VALUE status: " + (obsStatus.isEmpty() ? "MISSING" : obsStatus)
                        );
                    }

                    String metricId = obs.path("oid").asText(obs.path("sourceOid").asText("")).trim();
                    if (metricId.isBlank()) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_MISSING_METRIC_ID",
                                "SNMP observation at sequence " + sequence + " ordinal " + ordinal + " is missing required OID"
                        );
                    }

                    JsonNode valNode = obs.path("value");
                    if (valNode.isMissingNode() || valNode.isNull() || !valNode.isObject()) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_NON_NUMERIC_RECORD",
                                "Observation at sequence " + sequence + " ordinal " + ordinal + " missing value object"
                        );
                    }

                    // Check explicit value kind if present. A discriminator must agree
                    // with the single concrete numeric field; ambiguous typed values fail closed.
                    String declaredKind = null;
                    if (valNode.hasNonNull("kind")) {
                        declaredKind = valNode.path("kind").asText("").trim().toUpperCase();
                        boolean namedNumber = "NUMBER".equals(declaredKind) && namedUtilization(metricId);
                        if (!"INTEGER".equals(declaredKind) && !"UNSIGNED".equals(declaredKind) && !"COUNTER64".equals(declaredKind) && !namedNumber) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_UNSUPPORTED_RECORD_TYPE",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal + " contains unsupported value kind: " + declaredKind
                            );
                        }
                    }

                    int concreteNumericFields = (valNode.has("integer") ? 1 : 0)
                            + (valNode.has("unsigned") ? 1 : 0)
                            + (valNode.has("counter64") ? 1 : 0)
                            + (valNode.has("number") ? 1 : 0);
                    if (concreteNumericFields > 1) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_AMBIGUOUS_NUMERIC_VALUE",
                                "Observation at sequence " + sequence + " ordinal " + ordinal
                                        + " contains multiple numeric value fields"
                        );
                    }

                    // Reject text/string/bytes/opaque/ip/bits payload types
                    if (valNode.hasNonNull("text") || valNode.hasNonNull("string") || valNode.hasNonNull("bytes")
                            || valNode.hasNonNull("opaque") || valNode.hasNonNull("ip") || valNode.hasNonNull("ipAddress")
                            || valNode.hasNonNull("bits") || valNode.hasNonNull("bitLength") || valNode.hasNonNull("oid")) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_NON_NUMERIC_RECORD",
                                "Observation at sequence " + sequence + " ordinal " + ordinal + " contains non-numeric payload; fail closed"
                        );
                    }

                    Double numericVal = null;
                    if (namedUtilization(metricId) && valNode.hasNonNull("number")) {
                        if (declaredKind != null && !"NUMBER".equals(declaredKind)) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_VALUE_KIND_MISMATCH",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal
                                            + " declares kind " + declaredKind + " but carries number"
                            );
                        }
                        if (valNode.path("number").isNumber()) {
                            numericVal = valNode.path("number").asDouble();
                        } else {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_MALFORMED_NUMERIC_VALUE",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal + " has malformed percentage value"
                            );
                        }
                    } else if (valNode.hasNonNull("integer")) {
                        if (declaredKind != null && !"INTEGER".equals(declaredKind)) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_VALUE_KIND_MISMATCH",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal
                                            + " declares kind " + declaredKind + " but carries integer"
                            );
                        }
                        if (valNode.path("integer").isIntegralNumber()) {
                            numericVal = valNode.path("integer").asDouble();
                        } else {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_MALFORMED_NUMERIC_VALUE",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal + " has malformed integer value"
                            );
                        }
                    } else if (valNode.hasNonNull("unsigned")) {
                        if (declaredKind != null && !"UNSIGNED".equals(declaredKind)) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_VALUE_KIND_MISMATCH",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal
                                            + " declares kind " + declaredKind + " but carries unsigned"
                            );
                        }
                        if (valNode.path("unsigned").isIntegralNumber()) {
                            numericVal = valNode.path("unsigned").asDouble();
                        } else {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_MALFORMED_NUMERIC_VALUE",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal + " has malformed unsigned value"
                            );
                        }
                    } else if (valNode.has("counter64")) {
                        if (declaredKind != null && !"COUNTER64".equals(declaredKind)) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_VALUE_KIND_MISMATCH",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal
                                            + " declares kind " + declaredKind + " but carries counter64"
                            );
                        }
                        JsonNode c64Node = valNode.get("counter64");
                        if (c64Node == null || c64Node.isNull()) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_MALFORMED_COUNTER64",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal + " has empty Counter64 value"
                            );
                        }
                        if (!c64Node.isTextual()) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_COUNTER64_JSON_NUMBER",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal
                                            + " Counter64 must be a decimal string, not a JSON Number"
                            );
                        }
                        String c64Str = c64Node.asText();
                        if (c64Str.isEmpty()) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_MALFORMED_COUNTER64",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal + " has empty Counter64 value"
                            );
                        }
                        final BigInteger exactCounter;
                        try {
                            exactCounter = CanonicalCounterObservation.parseExactUnsigned64(c64Str);
                        } catch (IllegalArgumentException ex) {
                            throw new IngestionException(
                                    HttpStatus.BAD_REQUEST,
                                    "ERR_MALFORMED_COUNTER64",
                                    "Observation at sequence " + sequence + " ordinal " + ordinal
                                            + " has invalid Counter64 representation"
                            );
                        }

                        String stableCounterSeqId = authoritativeTenantId + ":"
                                + authoritativeSensorId + ":"
                                + batch.bootEpoch() + ":"
                                + sequence + ":"
                                + ordinal + ":"
                                + metricId;

                        counterResults.add(new CanonicalCounterObservation(
                                authoritativeTenantId,
                                claimedEntityId,
                                metricId,
                                authoritativeSensorId,
                                ts,
                                exactCounter,
                                qualityCode,
                                0,
                                stableCounterSeqId,
                                "snmp"
                        ));
                        ordinal++;
                        continue;
                    } else {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_NON_NUMERIC_RECORD",
                                "Observation at sequence " + sequence + " ordinal " + ordinal + " does not contain supported numeric field; fail closed"
                        );
                    }

                    if (numericVal == null || !Double.isFinite(numericVal)) {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_MALFORMED_NUMERIC_VALUE",
                                "Observation at sequence " + sequence + " ordinal " + ordinal + " is not a finite numeric value"
                        );
                    }
                    if (namedUtilization(metricId) && (numericVal < 0.0d || numericVal > 100.0d)) {
                        continue;
                    }

                    // P0 replay identity uses the durable Sensor spool stream generation.
                    // The v1 wire field remains named bootEpoch for compatibility, but the Sensor now
                    // supplies its persisted spool StreamID: stable across process restart and new only
                    // when the durable spool itself is recreated.
                    // <tenantId>:<sensorId>:<streamId>:<sequence>:<ordinal>:<metricId>
                    String stableSeqId = authoritativeTenantId + ":"
                            + authoritativeSensorId + ":"
                            + batch.bootEpoch() + ":"
                            + sequence + ":"
                            + ordinal + ":"
                            + metricId;

                    numericResults.add(new CanonicalObservation(
                            authoritativeTenantId,
                            claimedEntityId,
                            metricId,
                            authoritativeSensorId,
                            ts,
                            numericVal,
                            qualityCode,
                            0,
                            stableSeqId,
                            "snmp"
                    ));
                    ordinal++;
                }
            } else if (protocolPayload.has("metric_id") && protocolPayload.has("value")) {
                // Generic numeric metric with explicit metric_id and numeric value
                String metricId = protocolPayload.path("metric_id").asText("").trim();
                if (Set.of("icmp.evidence", "icmp.packet_loss_pct", "icmp.rtt_avg_micros").contains(metricId)) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_UNSUPPORTED_RECORD_TYPE",
                            "Record sequence " + sequence + " uses a metric reserved for typed ICMP observations"
                    );
                }
                if (metricId.isBlank()) {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_MISSING_METRIC_ID",
                            "Record sequence " + sequence + " is missing required metric_id"
                    );
                }

                JsonNode valNode = protocolPayload.path("value");
                if (valNode.isNumber()) {
                    double val = valNode.asDouble();
                    if (Double.isFinite(val)) {
                        String stableSeqId = authoritativeTenantId + ":"
                                + authoritativeSensorId + ":"
                                + batch.bootEpoch() + ":"
                                + sequence + ":0:"
                                + metricId;

                        numericResults.add(new CanonicalObservation(
                                authoritativeTenantId,
                                claimedEntityId,
                                metricId,
                                authoritativeSensorId,
                                ts,
                                val,
                                qualityCode,
                                0,
                                stableSeqId,
                                protocol
                        ));
                    } else {
                        throw new IngestionException(
                                HttpStatus.BAD_REQUEST,
                                "ERR_MALFORMED_NUMERIC_VALUE",
                                "Record sequence " + sequence + " metric value is not finite"
                        );
                    }
                } else {
                    throw new IngestionException(
                            HttpStatus.BAD_REQUEST,
                            "ERR_NON_NUMERIC_RECORD",
                            "Record sequence " + sequence + " value is non-numeric; partial source record ACK is prohibited"
                    );
                }
            } else {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_UNSUPPORTED_RECORD_TYPE",
                        "Record sequence " + sequence + " contains unsupported telemetry payload shape; fail closed"
                );
            }

            // Every source spool record in an accepted batch must be completely accounted for.
            // If any source record contains unsupported telemetry or yields zero valid facts,
            // reject the entire batch (fail closed at Sensor spool).
            if (numericResults.size() + counterResults.size() + flowResults.size() == initialCount) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_NON_NUMERIC_RECORD",
                        "Record sequence " + sequence + " contains no valid numeric facts; partial source record ACK is prohibited"
                );
            }
        }

        return new ValidatedTelemetryBatch(new TelemetryObservationBatch(numericResults, counterResults), flowResults);
    }

    private void enforceFlowRecordBounds(JsonNode recordNode, long sequence) {
        byte[] recordBytes;
        try {
            recordBytes = objectMapper.writeValueAsBytes(recordNode);
        } catch (Exception e) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD", "Failed to inspect flow record bounds");
        }
        if (recordBytes.length > MAX_RECORD_BYTES) {
            throw new IngestionException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "ERR_RECORD_TOO_LARGE",
                    "Record sequence " + sequence + " size (" + recordBytes.length + " bytes) exceeds maximum limit of " + MAX_RECORD_BYTES + " bytes"
            );
        }
    }

    private JsonNode parsePayloadEnvelope(JsonNode payloadNode, long sequence) {
        if (!payloadNode.isTextual()) {
            return payloadNode;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(payloadNode.asText());
            return objectMapper.readTree(decoded);
        } catch (Exception e) {
            try {
                return objectMapper.readTree(payloadNode.asText());
            } catch (Exception parseEx) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_MALFORMED_RECORD_PAYLOAD",
                        "Record sequence " + sequence + " has malformed payload JSON"
                );
            }
        }
    }

    private static boolean namedUtilization(String metricId) {
        return CPU_UTILIZATION.equals(metricId) || MEMORY_UTILIZATION.equals(metricId);
    }

    private static boolean skipOptionalHostResource(JsonNode obs, String metricId) {
        String oid = canonicalSnmpOid(metricId);
        if (!(oid.startsWith("1.3.6.1.2.1.25.3.3.1.")
                || oid.startsWith("1.3.6.1.2.1.25.2.3.1.")
                || "1.3.6.1.2.1.25.2.2.0".equals(oid))) {
            return false;
        }
        if (!"VALUE".equalsIgnoreCase(obs.path("status").asText("").trim())) {
            return true;
        }
        JsonNode valNode = obs.path("value");
        return valNode.isMissingNode() || valNode.isNull() || !valNode.isObject()
                || !(valNode.hasNonNull("integer") || valNode.hasNonNull("unsigned"));
    }

    private static boolean skipInvalidNamedPercent(JsonNode obs, String metricId) {
        if (!namedUtilization(metricId)) {
            return false;
        }
        if (!"VALUE".equalsIgnoreCase(obs.path("status").asText("").trim())) {
            return true;
        }
        JsonNode valNode = obs.path("value");
        if (valNode.isMissingNode() || valNode.isNull() || !valNode.isObject()) {
            return true;
        }
        Double value = null;
        if (valNode.hasNonNull("integer") && valNode.path("integer").isIntegralNumber()) {
            value = valNode.path("integer").asDouble();
        } else if (valNode.hasNonNull("number") && valNode.path("number").isNumber()) {
            value = valNode.path("number").asDouble();
        }
        return value == null || !Double.isFinite(value) || value < 0.0d || value > 100.0d;
    }

    private static String canonicalSnmpOid(String oid) {
        if (oid == null) {
            return "";
        }
        String trimmed = oid.trim();
        return trimmed.startsWith(".") ? trimmed.substring(1) : trimmed;
    }
}
