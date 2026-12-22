package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MembershipRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * WP-A2S / POC / NOT_CERTIFIED. Requirement oracle: Platform_02 threshold
 * families; Platform_22 6.1.3, 6.1.4, 6.1.8 (REQ-ALT-002), and REQ-ALT-010.
 * Real service/evaluator; persistence doubles retain exactly what was written.
 * Each tick carries a distinct qualified observation, 60 seconds apart.
 */
class WpA2sCompositeStateTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant T0 = Instant.parse("2026-12-12T08:00:00Z");
    private static final String CPU = "cpu.utilization";
    private static final String MEM = "memory.utilization";
    private static final String KEY = "policy:" + POLICY + "|entity:" + ENTITY;
    private static final SeverityMappingV1 SEVERITY = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");

    private static ThresholdExprV1 limit(String id, String metric, double threshold) {
        return ThresholdExprV1.staticExpr(id, metric,
                ComparisonV1.simple("GT", threshold, "%"), ComparisonV1.simple("LE", threshold, "%"));
    }

    private static ThresholdExprV1 streak(String id, String metric, int count) {
        return ThresholdExprV1.consecutive(id, limit(id + "-input", metric, 80), count, "RESET");
    }

    private static ThresholdExprV1 duration() {
        return ThresholdExprV1.duration("duration", limit("duration-input", CPU, 80), 120, "RESET", 0);
    }

    private static ThresholdExprV1 composite(String op, ThresholdExprV1... children) {
        return ThresholdExprV1.composite("root", op, List.of(children));
    }

    private record Tick(int created, int resolved, EvalStateSnapshot saved) {}

    private static final class Fixture {
        private final AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        private final AlertCurrentRepository alerts = mock(AlertCurrentRepository.class);
        private final AlertLifecycleEventRepository events = mock(AlertLifecycleEventRepository.class);
        private final List<AlertLifecycleEvent> history = new ArrayList<>();
        private final AlertGenerationService service;
        private EvalStateSnapshot stored;
        private AlertCurrent row;
        private int saves;
        private int tick;

        Fixture(ThresholdExprV1 root) {
            this(root, EvalStateSnapshot.initial());
        }

        Fixture(ThresholdExprV1 root, EvalStateSnapshot initial) {
            stored = initial;
            var entities = mock(EntityService.class);
            var collector = mock(CollectorHealthPort.class);
            var definition = new AlertPolicyDefinitionV1("1.0",
                    new SubjectSelectorV1("TENANT", null, CPU, null, false), "CPU", root, null,
                    SEVERITY, new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                    "contract-cpu-v1", Map.of());
            var policy = new AlertPolicy(POLICY, TENANT, "a2s-state", "CPU", Map.of(),
                    "ACTIVE", 1, 3L, T0, T0, "fixture");
            var version = new AlertPolicyVersion(POLICY, TENANT, 1, definition,
                    "contract-cpu-v1", new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1",
                    T0, "fixture", T0);
            var entity = new Entity(ENTITY, TENANT, "server", "a2s-fixture", null, null,
                    LifecycleState.ACTIVE, null, null, null, null, null, T0, T0, "system", T0, T0);
            when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(policy));
            when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(version));
            when(entities.list(eq(TENANT), eq(1), anyInt()))
                    .thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
            when(collector.assessEntities(eq(TENANT), any(), any(Instant.class))).thenAnswer(call ->
                    Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE",
                            "sensor-1", call.getArgument(2, Instant.class))));

            // Do not manufacture a next state, merge child state, or reset on clear in the double.
            when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenAnswer(call -> stored);
            doAnswer(call -> {
                stored = call.getArgument(3, EvalStateSnapshot.class);
                saves++;
                return null;
            }).when(policies).saveEvalState(eq(TENANT), eq(POLICY), eq(ENTITY),
                    any(EvalStateSnapshot.class), any(Instant.class));

            // Match the service repository's non-CLOSED row lookup, including RESOLVED.
            when(alerts.findOpenByTenantAndKeyForUpdate(TENANT, KEY))
                    .thenAnswer(call -> Optional.ofNullable(row));
            when(alerts.insertIfNoOpenConflict(any(AlertCurrent.class))).thenAnswer(call -> {
                if (row != null) return false;
                row = call.getArgument(0, AlertCurrent.class);
                return true;
            });
            when(alerts.updateAlertWithExpectedVersion(any(AlertCurrent.class), anyLong())).thenAnswer(call -> {
                if (row == null || row.version() != call.getArgument(1, Long.class)) return 0;
                row = call.getArgument(0, AlertCurrent.class);
                return 1;
            });
            when(events.nextSeqForAlert(eq(TENANT), any(UUID.class)))
                    .thenAnswer(call -> (long) history.size() + 1);
            doAnswer(call -> {
                history.add(call.getArgument(0, AlertLifecycleEvent.class));
                return null;
            }).when(events).append(any(AlertLifecycleEvent.class));

            service = new AlertGenerationService(mock(TenantService.class), entities, policies,
                    alerts, events, mock(EvidenceRefRepository.class), mock(TelemetryHealthEvidencePort.class),
                    collector, mock(MembershipRepository.class), Clock.fixed(T0, ZoneOffset.UTC));
        }

        Tick step(double cpu, double mem) {
            Instant now = T0.plusSeconds(60L * tick++);
            var samples = Map.of(CPU, new MetricSample(CPU, cpu, null, 1, now, "%"),
                    MEM, new MetricSample(MEM, mem, null, 1, now, "%"));
            int previousSaves = saves;
            var result = service.evaluatePolicy(TENANT, POLICY, now,
                    Map.of(ENTITY, samples), null, null, "fixture");
            assertEquals(1, result.evaluatedEntities(), "one actual evaluated entity");
            assertEquals(previousSaves + 1, saves, "one actual persisted snapshot per tick");
            assertEquals(now, stored.lastObservedAt(), "fresh observation must reach storage");
            return new Tick(result.alertsCreated(), result.alertsResolved(), stored);
        }

        List<Tick> breach(int ticks) {
            List<Tick> results = new ArrayList<>();
            for (int i = 0; i < ticks; i++) results.add(step(95, 10));
            return results;
        }

        List<String> transitions() {
            return history.stream().map(AlertLifecycleEvent::toState).toList();
        }
    }

    private static List<Integer> creations(List<Tick> ticks) {
        return ticks.stream().map(Tick::created).toList();
    }

    private static void assertThreeTickStreak(ThresholdExprV1 root) {
        var fixture = new Fixture(root);
        var ticks = fixture.breach(3);
        assertAll(
                () -> assertEquals(List.of(0, 0, 1), creations(ticks), "fire exactly at tick 3"),
                () -> assertEquals(List.of(1, 2, 3),
                        ticks.stream().map(t -> t.saved().consecutiveTrueCount()).toList(),
                        "persisted consecutive progress across ticks"),
                () -> assertEquals(List.of("NEW"), fixture.transitions(), "one creation event"));
    }

    private static void assertThreeTickDuration(ThresholdExprV1 root) {
        var fixture = new Fixture(root);
        var ticks = fixture.breach(3);
        assertAll(
                () -> assertEquals(List.of(0, 0, 1), creations(ticks), "fire only at elapsed 120s"),
                () -> assertEquals(List.of(T0, T0, T0),
                        ticks.stream().map(t -> t.saved().conditionStartedAt()).toList(),
                        "persist the initial breach timestamp at elapsed 0, 60, 120s"),
                () -> assertEquals(List.of("NEW"), fixture.transitions(), "one creation event"));
    }

    @Test void standaloneConsecutiveFiresOnThirdTick() {
        assertThreeTickStreak(streak("streak", CPU, 3));
    }

    @Test void andConsecutiveFirstFiresOnThirdTick() {
        assertThreeTickStreak(composite("AND", streak("streak", CPU, 3), limit("static", CPU, 80)));
    }

    @Test void andConsecutiveLastFiresOnThirdTick() {
        assertThreeTickStreak(composite("AND", limit("static", CPU, 80), streak("streak", CPU, 3)));
    }

    @Test void orConsecutiveLastFiresOnThirdTick() {
        assertThreeTickStreak(composite("OR", limit("false-mem", MEM, 90), streak("streak", CPU, 3)));
    }

    @Test void orConsecutiveFirstFiresOnThirdTick() {
        assertThreeTickStreak(composite("OR", streak("streak", CPU, 3), limit("false-mem", MEM, 90)));
    }

    @Test void andDurationFirstFiresAt120Seconds() {
        assertThreeTickDuration(composite("AND", duration(), limit("static", CPU, 80)));
    }

    @Test void andDurationLastFiresAt120Seconds() {
        assertThreeTickDuration(composite("AND", limit("static", CPU, 80), duration()));
    }

    @Test void genuineClearResolvesOnceAndResetsPersistedStreak() {
        // Seed two prior qualified samples at T0-120 and T0-60. This isolates
        // recovery from the independent failure to build the streak from zero.
        var seed = new EvalStateSnapshot(2, 0, T0.minusSeconds(120), null,
                TriState.FALSE, T0.minusSeconds(60), null, 95.0, 0, null, false);
        var fixture = new Fixture(composite("AND", streak("streak", CPU, 3),
                limit("static", CPU, 80)), seed);
        Tick fire = fixture.step(95, 10);
        assertEquals(1, fire.created(), "actual service activation before recovery");
        UUID opened = fixture.row.alertId();
        Tick clear = fixture.step(45, 10);
        Tick stillClear = fixture.step(45, 10);
        assertAll(
                () -> assertEquals(1, clear.resolved(), "first qualified clear resolves"),
                () -> assertEquals(0, stillClear.resolved(), "no duplicate resolution"),
                () -> assertEquals(0, clear.saved().consecutiveTrueCount(), "clear resets the persisted count"),
                () -> assertEquals(0, stillClear.saved().consecutiveTrueCount(), "no stale count on later clear"),
                () -> assertNull(clear.saved().conditionStartedAt(), "clear resets start time"),
                () -> assertEquals(List.of("NEW", "RESOLVED"), fixture.transitions()),
                () -> assertEquals(opened, fixture.row.alertId(), "same alert lifecycle"),
                () -> assertEquals("RESOLVED", fixture.row.lifecycleState()));
    }

    @Test void twoConsecutiveCountsFireOnlyOnFourthTick() {
        var fixture = new Fixture(composite("AND", streak("two", CPU, 2), streak("four", CPU, 4)));
        assertAll(
                () -> assertEquals(List.of(0, 0, 0, 1), creations(fixture.breach(4)),
                        "both children qualify, not merely the count-two child"),
                () -> assertEquals(List.of("NEW"), fixture.transitions()));
    }

    @Test void twoConsecutiveChildrenDoNotBorrowSiblingHistory() {
        // A shared scalar can accidentally pass the symmetric all-CPU-breach test.
        // Independent oracle: short MEM counts 1,2,0,1,2; long CPU counts 1,2,3,4,5.
        var fixture = new Fixture(composite("AND", streak("two-mem", MEM, 2), streak("four-cpu", CPU, 4)));
        var ticks = List.of(fixture.step(95, 95), fixture.step(95, 95), fixture.step(95, 10),
                fixture.step(95, 95), fixture.step(95, 95));
        assertAll(
                () -> assertEquals(List.of(0, 0, 0, 0, 1), creations(ticks),
                        "MEM reset must neither borrow CPU history nor reset the CPU sibling"),
                () -> assertEquals(List.of("NEW"), fixture.transitions()));
    }
}
