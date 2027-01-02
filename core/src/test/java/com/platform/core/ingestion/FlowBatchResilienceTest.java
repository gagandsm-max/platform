package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class FlowBatchResilienceTest {

    static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final Instant NOW = Instant.parse("2026-12-31T12:00:00Z");

    private ClickHouseClient client;
    private IngestionMetrics metrics;
    private ClickHouseTelemetryConsumer consumer;
    private Acknowledgment ack;
    private final List<List<CanonicalFlowRecord>> stored = new ArrayList<>();
    private HttpServer server;

    @BeforeEach
    void setUp() {
        client = mock(ClickHouseClient.class);
        metrics = new IngestionMetrics();
        consumer = new ClickHouseTelemetryConsumer(client, MAPPER, metrics, 2, 1);
        ack = mock(Acknowledgment.class);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    static CanonicalFlowRecord flow(String tenant, String seq, Instant event, Instant ingest) {
        return new CanonicalFlowRecord(tenant, "e1", 1L, "default", "s1", seq, "NETFLOW_V5",
                event, ingest, "198.51.100.1", "203.0.113.2", 1234, 443, 6, 0L, 0L, 100L, 1L, 1L, 0,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_UNKNOWN, null, null, 0, 1);
    }

    static ConsumerRecord<String, String> record(CanonicalFlowRecord flow, long offset, Instant broker) throws Exception {
        return new ConsumerRecord<>("telemetry.flow.v1", 0, offset, broker.toEpochMilli(), TimestampType.CREATE_TIME,
                0, 0, "k", MAPPER.writeValueAsString(flow), new RecordHeaders(), Optional.empty());
    }

    static List<ConsumerRecord<String, String>> manyDays(String tenant, String other, Instant base, int days) throws Exception {
        List<ConsumerRecord<String, String>> out = new ArrayList<>();
        for (int i = 0; i < days; i++) {
            Instant t = base.plus(Duration.ofDays(i));
            out.add(record(flow(tenant, "seq-" + i, t, t), i, t));
        }
        out.add(record(flow(other, "other", base, base), days, base));
        return out;
    }

    private void storeUnless(String failing, RuntimeException failure) throws Exception {
        doAnswer(inv -> {
            List<CanonicalFlowRecord> rows = inv.getArgument(0);
            if (rows.stream().anyMatch(r -> r.sequenceId().startsWith(failing))) {
                throw failure;
            }
            stored.add(List.copyOf(rows));
            return null;
        }).when(client).insertFlowBatch(anyList());
    }

    @Test
    void moreThanHundredEventDaysAreSplit() throws Exception {
        storeUnless("never", null);
        consumer.consumeFlow(manyDays("t1", "t2", NOW, 250), ack);
        assertEquals(3, stored.size());
        assertEquals(251, stored.stream().mapToInt(List::size).sum());
        for (List<CanonicalFlowRecord> part : stored) {
            assertTrue(part.stream().map(r -> r.eventTime().getEpochSecond() / 86400).distinct().count() <= 100);
        }
        verify(ack).acknowledge();
    }

    @Test
    void unstorableRecordsAreSkippedAndCounted() throws Exception {
        storeUnless("never", null);
        Instant far = Instant.parse("2090-01-01T00:00:00Z");
        Instant ancient = Instant.parse("1900-01-01T00:00:00Z");
        Instant beyond = Instant.parse("+10000-01-01T00:00:00Z");
        List<ConsumerRecord<String, String>> batch = new ArrayList<>();
        batch.add(record(flow("t1", "future", far, NOW), 0, NOW));
        batch.add(record(flow("t1", "past", NOW.minus(Duration.ofDays(31)), NOW), 1, NOW));
        batch.add(record(flow("t1", "both-future", far, far), 2, NOW));
        batch.add(record(flow("t1", "ancient", ancient, ancient), 3, NOW));
        batch.add(record(flow("t1", "beyond", beyond, beyond), 4, NOW));
        batch.add(record(flow("t1", "x".repeat(5000), NOW, NOW), 5, NOW));
        batch.add(record(flow("t1", "\uD800bad", NOW, NOW), 6, NOW));
        CanonicalFlowRecord good = flow("t2", "good", NOW.minus(Duration.ofDays(25)), NOW);
        batch.add(record(good, 7, NOW));
        consumer.consumeFlow(batch, ack);
        assertEquals(List.of(List.of(good)), stored);
        assertEquals(7L, metrics.getConsumerPoisonEvents());
        verify(ack).acknowledge();
    }

    @Test
    void unclassifiedErrorOnOneRowIsIsolatedWhenTableIsWritable() throws Exception {
        storeUnless("bad", new ClickHouseClient.ClickHouseUnclassifiedFlowException("x"));
        when(client.flowTableAcceptsInserts()).thenReturn(true);
        consumer.consumeFlow(List.of(record(flow("t1", "a", NOW, NOW), 0, NOW),
                record(flow("t1", "bad", NOW, NOW), 1, NOW), record(flow("t2", "c", NOW, NOW), 2, NOW)), ack);
        assertEquals(2, stored.stream().mapToInt(List::size).sum());
        assertEquals(1L, metrics.getConsumerPoisonEvents());
        verify(ack).acknowledge();
    }

    @Test
    void unclassifiedErrorHoldsOffsetWhenTableIsNotWritableOrWidespread() throws Exception {
        storeUnless("bad", new ClickHouseClient.ClickHouseUnclassifiedFlowException("x"));
        when(client.flowTableAcceptsInserts()).thenReturn(false);
        assertThrows(RuntimeException.class,
                () -> consumer.consumeFlow(List.of(record(flow("t1", "bad", NOW, NOW), 0, NOW)), ack));
        when(client.flowTableAcceptsInserts()).thenReturn(true);
        List<ConsumerRecord<String, String>> many = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            many.add(record(flow("t1", "bad" + i, NOW, NOW), i, NOW));
        }
        assertThrows(RuntimeException.class, () -> consumer.consumeFlow(many, ack));
        verify(ack, never()).acknowledge();
    }

    @Test
    void clickHouseCodesAreClassifiedForFlowInserts() throws Exception {
        AtomicInteger code = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            boolean empty = ex.getRequestBody().readAllBytes().length == 0;
            if (!empty) {
                ex.getResponseHeaders().add("X-ClickHouse-Exception-Code", String.valueOf(code.get()));
            }
            ex.sendResponseHeaders(empty ? 200 : 500, -1);
            ex.close();
        });
        server.start();
        ClickHouseClient real = new ClickHouseClient("127.0.0.1", server.getAddress().getPort(), "u", "p", MAPPER, metrics);
        List<CanonicalFlowRecord> rows = List.of(flow("t1", "a", NOW, NOW));
        code.set(6);
        assertThrows(ClickHouseClient.ClickHouseRejectedRecordException.class, () -> real.insertFlowBatch(rows));
        code.set(252);
        assertEquals(RuntimeException.class, assertThrows(RuntimeException.class, () -> real.insertFlowBatch(rows)).getClass());
        code.set(241);
        assertEquals(RuntimeException.class, assertThrows(RuntimeException.class, () -> real.insertFlowBatch(rows)).getClass());
        code.set(1001);
        assertEquals(RuntimeException.class, assertThrows(RuntimeException.class, () -> real.insertFlowBatch(rows)).getClass());
        code.set(49);
        assertThrows(ClickHouseClient.ClickHouseUnclassifiedFlowException.class, () -> real.insertFlowBatch(rows));
        assertTrue(real.flowTableAcceptsInserts());
    }

    @Test
    void tooManyPartsIsRetriedAndNeverSkippedOrAcknowledged() throws Exception {
        AtomicInteger status = new AtomicInteger(500);
        AtomicInteger attempts = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            boolean empty = ex.getRequestBody().readAllBytes().length == 0;
            if (!empty && status.get() != 200) {
                attempts.incrementAndGet();
                ex.getResponseHeaders().add("X-ClickHouse-Exception-Code", "252");
            }
            ex.sendResponseHeaders(empty ? 200 : status.get(), -1);
            ex.close();
        });
        server.start();
        ClickHouseClient real = new ClickHouseClient("127.0.0.1", server.getAddress().getPort(), "u", "p", MAPPER, metrics);
        ClickHouseTelemetryConsumer live = new ClickHouseTelemetryConsumer(real, MAPPER, metrics, 3, 1);
        ConsumerRecord<String, String> one = record(flow("t1", "a", NOW, NOW), 0, NOW);
        List<ConsumerRecord<String, String>> two = List.of(one, record(flow("t2", "b", NOW, NOW), 1, NOW));
        for (int http : new int[] {500, 503, 400, 422}) {
            status.set(http);
            for (List<ConsumerRecord<String, String>> batch : List.of(List.of(one), two)) {
                attempts.set(0);
                RuntimeException e = assertThrows(RuntimeException.class, () -> live.consumeFlow(batch, ack));
                assertTrue(e.getCause().getMessage().endsWith("code 252"), e.getCause().getMessage());
                assertEquals(3, attempts.get());
            }
        }
        assertEquals(0L, metrics.getConsumerPoisonEvents());
        verify(ack, never()).acknowledge();

        status.set(200);
        live.consumeFlow(two, ack);
        verify(ack).acknowledge();
    }
}
