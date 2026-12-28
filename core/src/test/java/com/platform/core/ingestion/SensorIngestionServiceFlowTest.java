package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.authority.TestSensorAuthorityResolver;
import com.platform.core.ingestion.dto.TelemetryAckResponse;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.ingestion.replay.TelemetryWatermarkStore;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.security.auth.x500.X500Principal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SensorIngestionServiceFlowTest {

    @Test
    @SuppressWarnings("unchecked")
    void testIngestFlowBatchPublishesToFlowTopicAndFinalizesWatermark() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
        UUID tenantId = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
        UUID entityId = UUID.fromString("018f0e0a-0000-7000-8000-000000000011");
        SensorScope scope = new SensorScope("sensor-net-01", tenantId, null, Set.of(entityId), false);

        TestSensorAuthorityResolver authorityResolver = new TestSensorAuthorityResolver();
        authorityResolver.registerScope("sensor-net-01", scope);

        IngestionMetrics metrics = new IngestionMetrics();
        IngestionValidator validator = new IngestionValidator(objectMapper, authorityResolver, metrics);
        TelemetryWatermarkStore watermarkStore = mock(TelemetryWatermarkStore.class);
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.isTransactional()).thenReturn(true);
        KafkaTelemetryProducer producer = new KafkaTelemetryProducer(kafkaTemplate, objectMapper, metrics, 2, "telemetry.flow.v1");

        SensorIngestionService service = new SensorIngestionService(
                validator, authorityResolver, watermarkStore, producer, metrics
        );

        String envelope = String.format("""
                {
                  "schemaVersion": 1,
                  "protocol": "NETFLOW_V5",
                  "sensorId": "sensor-net-01",
                  "tenantId": "%s",
                  "exporterEntityId": "%s",
                  "receivedAt": "2026-12-28T10:00:00Z",
                  "recordCount": 1,
                  "packet": {
                    "Header": {"UnixSecs": 1700000000, "SamplingInterval": 0},
                    "Records": [{"SrcAddr":[198,51,100,5],"DstAddr":[203,0,113,6],"SrcPort":1000,"DstPort":443,"Prot":6,"DOctets":500,"DPkts":5}]
                  }
                }
                """, tenantId, entityId);
        String encoded = Base64.getEncoder().encodeToString(envelope.getBytes(StandardCharsets.UTF_8));
        String recJson = "{\"sequence\":1,\"class\":\"FLOW\",\"type\":\"NETFLOW_V5_PACKET\",\"payload\":\"" + encoded + "\"}";
        String checksum = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(recJson.getBytes(StandardCharsets.UTF_8)));
        byte[] rawBody = String.format(
                "{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"s1\",\"batchId\":\"b1\",\"firstSequence\":1,\"lastSequence\":1,\"checksum\":\"%s\",\"records\":[%s]}",
                checksum, recJson).getBytes(StandardCharsets.UTF_8);
        TelemetryBatchRequest request = objectMapper.readValue(rawBody, TelemetryBatchRequest.class);

        when(watermarkStore.reserveBatch(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(ReplayReservation.reserved(0L));
        UUID owner = UUID.randomUUID();
        when(watermarkStore.claimPublisherLease(any(), any(), any(), anyLong(), anyLong(), any(), any()))
                .thenReturn(PublisherClaimResult.claimed(owner, 1L));

        KafkaOperations<String, String> ops = mock(KafkaOperations.class);
        when(ops.send(eq("telemetry.flow.v1"), anyString(), contains("\"srcIp\":\"198.51.100.5\"")))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(kafkaTemplate.executeInTransaction(any())).thenAnswer(inv -> {
            KafkaOperations.OperationsCallback<String, String, Object> cb = inv.getArgument(0);
            return cb.doInOperations(ops);
        });

        X509Certificate cert = mock(X509Certificate.class);
        when(cert.getSubjectX500Principal()).thenReturn(new X500Principal("CN=sensor-net-01"));

        TelemetryAckResponse ack = service.ingestTelemetry(rawBody, request, "b1", cert);
        assertEquals("ACCEPTED", ack.status());
        assertEquals(1L, ack.acceptedThroughSequence());
        verify(ops, times(1)).send(eq("telemetry.flow.v1"), anyString(), contains("\"observedBytes\":500"));
        verify(watermarkStore, times(1)).finalizeReservedBatch(eq(tenantId), eq("sensor-net-01"),
                eq("s1"), eq(1L), eq(1L), eq(checksum), eq("b1"), eq(owner), eq(1L));
    }
}
