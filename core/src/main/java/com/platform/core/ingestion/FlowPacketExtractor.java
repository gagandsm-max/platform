package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import org.springframework.http.HttpStatus;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * Extracts canonical flow tuples from Sensor {@code ClassFlow} telemetry records.
 * Enforces SensorScope tenant and exporter-entity boundaries and separates observed
 * counters from sampling-extrapolated estimated counters.
 */
final class FlowPacketExtractor {

    static final Set<String> SUPPORTED_FLOW_TYPES = Set.of(
            "NETFLOW_V5_PACKET",
            "NETFLOW_V9_PACKET",
            "IPFIX_PACKET",
            "SFLOW_V5_PACKET"
    );

    private static final int ETHER_TYPE_IPV4 = 0x0800;
    private static final int ETHER_TYPE_VLAN = 0x8100;
    private static final int ETHER_TYPE_QINQ = 0x88A8;
    private static final int ETHER_TYPE_IPV6 = 0x86DD;

    private static final int IPFIX_IN_BYTES = 1;
    private static final int IPFIX_IN_PKTS = 2;
    private static final int IPFIX_PROTOCOL = 4;
    private static final int IPFIX_TCP_FLAGS = 6;
    private static final int IPFIX_SRC_PORT = 7;
    private static final int IPFIX_IPV4_SRC = 8;
    private static final int IPFIX_INGRESS_IF = 10;
    private static final int IPFIX_DST_PORT = 11;
    private static final int IPFIX_IPV4_DST = 12;
    private static final int IPFIX_EGRESS_IF = 14;
    private static final int IPFIX_IPV6_SRC = 27;
    private static final int IPFIX_IPV6_DST = 28;
    private static final int IPFIX_DIRECTION = 61;
    private static final int IPFIX_OCTET_TOTAL = 85;
    private static final int IPFIX_PACKET_TOTAL = 86;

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
        JsonNode packet = envelopeNode.path("packet");
        if (!packet.isObject()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_MALFORMED_RECORD_PAYLOAD",
                    "Flow record sequence " + batchSequence + " missing packet object"
            );
        }

        String protocol = resolveProtocol(recordType, envelopeNode.path("protocol").asText(""));
        String seqPrefix = authoritativeTenantId + ":" + authoritativeSensorId + ":" + bootEpoch + ":" + batchSequence;

        List<CanonicalFlowRecord> extracted = switch (protocol) {
            case "NETFLOW_V5" -> extractNetFlowV5(
                    packet, authoritativeTenantId, exporterId, authoritativeSensorId, seqPrefix, receivedAt);
            case "IPFIX" -> extractIpfixOrV9(
                    packet, "IPFIX", authoritativeTenantId, exporterId, authoritativeSensorId, seqPrefix, receivedAt);
            case "NETFLOW_V9" -> extractIpfixOrV9(
                    packet, "NETFLOW_V9", authoritativeTenantId, exporterId, authoritativeSensorId, seqPrefix, receivedAt);
            case "SFLOW_V5" -> extractSFlowV5(
                    packet, authoritativeTenantId, exporterId, authoritativeSensorId, seqPrefix, receivedAt);
            default -> throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_UNSUPPORTED_RECORD_TYPE",
                    "Unsupported flow protocol: " + protocol
            );
        };

        if (extracted.isEmpty()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_NON_NUMERIC_RECORD",
                    "Flow record sequence " + batchSequence + " produced zero canonical flow tuples"
            );
        }
        return extracted;
    }

    private static List<CanonicalFlowRecord> extractNetFlowV5(
            JsonNode packet,
            String tenantId,
            String exporterId,
            String sensorId,
            String seqPrefix,
            Instant receivedAt
    ) {
        JsonNode header = packet.path("Header");
        if (!header.isObject()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD", "NetFlow v5 missing Header");
        }
        long unixSecs = header.path("UnixSecs").asLong(0);
        long unixNsecs = Math.max(0L, Math.min(999_999_999L, header.path("UnixNsecs").asLong(0)));
        Instant eventTime = unixSecs > 0 ? Instant.ofEpochSecond(unixSecs, unixNsecs) : receivedAt;
        long engineType = header.path("EngineType").asLong(0) & 0xFFL;
        long engineId = header.path("EngineID").asLong(0) & 0xFFL;
        long obsDomain = (engineType << 8) | engineId;

        int samplingInterval = header.path("SamplingInterval").asInt(0);
        int samplingMode = (samplingInterval >>> 14) & 0x3;
        int rateVal = samplingInterval & 0x3FFF;
        String samplingState;
        long samplingRate;
        if (samplingInterval == 0 || (samplingMode == 0 && rateVal <= 1)) {
            samplingState = CanonicalFlowRecord.SAMPLING_UNSAMPLED;
            samplingRate = 1L;
        } else if (rateVal > 0) {
            samplingState = CanonicalFlowRecord.SAMPLING_KNOWN;
            samplingRate = rateVal;
        } else {
            samplingState = CanonicalFlowRecord.SAMPLING_UNKNOWN;
            samplingRate = 0L;
        }

        JsonNode records = packet.path("Records");
        if (!records.isArray()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD", "NetFlow v5 missing Records");
        }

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
            long observedPackets = Math.max(0L, rec.path("DPkts").asLong(0));
            long observedBytes = Math.max(0L, rec.path("DOctets").asLong(0));
            Long estBytes = CanonicalFlowRecord.SAMPLING_KNOWN.equals(samplingState)
                    ? safeMultiply(observedBytes, samplingRate) : null;
            Long estPackets = CanonicalFlowRecord.SAMPLING_KNOWN.equals(samplingState)
                    ? safeMultiply(observedPackets, samplingRate) : null;

            out.add(new CanonicalFlowRecord(
                    tenantId,
                    exporterId,
                    obsDomain,
                    "default",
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
                    rec.path("Input").asLong(0),
                    rec.path("Output").asLong(0),
                    observedBytes,
                    observedPackets,
                    1L,
                    rec.path("TCPFlags").asInt(0) & 0xFFFF,
                    samplingState,
                    samplingRate,
                    "",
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

    private static List<CanonicalFlowRecord> extractIpfixOrV9(
            JsonNode packet,
            String protocol,
            String tenantId,
            String exporterId,
            String sensorId,
            String seqPrefix,
            Instant receivedAt
    ) {
        JsonNode headerScope = packet.has("DataSets") || packet.has("Sets")
                ? packet
                : packet.path("Message");

        long obsDomain = headerScope.path("ObservationDomainID").asLong(
                packet.path("Key").path("SourceID").asLong(
                        packet.path("Key").path("ObservationDomainID").asLong(0L)));

        long epochSecs = "IPFIX".equals(protocol)
                ? headerScope.path("ExportTime").asLong(0L)
                : headerScope.path("UnixSecs").asLong(0L);
        Instant eventTime = epochSecs > 0 ? Instant.ofEpochSecond(epochSecs) : receivedAt;

        JsonNode sets = "IPFIX".equals(protocol) ? headerScope.path("DataSets") : headerScope.path("Sets");
        if (!sets.isArray()) {
            throw new IngestionException(
                    HttpStatus.BAD_REQUEST,
                    "ERR_MALFORMED_RECORD_PAYLOAD",
                    protocol + " packet missing DataSets/Sets array"
            );
        }

        List<CanonicalFlowRecord> out = new ArrayList<>();
        int ordinal = 0;
        for (JsonNode setNode : sets) {
            int templateId = setNode.path("TemplateID").asInt(0) & 0xFFFF;
            JsonNode records = setNode.path("Records");
            if (!records.isArray()) {
                continue;
            }
            for (JsonNode rec : records) {
                JsonNode fields = rec.path("Fields");
                if (!fields.isArray()) {
                    continue;
                }
                String srcIp = null;
                String dstIp = null;
                int srcPort = 0;
                int dstPort = 0;
                int proto = 0;
                int tcpFlags = 0;
                long inIf = 0;
                long outIf = 0;
                Long deltaBytes = null;
                Long totalBytes = null;
                Long deltaPackets = null;
                Long totalPackets = null;
                String direction = CanonicalFlowRecord.DIRECTION_UNKNOWN;

                for (JsonNode field : fields) {
                    if (field.path("Enterprise").asBoolean(false) || field.path("EnterpriseNumber").asLong(0L) != 0L) {
                        continue;
                    }
                    int elemId = field.has("ElementID") ? field.path("ElementID").asInt(-1) : field.path("Type").asInt(-1);
                    byte[] rawVal = decodeBytesNode(field.get("Value"));
                    if (rawVal == null || rawVal.length == 0) {
                        continue;
                    }
                    switch (elemId) {
                        case IPFIX_IPV4_SRC -> srcIp = formatIpBytes(rawVal, 4);
                        case IPFIX_IPV4_DST -> dstIp = formatIpBytes(rawVal, 4);
                        case IPFIX_IPV6_SRC -> srcIp = formatIpBytes(rawVal, 16);
                        case IPFIX_IPV6_DST -> dstIp = formatIpBytes(rawVal, 16);
                        case IPFIX_SRC_PORT -> srcPort = (int) (decodeUnsignedInt(rawVal) & 0xFFFFL);
                        case IPFIX_DST_PORT -> dstPort = (int) (decodeUnsignedInt(rawVal) & 0xFFFFL);
                        case IPFIX_PROTOCOL -> proto = (int) (decodeUnsignedInt(rawVal) & 0xFFL);
                        case IPFIX_TCP_FLAGS -> tcpFlags = (int) (decodeUnsignedInt(rawVal) & 0xFFFFL);
                        case IPFIX_INGRESS_IF -> inIf = decodeUnsignedInt(rawVal);
                        case IPFIX_EGRESS_IF -> outIf = decodeUnsignedInt(rawVal);
                        case IPFIX_IN_BYTES -> deltaBytes = decodeUnsignedInt(rawVal);
                        case IPFIX_OCTET_TOTAL -> totalBytes = decodeUnsignedInt(rawVal);
                        case IPFIX_IN_PKTS -> deltaPackets = decodeUnsignedInt(rawVal);
                        case IPFIX_PACKET_TOTAL -> totalPackets = decodeUnsignedInt(rawVal);
                        case IPFIX_DIRECTION -> {
                            int dir = (int) decodeUnsignedInt(rawVal);
                            direction = dir == 0 ? CanonicalFlowRecord.DIRECTION_INGRESS
                                    : (dir == 1 ? CanonicalFlowRecord.DIRECTION_EGRESS
                                    : CanonicalFlowRecord.DIRECTION_UNKNOWN);
                        }
                        default -> { }
                    }
                }

                if (srcIp == null || dstIp == null) {
                    continue;
                }
                long observedBytes = deltaBytes != null ? deltaBytes : (totalBytes != null ? totalBytes : 0L);
                long observedPackets = deltaPackets != null ? deltaPackets : (totalPackets != null ? totalPackets : 0L);

                out.add(new CanonicalFlowRecord(
                        tenantId,
                        exporterId,
                        obsDomain,
                        "default",
                        sensorId,
                        seqPrefix + ":" + ordinal,
                        protocol,
                        eventTime,
                        receivedAt,
                        srcIp,
                        dstIp,
                        srcPort,
                        dstPort,
                        proto,
                        inIf,
                        outIf,
                        observedBytes,
                        observedPackets,
                        1L,
                        tcpFlags,
                        CanonicalFlowRecord.SAMPLING_UNSAMPLED,
                        1L,
                        "",
                        direction,
                        null,
                        null,
                        templateId,
                        1
                ));
                ordinal++;
            }
        }
        return out;
    }

    private static List<CanonicalFlowRecord> extractSFlowV5(
            JsonNode packet,
            String tenantId,
            String exporterId,
            String sensorId,
            String seqPrefix,
            Instant receivedAt
    ) {
        JsonNode datagram = packet.has("Datagram") ? packet.path("Datagram") : packet;
        if (!datagram.isObject()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD", "sFlow v5 missing Datagram");
        }
        long subAgentId = datagram.path("SubAgentID").asLong(0L);
        JsonNode samples = datagram.path("Samples");
        if (!samples.isArray()) {
            throw new IngestionException(HttpStatus.BAD_REQUEST, "ERR_MALFORMED_RECORD_PAYLOAD", "sFlow v5 missing Samples");
        }

        List<CanonicalFlowRecord> out = new ArrayList<>();
        int ordinal = 0;
        for (JsonNode sample : samples) {
            long rate = sample.path("SamplingRate").asLong(0L);
            String samplingState = rate > 0
                    ? CanonicalFlowRecord.SAMPLING_KNOWN
                    : CanonicalFlowRecord.SAMPLING_UNKNOWN;
            long inIf = sample.path("InputValue").asLong(0L);
            long outIf = sample.path("OutputValue").asLong(0L);

            JsonNode records = sample.path("Records");
            if (!records.isArray()) {
                continue;
            }
            for (JsonNode rec : records) {
                JsonNode hdr = rec.path("Header");
                if (!hdr.isObject()) {
                    continue;
                }
                int hdrProtocol = hdr.path("Protocol").asInt(1);
                byte[] captured = decodeBytesNode(hdr.get("Captured"));
                if (captured == null || captured.length == 0) {
                    continue;
                }
                ParsedPacketHeader parsed = parseSampledHeader(hdrProtocol, captured);
                if (parsed == null) {
                    continue;
                }
                long observedBytes = hdr.path("FrameLength").asLong(captured.length);
                if (observedBytes < 0) {
                    observedBytes = captured.length;
                }
                long observedPackets = 1L;
                Long estBytes = CanonicalFlowRecord.SAMPLING_KNOWN.equals(samplingState)
                        ? safeMultiply(observedBytes, rate) : null;
                Long estPackets = CanonicalFlowRecord.SAMPLING_KNOWN.equals(samplingState)
                        ? rate : null;

                out.add(new CanonicalFlowRecord(
                        tenantId,
                        exporterId,
                        subAgentId,
                        "default",
                        sensorId,
                        seqPrefix + ":" + ordinal,
                        "SFLOW_V5",
                        receivedAt,
                        receivedAt,
                        parsed.srcIp,
                        parsed.dstIp,
                        parsed.srcPort,
                        parsed.dstPort,
                        parsed.proto,
                        inIf,
                        outIf,
                        observedBytes,
                        observedPackets,
                        1L,
                        parsed.tcpFlags,
                        samplingState,
                        rate,
                        "",
                        CanonicalFlowRecord.DIRECTION_UNKNOWN,
                        estBytes,
                        estPackets,
                        0,
                        1
                ));
                ordinal++;
            }
        }
        return out;
    }

    private record ParsedPacketHeader(String srcIp, String dstIp, int srcPort, int dstPort, int proto, int tcpFlags) {
    }

    private static ParsedPacketHeader parseSampledHeader(int hdrProtocol, byte[] raw) {
        int offset = 0;
        int etherType;
        if (hdrProtocol == 1) {
            if (raw.length < 14) {
                return null;
            }
            etherType = ((raw[12] & 0xFF) << 8) | (raw[13] & 0xFF);
            offset = 14;
            while ((etherType == ETHER_TYPE_VLAN || etherType == ETHER_TYPE_QINQ) && offset + 4 <= raw.length) {
                etherType = ((raw[offset + 2] & 0xFF) << 8) | (raw[offset + 3] & 0xFF);
                offset += 4;
            }
        } else if (hdrProtocol == 11) {
            etherType = ETHER_TYPE_IPV4;
        } else if (hdrProtocol == 12) {
            etherType = ETHER_TYPE_IPV6;
        } else {
            return null;
        }

        if (etherType == ETHER_TYPE_IPV4) {
            if (offset + 20 > raw.length) {
                return null;
            }
            int ihl = (raw[offset] & 0x0F) * 4;
            if ((raw[offset] >>> 4 & 0x0F) != 4 || ihl < 20 || offset + ihl > raw.length) {
                return null;
            }
            int proto = raw[offset + 9] & 0xFF;
            String srcIp = formatIpRange(raw, offset + 12, 4);
            String dstIp = formatIpRange(raw, offset + 16, 4);
            return parseL4Ports(raw, offset + ihl, proto, srcIp, dstIp);
        }

        if (etherType == ETHER_TYPE_IPV6) {
            if (offset + 40 > raw.length) {
                return null;
            }
            if (((raw[offset] >>> 4) & 0x0F) != 6) {
                return null;
            }
            int proto = raw[offset + 6] & 0xFF;
            String srcIp = formatIpRange(raw, offset + 8, 16);
            String dstIp = formatIpRange(raw, offset + 24, 16);
            return parseL4Ports(raw, offset + 40, proto, srcIp, dstIp);
        }
        return null;
    }

    private static ParsedPacketHeader parseL4Ports(byte[] raw, int l4Offset, int proto, String srcIp, String dstIp) {
        if (srcIp == null || dstIp == null) {
            return null;
        }
        int srcPort = 0;
        int dstPort = 0;
        int tcpFlags = 0;
        if ((proto == 6 || proto == 17) && l4Offset + 4 <= raw.length) {
            srcPort = ((raw[l4Offset] & 0xFF) << 8) | (raw[l4Offset + 1] & 0xFF);
            dstPort = ((raw[l4Offset + 2] & 0xFF) << 8) | (raw[l4Offset + 3] & 0xFF);
            if (proto == 6 && l4Offset + 14 <= raw.length) {
                tcpFlags = raw[l4Offset + 13] & 0x3F;
            }
        }
        return new ParsedPacketHeader(srcIp, dstIp, srcPort, dstPort, proto, tcpFlags);
    }

    private static String resolveProtocol(String recordType, String declared) {
        String norm = declared == null ? "" : declared.trim().toUpperCase();
        if (!norm.isEmpty()) {
            return norm;
        }
        return switch (recordType) {
            case "NETFLOW_V5_PACKET" -> "NETFLOW_V5";
            case "NETFLOW_V9_PACKET" -> "NETFLOW_V9";
            case "IPFIX_PACKET" -> "IPFIX";
            case "SFLOW_V5_PACKET" -> "SFLOW_V5";
            default -> "";
        };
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
                try {
                    return InetAddress.getByName(text).getHostAddress();
                } catch (Exception e) {
                    return null;
                }
            }
            byte[] decoded = decodeBase64Quietly(text);
            return decoded != null && decoded.length == 4 ? formatIpRange(decoded, 0, 4) : null;
        }
        return null;
    }

    private static byte[] decodeBytesNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isTextual()) {
            return decodeBase64Quietly(node.asText(""));
        }
        if (node.isArray()) {
            byte[] out = new byte[node.size()];
            for (int i = 0; i < node.size(); i++) {
                int b = node.get(i).asInt(-1);
                if (b < 0 || b > 255) {
                    return null;
                }
                out[i] = (byte) b;
            }
            return out;
        }
        return null;
    }

    private static byte[] decodeBase64Quietly(String value) {
        try {
            return Base64.getDecoder().decode(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String formatIpBytes(byte[] raw, int expectedLen) {
        return raw != null && raw.length == expectedLen ? formatIpRange(raw, 0, expectedLen) : null;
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

    private static long decodeUnsignedInt(byte[] raw) {
        int len = Math.min(raw.length, 8);
        byte[] padded = new byte[8];
        System.arraycopy(raw, raw.length - len, padded, 8 - len, len);
        long value = ByteBuffer.wrap(padded).getLong();
        return Math.max(0L, value);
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
