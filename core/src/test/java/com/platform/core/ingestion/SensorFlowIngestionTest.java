package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.authority.TestSensorAuthorityResolver;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.ingestion.dto.TelemetryAckResponse;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.dto.ValidatedTelemetryBatch;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.ingestion.replay.TelemetryWatermarkStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SensorFlowIngestionTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final UUID tenantId = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private final UUID exporterEntityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
    private final UUID unauthorizedEntityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000099");
    private final SensorScope scope = new SensorScope("sensor-net-01", tenantId, null, Set.of(exporterEntityId), false);
    private final UUID ownerToken = UUID.fromString("018f0e0a-0000-7000-8000-00000000cafe");

    private IngestionMetrics metrics;
    private IngestionValidator validator;
    private TelemetryWatermarkStore watermarkStore;
    private KafkaTelemetryProducer kafkaProducer;
    private SensorIngestionService service;

    @BeforeEach
    void setUp() {
        TestSensorAuthorityResolver resolver = new TestSensorAuthorityResolver();
        resolver.registerScope("sensor-net-01", scope);
        metrics = new IngestionMetrics();
        validator = new IngestionValidator(objectMapper, resolver, metrics);
        watermarkStore = mock(TelemetryWatermarkStore.class);
        kafkaProducer = mock(KafkaTelemetryProducer.class);
        service = new SensorIngestionService(validator, resolver, watermarkStore, kafkaProducer, metrics);
        when(watermarkStore.reserveBatch(any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0));
        when(watermarkStore.claimPublisherLease(any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(PublisherClaimResult.claimed(ownerToken, 1L));
    }

    @Test
    void acceptedNetFlowUsesAuthenticatedTenantAndSensor() throws Exception {
        byte[] raw = batch("b-flow", 1, 1, flowRecord(1, exporterEntityId, tenantId));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch accepted = validator.validateAndExtractSensorBatch(raw, req, scope);
        assertEquals(1, accepted.flows().size());
        CanonicalFlowRecord flow = accepted.flows().get(0);
        assertEquals(tenantId.toString(), flow.tenantId());
        assertEquals("sensor-net-01", flow.sensorId());
        assertEquals(exporterEntityId.toString(), flow.exporterId());

        TelemetryAckResponse ack = service.ingestTelemetry(raw, req, "b-flow", cert());
        assertEquals("ACCEPTED", ack.status());
        ArgumentCaptor<ValidatedTelemetryBatch> published = ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer).publishSensorBatchTransactionally(published.capture());
        assertEquals(tenantId.toString(), published.getValue().flows().get(0).tenantId());
        assertEquals("sensor-net-01", published.getValue().flows().get(0).sensorId());
        verify(watermarkStore).finalizeReservedBatch(
                eq(tenantId), eq("sensor-net-01"), eq("stream-flow-1"), eq(1L), eq(1L), anyString(), eq("b-flow"),
                eq(ownerToken), eq(1L));
    }

    @Test
    void rejectedFlowDoesNotBlockMetricInTheSameBatch() throws Exception {
        byte[] raw = batch(
                "b-mixed",
                1,
                2,
                flowRecord(1, unauthorizedEntityId, tenantId),
                metricRecord(2)
        );
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch accepted = validator.validateAndExtractSensorBatch(raw, req, scope);
        assertTrue(accepted.flows().isEmpty());
        assertEquals(1, accepted.metrics().numericObservations().size());

        TelemetryAckResponse ack = service.ingestTelemetry(raw, req, "b-mixed", cert());
        assertEquals("ACCEPTED", ack.status());
        ArgumentCaptor<ValidatedTelemetryBatch> published = ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer).publishSensorBatchTransactionally(published.capture());
        assertTrue(published.getValue().flows().isEmpty());
        assertEquals(1, published.getValue().metrics().numericObservations().size());
    }

    @Test
    void rejectedFlowOnlyBatchIsAcknowledgedAndLaterMetricStillUploads() throws Exception {
        byte[] rejected = batch("b-bad-flow", 1, 1, flowRecord(1, exporterEntityId, UUID.randomUUID()));
        TelemetryBatchRequest rejectedReq = objectMapper.readValue(rejected, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch dropped = validator.validateAndExtractSensorBatch(rejected, rejectedReq, scope);
        assertTrue(dropped.isEmpty());

        TelemetryAckResponse rejectedAck = service.ingestTelemetry(rejected, rejectedReq, "b-bad-flow", cert());
        assertEquals("ACCEPTED", rejectedAck.status());
        assertEquals(1L, rejectedAck.acceptedThroughSequence());

        byte[] metric = batch("b-metric", 2, 2, metricRecord(2));
        TelemetryBatchRequest metricReq = objectMapper.readValue(metric, TelemetryBatchRequest.class);
        TelemetryAckResponse metricAck = service.ingestTelemetry(metric, metricReq, "b-metric", cert());
        assertEquals("ACCEPTED", metricAck.status());

        ArgumentCaptor<ValidatedTelemetryBatch> published = ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer, times(2)).publishSensorBatchTransactionally(published.capture());
        assertTrue(published.getAllValues().get(0).isEmpty());
        assertEquals(1, published.getAllValues().get(1).metrics().numericObservations().size());
    }

    @Test
    void typedValidatorStillRejectsABadFlowBatch() throws Exception {
        byte[] raw = batch("b-closed", 1, 1, flowRecord(1, unauthorizedEntityId, tenantId));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);
        IngestionException ex = assertThrows(
                IngestionException.class,
                () -> validator.validateAndExtractTyped(raw, req, scope)
        );
        assertEquals("ERR_ENTITY_SCOPE_UNAUTHORIZED", ex.getCode());
    }

    @Test
    void claimedSensorMismatchIsDroppedAndDoesNotPublishFlowIdentity() throws Exception {
        String packet = """
                {"Header":{"Version":5,"Count":1,"SysUptime":10000,"UnixSecs":1700000000,"UnixNsecs":0,"FlowSequence":42,"EngineType":1,"EngineID":2,"SamplingInterval":0},"Records":[{"SrcAddr":[198,51,100,10],"DstAddr":[203,0,113,20],"Input":3,"Output":7,"DPkts":10,"DOctets":1500,"First":5000,"Last":8500,"SrcPort":51500,"DstPort":443,"TCPFlags":24,"Prot":6}]}
                """;
        String envelope = """
                {"schemaVersion":1,"protocol":"NETFLOW_V5","sensorId":"claimed-sensor","tenantId":"%s","exporterEntityId":"%s","receivedAt":"2026-12-28T10:00:00Z","recordCount":1,"packet":%s}
                """.formatted(tenantId, exporterEntityId, packet.trim());
        byte[] raw = batch("b-sensor-claim", 1, 1, recordJson(1, "FLOW", "NETFLOW_V5_PACKET", envelope));
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        ValidatedTelemetryBatch accepted = validator.validateAndExtractSensorBatch(raw, req, scope);
        assertTrue(accepted.isEmpty());

        TelemetryAckResponse ack = service.ingestTelemetry(raw, req, "b-sensor-claim", cert());
        assertEquals("ACCEPTED", ack.status());
        ArgumentCaptor<ValidatedTelemetryBatch> published = ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer).publishSensorBatchTransactionally(published.capture());
        assertTrue(published.getValue().flows().isEmpty());
    }

    @Test
    void badMetricStillRejectsTheSensorBatch() throws Exception {
        String payload = "{"
                + "\"tenantId\":\"" + tenantId + "\","
                + "\"entityId\":\"" + unauthorizedEntityId + "\","
                + "\"collectedAt\":\"2026-12-28T10:00:00Z\","
                + "\"protocol\":\"snmp\","
                + "\"protocolPayload\":{\"metric_id\":\"cpu.util\",\"value\":42.0}"
                + "}";
        String badMetric = "{\"sequence\":2,\"class\":\"METRIC\",\"type\":\"SNMP_OBSERVATION\",\"payload\":" + payload + "}";
        byte[] raw = batch("b-bad-metric", 1, 2, flowRecord(1, exporterEntityId, tenantId), badMetric);
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        IngestionException ex = assertThrows(
                IngestionException.class,
                () -> validator.validateAndExtractSensorBatch(raw, req, scope)
        );
        assertEquals("ERR_ENTITY_SCOPE_UNAUTHORIZED", ex.getCode());
        assertThrows(IngestionException.class, () -> service.ingestTelemetry(raw, req, "b-bad-metric", cert()));
        verify(kafkaProducer, never()).publishSensorBatchTransactionally(any());
        verify(watermarkStore, never()).reserveBatch(
                any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString());
    }

    @Test
    void quarantineFlowIsDroppedOnTheSensorPath() throws Exception {
        String record = recordJson(1, "FLOW", "FLOW_QUARANTINE_UNBOUND", "{\"schemaVersion\":1}");
        byte[] raw = batch("b-quarantine", 1, 1, record);
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);
        ValidatedTelemetryBatch accepted = validator.validateAndExtractSensorBatch(raw, req, scope);
        assertTrue(accepted.isEmpty());
        assertEquals(1L, metrics.getFlowRecordsDropped());
    }

    @Test
    void oversizedFlowRecordIsDroppedAndCountedWithoutBlockingMetricInSameBatch() throws Exception {
        String largePadding = "a".repeat(520 * 1024);
        String oversizedEnvelope = "{\"schemaVersion\":1,\"protocol\":\"IPFIX\",\"sensorId\":\"sensor-net-01\",\"tenantId\":\""
                + tenantId + "\",\"exporterEntityId\":\"" + exporterEntityId
                + "\",\"receivedAt\":\"2026-12-28T10:00:00Z\",\"recordCount\":1,\"packet\":{\"pad\":\"" + largePadding + "\"}}";
        String oversizedFlow = recordJson(1, "FLOW", "IPFIX_PACKET", oversizedEnvelope);
        byte[] raw = batch("b-oversized-mixed", 1, 2, oversizedFlow, metricRecord(2));
        assertTrue(raw.length < IngestionValidator.MAX_BATCH_BYTES);
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        // Fail-closed typed validator still rejects the oversized flow record.
        IngestionException typedEx = assertThrows(IngestionException.class,
                () -> validator.validateAndExtractTyped(raw, req, scope));
        assertEquals("ERR_RECORD_TOO_LARGE", typedEx.getCode());

        // Sensor upload path drops and counts it while accepting and publishing the metric.
        TelemetryAckResponse ack = service.ingestTelemetry(raw, req, "b-oversized-mixed", cert());
        assertEquals("ACCEPTED", ack.status());
        assertEquals(2L, ack.acceptedThroughSequence());
        assertEquals(1L, metrics.getFlowOversizedDropped());
        assertEquals(1L, metrics.getFlowRecordsDropped());

        ArgumentCaptor<ValidatedTelemetryBatch> published = ArgumentCaptor.forClass(ValidatedTelemetryBatch.class);
        verify(kafkaProducer).publishSensorBatchTransactionally(published.capture());
        assertTrue(published.getValue().flows().isEmpty());
        assertEquals(1, published.getValue().metrics().numericObservations().size());
    }

    @Test
    void oversizedFlowOnlyBatchUnderRequestLimitIsAcknowledgedAndCounted() throws Exception {
        String largePadding = "b".repeat(520 * 1024);
        String oversizedEnvelope = "{\"schemaVersion\":1,\"protocol\":\"NETFLOW_V5\",\"sensorId\":\"sensor-net-01\",\"tenantId\":\""
                + tenantId + "\",\"exporterEntityId\":\"" + exporterEntityId
                + "\",\"receivedAt\":\"2026-12-28T10:00:00Z\",\"recordCount\":1,\"packet\":{\"pad\":\"" + largePadding + "\"}}";
        byte[] raw = batch("b-oversized-only", 1, 1, recordJson(1, "FLOW", "NETFLOW_V5_PACKET", oversizedEnvelope));
        assertTrue(raw.length < IngestionValidator.MAX_BATCH_BYTES);
        TelemetryBatchRequest req = objectMapper.readValue(raw, TelemetryBatchRequest.class);

        TelemetryAckResponse ack = service.ingestTelemetry(raw, req, "b-oversized-only", cert());
        assertEquals("ACCEPTED", ack.status());
        assertEquals(1L, ack.acceptedThroughSequence());
        assertEquals(1L, metrics.getFlowOversizedDropped());
        verify(kafkaProducer).publishSensorBatchTransactionally(argThat(ValidatedTelemetryBatch::isEmpty));
    }

    private X509Certificate cert() {
        X509Certificate cert = mock(X509Certificate.class);
        when(cert.getSubjectX500Principal()).thenReturn(new javax.security.auth.x500.X500Principal("CN=sensor-net-01"));
        return cert;
    }

    private String flowRecord(long sequence, UUID exporter, UUID claimedTenant) {
        String packet = """
                {"Header":{"Version":5,"Count":1,"SysUptime":10000,"UnixSecs":1700000000,"UnixNsecs":0,"FlowSequence":42,"EngineType":1,"EngineID":2,"SamplingInterval":0},"Records":[{"SrcAddr":[198,51,100,10],"DstAddr":[203,0,113,20],"Input":3,"Output":7,"DPkts":10,"DOctets":1500,"First":5000,"Last":8500,"SrcPort":51500,"DstPort":443,"TCPFlags":24,"Prot":6}]}
                """;
        String envelope = """
                {"schemaVersion":1,"protocol":"NETFLOW_V5","sensorId":"sensor-net-01","tenantId":"%s","exporterEntityId":"%s","receivedAt":"2026-12-28T10:00:00Z","recordCount":1,"packet":%s}
                """.formatted(claimedTenant, exporter, packet.trim());
        return recordJson(sequence, "FLOW", "NETFLOW_V5_PACKET", envelope);
    }

    private String metricRecord(long sequence) {
        String payload = "{"
                + "\"tenantId\":\"" + tenantId + "\","
                + "\"entityId\":\"" + exporterEntityId + "\","
                + "\"collectedAt\":\"2026-12-28T10:00:00Z\","
                + "\"protocol\":\"snmp\","
                + "\"protocolPayload\":{\"metric_id\":\"cpu.util\",\"value\":42.0}"
                + "}";
        return "{\"sequence\":" + sequence + ",\"class\":\"METRIC\",\"type\":\"SNMP_OBSERVATION\",\"payload\":" + payload + "}";
    }

    private String recordJson(long sequence, String recordClass, String type, String payloadJson) {
        String encoded = Base64.getEncoder().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        return "{\"sequence\":" + sequence + ",\"class\":\"" + recordClass + "\",\"type\":\"" + type
                + "\",\"payload\":\"" + encoded + "\"}";
    }

    private byte[] batch(String batchId, long first, long last, String... records) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String record : records) {
            digest.update(record.getBytes(StandardCharsets.UTF_8));
        }
        String checksum = HexFormat.of().formatHex(digest.digest());
        String json = """
                {"schemaVersion":1,"sensorId":"sensor-net-01","bootEpoch":"stream-flow-1","batchId":"%s","firstSequence":%d,"lastSequence":%d,"checksum":"%s","records":[%s]}
                """.formatted(batchId, first, last, checksum, String.join(",", records));
        return json.getBytes(StandardCharsets.UTF_8);
    }
}
