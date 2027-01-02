package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.ClickHouseClient;
import com.platform.core.ingestion.IngestionMetrics;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import com.platform.core.telemetry.read.FlowQuery.Dimension;
import com.platform.core.telemetry.read.FlowQuery.RankMetric;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the real Top Talkers queries on a real ClickHouse. Invoked by tests/run-labelled-clickhouse-readback-test.sh. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FlowTopTalkersClickHouseIT {

    private final UUID tenantA = UUID.randomUUID();
    private final UUID tenantB = UUID.randomUUID();
    private final Instant from = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofHours(1));
    private final Instant to = from.plus(Duration.ofMinutes(30));
    private ClickHouseFlowReader reader;

    @BeforeEach
    void setUp() throws Exception {
        String host = System.getenv().getOrDefault("CLICKHOUSE_HOST", "");
        assertFalse(host.isBlank(), "CLICKHOUSE_HOST is required");
        int port = Integer.parseInt(System.getenv().getOrDefault("CLICKHOUSE_HTTP_PORT", "8123"));
        String user = System.getenv("CLICKHOUSE_USER");
        String password = System.getenv("CLICKHOUSE_PASSWORD");
        ObjectMapper mapper = new ObjectMapper();
        ClickHouseClient writer = new ClickHouseClient(host, port, user, password, mapper, new IngestionMetrics());
        reader = new ClickHouseFlowReader(host, port, user, password, mapper);

        Instant mid = from.plusSeconds(60);
        // 1000 < 900 as text, so a lexical sort fails this fixture. Bytes and packets rank in opposite order.
        List<CanonicalFlowRecord> rows = List.of(
                flow(tenantA, "a1", from, 1, 600, 2),
                flow(tenantA, "a2", mid, 1, 400, 3),
                flow(tenantA, "a3", mid, 2, 900, 20),
                flow(tenantA, "before", from.minusMillis(1), 3, 50_000, 500),
                flow(tenantA, "after", to, 3, 50_000, 500),
                flow(tenantB, "b1", mid, 1, 70_000, 700),
                flow(tenantB, "b2", mid, 4, 80_000, 800));
        writer.insertFlowBatch(rows);
        writer.insertFlowBatch(rows); // replay must not double count
    }

    @Test
    void everyDimensionAndMetricRanksNumerically() {
        for (Dimension d : Dimension.values()) {
            List<FlowTalkerRow> byBytes = read(tenantA, d, RankMetric.BYTES, 10).items();
            assertEquals(List.of(key(d, 1), key(d, 2)), keys(byBytes), d.name());
            assertEquals("1000", byBytes.get(0).observedBytes());
            assertEquals("5", byBytes.get(0).observedPackets());
            assertEquals("2", byBytes.get(0).flowCount());
            List<FlowTalkerRow> byPackets = read(tenantA, d, RankMetric.PACKETS, 10).items();
            assertEquals(List.of(key(d, 2), key(d, 1)), keys(byPackets), d.name());
            assertEquals("20", byPackets.get(0).observedPackets());
        }
    }

    @Test
    void otherTenantsRowsNeverAppear() {
        for (Dimension d : Dimension.values()) {
            for (RankMetric m : RankMetric.values()) {
                List<FlowTalkerRow> a = read(tenantA, d, m, 100).items();
                assertFalse(keys(a).contains(key(d, 4)));
                FlowTalkerRow shared = a.stream().filter(r -> r.key().equals(key(d, 1))).findFirst().orElseThrow();
                assertEquals("1000", shared.observedBytes());
                List<FlowTalkerRow> b = read(tenantB, d, m, 100).items();
                assertEquals(List.of(key(d, 4), key(d, 1)), keys(b));
                assertEquals("70000", b.get(1).observedBytes());
                assertTrue(read(UUID.randomUUID(), d, m, 100).items().isEmpty());
            }
        }
    }

    @Test
    void windowLimitAndTruncationHold() {
        ClickHouseFlowReader.FlowPage one = read(tenantA, Dimension.SOURCE, RankMetric.BYTES, 1);
        assertEquals(List.of(key(Dimension.SOURCE, 1)), keys(one.items()));
        assertTrue(one.truncated());
        assertFalse(read(tenantA, Dimension.SOURCE, RankMetric.BYTES, 2).truncated());
    }

    private ClickHouseFlowReader.FlowPage read(UUID tenant, Dimension d, RankMetric m, int limit) {
        return reader.readTopTalkers(new FlowQuery(tenant, from, to, d, m, limit));
    }

    private static List<String> keys(List<FlowTalkerRow> rows) {
        return rows.stream().map(FlowTalkerRow::key).toList();
    }

    private static String key(Dimension d, int n) {
        return switch (d) {
            case SOURCE -> "198.51.100." + n;
            case DESTINATION -> "203.0.113." + n;
            case CONVERSATION -> "198.51.100." + n + ":" + (1000 + n) + " -> 203.0.113." + n + ":" + (2000 + n) + "/6";
            case PORT_PROTOCOL -> "6/" + (1000 + n) + "/" + (2000 + n);
        };
    }

    private static CanonicalFlowRecord flow(UUID tenant, String seq, Instant at, int n, long bytes, long packets) {
        return new CanonicalFlowRecord(tenant.toString(), "e1", 1L, "default", "s1", seq, "NETFLOW_V5",
                at, at, "198.51.100." + n, "203.0.113." + n, 1000 + n, 2000 + n, 6, 0L, 0L, bytes, packets, 1L, 0,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED, 1L, "cohort/unsampled",
                CanonicalFlowRecord.DIRECTION_UNKNOWN, null, null, 0, 1);
    }
}
