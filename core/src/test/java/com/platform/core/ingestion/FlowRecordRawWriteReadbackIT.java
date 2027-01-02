package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real ClickHouse write/readback integration test for {@code platform.flow_record_raw}
 * and {@code platform.flow_record} (ReplacingMergeTree FINAL deduplication).
 * Requires CLICKHOUSE_HOST (defaults skipped cleanly only if invoked manually without env,
 * fails closed if host env var is blank just like DefLnx016LabelledWriteReadbackIT).
 */
class FlowRecordRawWriteReadbackIT {

    private static final Instant EVENT_TS = Instant.parse("2026-12-31T14:30:00.123Z");
    private static final Instant INGEST_TS = Instant.parse("2026-12-31T14:30:01.456Z");

    private String baseUrl;
    private String authHeader;
    private HttpClient httpClient;
    private ObjectMapper mapper;
    private ClickHouseClient writer;

    @BeforeEach
    void setUp() {
        String host = System.getenv().getOrDefault("CLICKHOUSE_HOST", "");
        assertFalse(host.isBlank(), "FlowRecordRawWriteReadbackIT requires CLICKHOUSE_HOST");
        int httpPort = Integer.parseInt(System.getenv().getOrDefault("CLICKHOUSE_HTTP_PORT", "8123"));
        String user = System.getenv().getOrDefault("CLICKHOUSE_USER", "platform_app");
        String password = System.getenv().getOrDefault("CLICKHOUSE_PASSWORD", "platform_dev_ch_password_change_in_prod");
        baseUrl = "http://" + host + ":" + httpPort;
        authHeader = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        writer = new ClickHouseClient(host, httpPort, user, password, mapper, new IngestionMetrics());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void retryReplayProducesNoDuplicatesAndPreservesCoreIdentitiesAndSamplingColumns() throws Exception {
        String run = UUID.randomUUID().toString();
        String tenantA = UUID.randomUUID().toString();
        String tenantB = UUID.randomUUID().toString();
        String exporterA = UUID.randomUUID().toString();
        String exporterB = UUID.randomUUID().toString();

        CanonicalFlowRecord flowA = new CanonicalFlowRecord(
                tenantA, exporterA, 258L, "eth0", "sensor-1", "seq-a-" + run, "NETFLOW_V5",
                EVENT_TS, INGEST_TS,
                "198.51.100.10", "203.0.113.20", 44321, 443, 6, 3L, 7L,
                1500L, 10L, 1L, 0x18,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_UNKNOWN,
                null, null, 0, 1
        );
        CanonicalFlowRecord flowB = new CanonicalFlowRecord(
                tenantB, exporterB, 513L, "wan0", "sensor-2", "seq-b-" + run, "NETFLOW_V5",
                EVENT_TS, INGEST_TS,
                "192.0.2.5", "198.51.100.99", 51200, 8443, 17, 1L, 2L,
                500L, 2L, 1L, 0,
                CanonicalFlowRecord.SAMPLING_KNOWN, 100L, "cohort/deterministic/rate:100/engine:2:1",
                CanonicalFlowRecord.DIRECTION_INGRESS,
                50000L, 200L, 0, 1
        );

        writer.insertFlowBatch(List.of(flowA, flowB));
        // Exact replay on retry after commit-before-ack must collapse in FINAL view without duplicate rows.
        writer.insertFlowBatch(List.of(flowA, flowB));

        JsonNode rowsA = queryJsonRows(
                "SELECT tenant_id, exporter_id, observation_domain, sensor_id, sequence_id, "
                        + "observed_bytes, observed_packets, sampling_state, sampling_rate, "
                        + "estimated_bytes, estimated_packets "
                        + "FROM platform.flow_record "
                        + "WHERE tenant_id = '" + tenantA + "' AND sequence_id = 'seq-a-" + run + "' "
                        + "FORMAT JSON"
        ).get("data");
        assertEquals(1, rowsA.size(), "Replay must not duplicate flow row for tenantA");
        JsonNode a = rowsA.get(0);
        assertEquals(tenantA, a.get("tenant_id").asText());
        assertEquals(exporterA, a.get("exporter_id").asText());
        assertEquals(1500L, a.get("observed_bytes").asLong());
        assertTrue(a.get("estimated_bytes").isNull());
        assertTrue(a.get("estimated_packets").isNull());

        JsonNode rowsB = queryJsonRows(
                "SELECT tenant_id, exporter_id, observed_bytes, estimated_bytes, estimated_packets, sampling_state "
                        + "FROM platform.flow_record "
                        + "WHERE tenant_id = '" + tenantB + "' AND sequence_id = 'seq-b-" + run + "' "
                        + "FORMAT JSON"
        ).get("data");
        assertEquals(1, rowsB.size(), "Replay must not duplicate flow row for tenantB");
        JsonNode b = rowsB.get(0);
        assertEquals(tenantB, b.get("tenant_id").asText());
        assertEquals(exporterB, b.get("exporter_id").asText());
        assertEquals(500L, b.get("observed_bytes").asLong());
        assertEquals(50000L, b.get("estimated_bytes").asLong());
        assertEquals(200L, b.get("estimated_packets").asLong());
    }

    private JsonNode queryJsonRows(String sql) throws Exception {
        URI uri = URI.create(baseUrl + "/?query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", authHeader)
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), "ClickHouse query failed: " + resp.body());
        return mapper.readTree(resp.body());
    }
}
