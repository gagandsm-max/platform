package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import org.springframework.http.HttpStatus;

import java.net.InetAddress;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Extracts canonical flow tuples from Sensor {@code ClassFlow} records. NetFlow v5 arrives as the packet;
 * NetFlow v9, IPFIX and sFlow v5 arrive already decoded by the Sensor.
 * Enforces SensorScope tenant/exporter authorization, preserves transport ingress context
 * and per-record flow timing, keeps reserved sampling modes unknown, and deduplicates
 * repeated NetFlow v5 datagrams using protocol-level exporter sequence identity.
 */
final class FlowPacketExtractor {

    static final Set<String> SUPPORTED_FLOW_TYPES = Set.copyOf(protocols().keySet());
    private static final int MAX_DECODED_FLOWS = 4096;

    private static Map<String, String> protocols() {
        return Map.of("NETFLOW_V5_PACKET", "NETFLOW_V5", "NETFLOW_V9_PACKET", "NETFLOW_V9",
                "IPFIX_PACKET", "IPFIX", "SFLOW_V5_PACKET", "SFLOW_V5");
    }

    private FlowPacketExtractor() {
    }

    static boolean isSupportedFlowRecord(String recordClass, String recordType) {
        return "FLOW".equals(recordClass) && SUPPORTED_FLOW_TYPES.contains(recordType);
    }

    static List<CanonicalFlowRecord> extract(
            JsonNode envelopeNode,
            String recordType,
            SensorScope scope,
            String bootEpoch,
            long batchSequence
    ) {
        if (envelopeNode == null || !envelopeNode.isObject()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_MALFORMED_RECORD_PAYLOAD",
                    "Flow record sequence " + batchSequence + " payload must be a JSON object"
            );
        }

