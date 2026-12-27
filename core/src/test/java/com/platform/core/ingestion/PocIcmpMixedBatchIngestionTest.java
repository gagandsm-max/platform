package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.replay.PublisherClaimResult;
import com.platform.core.ingestion.replay.ReplayReservation;
import com.platform.core.ingestion.replay.TelemetryWatermarkStore;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * POC verification for Issue #218 / AVL-01 / AVL-02A..02D:
 * verifies icmp_observation_v1 alone and in a mixed SNMP + ICMP Sensor batch.
 */
class PocIcmpMixedBatchIngestionTest {

    private static final String TENANT = "11111111-1111-1111-1111-111111111111";
    private static final String ENTITY = "22222222-2222-2222-2222-222222222222";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final SensorScope scope = new SensorScope(
            "sensor-net-01", UUID.fromString(TENANT), null, Set.of(UUID.fromString(ENTITY)), false);

    private record Sent(String topic, String key, String value) {}

    private ObjectNode snmpRecord(long sequence) throws Exception {
        String json = """
                {
                  "sequence": %d,
                  "class": "METRIC",
                  "type": "SNMP_OBSERVATION_BATCH",
                  "payload": {
                    "tenantId": "%s",
                    "entityId": "%s",
                    "collectedAt": "2026-12-14T08:00:00Z",
                    "quality": "GOOD",
                    "protocol": "snmp",
                    "protocolPayload": {
                      "observations": [
                        {"oid": ".1.3.6.1.2.1.2.2.1.8.1", "status": "VALUE", "value": {"kind": "INTEGER", "integer": 1}},
                        {"oid": ".1.3.6.1.2.1.31.1.1.1.6.1", "status": "VALUE", "value": {"kind": "COUNTER64", "counter64": "18446744073709551600"}}
                      ]
                    }
                  }
                }
                """.formatted(sequence, TENANT, ENTITY);
        return (ObjectNode) mapper.readTree(json);
    }

    private ObjectNode icmpCollectedRecord(long sequence) throws Exception {
        String json = """
                {
                  "sequence": %d,
                  "class": "METRIC",
                  "type": "icmp_observation_v1",
                  "payload": {
                    "schemaVersion": 1,
                    "batchId": "icmp-ok-%d",
                    "recordType": "icmp_observation_v1",
                    "collectedAt": "2026-12-14T08:00:00Z",
                    "sensorId": "sensor-net-01",
                    "tenantId": "%s",
                    "entityId": "%s",
                    "job": {"jobId": "job-1", "assignmentKey": "assign-icmp", "assignmentVersion": 1, "attempt": 1},
                    "protocol": "ICMP",
                    "protocolVersion": "4",
                    "operation": "ECHO",
                    "status": "COLLECTED",
                    "quality": "GOOD",
                    "protocolSchemaVersion": 1,
                    "protocolPayload": {
                      "schemaVersion": 1,
                      "target": "192.0.2.1",
                      "ipVersion": 4,
                      "source": "SENSOR_PING_SOCKET",
                      "startedAt": "2026-12-14T07:59:59Z",
                      "completedAt": "2026-12-14T08:00:00Z",
                      "requestedSamples": 2,
                      "received": 2,
                      "packetLossPct": 0.0,
                      "minRttMicros": 1000,
                      "avgRttMicros": 1500,
                      "maxRttMicros": 2000,
                      "samples": [
                        {"sequence": 1, "success": true, "rttMicros": 1000},
                        {"sequence": 2, "success": true, "rttMicros": 2000}
                      ]
                    }
                  }
                }
                """.formatted(sequence, sequence, TENANT, ENTITY);
        return (ObjectNode) mapper.readTree(json);
    }

    private ObjectNode icmpFailedRecord(long sequence) throws Exception {
        String json = """
                {
                  "sequence": %d,
                  "class": "METRIC",
                  "type": "icmp_observation_v1",
                  "payload": {
                    "schemaVersion": 1,
                    "batchId": "icmp-fail-%d",
                    "recordType": "icmp_observation_v1",
                    "collectedAt": "2026-12-14T08:00:30Z",
                    "sensorId": "sensor-net-01",
                    "tenantId": "%s",
                    "entityId": "%s",
                    "job": {"jobId": "job-2", "assignmentKey": "assign-icmp", "assignmentVersion": 1, "attempt": 1},
                    "protocol": "ICMP",
                    "protocolVersion": "4",
                    "operation": "ECHO",
                    "status": "COLLECTION_FAILED",
                    "quality": "UNKNOWN",
                    "protocolSchemaVersion": 1,
                    "protocolPayload": {
                      "schemaVersion": 1,
                      "target": "192.0.2.1",
                      "ipVersion": 4,
                      "source": "SENSOR_PING_SOCKET",
                      "startedAt": "2026-12-14T08:00:29Z",
                      "completedAt": "2026-12-14T08:00:30Z",
                      "received": 0,
                      "errorCode": "ICMP_DEADLINE_EXCEEDED"
                    }
                  }
                }
                """.formatted(sequence, sequence, TENANT, ENTITY);
        return (ObjectNode) mapper.readTree(json);
    }

