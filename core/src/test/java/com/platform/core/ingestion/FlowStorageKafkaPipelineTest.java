package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import com.platform.core.ingestion.dto.ValidatedTelemetryBatch;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end EmbeddedKafka verification for Stage 1 flow storage:
 * - consumes telemetry.flow.v1 and writes platform.flow_record_raw
 * - keeps tenant_id and exporter_id as Core published them
 * - retains and delivers records without loss across ClickHouse outage + recovery
 * - advances past bad/poison records without stalling subsequent valid flow records
 */
@SpringJUnitConfig(classes = FlowStorageKafkaPipelineTest.TestConfig.class)
@TestPropertySource(properties = {
        "platform.telemetry.flow.consumer.enabled=true",
        "spring.kafka.producer.transaction-id-prefix=tx-flow-test-"
})
@EmbeddedKafka(
        partitions = 1,
        topics = {KafkaTelemetryProducer.TOPIC_TELEMETRY_FLOW},
        brokerProperties = {
                "transaction.state.log.replication.factor=1",
                "transaction.state.log.min.isr=1",
                "offsets.topic.replication.factor=1"
        }
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class FlowStorageKafkaPipelineTest {

    @Configuration
    @EnableKafka
    static class TestConfig {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }

        @Bean
        IngestionMetrics ingestionMetrics() {
            return new IngestionMetrics();
        }

        @Bean
        StubClickHouseServer stubClickHouseServer() throws IOException {
            return new StubClickHouseServer();
        }

        @Bean
        ClickHouseClient clickHouseClient(
                StubClickHouseServer stubServer,
                ObjectMapper objectMapper,
                IngestionMetrics metrics
        ) {
            return new ClickHouseClient(
                    "127.0.0.1", stubServer.port(), "platform_app", "test-pass", objectMapper, metrics);
        }

        @Bean
        KafkaProperties kafkaProperties(EmbeddedKafkaBroker broker) {
            KafkaProperties props = new KafkaProperties();
            props.setBootstrapServers(List.of(broker.getBrokersAsString()));
            props.getProducer().setKeySerializer(StringSerializer.class);
            props.getProducer().setValueSerializer(StringSerializer.class);
            props.getProducer().setTransactionIdPrefix("tx-flow-test-");
            props.getConsumer().setGroupId("flow-storage-test-group");
            props.getConsumer().setAutoOffsetReset("earliest");
            props.getConsumer().setKeyDeserializer(StringDeserializer.class);
            props.getConsumer().setValueDeserializer(StringDeserializer.class);
            props.getConsumer().getProperties().put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
            return props;
        }

        @Bean
        IngestionKafkaConfiguration ingestionKafkaConfiguration() {
            return new IngestionKafkaConfiguration();
        }

        @Bean
        org.springframework.kafka.core.ProducerFactory<String, String> kafkaProducerFactory(
                IngestionKafkaConfiguration cfg,
                KafkaProperties props
        ) {
            return cfg.kafkaProducerFactory(props);
        }

        @Bean
        KafkaTemplate<String, String> kafkaTemplate(
                org.springframework.kafka.core.ProducerFactory<String, String> producerFactory
        ) {
            return new KafkaTemplate<>(producerFactory);
        }

        @Bean
        ConsumerFactory<String, String> consumerFactory(KafkaProperties props) {
            Map<String, Object> consumerProps = props.buildConsumerProperties(null);
            return new DefaultKafkaConsumerFactory<>(consumerProps);
        }

        @Bean
        org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory<String, String>
        flowKafkaListenerContainerFactory(
                IngestionKafkaConfiguration cfg,
                ConsumerFactory<String, String> consumerFactory
        ) {
            return cfg.flowKafkaListenerContainerFactory(consumerFactory, 50L);
        }

        @Bean
        org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory<String, String>
        telemetryKafkaListenerContainerFactory(
                IngestionKafkaConfiguration cfg,
                ConsumerFactory<String, String> consumerFactory
        ) {
            return cfg.telemetryKafkaListenerContainerFactory(consumerFactory);
        }

        @Bean
        KafkaTelemetryProducer kafkaTelemetryProducer(
                KafkaTemplate<String, String> template,
                ObjectMapper objectMapper,
                IngestionMetrics metrics
        ) {
            return new KafkaTelemetryProducer(template, objectMapper, metrics, 20L);
        }

        @Bean
        ClickHouseTelemetryConsumer clickHouseTelemetryConsumer(
                ClickHouseClient clickHouseClient,
                ObjectMapper objectMapper,
                IngestionMetrics metrics
        ) {
            return new ClickHouseTelemetryConsumer(clickHouseClient, objectMapper, metrics, 2, 10L);
        }
    }

    static final class StubClickHouseServer implements AutoCloseable {
        private final HttpServer server;
        private final AtomicBoolean unavailable = new AtomicBoolean(false);
        private final AtomicInteger attempts = new AtomicInteger(0);
        private final List<String> insertedRows = new CopyOnWriteArrayList<>();

        StubClickHouseServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int attempt = attempts.incrementAndGet();
                if (unavailable.get()) {
                    byte[] resp = "ClickHouse outage".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, resp.length);
                    exchange.getResponseBody().write(resp);
                    exchange.close();
                    return;
                }
                String query = exchange.getRequestURI().getQuery();
                if (query == null || !query.contains("platform.flow_record_raw")) {
                    byte[] resp = ("Unexpected table query: " + query).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400, resp.length);
                    exchange.getResponseBody().write(resp);
                    exchange.close();
                    return;
                }
                for (String line : body.split("\n")) {
                    if (!line.isBlank()) {
                        insertedRows.add(line);
                    }
                }
                byte[] resp = ("ok-" + attempt).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();
        }

        int port() { return server.getAddress().getPort(); }
        void setUnavailable(boolean down) { unavailable.set(down); }
        int attempts() { return attempts.get(); }
        List<String> insertedRows() { return insertedRows; }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Autowired private KafkaTelemetryProducer producer;
    @Autowired private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired private StubClickHouseServer clickHouseServer;
    @Autowired private IngestionMetrics metrics;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void resetServerState() {
        clickHouseServer.setUnavailable(false);
    }

    @Test
    void outageRetriesWithoutLossAndPoisonRecordDoesNotStallValidFlowRecords() throws Exception {
        String tenantA = "018f0e0a-0000-7000-8000-00000000aa01";
        String exporterA = "018f0e0a-0000-7000-8000-00000000ee01";
        String tenantB = "018f0e0a-0000-7000-8000-00000000bb02";
        String exporterB = "018f0e0a-0000-7000-8000-00000000ee02";

        // 1. Sustained ClickHouse outage (> 4 attempts) must retain valid flow record without loss and recover automatically.
        clickHouseServer.setUnavailable(true);
        CanonicalFlowRecord outageFlow = sampleFlow(tenantA, exporterA, "seq-outage-recover");
        producer.publishSensorBatchTransactionally(new ValidatedTelemetryBatch(
                new TelemetryObservationBatch(List.of(), List.of()), List.of(outageFlow)));

        awaitCondition(Duration.ofSeconds(10),
                () -> clickHouseServer.attempts() >= 4 && metrics.isConsumerDegraded());
        assertTrue(clickHouseServer.insertedRows().isEmpty());

        clickHouseServer.setUnavailable(false);
        awaitCondition(Duration.ofSeconds(10), () -> clickHouseServer.insertedRows().size() == 1);
        awaitCondition(Duration.ofSeconds(5), () -> !metrics.isConsumerDegraded());

        // 2. Poison/bad flow records on the same partition must NOT stall subsequent valid records.
        kafkaTemplate.executeInTransaction(ops -> {
            ops.send(KafkaTelemetryProducer.TOPIC_TELEMETRY_FLOW, "bad-1", "{corrupt-json").join();
            ops.send(KafkaTelemetryProducer.TOPIC_TELEMETRY_FLOW, "bad-2", "{\"tenantId\":\"only-tenant\"}").join();
            return true;
        });

        CanonicalFlowRecord afterPoisonFlow = sampleFlow(tenantB, exporterB, "seq-after-poison");
        producer.publishSensorBatchTransactionally(new ValidatedTelemetryBatch(
                new TelemetryObservationBatch(List.of(), List.of()), List.of(afterPoisonFlow)));

        awaitCondition(Duration.ofSeconds(10), () -> clickHouseServer.insertedRows().size() == 2);
        awaitCondition(Duration.ofSeconds(5), () -> metrics.getConsumerPoisonEvents() == 2);

        List<JsonNode> persisted = clickHouseServer.insertedRows().stream()
                .map(line -> {
                    try {
                        return objectMapper.readTree(line);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                })
                .collect(Collectors.toList());

        assertEquals(Set.of("seq-outage-recover", "seq-after-poison"),
                persisted.stream().map(n -> n.get("sequence_id").asText()).collect(Collectors.toSet()));
        assertTrue(persisted.stream().anyMatch(n ->
                tenantA.equals(n.get("tenant_id").asText())
                        && exporterA.equals(n.get("exporter_id").asText())
                        && "seq-outage-recover".equals(n.get("sequence_id").asText())));
        assertTrue(persisted.stream().anyMatch(n ->
                tenantB.equals(n.get("tenant_id").asText())
                        && exporterB.equals(n.get("exporter_id").asText())
                        && "seq-after-poison".equals(n.get("sequence_id").asText())));
        assertFalse(metrics.isConsumerDegraded());
    }

    private static CanonicalFlowRecord sampleFlow(String tenantId, String exporterId, String sequenceId) {
        return new CanonicalFlowRecord(
                tenantId, exporterId, 258L, "eth0", "sensor-1", sequenceId, "NETFLOW_V5",
                Instant.parse("2026-12-31T15:00:00Z"),
                Instant.parse("2026-12-31T15:00:01Z"),
                "198.51.100.10", "203.0.113.20", 12345, 443, 6, 1L, 2L,
                2048L, 16L, 1L, 16,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_UNKNOWN,
                null, null, 0, 1
        );
    }

    private static void awaitCondition(Duration timeout, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        fail("Timed out waiting for condition after " + timeout);
    }
}
