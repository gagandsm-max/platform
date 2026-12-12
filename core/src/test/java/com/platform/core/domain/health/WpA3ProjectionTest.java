package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.MembershipRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** WP-A3 failing-first: current availability must not be inferred from unqualified evidence. POC / NOT_CERTIFIED. */
@ExtendWith(MockitoExtension.class)
class WpA3ProjectionTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID E = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID E2 = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");
    private static final UUID P = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant NOW = Instant.parse("2026-12-12T08:00:00Z");
    private static final CollectorHealthAssessment HEALTHY =
            new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW.minusSeconds(5));

    @Mock private TenantService tenants;
    @Mock private EntityService entities;
    @Mock private AlertCurrentRepository alerts;
    @Mock private TelemetryHealthEvidencePort telemetry;
    @Mock private CollectorHealthPort collectors;
    @Mock private MembershipRepository memberships;
    @Mock private AlertPolicyRepository policies;
    private HealthQueryService service;

    @BeforeEach void setup() {
        service = new HealthQueryService(tenants, entities, alerts, telemetry, collectors,
                memberships, Clock.fixed(NOW, ZoneOffset.UTC), 300L, null, policies);
    }

    private static Entity entity(UUID id) {
        return new Entity(id, TENANT, "router", "poc-router-" + id, null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, NOW, NOW, "fixture", NOW, NOW);
    }

    private static EntityTelemetrySnapshot snapshot(Instant ts, int quality, Map<String, Integer> perMetric) {
        return new EntityTelemetrySnapshot(E, 1, ts, quality, "s1", "SNMP",
                Map.of("cpu.utilization", 95.0), perMetric);
    }

    private static EvalStateSnapshot evaluation(TriState result, Instant observed, int streak, int clear) {
        return new EvalStateSnapshot(streak, clear, streak > 0 ? observed : null, null,
                result, observed, null, 95.0, 0, null, false);
    }

    private static AlertCurrent alert(String semantic) {
        Instant old = NOW.minusSeconds(900);
        return new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a301"),
                TENANT, "poc-history", E, P, 1, semantic, "CRITICAL", "HIGH", "ACKNOWLEDGED",
                null, null, null, List.of(), 1, old, old, "old-evidence",
                UUID.fromString("018f0e0a-0000-7000-8000-00000000d001"), 1L, old, old);
    }

    private void fixture(List<Entity> inventory, Map<UUID, CollectorHealthAssessment> collectorMap,
                         TelemetryEvidenceBatch batch, Map<UUID, List<EvalStateSnapshot>> evals,
                         List<AlertCurrent> history, Instant asOf) {
        Instant end = asOf == null ? NOW : asOf;
        List<UUID> ids = inventory.stream().map(Entity::entityId).toList();
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(inventory, 1, 50, inventory.size(), false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), anyInt(), anyLong())).thenReturn(history);
        when(collectors.assessEntities(TENANT, ids, end)).thenReturn(collectorMap);
        when(telemetry.readLatestForEntities(eq(TENANT), eq(ids), any(), eq(end))).thenReturn(batch);
        when(policies.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(ids))).thenReturn(evals);
    }

    private void one(EntityTelemetrySnapshot snap, CollectorHealthAssessment collector,
                     List<EvalStateSnapshot> evals, List<AlertCurrent> history, Instant asOf) {
        fixture(List.of(entity(E)), Map.of(E, collector),
                new TelemetryEvidenceBatch(true, snap == null ? Map.of() : Map.of(E, snap)),
                Map.of(E, evals), history, asOf);
    }

    private void noUpOrDown(Instant asOf, int expectedAlerts) {
        var grid = service.grid(TENANT, null, null, null, null, null, null, 50, asOf);
        var summary = service.summary(TENANT, null, null, null, null, asOf);
        assertEquals(1, grid.items().size());
        var item = grid.items().get(0);
        assertEquals(expectedAlerts, item.openAlerts());
        assertAll("current state must not be fabricated",
                () -> assertFalse(List.of("UP", "DOWN").contains(item.semanticState()), "grid: " + item.semanticState()),
                () -> assertFalse(List.of("UP", "DOWN").contains(summary.semanticState()), "summary: " + summary.semanticState()),
                () -> assertFalse(summary.countsByState().containsKey("UP"), "summary UP count"),
                () -> assertFalse(summary.countsByState().containsKey("DOWN"), "summary DOWN count"));
    }

    @Test void unknownCollectorCannotEstablishUp() {
        one(snapshot(NOW.minusSeconds(5), 1, Map.of("cpu.utilization", 1)),
                CollectorHealthAssessment.unknown("NO_COLLECTOR_RECORD"), List.of(), List.of(), null);
        noUpOrDown(null, 0);
    }

    @Test void missingObservationTimestampCannotEstablishUp() {
        one(snapshot(null, 1, Map.of("cpu.utilization", 1)), HEALTHY, List.of(), List.of(), null);
        noUpOrDown(null, 0);
    }

    @Test void futureObservationCannotEstablishUp() {
        one(snapshot(NOW.plusSeconds(600), 1, Map.of("cpu.utilization", 1)),
                HEALTHY, List.of(), List.of(), null);
        noUpOrDown(null, 0);
    }

    @Test void unsupportedQualityCannotEstablishUp() {
        one(snapshot(NOW.minusSeconds(5), 3, Map.of("cpu.utilization", 3)),
                HEALTHY, List.of(), List.of(), null);
        noUpOrDown(null, 0);
    }

    @Test void missingPerMetricQualityCannotEstablishUp() {
        one(snapshot(NOW.minusSeconds(5), 1, Map.of()), HEALTHY, List.of(), List.of(), null);
        noUpOrDown(null, 0);
    }

    @Test void pendingFalseEvaluationCannotEstablishUp() {
        Instant ts = NOW.minusSeconds(5);
        one(snapshot(ts, 1, Map.of("cpu.utilization", 1)), HEALTHY,
                List.of(evaluation(TriState.FALSE, ts, 1, 0)), List.of(), null);
        noUpOrDown(null, 0);
    }

    @Test void historicalWindowCannotTreatOldEvidenceAsFreshAtAsOf() {
        Instant asOf = NOW.minusSeconds(3600);
        one(snapshot(asOf.minusSeconds(900), 1, Map.of("cpu.utilization", 1)),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", asOf.minusSeconds(5)),
                List.of(), List.of(), asOf);
        noUpOrDown(asOf, 0);
    }

    @Test void openUpHistoryCannotOverrideMissingTelemetry() {
        one(null, HEALTHY, List.of(), List.of(alert("UP")), null);
        noUpOrDown(null, 1);
    }

    @Test void openUpHistoryCannotOverrideUnknownEvaluation() {
        Instant ts = NOW.minusSeconds(5);
        one(snapshot(ts, 1, Map.of("cpu.utilization", 1)), HEALTHY,
                List.of(evaluation(TriState.UNKNOWN, ts, 0, 0)), List.of(alert("UP")), null);
        noUpOrDown(null, 1);
    }

    @Test void openDownRemainsVisibleWithMissingTelemetryControl() {
        one(null, HEALTHY, List.of(), List.of(alert("DOWN")), null);
        var grid = service.grid(TENANT, null, null, null, null, null, null, 50, null);
        var summary = service.summary(TENANT, null, null, null, null, null);
        assertEquals("NO_DATA", grid.items().get(0).semanticState());
        assertEquals(1, grid.items().get(0).openAlerts());
        assertEquals(1, grid.items().get(0).openIncidents());
        assertEquals("NO_DATA", summary.semanticState());
        assertEquals(1, summary.topRisks().size());
    }

    @Test void scopeWithMissingMemberCannotProjectUnqualifiedUp() {
        Instant ts = NOW.minusSeconds(5);
        fixture(List.of(entity(E), entity(E2)), Map.of(E, HEALTHY, E2, HEALTHY),
                new TelemetryEvidenceBatch(true, Map.of(E, snapshot(ts, 1, Map.of("cpu.utilization", 1)))),
                Map.of(E, List.of(evaluation(TriState.FALSE, ts, 0, 2))), List.of(), null);
        var summary = service.summary(TENANT, null, null, null, null, null);
        assertEquals(1L, summary.countsByState().get("NO_DATA"));
        assertNotEquals("UP", summary.semanticState(), "NO_DATA member must prevent a scope-wide UP assertion");
    }

    @Test void unrelatedMetricWithoutAvailabilityQualificationCannotEstablishRouterUp() {
        one(snapshot(NOW.minusSeconds(5), 1, Map.of("cpu.utilization", 1)),
                HEALTHY, List.of(), List.of(), null);
        noUpOrDown(null, 0);
    }
}
