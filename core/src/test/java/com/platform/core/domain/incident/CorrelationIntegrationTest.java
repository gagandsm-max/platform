package com.platform.core.domain.incident;

import com.platform.core.persistence.AlertNotifyRepository;
import com.platform.core.persistence.ThresholdAlertRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("postgres")
class CorrelationIntegrationTest {

    private static final UUID PING_RULE = UUID.fromString("018f0e12-0000-7000-8000-000000000301");

    private PostgresTestSupport pg;
    private ThresholdAlertRepository alerts;
    private AlertNotifyRepository deliveries;
    private IncidentReadService incidents;
    private UUID tenant;
    private Instant now;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        alerts = new ThresholdAlertRepository(pg.namedJdbc());
        deliveries = new AlertNotifyRepository(pg.namedJdbc());
        incidents = new IncidentReadService(pg.namedJdbc());
        tenant = tenant("corr-a");
        now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    private UUID tenant(String name) {
        UUID id = UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, "
                + "updated_at) VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())", id, name);
        return id;
    }

    private UUID device(String name, UUID... upstreams) {
        UUID id = UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name, "
                + "lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at) "
                + "VALUES (?, ?, 'NETWORK_DEVICE', ?, 'ACTIVE', NOW(), NOW(), 'tester', NOW(), NOW())",
                id, tenant, name);
        for (UUID upstream : upstreams) {
            pg.jdbc().update("INSERT INTO platform.entity_dependency (dependency_id, tenant_id, entity_id, "
                    + "upstream_entity_id, valid_from, created_by) VALUES (?, ?, ?, ?, NOW(), 'tester')",
                    UUID.randomUUID(), tenant, id, upstream);
        }
        return id;
    }

    /** The evaluator's own writes: an open ping alert, then one message per channel. */
    private UUID down(UUID device) {
        UUID alert = UUID.randomUUID();
        alerts.insertAlert(alert, tenant, "ping:" + device + ":" + alert, device, PING_RULE, "CRITICAL", now,
                "Not responding to ping");
        deliveries.enqueue(UUID.randomUUID(), tenant, alert, "OPEN", "EMAIL", now);
        return alert;
    }

    private void up(UUID alert, Instant at) {
        alerts.closeAlert(tenant, alert, at);
        deliveries.enqueue(UUID.randomUUID(), tenant, alert, "CLEAR", "EMAIL", at);
    }

    private void correlate(Instant at) {
        CorrelationService service = new CorrelationService(pg.namedJdbc(), Clock.fixed(at, ZoneOffset.UTC));
        pg.tx().executeWithoutResult(status -> service.correlate(tenant));
    }

    private String status(UUID alert, String event) {
        List<String> found = pg.jdbc().queryForList("SELECT status FROM platform.alert_notify_delivery "
                + "WHERE alert_id = ? AND event_kind = ?", String.class, alert, event);
        return found.isEmpty() ? "NONE" : found.get(0);
    }

    private long waitSeconds(UUID alert) {
        return pg.jdbc().queryForObject("SELECT EXTRACT(EPOCH FROM next_attempt_at - created_at)::bigint "
                + "FROM platform.alert_notify_delivery WHERE alert_id = ? AND event_kind = 'OPEN'", Long.class, alert);
    }

    private IncidentReadService.Incident only() {
        List<IncidentReadService.Incident> found = incidents.latest(tenant).stream()
                .filter(incident -> incident.members().stream()
                        .noneMatch(member -> "cause found further up".equals(member.reason())))
                .toList();
        assertEquals(1, found.size());
        return found.get(0);
    }

    private static long current(IncidentReadService.Incident incident) {
        return incident.members().stream().filter(member -> member.leftAt() == null).count();
    }

    @Test
    void aChainReportingFromTheBottomBecomesOneIncidentAndOnlyTheRootSends() {
        UUID router = device("router");
        UUID distribution = device("distribution", router);
        UUID access = device("access", distribution);
        UUID accessDown = down(access);
        UUID distributionDown = down(distribution);
        correlate(now);
        UUID routerDown = down(router);
        correlate(now.plusSeconds(1));
        correlate(now.plusSeconds(2));

        IncidentReadService.Incident incident = only();
        assertEquals(router, incident.rootEntityId());
        assertEquals("PROBABLE", incident.cause());
        assertEquals("OPEN", incident.state());
        assertEquals(3, current(incident));
        assertEquals("PENDING", status(routerDown, "OPEN"));
        assertEquals(0, waitSeconds(routerDown));
        assertEquals("SUPPRESSED", status(distributionDown, "OPEN"));
        assertEquals("SUPPRESSED", status(accessDown, "OPEN"));
        assertEquals(60, waitSeconds(accessDown));

        up(accessDown, now.plusSeconds(30));
        assertEquals("SUPPRESSED", status(accessDown, "CLEAR"), "a held open has no clear");
    }

    @Test
    void whatStaysDownAfterTheUpstreamReturnsIsSentOnItsOwn() {
        UUID core = device("core");
        UUID first = device("first", core);
        UUID second = device("second", core);
        UUID coreDown = down(core);
        UUID firstDown = down(first);
        UUID secondDown = down(second);
        correlate(now);
        assertEquals(3, current(only()));

        up(coreDown, now.plusSeconds(30));
        correlate(now.plusSeconds(31));
        assertEquals("RECOVERING", only().state());
        assertEquals("SUPPRESSED", status(firstDown, "OPEN"), "not measured since the upstream returned");

        up(firstDown, now.plusSeconds(40));
        alerts.touchAlert(tenant, secondDown, now.plusSeconds(45));
        correlate(now.plusSeconds(46));
        assertEquals("RESOLVED", only().state());
        assertEquals("PENDING", status(secondDown, "OPEN"));
        assertEquals("SUPPRESSED", status(firstDown, "CLEAR"));
    }

    @Test
    void aRootThatFailsAgainSoonRejoinsItsIncident() {
        UUID core = device("core");
        UUID leaf = device("leaf", core);
        UUID coreDown = down(core);
        UUID leafDown = down(leaf);
        correlate(now);
        UUID id = only().incidentId();
        up(coreDown, now.plusSeconds(30));
        up(leafDown, now.plusSeconds(30));
        correlate(now.plusSeconds(31));
        assertEquals("RESOLVED", only().state());
        down(core);
        down(leaf);
        correlate(now.plusSeconds(60));
        assertEquals(id, only().incidentId());
        assertEquals("OPEN", only().state());
    }

    @Test
    void bothUpstreamsMustFailAndTwoCausesOrAnOldReadingHoldNothingBack() {
        UUID left = device("left");
        UUID right = device("right");
        UUID leaf = device("leaf", left, right);
        UUID leafDown = down(leaf);
        down(left);
        correlate(now);
        assertEquals(List.of(), incidents.latest(tenant), "the second path is still up");
        assertEquals("PENDING", status(leafDown, "OPEN"));
        down(right);
        correlate(now.plusSeconds(1));
        IncidentReadService.Incident incident = only();
        assertEquals("INCONCLUSIVE", incident.cause());
        assertEquals("PENDING", status(leafDown, "OPEN"));

        UUID core = device("core");
        UUID below = device("below", core);
        down(core);
        UUID belowDown = down(below);
        correlate(now.plusSeconds(600));
        assertEquals("PENDING", status(belowDown, "OPEN"), "the upstream reading is ten minutes old");
    }

    @Test
    void anotherTenantsAlertsAreUntouchedAndCpuAlertsAreNotGrouped() {
        UUID core = device("core");
        UUID leaf = device("leaf", core);
        down(core);
        UUID cpu = UUID.randomUUID();
        alerts.insertAlert(cpu, tenant, "cpu:" + leaf, leaf,
                UUID.fromString("018f0e12-0000-7000-8000-000000000302"), "WARNING", now, "CPU high");
        correlate(now);
        UUID other = tenant("corr-b");
        pg.tx().executeWithoutResult(status ->
                new CorrelationService(pg.namedJdbc()).correlate(other));
        assertEquals(List.of(), incidents.latest(tenant));
        assertEquals(List.of(), incidents.latest(other));
    }

    @Test
    void aSlowUpstreamThatStillAnswersCausesAndHoldsNothing() {
        UUID latency = UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.threshold_rule (rule_id, title, metric_id, operator, limit_value, "
                + "consecutive_samples, severity, unknown_behavior) VALUES (?, 'Slow', 'icmp.rtt_avg_micros', "
                + "'GT', 1000, 2, 'WARNING', 'SKIP')", latency);
        UUID core = device("core");
        UUID leaf = device("leaf", core);
        alerts.insertAlert(UUID.randomUUID(), tenant, "rtt:" + core, core, latency, "WARNING", now, "Slow");
        UUID leafDown = down(leaf);
        correlate(now);
        assertEquals(List.of(), incidents.latest(tenant));
        assertEquals("PENDING", status(leafDown, "OPEN"));
        assertEquals(60, waitSeconds(leafDown), "the leaf itself is still held for its upstream");
    }

    @Test
    void aChildWaitsForItsOwnReadingWhileOnlyTheMiddleHasReturned() {
        UUID root = device("root");
        UUID middle = device("middle", root);
        UUID child = device("child", middle);
        UUID rootDown = down(root);
        UUID middleDown = down(middle);
        UUID childDown = down(child);
        correlate(now);

        up(middleDown, now.plusSeconds(30));
        alerts.touchAlert(tenant, rootDown, now.plusSeconds(30));
        correlate(now.plusSeconds(31));
        assertEquals("SUPPRESSED", status(childDown, "OPEN"), "not measured since the middle returned");

        alerts.touchAlert(tenant, childDown, now.plusSeconds(45));
        correlate(now.plusSeconds(46));
        assertEquals("PENDING", status(childDown, "OPEN"));
    }

    @Test
    void aHeldMessageIsSentOnceTheRootsReadingIsTooOld() {
        UUID core = device("core");
        UUID leaf = device("leaf", core);
        down(core);
        UUID leafDown = down(leaf);
        correlate(now);
        assertEquals("SUPPRESSED", status(leafDown, "OPEN"));
        alerts.touchAlert(tenant, leafDown, now.plusSeconds(600));
        correlate(now.plusSeconds(601));
        assertEquals("PENDING", status(leafDown, "OPEN"));
        assertEquals("INCONCLUSIVE", only().cause());
        assertEquals(2, current(only()), "still grouped");
    }
}
