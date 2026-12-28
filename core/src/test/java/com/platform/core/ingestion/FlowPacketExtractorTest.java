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
    void testNetFlowV5ExtractionSeparatesObservedAndEstimatedCounters() throws Exception {
        String packetJson = """
                {
                  "Header": {
                    "Version": 5,
                    "Count": 1,
                    "SysUptime": 1000,
                    "UnixSecs": 1700000000,
                    "UnixNsecs": 0,
                    "FlowSequence": 42,
                    "EngineType": 1,
                    "EngineID": 2,
                    "SamplingInterval": 16394
                  },
                  "Records": [
                    {
                      "SrcAddr": [198, 51, 100, 10],
                      "DstAddr": [203, 0, 113, 20],
                      "Input": 3,
                      "Output": 7,
                      "DPkts": 10,
                      "DOctets": 1500,
                      "SrcPort": 51500,
                      "DstPort": 443,
                      "TCPFlags": 24,
                      "Prot": 6
                    }
                  ]
                }
                """;

        byte[] raw = signedBatchJson("NETFLOW_V5_PACKET", "FLOW", flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch typed = validator.validateAndExtractTyped(raw, req, scope);
        assertEquals(1, typed.flows().size());
        CanonicalFlowRecord flow = typed.flows().get(0);
        assertEquals(tenantId.toString(), flow.tenantId());
        assertEquals(exporterEntityId.toString(), flow.exporterId());
        assertEquals("NETFLOW_V5", flow.protocol());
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
        assertEquals(Instant.ofEpochSecond(1700000000L), flow.eventTime());
    }

    @Test
    void testIpfixIpv6ExtractionLeavesEstimatedCountersNullWhenUnsampled() throws Exception {
        String srcB64 = Base64.getEncoder().encodeToString(new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
        String dstB64 = Base64.getEncoder().encodeToString(new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2});
        String srcPortB64 = Base64.getEncoder().encodeToString(new byte[]{0x30, 0x39});
        String dstPortB64 = Base64.getEncoder().encodeToString(new byte[]{0x00, 0x50});
        String protoB64 = Base64.getEncoder().encodeToString(new byte[]{17});
        String bytesB64 = Base64.getEncoder().encodeToString(new byte[]{0, 0, 0x09, 0x60});
        String pktsB64 = Base64.getEncoder().encodeToString(new byte[]{0, 0, 0, 4});

        String packetJson = String.format("""
                {
                  "ExportTime": 1700000100,
                  "ObservationDomainID": 77,
                  "SequenceNumber": 9,
                  "DataSets": [
                    {
                      "TemplateID": 256,
                      "Records": [
                        {
                          "Fields": [
                            {"ElementID": 27, "Length": 16, "Value": "%s"},
                            {"ElementID": 28, "Length": 16, "Value": "%s"},
                            {"ElementID": 7, "Length": 2, "Value": "%s"},
                            {"ElementID": 11, "Length": 2, "Value": "%s"},
                            {"ElementID": 4, "Length": 1, "Value": "%s"},
                            {"ElementID": 1, "Length": 4, "Value": "%s"},
                            {"ElementID": 2, "Length": 4, "Value": "%s"}
                          ]
                        }
                      ]
                    }
                  ]
                }
                """, srcB64, dstB64, srcPortB64, dstPortB64, protoB64, bytesB64, pktsB64);

        byte[] raw = signedBatchJson("IPFIX_PACKET", "FLOW", flowEnvelope("IPFIX", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch typed = validator.validateAndExtractTyped(raw, req, scope);
        assertEquals(1, typed.flows().size());
        CanonicalFlowRecord flow = typed.flows().get(0);
        assertEquals("IPFIX", flow.protocol());
        assertEquals(77L, flow.observationDomain());
        assertEquals(256, flow.templateId());
        assertEquals("2001:db8:0:0:0:0:0:1", flow.srcIp());
        assertEquals("2001:db8:0:0:0:0:0:2", flow.dstIp());
        assertEquals(12345, flow.srcPort());
        assertEquals(80, flow.dstPort());
        assertEquals(17, flow.proto());
        assertEquals(2400L, flow.observedBytes());
        assertEquals(4L, flow.observedPackets());
        assertEquals(CanonicalFlowRecord.SAMPLING_UNSAMPLED, flow.samplingState());
        assertNull(flow.estimatedBytes());
        assertNull(flow.estimatedPackets());
    }

    @Test
    void testSFlowV5EthernetIpv4TcpHeaderExtraction() throws Exception {
        byte[] frame = new byte[14 + 20 + 20];
        // Ethernet IPv4 (0x0800)
        frame[12] = 0x08;
        frame[13] = 0x00;
        // IPv4 header: v4, IHL=5, proto=6 (TCP), src=192.0.2.10, dst=198.51.100.20
        frame[14] = 0x45;
        frame[23] = 0x06;
        frame[26] = (byte) 192;
        frame[27] = 0;
        frame[28] = 2;
        frame[29] = 10;
        frame[30] = (byte) 198;
        frame[31] = 51;
        frame[32] = 100;
        frame[33] = 20;
        // TCP srcPort=40000 (0x9C40), dstPort=22 (0x0016), flags=ACK|PSH (0x18)
        frame[34] = (byte) 0x9C;
        frame[35] = 0x40;
        frame[36] = 0x00;
        frame[37] = 0x16;
        frame[47] = 0x18;

        String capturedB64 = Base64.getEncoder().encodeToString(frame);
        String packetJson = String.format("""
                {
                  "Datagram": {
                    "SubAgentID": 3,
                    "SequenceNumber": 11,
                    "Samples": [
                      {
                        "Format": 1,
                        "SamplingRate": 256,
                        "InputValue": 12,
                        "OutputValue": 14,
                        "Records": [
                          {
                            "Format": 1,
                            "Header": {
                              "Protocol": 1,
                              "FrameLength": 512,
                              "Stripped": 4,
                              "Captured": "%s"
                            }
                          }
                        ]
                      }
                    ]
                  }
                }
                """, capturedB64);

        byte[] raw = signedBatchJson("SFLOW_V5_PACKET", "FLOW", flowEnvelope("SFLOW_V5", exporterEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch typed = validator.validateAndExtractTyped(raw, req, scope);
        assertEquals(1, typed.flows().size());
        CanonicalFlowRecord flow = typed.flows().get(0);
        assertEquals("SFLOW_V5", flow.protocol());
        assertEquals("192.0.2.10", flow.srcIp());
        assertEquals("198.51.100.20", flow.dstIp());
        assertEquals(40000, flow.srcPort());
        assertEquals(22, flow.dstPort());
        assertEquals(6, flow.proto());
        assertEquals(0x18, flow.tcpFlags());
        assertEquals(512L, flow.observedBytes());
        assertEquals(1L, flow.observedPackets());
        assertEquals(CanonicalFlowRecord.SAMPLING_KNOWN, flow.samplingState());
        assertEquals(256L, flow.samplingRate());
        assertEquals(512L * 256L, flow.estimatedBytes());
        assertEquals(256L, flow.estimatedPackets());
    }

    @Test
    void testQuarantineAndUnauthorizedExporterFailClosed() throws Exception {
        byte[] quarantineRaw = signedBatchJson("FLOW_QUARANTINE_UNBOUND", "FLOW", "{\"reason\":\"UNBOUND\"}");
        TelemetryBatchRequest quarantineReq = objectMapper.readValue(quarantineRaw, TelemetryBatchRequest.class);
        IngestionException qEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(quarantineRaw, quarantineReq, scope));
        assertEquals("ERR_UNSUPPORTED_RECORD_TYPE", qEx.getCode());

        String packetJson = "{\"Header\":{\"UnixSecs\":1700000000,\"SamplingInterval\":0},\"Records\":[{\"SrcAddr\":[198,51,100,1],\"DstAddr\":[198,51,100,2],\"DOctets\":64,\"DPkts\":1}]}";
        byte[] badEntityRaw = signedBatchJson("NETFLOW_V5_PACKET", "FLOW", flowEnvelope("NETFLOW_V5", unauthorizedEntityId.toString(), tenantId.toString(), packetJson));
        TelemetryBatchRequest badEntityReq = objectMapper.readValue(badEntityRaw, TelemetryBatchRequest.class);
        IngestionException eEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(badEntityRaw, badEntityReq, scope));
        assertEquals(HttpStatus.FORBIDDEN, eEx.getStatus());
        assertEquals("ERR_ENTITY_SCOPE_UNAUTHORIZED", eEx.getCode());

        byte[] badTenantRaw = signedBatchJson("NETFLOW_V5_PACKET", "FLOW", flowEnvelope("NETFLOW_V5", exporterEntityId.toString(), UUID.randomUUID().toString(), packetJson));
        TelemetryBatchRequest badTenantReq = objectMapper.readValue(badTenantRaw, TelemetryBatchRequest.class);
        IngestionException tEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(badTenantRaw, badTenantReq, scope));
        assertEquals(HttpStatus.FORBIDDEN, tEx.getStatus());
        assertEquals("ERR_TENANT_SCOPE_MISMATCH", tEx.getCode());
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

    private byte[] signedBatchJson(String recordType, String recordClass, String payloadJson) throws Exception {
        String encodedPayload = Base64.getEncoder().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String recordJson = String.format(
                "{\"sequence\":1,\"class\":\"%s\",\"type\":\"%s\",\"payload\":\"%s\"}",
                recordClass, recordType, encodedPayload
        );
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(recordJson.getBytes(StandardCharsets.UTF_8));
        String checksum = HexFormat.of().formatHex(digest);
        String batchJson = String.format("""
                {
                  "schemaVersion": 1,
                  "sensorId": "sensor-net-01",
                  "bootEpoch": "stream-flow-1",
                  "batchId": "batch-flow-1",
                  "firstSequence": 1,
                  "lastSequence": 1,
                  "checksum": "%s",
                  "records": [%s]
                }
                """, checksum, recordJson);
        return batchJson.getBytes(StandardCharsets.UTF_8);
    }
}
