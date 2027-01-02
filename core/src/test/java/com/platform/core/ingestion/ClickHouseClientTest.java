package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ClickHouseClientTest {

    private HttpServer server;
    private int port;
    private ObjectMapper objectMapper;
    private IngestionMetrics metrics;
    private ClickHouseClient client;
    private final AtomicInteger statusCode = new AtomicInteger(200);
    private final List<String> recordedQueries = new CopyOnWriteArrayList<>();
    private final List<String> recordedBodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            recordedQueries.add(exchange.getRequestURI().getQuery());
            recordedBodies.add(new String(reqBytes, StandardCharsets.UTF_8));
            int code = statusCode.get();
            byte[] resp = code == 200 ? "ok".getBytes(StandardCharsets.UTF_8)
                    : "error".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        port = server.getAddress().getPort();

        objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        metrics = new IngestionMetrics();
        client = new ClickHouseClient("127.0.0.1", port, "platform_app", "test-pass", objectMapper, metrics);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void insertFlowBatchWritesCanonicalColumnsAndPreservesCoreIdentities() throws Exception {
        String tenantA = "018f0e0a-0000-7000-8000-000000000011";
        String exporterA = "018f0e0a-0000-7000-8000-0000000000a1";
        String tenantB = "018f0e0a-0000-7000-8000-000000000022";
        String exporterB = "018f0e0a-0000-7000-8000-0000000000b2";

        CanonicalFlowRecord unsampled = new CanonicalFlowRecord(
                tenantA, exporterA, 258L, "eth0", "sensor-edge-01", "seq-1", "NETFLOW_V5",
                Instant.parse("2026-12-31T10:00:00.123Z"),
                Instant.parse("2026-12-31T10:00:01.456Z"),
                "198.51.100.10", "203.0.113.20", 44321, 443, 6, 3L, 7L,
                15000L, 12L, 1L, 0x18,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_INGRESS,
                null, null, 0, 1
        );
        CanonicalFlowRecord sampled = new CanonicalFlowRecord(
                tenantB, exporterB, 513L, "wan0", "sensor-edge-02", "seq-2", "NETFLOW_V5",
                Instant.parse("2026-12-31T10:05:00.000Z"),
                Instant.parse("2026-12-31T10:05:01.000Z"),
                "192.0.2.5", "198.51.100.99", 51200, 8443, 17, 1L, 2L,
                500L, 2L, 1L, 0,
                CanonicalFlowRecord.SAMPLING_KNOWN, 100L, "cohort/deterministic/rate:100/engine:2:1",
                CanonicalFlowRecord.DIRECTION_EGRESS,
                50000L, 200L, 0, 1
        );

        client.insertFlowBatch(List.of(unsampled, sampled));

        assertEquals(1, recordedQueries.size());
        assertEquals("query=INSERT+INTO+platform.flow_record_raw+FORMAT+JSONEachRow", recordedQueries.get(0));

        String[] lines = recordedBodies.get(0).trim().split("\n");
        assertEquals(2, lines.length);

        JsonNode row0 = objectMapper.readTree(lines[0]);
        assertEquals(tenantA, row0.get("tenant_id").asText());
        assertEquals(exporterA, row0.get("exporter_id").asText());
        assertEquals(258L, row0.get("observation_domain").asLong());
        assertEquals("eth0", row0.get("ingress_context_id").asText());
        assertEquals("sensor-edge-01", row0.get("sensor_id").asText());
        assertEquals("seq-1", row0.get("sequence_id").asText());
        assertEquals("NETFLOW_V5", row0.get("protocol").asText());
        assertEquals("2026-12-31 10:00:00.123", row0.get("event_time").asText());
        assertEquals("2026-12-31 10:00:01.456", row0.get("ingest_time").asText());
        assertEquals("198.51.100.10", row0.get("src_ip").asText());
        assertEquals("203.0.113.20", row0.get("dst_ip").asText());
        assertEquals(44321, row0.get("src_port").asInt());
        assertEquals(443, row0.get("dst_port").asInt());
        assertEquals(6, row0.get("proto").asInt());
        assertEquals(3L, row0.get("in_if").asLong());
        assertEquals(7L, row0.get("out_if").asLong());
        assertEquals(15000L, row0.get("observed_bytes").asLong());
        assertEquals(12L, row0.get("observed_packets").asLong());
        assertEquals(1L, row0.get("flow_count").asLong());
        assertEquals(0x18, row0.get("tcp_flags").asInt());
        assertEquals(CanonicalFlowRecord.SAMPLING_UNSAMPLED, row0.get("sampling_state").asText());
        assertEquals(1L, row0.get("sampling_rate").asLong());
        assertEquals("cohort/unsampled", row0.get("sampling_cohort_id").asText());
        assertEquals(CanonicalFlowRecord.DIRECTION_INGRESS, row0.get("direction").asText());
        assertTrue(row0.get("estimated_bytes").isNull());
        assertTrue(row0.get("estimated_packets").isNull());
        assertEquals(0, row0.get("template_id").asInt());
        assertEquals(1, row0.get("quality").asInt());

        JsonNode row1 = objectMapper.readTree(lines[1]);
        assertEquals(tenantB, row1.get("tenant_id").asText());
        assertEquals(exporterB, row1.get("exporter_id").asText());
        assertEquals(500L, row1.get("observed_bytes").asLong());
        assertEquals(50000L, row1.get("estimated_bytes").asLong());
        assertEquals(200L, row1.get("estimated_packets").asLong());
        assertEquals(2L, metrics.getClickHouseInserts());
        assertEquals(0L, metrics.getClickHouseFailures());
    }

    @Test
    void emptyFlowBatchIsNoOp() throws Exception {
        client.insertFlowBatch(List.of());
        client.insertFlowBatch(null);
        assertTrue(recordedQueries.isEmpty());
    }

    @Test
    void rejectsOutOfRangeUnsignedColumnBeforeHttpPost() {
        CanonicalFlowRecord badPort = new CanonicalFlowRecord(
                "tenant-1", "exporter-1", 1L, "default", "sensor-1", "seq-bad", "NETFLOW_V5",
                Instant.now(), Instant.now(), "198.51.100.1", "203.0.113.2",
                70000, 443, 6, 0L, 0L, 100L, 1L, 1L, 0,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_UNKNOWN, null, null, 0, 1
        );

        assertThrows(IllegalArgumentException.class, () -> client.insertFlowBatch(List.of(badPort)));
        assertTrue(recordedQueries.isEmpty());
    }

    @Test
    void mapsHttp400ToPermanentRejectionAndHttp503ToTransientFailure() {
        CanonicalFlowRecord valid = new CanonicalFlowRecord(
                "tenant-1", "exporter-1", 1L, "default", "sensor-1", "seq-1", "NETFLOW_V5",
                Instant.now(), Instant.now(), "198.51.100.1", "203.0.113.2",
                12345, 443, 6, 0L, 0L, 100L, 1L, 1L, 0,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_UNKNOWN, null, null, 0, 1
        );

        statusCode.set(400);
        assertThrows(ClickHouseClient.ClickHouseRejectedRecordException.class,
                () -> client.insertFlowBatch(List.of(valid)));

        statusCode.set(503);
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> client.insertFlowBatch(List.of(valid)));
        assertFalse(ex instanceof ClickHouseClient.ClickHouseRejectedRecordException);
        assertEquals(2L, metrics.getClickHouseFailures());
    }
}
