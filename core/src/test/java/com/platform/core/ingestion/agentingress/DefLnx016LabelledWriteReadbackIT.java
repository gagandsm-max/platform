package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.ClickHouseClient;
import com.platform.core.ingestion.IngestionMetrics;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.telemetry.read.ClickHouseMetricObservationReader;
import com.platform.core.telemetry.read.MetricObservationPage;
import com.platform.core.telemetry.read.MetricObservationQuery;
import com.platform.core.telemetry.read.MetricObservationRow;
import com.platform.core.telemetry.read.MetricValueKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DEF-LNX-016 labelled write via {@link ClickHouseClient} and authorized entity-scoped
 * readback via {@link ClickHouseMetricObservationReader}. Requires an admitted ClickHouse
 * with V004 labels schema (set CLICKHOUSE_HOST / CLICKHOUSE_HTTP_PORT).
 * Does not claim CORE-X-024 label-scoped query selectors.
 */
class DefLnx016LabelledWriteReadbackIT {

    private static final Instant TS = Instant.parse("2026-11-30T12:00:00Z");
    // Fresh identities prevent an earlier execution's rows from satisfying this run.
    private final UUID tenantA = UUID.randomUUID();
    private final UUID tenantB = UUID.randomUUID();
    private final UUID entity1 = UUID.randomUUID();
    private final UUID entity2 = UUID.randomUUID();

    private String host;
    private int httpPort;
    private String user;
    private String password;
    private ObjectMapper mapper;
    private ClickHouseClient writer;
    private ClickHouseMetricObservationReader reader;

    @BeforeEach
    void setUp() {
        host = System.getenv().getOrDefault("CLICKHOUSE_HOST", "");
        assertFalse(host.isBlank(), "Mandatory labelled CH IT requires CLICKHOUSE_HOST");
        httpPort = Integer.parseInt(System.getenv().getOrDefault("CLICKHOUSE_HTTP_PORT", "8123"));
        user = System.getenv().getOrDefault("CLICKHOUSE_USER", "platform_app");
        password = System.getenv().getOrDefault("CLICKHOUSE_PASSWORD", "platform_dev_ch_password_change_in_prod");
        mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        writer = new ClickHouseClient(host, httpPort, user, password, mapper, new IngestionMetrics());
        reader = new ClickHouseMetricObservationReader(host, httpPort, user, password, mapper);
        assertTrue(ping(), "Mandatory ClickHouse HTTP not reachable at " + host + ":" + httpPort);
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void labelledWriteReadbackPreservesDimensionsCounterAndTenantIsolation() throws Exception {
        String run = UUID.randomUUID().toString();

        String maxU64 = "18446744073709551615";
        String midU64 = "9007199254740993"; // > 2^53 exact Counter64

        // Same entity, different interfaces (Counter64 producer key)
        CanonicalCounterObservation eth0 = counter(tenantA, entity1, "system.network.rx.bytes",
                "seq-if-eth0-" + run, Map.of("interface", "eth0"), maxU64);
        CanonicalCounterObservation eth1 = counter(tenantA, entity1, "system.network.rx.bytes",
                "seq-if-eth1-" + run, Map.of("interface", "eth1"), midU64);

        // Same entity, different block devices / filesystems
        CanonicalObservation sda = gauge(tenantA, entity1, "system.filesystem.utilization",
                "seq-fs-sda-" + run, Map.of("device", "sda", "mount", "/"), 40.0);
        CanonicalObservation sdb = gauge(tenantA, entity1, "system.filesystem.utilization",
                "seq-fs-sdb-" + run, Map.of("device", "sdb", "mount", "/data"), 55.0);

        // Identical dimension names across different entities
        CanonicalCounterObservation e2 = counter(tenantA, entity2, "system.network.rx.bytes",
                "seq-e2-eth0-" + run, Map.of("interface", "eth0"), "42");

        // Overlapping entity identifiers across tenants
        CanonicalCounterObservation otherTenant = counter(tenantB, entity1, "system.network.rx.bytes",
                "seq-tb-eth0-" + run, Map.of("interface", "eth0"), "99");

        writer.insertNumericBatch(List.of(sda, sdb));
        writer.insertCounterBatch(List.of(eth0, eth1, e2, otherTenant));

        // Duplicate / replay — same durable identity
        writer.insertCounterBatch(List.of(eth0));
        writer.insertNumericBatch(List.of(sda));

        MetricObservationPage ifaces = read(tenantA, entity1, "system.network.rx.bytes", MetricValueKind.COUNTER64);
        assertEquals(2, ifaces.observations().stream()
                .filter(r -> r.sequenceId().contains(run)).count());
        assertTrue(ifaces.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-if-eth0-" + run)
                        && "eth0".equals(r.labels().get("interface")) && maxU64.equals(r.counterValue())));
        assertTrue(ifaces.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-if-eth1-" + run)
                        && "eth1".equals(r.labels().get("interface")) && midU64.equals(r.counterValue())));

