package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.authority.TestSensorAuthorityResolver;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.dto.ValidatedTelemetryBatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FlowPacketExtractorTest {

    private ObjectMapper objectMapper;
    private IngestionValidator validator;

    private final UUID tenantId = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private final UUID exporterEntityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
    private final UUID unauthorizedEntityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000099");
    private final SensorScope scope = new SensorScope("sensor-net-01", tenantId, null, Set.of(exporterEntityId), false);

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().findAndRegisterModules();
        TestSensorAuthorityResolver resolver = new TestSensorAuthorityResolver();
        resolver.registerScope("sensor-net-01", scope);
        validator = new IngestionValidator(objectMapper, resolver, new IngestionMetrics());
    }

    @Test
    void testNetFlowV5ExtractionPreservesTimingIngressContextAndSampling() throws Exception {
        String packetJson = """
                {
                  "Header": {
                    "Version": 5,
                    "Count": 1,
                    "SysUptime": 10000,
                    "UnixSecs": 1700000000,
                    "UnixNsecs": 0,
                    "FlowSequence": 42,
                    "EngineType": 1,
                    "EngineID": 2,
                    "SamplingInterval": 16394
                  },
                  "Transport": {
                    "ingressContext": "vrf-corp"
                  },
                  "Records": [
                    {
                      "SrcAddr": [198, 51, 100, 10],
                      "DstAddr": [203, 0, 113, 20],
                      "Input": 3,
                      "Output": 7,
                      "DPkts": 10,
                      "DOctets": 1500,
                      "First": 5000,
                      "Last": 8500,
                      "SrcPort": 51500,
                      "DstPort": 443,
                      "TCPFlags": 24,
                      "Prot": 6
                    }
                  ]
                }
                """;

        byte[] raw = signedBatchJson("b1", 1L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch typed = validator.validateAndExtractTyped(raw, req, scope);
        assertEquals(1, typed.flows().size());
        CanonicalFlowRecord flow = typed.flows().get(0);
        assertEquals(tenantId.toString(), flow.tenantId());
        assertEquals(exporterEntityId.toString(), flow.exporterId());
        assertEquals("NETFLOW_V5", flow.protocol());
        assertEquals("vrf-corp", flow.ingressContextId());
        assertEquals("198.51.100.10", flow.srcIp());
        assertEquals("203.0.113.20", flow.dstIp());
        assertEquals(51500, flow.srcPort());
        assertEquals(443, flow.dstPort());
        assertEquals(6, flow.proto());
        assertEquals(1500L, flow.observedBytes());
        assertEquals(10L, flow.observedPackets());
        assertEquals(CanonicalFlowRecord.SAMPLING_KNOWN, flow.samplingState());
        assertEquals(10L, flow.samplingRate());
        assertEquals(15000L, flow.estimatedBytes());
        assertEquals(100L, flow.estimatedPackets());
        assertEquals(Instant.ofEpochSecond(1700000000L).minusMillis(1500L), flow.eventTime());

        // Replayed datagram at a new Sensor batch sequence keeps identical deduplication key.
        byte[] replayRaw = signedBatchJson("b2", 99L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest replayReq = objectMapper.readValue(replayRaw, TelemetryBatchRequest.class);
        ValidatedTelemetryBatch replayTyped = validator.validateAndExtractTyped(replayRaw, replayReq, scope);
        assertEquals(flow.sequenceId(), replayTyped.flows().get(0).sequenceId());
    }

    @Test
    void testNetFlowV5ReservedSamplingModeLeavesEstimatesNull() throws Exception {
        // SamplingInterval mode bits 11 (0xC000) | 10 = 49162 -> reserved mode must stay SAMPLED_UNKNOWN
        String packetJson = """
                {
                  "Header": {
                    "Version": 5,
                    "Count": 1,
                    "SysUptime": 1000,
                    "UnixSecs": 1700000000,
                    "FlowSequence": 7,
                    "SamplingInterval": 49162
                  },
                  "Records": [
                    {
                      "SrcAddr": [198, 51, 100, 1],
                      "DstAddr": [203, 0, 113, 2],
                      "DPkts": 5,
                      "DOctets": 400,
                      "Prot": 17
                    }
                  ]
                }
                """;

        byte[] raw = signedBatchJson("b3", 1L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch typed = validator.validateAndExtractTyped(raw, req, scope);
        CanonicalFlowRecord flow = typed.flows().get(0);
        assertEquals(CanonicalFlowRecord.SAMPLING_UNKNOWN, flow.samplingState());
        assertEquals(0L, flow.samplingRate());
        assertNull(flow.estimatedBytes());
        assertNull(flow.estimatedPackets());
    }

    @Test
    void decodedNetFlowV9IpfixAndSflowAreStoredWithTheirSampling() throws Exception {
        String[][] formats = {{"NETFLOW_V9_PACKET", "NETFLOW_V9", "0"}, {"IPFIX_PACKET", "IPFIX", "1"},
                {"SFLOW_V5_PACKET", "SFLOW_V5", "512"}};
        for (String[] format : formats) {
            String envelope = "{\"schemaVersion\":1,\"protocol\":\"" + format[1] + "\",\"tenantId\":\"" + tenantId
                    + "\",\"exporterEntityId\":\"" + exporterEntityId + "\",\"receivedAt\":\"2027-01-02T00:00:00Z\","
                    + "\"observationDomain\":7,\"exporterSequence\":\"1:2\",\"flows\":["
                    + "{\"srcIp\":\"10.0.0.1\",\"dstIp\":\"2001:db8::2\",\"srcPort\":40000,\"dstPort\":443,"
                    + "\"proto\":6,\"bytes\":1500,\"packets\":1,\"samplingRate\":" + format[2] + "}]}";
            byte[] raw = signedBatchJson("b-" + format[1], 1L, format[0], "FLOW", envelope);
            TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

            CanonicalFlowRecord flow = validator.validateAndExtractTyped(raw, req, scope).flows().get(0);

            assertEquals(format[1], flow.protocol());
            assertEquals("2001:db8:0:0:0:0:0:2", flow.dstIp());
            assertEquals(443, flow.dstPort());
            assertEquals(1500L, flow.observedBytes());
            assertEquals("512".equals(format[2]) ? Long.valueOf(768_000L) : null, flow.estimatedBytes());
            assertTrue(flow.sequenceId().endsWith(format[1] + ":7:1:2:0"), flow.sequenceId());
        }
    }

    @Test
    void decodedFlowWithAHostNameOrAMismatchedTypeIsRejected() throws Exception {
        String envelope = "{\"schemaVersion\":1,\"protocol\":\"IPFIX\",\"tenantId\":\"" + tenantId
                + "\",\"exporterEntityId\":\"" + exporterEntityId + "\",\"receivedAt\":\"2027-01-02T00:00:00Z\","
                + "\"exporterSequence\":\"1\",\"flows\":[{\"srcIp\":\"example.com\",\"dstIp\":\"10.0.0.2\"}]}";
        for (String type : new String[]{"IPFIX_PACKET", "NETFLOW_V9_PACKET"}) {
            byte[] raw = signedBatchJson("b-bad", 1L, type, "FLOW", envelope);
            TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);
            assertThrows(IngestionException.class, () -> validator.validateAndExtractTyped(raw, req, scope));
        }
    }

    @Test
    void testQuarantineUnauthorizedAndUnimplementedFlowTypesFailClosed() throws Exception {
        for (String rejectedType : new String[]{"FLOW_QUARANTINE_UNBOUND", "FLOW_QUARANTINE_AMBIGUOUS", "JFLOW_PACKET"}) {
            byte[] raw = signedBatchJson("b-rej", 1L, rejectedType, "FLOW", "{\"schemaVersion\":1}");
            TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);
            IngestionException ex = assertThrows(IngestionException.class,
                    () -> validator.validateAndExtractTyped(raw, req, scope));
            assertEquals("ERR_UNSUPPORTED_RECORD_TYPE", ex.getCode());
        }

        String packetJson = "{\"Header\":{\"UnixSecs\":1700000000,\"SamplingInterval\":0},\"Records\":[{\"SrcAddr\":[198,51,100,1],\"DstAddr\":[198,51,100,2],\"DOctets\":64,\"DPkts\":1}]}";
        byte[] badEntityRaw = signedBatchJson("b4", 1L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", unauthorizedEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest badEntityReq = objectMapper.readValue(badEntityRaw, TelemetryBatchRequest.class);
        IngestionException eEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(badEntityRaw, badEntityReq, scope));
        assertEquals(HttpStatus.FORBIDDEN, eEx.getStatus());
        assertEquals("ERR_ENTITY_SCOPE_UNAUTHORIZED", eEx.getCode());

        byte[] badTenantRaw = signedBatchJson("b5", 1L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), UUID.randomUUID().toString(), packetJson));
        TelemetryBatchRequest badTenantReq = objectMapper.readValue(badTenantRaw, TelemetryBatchRequest.class);
        IngestionException tEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(badTenantRaw, badTenantReq, scope));
        assertEquals(HttpStatus.FORBIDDEN, tEx.getStatus());
        assertEquals("ERR_TENANT_SCOPE_MISMATCH", tEx.getCode());

        // Legacy validateAndExtract still rejects FLOW batches fail-closed.
        byte[] v5Raw = signedBatchJson("b6", 1L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest v5Req = objectMapper.readValue(v5Raw, TelemetryBatchRequest.class);
        IngestionException legacyEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtract(v5Raw, v5Req, scope));
        assertEquals("ERR_UNSUPPORTED_RECORD_TYPE", legacyEx.getCode());
    }

    @Test
    void testNetFlowV5EventTimeHandlesClockSkewWithout49DayShiftAndHandlesRollover() throws Exception {
        long exportEpochSec = Instant.parse("2027-01-01T00:00:00Z").getEpochSecond();

        // 1ms exporter clock skew where Last (10001) > SysUptime (10000) must not shift 49.7 days back.
        String skewPacketJson = String.format("""
                {
                  "Header": {
                    "Version": 5,
                    "Count": 1,
                    "SysUptime": 10000,
                    "UnixSecs": %d,
                    "UnixNsecs": 0,
                    "FlowSequence": 101,
                    "SamplingInterval": 0
                  },
                  "Records": [
                    {
                      "SrcAddr": [198, 51, 100, 10],
                      "DstAddr": [203, 0, 113, 20],
                      "DPkts": 1,
                      "DOctets": 64,
                      "First": 9990,
                      "Last": 10001,
                      "Prot": 6
                    }
                  ]
                }
                """, exportEpochSec);
        byte[] skewRaw = signedBatchJson("b-skew", 1L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), skewPacketJson));
        ValidatedTelemetryBatch skewBatch = validator.validateAndExtractTyped(
                skewRaw, objectMapper.readValue(skewRaw, TelemetryBatchRequest.class), scope);
        assertEquals(Instant.ofEpochSecond(exportEpochSec), skewBatch.flows().get(0).eventTime());

        // True uint32 rollover: Last = 2^32 - 296 (4294967000), SysUptime = 5000 -> elapsed = 5296ms.
        String wrapPacketJson = String.format("""
                {
                  "Header": {
                    "Version": 5,
                    "Count": 1,
                    "SysUptime": 5000,
                    "UnixSecs": %d,
                    "UnixNsecs": 0,
                    "FlowSequence": 102,
                    "SamplingInterval": 0
                  },
                  "Records": [
                    {
                      "SrcAddr": [198, 51, 100, 10],
                      "DstAddr": [203, 0, 113, 20],
                      "DPkts": 1,
                      "DOctets": 64,
                      "First": 4294966000,
                      "Last": 4294967000,
                      "Prot": 6
                    }
                  ]
                }
                """, exportEpochSec);
        byte[] wrapRaw = signedBatchJson("b-wrap", 2L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), wrapPacketJson));
        ValidatedTelemetryBatch wrapBatch = validator.validateAndExtractTyped(
                wrapRaw, objectMapper.readValue(wrapRaw, TelemetryBatchRequest.class), scope);
        assertEquals(Instant.ofEpochSecond(exportEpochSec).minusMillis(5296L), wrapBatch.flows().get(0).eventTime());

        // Out-of-range UnixSecs and non-literal hostname SrcAddr are rejected cleanly with IngestionException (400).
        String badEpochPacket = "{\"Header\":{\"UnixSecs\":99999999999999999,\"SamplingInterval\":0},\"Records\":[{\"SrcAddr\":[198,51,100,1],\"DstAddr\":[198,51,100,2],\"DOctets\":64,\"DPkts\":1}]}";
        byte[] badEpochRaw = signedBatchJson("b-epoch", 3L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), badEpochPacket));
        IngestionException epochEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(badEpochRaw, objectMapper.readValue(badEpochRaw, TelemetryBatchRequest.class), scope));
        assertEquals("ERR_INVALID_TIMESTAMP", epochEx.getCode());

        String badHostPacket = "{\"Header\":{\"UnixSecs\":1700000000,\"SamplingInterval\":0},\"Records\":[{\"SrcAddr\":\"not.a.literal.invalid\",\"DstAddr\":\"203.0.113.20\",\"DOctets\":64,\"DPkts\":1}]}";
        byte[] badHostRaw = signedBatchJson("b-host", 4L, "NETFLOW_V5_PACKET", "FLOW",
                flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), badHostPacket));
        IngestionException hostEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(badHostRaw, objectMapper.readValue(badHostRaw, TelemetryBatchRequest.class), scope));
        assertEquals("ERR_MALFORMED_RECORD_PAYLOAD", hostEx.getCode());
    }

    private String flowEnvelope(String protocol, String entityId, String claimedTenant, String packetJson) {
        return String.format("""
                {
                  "schemaVersion": 1,
                  "protocol": "%s",
                  "sensorId": "sensor-net-01",
                  "tenantId": "%s",
                  "exporterEntityId": "%s",
                  "receivedAt": "2026-12-28T10:00:00Z",
                  "recordCount": 1,
                  "packet": %s
                }
                """, protocol, claimedTenant, entityId, packetJson);
    }

    private byte[] signedBatchJson(String batchId, long seq, String recordType, String recordClass, String payloadJson) throws Exception {
        String encodedPayload = Base64.getEncoder().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String recordJson = String.format(
                "{\"sequence\":%d,\"class\":\"%s\",\"type\":\"%s\",\"payload\":\"%s\"}",
                seq, recordClass, recordType, encodedPayload
        );
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(recordJson.getBytes(StandardCharsets.UTF_8));
        String checksum = HexFormat.of().formatHex(digest);
        String batchJson = String.format("""
                {
                  "schemaVersion": 1,
                  "sensorId": "sensor-net-01",
                  "bootEpoch": "stream-flow-1",
                  "batchId": "%s",
                  "firstSequence": %d,
                  "lastSequence": %d,
                  "checksum": "%s",
                  "records": [%s]
                }
                """, batchId, seq, seq, checksum, recordJson);
        return batchJson.getBytes(StandardCharsets.UTF_8);
    }
}
