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
    void partitionLimitCodeIsPermanentAndBadClocksAreSkipped() throws Exception {
        List<CanonicalFlowRecord> rows = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            Instant t = now.plus(Duration.ofDays(i));
            rows.add(flow(tenantA, "s" + i, t, t));
        }
        RuntimeException e = assertThrows(ClickHouseClient.ClickHouseRejectedRecordException.class,
                () -> client.insertFlowBatch(rows));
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

    private String count(String tenant) throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(baseUrl))
                .header("Authorization", auth)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "SELECT count() FROM platform.flow_record WHERE tenant_id = '" + tenant + "'"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return r.body().trim();
    }
}