        MetricObservationPage filesystems = read(tenantA, entity1, "system.filesystem.utilization", MetricValueKind.NUMERIC);
        assertEquals(2, filesystems.observations().size());
        assertTrue(filesystems.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-fs-sda-" + run)
                        && Double.valueOf(40.0).equals(r.numericValue())
                        && "sda".equals(r.labels().get("device")) && "/".equals(r.labels().get("mount"))));
        assertTrue(filesystems.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-fs-sdb-" + run)
                        && Double.valueOf(55.0).equals(r.numericValue())
                        && "sdb".equals(r.labels().get("device")) && "/data".equals(r.labels().get("mount"))));

        MetricObservationPage secondEntity = read(tenantA, entity2, "system.network.rx.bytes", MetricValueKind.COUNTER64);
        assertTrue(secondEntity.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-e2-eth0-" + run)
                        && "eth0".equals(r.labels().get("interface")) && "42".equals(r.counterValue())));

        // Cross-tenant isolation on overlapping entity UUID
        assertTrue(ifaces.observations().stream()
                .filter(r -> r.sequenceId().contains(run))
                .noneMatch(r -> "99".equals(r.counterValue())));
        MetricObservationPage otherTenantPage = read(tenantB, entity1, "system.network.rx.bytes", MetricValueKind.COUNTER64);
        assertTrue(otherTenantPage.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-tb-eth0-" + run) && "99".equals(r.counterValue())));
        assertTrue(otherTenantPage.observations().stream()
                .filter(r -> r.sequenceId().contains(run))
                .noneMatch(r -> maxU64.equals(r.counterValue())));

        // Canonical FINAL view collapses replay to one logical row for eth0
        long eth0Hits = ifaces.observations().stream()
                .filter(r -> r.sequenceId().equals("seq-if-eth0-" + run)).count();
        assertEquals(1, eth0Hits);

        // Missing / partial evidence: empty labels allowed
        CanonicalObservation bare = gauge(tenantA, entity1, "system.cpu.utilization",
                "seq-bare-" + run, Map.of(), 1.5);
        writer.insertNumericBatch(List.of(bare));
        MetricObservationPage barePage = read(tenantA, entity1, "system.cpu.utilization", MetricValueKind.NUMERIC);
        assertTrue(barePage.observations().stream().anyMatch(r ->
                r.sequenceId().equals("seq-bare-" + run)
                        && Double.valueOf(1.5).equals(r.numericValue()) && r.labels().isEmpty()));
    }

    private static CanonicalCounterObservation counter(
            UUID tenant, UUID entity, String metric, String seq, Map<String, String> labels, String value) {
        return new CanonicalCounterObservation(
                tenant.toString(), entity.toString(), metric, "sensor-1",
                TS, new BigInteger(value), 1, 0, seq, "AGENT_HOST", labels);
    }

    private MetricObservationPage read(UUID tenant, UUID entity, String metric, MetricValueKind kind) {
        MetricObservationQuery query = MetricObservationQuery.parse(
                tenant, entity, metric, kind.name(),
                TS.minusSeconds(60), TS.plusSeconds(60), 100);
        return reader.read(query);
    }

    private static CanonicalObservation gauge(
            UUID tenant, UUID entity, String metric, String seq, Map<String, String> labels, double value) {
        return new CanonicalObservation(
                tenant.toString(), entity.toString(), metric, "sensor-1",
                TS, value, 1, 0, seq, "AGENT_HOST", labels);
    }

    private boolean ping() {
        try {
            String creds = user + ":" + password;
            String auth = "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + host + ":" + httpPort + "/?query=SELECT%201"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Authorization", auth)
                    .GET()
                    .build();
            HttpResponse<String> resp = HttpClient.newHttpClient()
                    .send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200 && resp.body().trim().startsWith("1");
        } catch (Exception ex) {
            return false;
        }
    }
}
