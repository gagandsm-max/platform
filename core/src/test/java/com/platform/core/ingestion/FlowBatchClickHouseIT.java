package com.platform.core.ingestion;

import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.kafka.support.Acknowledgment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.platform.core.ingestion.FlowBatchResilienceTest.MAPPER;
import static com.platform.core.ingestion.FlowBatchResilienceTest.flow;
import static com.platform.core.ingestion.FlowBatchResilienceTest.record;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Runs flow batch storage against a real ClickHouse. Invoked by tests/run-labelled-clickhouse-readback-test.sh. */
class FlowBatchClickHouseIT {

    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private final String tenantA = UUID.randomUUID().toString();
    private final String tenantB = UUID.randomUUID().toString();
    private final IngestionMetrics metrics = new IngestionMetrics();
    private final Acknowledgment ack = mock(Acknowledgment.class);
    private String baseUrl;
    private String auth;
    private ClickHouseClient client;
    private ClickHouseTelemetryConsumer consumer;

    @BeforeEach
    void setUp() {
        String host = System.getenv().getOrDefault("CLICKHOUSE_HOST", "");
        assertFalse(host.isBlank(), "CLICKHOUSE_HOST is required");
        int port = Integer.parseInt(System.getenv().getOrDefault("CLICKHOUSE_HTTP_PORT", "8123"));
        String user = System.getenv("CLICKHOUSE_USER");
        String password = System.getenv("CLICKHOUSE_PASSWORD");
        baseUrl = "http://" + host + ":" + port;
        auth = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        client = new ClickHouseClient(host, port, user, password, MAPPER, metrics);
        consumer = new ClickHouseTelemetryConsumer(client, MAPPER, metrics, 2, 10);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void batchOverHundredEventDaysIsStored() throws Exception {
        consumer.consumeFlow(FlowBatchResilienceTest.manyDays(tenantA, tenantB, now, 101), ack);
        verify(ack).acknowledge();
        assertEquals("101", count(tenantA));
        assertEquals("1", count(tenantB));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void partitionLimitCodeIsRetryableAndBadClocksAreSkipped() throws Exception {
        List<CanonicalFlowRecord> rows = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            Instant t = now.plus(Duration.ofDays(i));
            rows.add(flow(tenantA, "s" + i, t, t));
        }
        RuntimeException e = assertThrows(RuntimeException.class, () -> client.insertFlowBatch(rows));
        assertEquals(RuntimeException.class, e.getClass());
        assertTrue(e.getMessage().endsWith("code 252"), e.getMessage());
        assertTrue(client.flowTableAcceptsInserts());

        Instant beyond = Instant.parse("+10000-01-01T00:00:00Z");
        consumer.consumeFlow(List.<ConsumerRecord<String, String>>of(
                record(flow(tenantA, "beyond", beyond, beyond), 0, now),
                record(flow(tenantA, "\uD800", now, now), 1, now),
                record(flow(tenantB, "ok", now, now), 2, now)), ack);
        verify(ack).acknowledge();
        assertEquals(2L, metrics.getConsumerPoisonEvents());
        assertEquals("1", count(tenantB));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void tooManyPartsHoldsOffsetUntilClickHouseRecovers() throws Exception {
        String table = "platform.flow_record_raw";
        List<ConsumerRecord<String, String>> batch = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            batch.add(record(flow(tenantB, "held-" + i, now, now), i, now));
        }
        query("SYSTEM STOP MERGES " + table);
        try {
            for (int i = 0; i < 4; i++) {
                client.insertFlowBatch(List.of(flow(tenantA, "fill-" + i, now, now)));
            }
            query("ALTER TABLE " + table + " MODIFY SETTING parts_to_delay_insert = 2, parts_to_throw_insert = 3");
            for (List<ConsumerRecord<String, String>> poll : List.of(batch, batch.subList(0, 1))) {
                RuntimeException e = assertThrows(RuntimeException.class, () -> consumer.consumeFlow(poll, ack));
                assertTrue(e.getCause().getMessage().endsWith("code 252"), e.getCause().getMessage());
            }
            verify(ack, never()).acknowledge();
            assertEquals(0L, metrics.getConsumerPoisonEvents());
            assertEquals("0", count(tenantB));
        } finally {
            try {
                query("ALTER TABLE " + table + " RESET SETTING parts_to_delay_insert, parts_to_throw_insert");
            } finally {
                query("SYSTEM START MERGES " + table);
            }
        }
        consumer.consumeFlow(batch, ack);
        verify(ack).acknowledge();
        assertEquals("20", count(tenantB));
    }

    private String count(String tenant) throws Exception {
        return query("SELECT count() FROM platform.flow_record WHERE tenant_id = '" + tenant + "'");
    }

    private String query(String sql) throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(baseUrl))
                .header("Authorization", auth)
                .POST(HttpRequest.BodyPublishers.ofString(sql))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return r.body().trim();
    }
}