    private TelemetryBatchRequest buildBatch(String batchId, List<JsonNode> records) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (JsonNode r : records) {
            digest.update(mapper.writeValueAsBytes(r));
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return new TelemetryBatchRequest(
                1, scope.sensorId(), "boot-1", batchId, 1, records.size(), hex.toString(), records);
    }

    @SuppressWarnings("unchecked")
    private KafkaTelemetryProducer mockProducer(List<Sent> sent, AtomicInteger txCount) {
        KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
        KafkaOperations<String, String> ops = mock(KafkaOperations.class);
        when(template.isTransactional()).thenReturn(true);
        when(ops.send(anyString(), anyString(), anyString())).thenAnswer(call -> {
            sent.add(new Sent(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
            return CompletableFuture.completedFuture(null);
        });
        when(template.executeInTransaction(any())).thenAnswer(call -> {
            txCount.incrementAndGet();
            KafkaOperations.OperationsCallback<String, String, Object> cb = call.getArgument(0);
            return cb.doInOperations(ops);
        });
        return new KafkaTelemetryProducer(template, mapper, new IngestionMetrics(), 5);
    }

    private SensorIngestionService service(TelemetryWatermarkStore store, KafkaTelemetryProducer producer) {
        SensorAuthorityResolver auth = mock(SensorAuthorityResolver.class);
        when(auth.resolve(any())).thenReturn(scope);
        return new SensorIngestionService(
                new IngestionValidator(mapper, auth), auth, store, producer, new IngestionMetrics());
    }

    @Test
    void icmpOnlyBatchAcceptsCollectedAndCollectionFailed() throws Exception {
        var sent = new ArrayList<Sent>();
        var tx = new AtomicInteger();
        var store = mock(TelemetryWatermarkStore.class);
        when(store.reserveBatch(any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0));
        when(store.claimPublisherLease(any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(PublisherClaimResult.claimed(UUID.randomUUID(), 1));

        var req = buildBatch("icmp-only", List.of(icmpCollectedRecord(1), icmpFailedRecord(2)));
        var ack = service(store, mockProducer(sent, tx))
                .ingestTelemetry(mapper.writeValueAsBytes(req), req, req.batchId(), mock(X509Certificate.class));

        assertEquals(2L, ack.acceptedThroughSequence());
        assertEquals(1, tx.get());
        assertEquals(2, sent.size());
        assertTrue(sent.stream().allMatch(s -> "telemetry.event.v1".equals(s.topic())));
        verify(store).finalizeReservedBatch(any(), anyString(), anyString(), eq(1L), eq(2L), anyString(), anyString(), any(), eq(1L));
    }

    @Test
    void mixedSnmpAndIcmpBatchAcceptedAtomicallyAndPersistsAllFamilies() throws Exception {
        var sent = new ArrayList<Sent>();
        var tx = new AtomicInteger();
        var store = mock(TelemetryWatermarkStore.class);
        when(store.reserveBatch(any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(ReplayReservation.reserved(0));
        when(store.claimPublisherLease(any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(PublisherClaimResult.claimed(UUID.randomUUID(), 1));

        var req = buildBatch("mixed-snmp-icmp", List.of(snmpRecord(1), icmpCollectedRecord(2)));
        var ack = service(store, mockProducer(sent, tx))
                .ingestTelemetry(mapper.writeValueAsBytes(req), req, req.batchId(), mock(X509Certificate.class));

        assertEquals(2L, ack.acceptedThroughSequence());
        assertEquals(1, tx.get());
        assertEquals(3, sent.size()); // 1 numeric + 1 counter64 + 1 typed ICMP

        List<String> queries = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try {
                queries.add(ex.getRequestURI().getRawQuery());
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(200, -1);
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            var writer = new ClickHouseClient("127.0.0.1", server.getAddress().getPort(),
                    "u", "p", mapper, new IngestionMetrics());
            var consumer = new ClickHouseTelemetryConsumer(writer, mapper, new IngestionMetrics(), 1, 0);
            for (Sent s : sent) {
                Acknowledgment offsetAck = mock(Acknowledgment.class);
                consumer.consume(new ConsumerRecord<>(s.topic(), 0, 1, s.key(), s.value()), offsetAck);
                verify(offsetAck).acknowledge();
            }
            assertEquals(3, queries.size());
            assertTrue(queries.stream().anyMatch(q -> q.contains("metric_numeric_raw")));
            assertTrue(queries.stream().anyMatch(q -> q.contains("metric_counter_raw")));
            assertTrue(queries.stream().anyMatch(q -> q.contains("icmp_observation_raw")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void malformedMixedBatchRejectsAtomicallyWithoutReservation() throws Exception {
        var store = mock(TelemetryWatermarkStore.class);
        ObjectNode badIcmp = icmpCollectedRecord(2);
        ((ObjectNode) badIcmp.path("payload")).put("recordType", "bogus_type");
        var req = buildBatch("mixed-bad", List.of(snmpRecord(1), badIcmp));
        var svc = service(store, mockProducer(new ArrayList<>(), new AtomicInteger()));

        assertThrows(IngestionException.class, () ->
                svc.ingestTelemetry(mapper.writeValueAsBytes(req), req, req.batchId(), mock(X509Certificate.class)));
        verifyNoInteractions(store);
    }
}