        if (envelopeNode.path("schemaVersion").asInt(-1) != 1) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_UNSUPPORTED_SCHEMA_VERSION",
                    "Flow record sequence " + batchSequence + " must use schemaVersion 1"
            );
        }

        String authoritativeTenantId = scope.tenantId().toString();
        String authoritativeSensorId = scope.sensorId().trim();

        if (envelopeNode.hasNonNull("tenantId")) {
            String claimedTenant = envelopeNode.path("tenantId").asText("").trim();
            if (!claimedTenant.equalsIgnoreCase(authoritativeTenantId)) {
                throw new IngestionException(
                        HttpStatus.FORBIDDEN,
                        "ERR_TENANT_SCOPE_MISMATCH",
                        "Flow record claimed tenant '" + claimedTenant + "' does not match authoritative scope tenant '"
                                + authoritativeTenantId + "'"
                );
            }
        }

        if (envelopeNode.hasNonNull("sensorId")) {
            String claimedSensor = envelopeNode.path("sensorId").asText("").trim();
            if (!claimedSensor.isEmpty() && !claimedSensor.equals(authoritativeSensorId)) {
                throw new IngestionException(
                        HttpStatus.FORBIDDEN,
                        "ERR_AUTH_IDENTITY_MISMATCH",
                        "Flow record sensorId '" + claimedSensor + "' does not match authoritative scope sensorId '"
                                + authoritativeSensorId + "'"
                );
            }
        }

        String exporterId = envelopeNode.path("exporterEntityId").asText("").trim();
        if (exporterId.isBlank()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_ENTITY_ID_REQUIRED",
                    "Flow record sequence " + batchSequence + " is missing required exporterEntityId"
            );
        }
        if (!scope.isEntityAllowed(exporterId)) {
            throw new IngestionException(
                    HttpStatus.FORBIDDEN,
                    "ERR_ENTITY_SCOPE_UNAUTHORIZED",
                    "Flow exporter entity '" + exporterId + "' is not authorized in sensor scope"
            );
        }

        Instant receivedAt = parseRequiredTimestamp(envelopeNode.path("receivedAt").asText(""), batchSequence);
        String protocol = resolveProtocol(recordType, envelopeNode.path("protocol").asText(""));
        if (!protocol.equals(protocols().get(recordType))) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_UNSUPPORTED_RECORD_TYPE",
                    "Unsupported flow protocol: " + protocol
            );
        }
        if (!"NETFLOW_V5".equals(protocol)) {
            // A packet may hold only templates or counters, which is no flow and no error.
            return extractDecoded(envelopeNode, protocol, authoritativeTenantId, exporterId,
                    authoritativeSensorId, batchSequence, receivedAt);
        }

        JsonNode packet = envelopeNode.path("packet");
        if (!packet.isObject()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_MALFORMED_RECORD_PAYLOAD",
                    "Flow record sequence " + batchSequence + " missing packet object"
            );
        }

        List<CanonicalFlowRecord> extracted = extractNetFlowV5(
                packet, authoritativeTenantId, exporterId, authoritativeSensorId, bootEpoch, batchSequence, receivedAt);
        if (extracted.isEmpty()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_NON_NUMERIC_RECORD",
                    "Flow record sequence " + batchSequence + " produced zero canonical flow tuples"
            );
        }
        return extracted;
    }

    private static List<CanonicalFlowRecord> extractDecoded(
            JsonNode envelope,
            String protocol,
            String tenantId,
            String exporterId,
            String sensorId,
            long batchSequence,
            Instant receivedAt
    ) {
        JsonNode flows = envelope.path("flows");
        String exporterSequence = envelope.path("exporterSequence").asText("").trim();
        if (!flows.isArray() || flows.size() > MAX_DECODED_FLOWS || exporterSequence.isEmpty()
                || exporterSequence.length() > 128) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD",
                    "Flow record sequence " + batchSequence + " has no usable decoded flows");
        }
        long domain = envelope.path("observationDomain").asLong(0L) & 0xFFFFFFFFL;
        // Identity of the export packet, so that a repeated datagram is stored once.
        String prefix = tenantId + ":" + exporterId + ":" + protocol + ":" + domain + ":" + exporterSequence;

        List<CanonicalFlowRecord> out = new ArrayList<>(flows.size());
        int ordinal = 0;
        for (JsonNode flow : flows) {
            String srcIp = parseAddress(flow.path("srcIp").asText(""));
            String dstIp = parseAddress(flow.path("dstIp").asText(""));
            if (srcIp == null || dstIp == null) {
                throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD",
                        "Flow ordinal " + ordinal + " is missing a valid address");
            }
            long bytes = Math.max(0L, flow.path("bytes").asLong(0L));
            long packets = Math.max(0L, flow.path("packets").asLong(0L));
            long rate = Math.max(0L, flow.path("samplingRate").asLong(0L));
            String state = rate == 0 ? CanonicalFlowRecord.SAMPLING_UNKNOWN
                    : rate == 1 ? CanonicalFlowRecord.SAMPLING_UNSAMPLED : CanonicalFlowRecord.SAMPLING_KNOWN;
            String cohort = rate == 0 ? "cohort/sampled_unknown"
                    : rate == 1 ? "cohort/unsampled" : "cohort/rate:" + rate;
            boolean sampled = rate > 1;
            out.add(new CanonicalFlowRecord(
                    tenantId, exporterId, domain, resolveIngressContext(envelope), sensorId,
                    prefix + ":" + ordinal, protocol, receivedAt, receivedAt, srcIp, dstIp,
                    flow.path("srcPort").asInt(0) & 0xFFFF,
                    flow.path("dstPort").asInt(0) & 0xFFFF,
                    flow.path("proto").asInt(0) & 0xFF,
                    flow.path("inIf").asLong(0L),
                    flow.path("outIf").asLong(0L),
                    bytes, packets, 1L,
                    flow.path("tcpFlags").asInt(0) & 0xFFFF,
                    state, rate, cohort,
                    CanonicalFlowRecord.DIRECTION_UNKNOWN,
                    sampled ? safeMultiply(bytes, rate) : null,
                    sampled ? safeMultiply(packets, rate) : null,
                    0, 1));
            ordinal++;
        }
        return out;
    }

    /** An IPv4 or IPv6 literal; never a name to resolve. */
    private static String parseAddress(String text) {
        if (text.indexOf(':') < 0) {
            return parseIpv4Literal(text);
        }
        if (!text.matches("[0-9A-Fa-f:.]{2,45}")) {
            return null;
        }
        try {
            return InetAddress.getByName(text).getHostAddress();
        } catch (java.net.UnknownHostException e) {
            return null;
        }
    }

    private static List<CanonicalFlowRecord> extractNetFlowV5(
            JsonNode packet,
            String tenantId,
            String exporterId,
            String sensorId,
            String bootEpoch,
            long batchSequence,
            Instant receivedAt
    ) {
        JsonNode header = packet.path("Header");
        if (!header.isObject()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD", "NetFlow v5 missing Header");
        }
        long unixSecs = header.path("UnixSecs").asLong(0L);
        long unixNsecs = Math.max(0L, Math.min(999_999_999L, header.path("UnixNsecs").asLong(0L)));
        Instant exportEpoch;
        try {
            exportEpoch = unixSecs > 0 ? Instant.ofEpochSecond(unixSecs, unixNsecs) : receivedAt;
        } catch (DateTimeException e) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_INVALID_TIMESTAMP",
                    "NetFlow v5 header UnixSecs out of range: " + unixSecs
            );
        }
        long sysUptimeMs = header.path("SysUptime").asLong(0L) & 0xFFFFFFFFL;
        long flowSeq = header.path("FlowSequence").asLong(0L) & 0xFFFFFFFFL;
        long engineType = header.path("EngineType").asLong(0L) & 0xFFL;
        long engineId = header.path("EngineID").asLong(0L) & 0xFFL;
        long obsDomain = (engineType << 8) | engineId;

        String ingressContext = resolveIngressContext(packet);
        SamplingMeta sampling = decodeNetFlowV5Sampling(header.path("SamplingInterval").asInt(0), engineType, engineId);

        JsonNode records = packet.path("Records");
        if (!records.isArray()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD", "NetFlow v5 missing Records");
        }

        String seqPrefix = unixSecs > 0
                ? tenantId + ":" + exporterId + ":nfv5:" + ingressContext + ":"
                  + engineType + ":" + engineId + ":" + flowSeq + ":" + unixSecs + ":" + unixNsecs
                : tenantId + ":" + sensorId + ":" + bootEpoch + ":" + batchSequence;

        List<CanonicalFlowRecord> out = new ArrayList<>(records.size());
        int ordinal = 0;
        for (JsonNode rec : records) {
            String srcIp = parseIpv4Node(rec.get("SrcAddr"));
            String dstIp = parseIpv4Node(rec.get("DstAddr"));
            if (srcIp == null || dstIp == null) {
                throw new IngestionException(
                        HttpStatus.BAD_REQUEST,
                        "ERR_MALFORMED_RECORD_PAYLOAD",
                        "NetFlow v5 record ordinal " + ordinal + " missing valid SrcAddr/DstAddr"
                );
            }
            long observedPackets = Math.max(0L, rec.path("DPkts").asLong(0L));
            long observedBytes = Math.max(0L, rec.path("DOctets").asLong(0L));
            Long estBytes = CanonicalFlowRecord.SAMPLING_KNOWN.equals(sampling.state)
                    ? safeMultiply(observedBytes, sampling.rate) : null;
            Long estPackets = CanonicalFlowRecord.SAMPLING_KNOWN.equals(sampling.state)
                    ? safeMultiply(observedPackets, sampling.rate) : null;

            Instant eventTime = resolveRecordEventTime(exportEpoch, sysUptimeMs, rec, unixSecs > 0);

            out.add(new CanonicalFlowRecord(
                    tenantId,
                    exporterId,
                    obsDomain,
                    ingressContext,
                    sensorId,
                    seqPrefix + ":" + ordinal,
                    "NETFLOW_V5",
                    eventTime,
                    receivedAt,
                    srcIp,
                    dstIp,
                    rec.path("SrcPort").asInt(0) & 0xFFFF,
                    rec.path("DstPort").asInt(0) & 0xFFFF,
                    rec.path("Prot").asInt(0) & 0xFF,
                    rec.path("Input").asLong(0L),
                    rec.path("Output").asLong(0L),
                    observedBytes,
                    observedPackets,
                    1L,
                    rec.path("TCPFlags").asInt(0) & 0xFFFF,
                    sampling.state,
                    sampling.rate,
                    sampling.cohortId,
                    CanonicalFlowRecord.DIRECTION_UNKNOWN,
                    estBytes,
                    estPackets,
                    0,
                    1
            ));
            ordinal++;
        }
        return out;
    }

    private record SamplingMeta(String state, long rate, String cohortId) {
    }

    private static SamplingMeta decodeNetFlowV5Sampling(int samplingInterval, long engineType, long engineId) {
        int modeBits = (samplingInterval >>> 14) & 0x03;
        int intervalVal = samplingInterval & 0x3FFF;
        return switch (modeBits) {
            case 0 -> intervalVal <= 1
                    ? new SamplingMeta(CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled")
                    : new SamplingMeta(CanonicalFlowRecord.SAMPLING_KNOWN, intervalVal,
                    "cohort/deterministic/rate:" + intervalVal + "/engine:" + engineType + ":" + engineId);
            case 1 -> intervalVal >= 1
                    ? new SamplingMeta(CanonicalFlowRecord.SAMPLING_KNOWN, intervalVal,
                    "cohort/deterministic/rate:" + intervalVal + "/engine:" + engineType + ":" + engineId)
                    : new SamplingMeta(CanonicalFlowRecord.SAMPLING_UNKNOWN, 0L, "cohort/sampled_unknown");
            case 2 -> intervalVal >= 1
                    ? new SamplingMeta(CanonicalFlowRecord.SAMPLING_KNOWN, intervalVal,
                    "cohort/random/rate:" + intervalVal + "/engine:" + engineType + ":" + engineId)
                    : new SamplingMeta(CanonicalFlowRecord.SAMPLING_UNKNOWN, 0L, "cohort/sampled_unknown");
            default -> new SamplingMeta(CanonicalFlowRecord.SAMPLING_UNKNOWN, 0L, "cohort/sampled_unknown");
        };
    }

    private static String resolveIngressContext(JsonNode packet) {
        String ingress = packet.path("Transport").path("ingressContext").asText("").trim();
        if (!ingress.isEmpty()) {
            return ingress;
        }
        String routingDomain = packet.path("Exporter").path("routingDomain").asText("").trim();
        return routingDomain.isEmpty() ? "default" : routingDomain;
    }

    private static Instant resolveRecordEventTime(
            Instant exportEpoch,
            long sysUptimeMs,
            JsonNode rec,
            boolean hasExportEpoch
    ) {
        if (!hasExportEpoch || (!rec.hasNonNull("Last") && !rec.hasNonNull("First"))) {
            return exportEpoch;
        }
        long refUptime = rec.hasNonNull("Last")
                ? (rec.path("Last").asLong(0L) & 0xFFFFFFFFL)
                : (rec.path("First").asLong(0L) & 0xFFFFFFFFL);
        // Signed 32-bit wrap difference handles uint32 rollover and small forward exporter skew alike.
        long signedDeltaMs = (int) (sysUptimeMs - refUptime);
        if (signedDeltaMs < 0L) {
            return exportEpoch;
        }
        return exportEpoch.minusMillis(signedDeltaMs);
    }

    private static String resolveProtocol(String recordType, String declared) {
        String norm = declared == null ? "" : declared.trim().toUpperCase();
        if (!norm.isEmpty()) {
            return norm;
        }
        return "NETFLOW_V5_PACKET".equals(recordType) ? "NETFLOW_V5" : "";
    }

    private static Instant parseRequiredTimestamp(String value, long seq) {
        if (value == null || value.isBlank()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_INVALID_TIMESTAMP",
                    "Flow record sequence " + seq + " is missing receivedAt timestamp"
            );
        }
        try {
            return Instant.parse(value.trim());
        } catch (Exception e) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_INVALID_TIMESTAMP",
                    "Invalid receivedAt ISO-8601 timestamp: " + value
            );
        }
    }

    private static String parseIpv4Node(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isArray() && node.size() == 4) {
            byte[] octets = new byte[4];
            for (int i = 0; i < 4; i++) {
                int v = node.get(i).asInt(-1);
                if (v < 0 || v > 255) {
                    return null;
                }
                octets[i] = (byte) v;
            }
            return formatIpRange(octets, 0, 4);
        }
        if (node.isTextual()) {
            String text = node.asText("").trim();
            if (text.isEmpty()) {
                return null;
            }
            if (text.indexOf('.') >= 0) {
                return parseIpv4Literal(text);
            }
            try {
                byte[] decoded = Base64.getDecoder().decode(text);
                return decoded.length == 4 ? formatIpRange(decoded, 0, 4) : null;
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return null;
    }

    private static String parseIpv4Literal(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] octets = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            for (int j = 0; j < p.length(); j++) {
                if (p.charAt(j) < '0' || p.charAt(j) > '9') {
                    return null;
                }
            }
            int v = Integer.parseInt(p);
            if (v > 255) {
                return null;
            }
            octets[i] = (byte) v;
        }
        return formatIpRange(octets, 0, 4);
    }

    private static String formatIpRange(byte[] buf, int offset, int len) {
        if (offset < 0 || offset + len > buf.length) {
            return null;
        }
        byte[] slice = new byte[len];
        System.arraycopy(buf, offset, slice, 0, len);
        try {
            return InetAddress.getByAddress(slice).getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }

    private static Long safeMultiply(long observed, long samplingRate) {
        if (samplingRate <= 0) {
            return null;
        }
        try {
            return Math.multiplyExact(observed, samplingRate);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }
}
