package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MaintenanceWindowRepository;
import com.platform.core.persistence.MembershipRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;

class WpF1RecoveryStabilityTest {

    private static final Instant START = Instant.parse("2026-12-12T12:00:00Z");
    private static final UUID TENANT = new UUID(1, 1);
    private static final UUID POLICY = new UUID(1, 2);
    private static final UUID ENTITY = new UUID(1, 3);
    private static final UUID ALERT = new UUID(1, 4);
    private static final String KEY = "policy:" + POLICY + "|entity:" + ENTITY;
    private static final String METRIC = "cpu.utilization";

    enum Path { LIVE, SCHEDULED }

    enum Breaker { TRUE, UNKNOWN, PENDING, STALE, FUTURE, MAINTENANCE_EXPECTED, MAINTENANCE_SUPPRESSED }

    @ParameterizedTest
    @EnumSource(Path.class)
    void resolvesOnlyOnThirdDistinctQualifiedClearAfterServiceRecreation(Path path) {
        Fixture f = new Fixture(3, cpu());
        f.evaluate(START, 20.0, START, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), 21.0, START.plusSeconds(60), path).expectOpenWithCount(2);
        f.evaluate(START.plusSeconds(120), 22.0, START.plusSeconds(120), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void replayedFreshObservationDoesNotIncrementOrDiscardStreak(Path path) {
        Fixture f = new Fixture(2, cpu());
        f.seedOneClear(START.minusSeconds(10));
        f.evaluate(START, 20.0, START.minusSeconds(10), path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), 21.0, START.plusSeconds(60), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void absentCountPreservesLegacyOneClearBehavior(Path path) {
        new Fixture(null, cpu()).evaluate(START, 20.0, START, path).expectResolved();
    }

    @Test
    void explicitOnePreservesLegacyOneClearBehavior() {
        new Fixture(1, cpu()).evaluate(START, 20.0, START, Path.LIVE).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Breaker.class)
    void disqualifyingCycleResetsPersistedStreak(Breaker breaker) {
        resetCase(breaker, Path.LIVE);
    }

    @ParameterizedTest
    @EnumSource(Breaker.class)
    void scheduledDisqualifyingCycleResetsPersistedStreak(Breaker breaker) {
        resetCase(breaker, Path.SCHEDULED);
    }

    private void resetCase(Breaker breaker, Path path) {
        boolean pending = breaker == Breaker.PENDING;
        ThresholdExprV1 root = pending
                ? ThresholdExprV1.composite("absence-is-not-clear", "NOT",
                        List.of(ThresholdExprV1.missing("missing-cpu", METRIC, 60, 60)))
                : cpu();
        Fixture f = new Fixture(2, root);
        // Seed the durable row so a broken first-clear gate cannot mask a separate reset defect.
        f.seedOneClear(START.minusSeconds(90));
        double clear = pending ? 97.0 : 20.0;
        if (breaker == Breaker.MAINTENANCE_EXPECTED || breaker == Breaker.MAINTENANCE_SUPPRESSED) {
            f.maintenance(breaker == Breaker.MAINTENANCE_EXPECTED ? "EXPECTED_STATE" : "SUPPRESS_ALERTING");
        }
        Instant observedAt = switch (breaker) {
            case STALE -> START.minusSeconds(301);
            case PENDING -> START.minusSeconds(61);
            case FUTURE -> START.plusSeconds(1);
            default -> START;
        };
        Double value = switch (breaker) {
            case TRUE -> 97.0;
            case UNKNOWN -> null;
            default -> 20.0;
        };
        f.evaluate(START, value, observedAt, path).expectOpenWithCount(0);
        // NOT(MISSING) is used only to make a real pending FALSE; it has no qualified
        // FALSE under the approved F2 semantics. Numeric roots demonstrate full recovery.
        if (!pending) {
            f.evaluate(START.plusSeconds(60), clear, START.plusSeconds(60), path).expectOpenWithCount(1);
            f.evaluate(START.plusSeconds(120), clear, START.plusSeconds(120), path).expectResolved();
        }
    }

    private static ThresholdExprV1 cpu() {
        return ThresholdExprV1.staticExpr("cpu", METRIC,
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
    }

    private record Tick(int resolved, EvalStateSnapshot state, AlertCurrent alert,
                        List<AlertLifecycleEvent> events) {
        void expectOpenWithCount(int count) {
            assertEquals(0, resolved, "no recovery before the configured stability threshold");
            assertEquals(false, "RESOLVED".equals(alert.lifecycleState()), "persisted alert must remain open");
            assertEquals(0L, events.stream().filter(e -> "RESOLVED".equals(e.toState())).count(),
                    "no recovery event before stability is proven");
            assertEquals(count, state.consecutiveClearCount(), "persisted recovery streak");
        }

        void expectResolved() {
            assertEquals(1, resolved, "the decisive fresh clear must resolve the one existing alert");
            assertEquals("RESOLVED", alert.lifecycleState(), "persisted alert lifecycle");
            assertEquals(1L, events.stream().filter(e -> "RESOLVED".equals(e.toState())).count(),
                    "exactly one recovery event");
        }
    }

    /** Storage seam: each new service instance reads the exact state last passed to the repository. */
    private static final class Fixture {
        private final TenantService tenants = mock(TenantService.class);
        private final EntityService entities = mock(EntityService.class);
        private final AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        private final AlertCurrentRepository alerts = mock(AlertCurrentRepository.class);
        private final AlertLifecycleEventRepository lifecycle = mock(AlertLifecycleEventRepository.class);
        private final EvidenceRefRepository evidence = mock(EvidenceRefRepository.class);
        private final TelemetryHealthEvidencePort telemetry = mock(TelemetryHealthEvidencePort.class);
        private final CollectorHealthPort collectors = mock(CollectorHealthPort.class);
        private final MembershipRepository memberships = mock(MembershipRepository.class);
        private final MaintenanceWindowRepository maintenance = mock(MaintenanceWindowRepository.class);
        private final List<AlertLifecycleEvent> events = new ArrayList<>();
        private EvalStateSnapshot persisted = EvalStateSnapshot.initial();
        private Instant savedAt;
        private AlertCurrent alert = new AlertCurrent(ALERT, TENANT, KEY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null, List.of(), 1,
                START.minusSeconds(600), START.minusSeconds(120), "fixture-before", null, 1L, START, START);

        Fixture(Integer count, ThresholdExprV1 root) {
            var definition = new AlertPolicyDefinitionV1("1.0",
                    new SubjectSelectorV1("TENANT", null, METRIC, null, false), "CPU", root, null,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                    new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, count), "f1-test", Map.of());
            var policy = new AlertPolicy(POLICY, TENANT, "f1", "CPU", Map.of(), "ACTIVE", 1, 3L,
                    START, START, "fixture");
            var version = new AlertPolicyVersion(POLICY, TENANT, 1, definition, "f1-test",
                    new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", START, "fixture", START);
            var entity = new Entity(ENTITY, TENANT, "server", "fixture", null, null,
                    LifecycleState.ACTIVE, null, null, null, null, null, START, START,
                    "fixture", START, START);
            when(entities.list(eq(TENANT), eq(1), anyInt()))
                    .thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
            when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(policy));
            when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(policy));
            when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(version));
            when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenAnswer(call -> persisted);
            when(policies.latestEvalUpdatedAtForPolicy(TENANT, POLICY)).thenAnswer(call -> Optional.ofNullable(savedAt));
            doAnswer(call -> {
                persisted = call.getArgument(3);
                savedAt = call.getArgument(4);
                return null;
            }).when(policies).saveEvalState(eq(TENANT), eq(POLICY), eq(ENTITY), any(), any());
            when(alerts.findOpenByTenantAndKeyForUpdate(TENANT, KEY))
                    .thenAnswer(call -> "RESOLVED".equals(alert.lifecycleState()) ? Optional.empty() : Optional.of(alert));
            when(alerts.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(call -> {
                assertEquals(alert.version(), call.<Long>getArgument(1).longValue(), "optimistic lock fixture");
                alert = call.getArgument(0);
                return 1;
            });
            when(lifecycle.nextSeqForAlert(TENANT, ALERT)).thenAnswer(call -> (long) events.size() + 1L);
            doAnswer(call -> {
                events.add(call.getArgument(0));
                return null;
            }).when(lifecycle).append(any(AlertLifecycleEvent.class));
        }

        void seedOneClear(Instant observedAt) {
            persisted = new EvalStateSnapshot(0, 1, null, null, TriState.FALSE, observedAt,
                    null, 20.0, 0, null, false);
        }

        void maintenance(String effect) {
            var window = new MaintenanceWindow(new UUID(1, 5), TENANT,
                    Map.of("scopeKind", "ENTITY", "scopeId", ENTITY.toString()), "UTC", null,
                    START.minusSeconds(10), START.plusSeconds(10), effect, "ACTIVE",
                    "fixture", null, null, 1L, START, START, "fixture");
            when(maintenance.listByTenant(TENANT, null)).thenReturn(List.of(window));
        }

        Tick evaluate(Instant now, Double value, Instant observedAt, Path path) {
            var service = new AlertGenerationService(tenants, entities, policies, alerts, lifecycle, evidence,
                    telemetry, collectors, memberships, maintenance, null, null, null,
                    Clock.fixed(now, ZoneOffset.UTC));
            when(collectors.assessEntities(eq(TENANT), any(), eq(now))).thenReturn(Map.of(ENTITY,
                    new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "fixture-agent", now)));
            Map<UUID, EntityTelemetrySnapshot> snapshots = value == null ? Map.of() : Map.of(ENTITY,
                    new EntityTelemetrySnapshot(ENTITY, 1, observedAt, 1, "fixture-agent", "AGENT",
                            Map.of(METRIC, value), Map.of(METRIC, 1), Map.of(), Map.of(METRIC, observedAt)));
            when(telemetry.readLatestForEntities(eq(TENANT), any(), any(), eq(now)))
                    .thenReturn(new TelemetryEvidenceBatch(true, snapshots));
            int resolved = path == Path.LIVE
                    ? service.evaluatePolicy(TENANT, POLICY, now, null, null, null, "f1-test").alertsResolved()
                    : service.evaluateTenantPolicies(TENANT, now, "f1-test", 10, true).alertsResolved();
            assertEquals(now, savedAt, "policy/entity must actually evaluate and save its state");
            return new Tick(resolved, persisted, alert, List.copyOf(events));
        }
    }
}
