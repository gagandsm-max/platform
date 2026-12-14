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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP-F1 / Codex finding F1-01 (LEAD-AUTHORED by Claude, NOT_CERTIFIED, needs an independent audit).
 *
 * A MISSING root must not treat a fresh quality-2 (DEGRADED) observation as a qualified clear. Before the fix,
 * {@code evalMissing} rejected only quality 0, so N distinct degraded observations resolved an open alert without
 * any GOOD clear (at count 1 a single degraded observation resolved it). Static, rate and baseline already reject
 * quality 2. The tests drive the real {@code AlertGenerationService} through the live and the scheduled path; the
 * quality is the only thing that varies between the failing sequence and its GOOD control.
 */
class WpF1MissingQualityTest {

    private static final Instant START = Instant.parse("2026-12-12T12:00:00Z");
    private static final UUID TENANT = new UUID(1, 1);
    private static final UUID POLICY = new UUID(1, 2);
    private static final UUID ENTITY = new UUID(1, 3);
    private static final UUID ALERT = new UUID(1, 4);
    private static final String KEY = "policy:" + POLICY + "|entity:" + ENTITY;
    private static final String METRIC = "cpu.utilization";
    private static final int GOOD = 1;
    private static final int DEGRADED = 2;

    enum Path { LIVE, SCHEDULED }

    // ---- Evaluator level -------------------------------------------------------------------------------------

    private static EvaluationContext ctx(MetricSample s, EvalStateSnapshot state) {
        return new EvaluationContext(TENANT, ENTITY, START, Map.of("m", s),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", START), null, state);
    }

    private static MetricSample sample(int quality, Instant at) {
        return new MetricSample("m", 1.0, null, quality, at, null);
    }

    @Test
    void degradedFreshObservationIsUnknownAndNeverQualifiesRecovery() {
        var expr = ThresholdExprV1.missing("miss", "m", 60, 1800);
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(expr,
                ctx(sample(DEGRADED, START.minusSeconds(10)), EvalStateSnapshot.initial()));
        assertEquals(TriState.UNKNOWN, d.outcome(), "a degraded observation is not a clear");
        assertFalse(d.recoveryQualified(), "a degraded observation must not qualify recovery");
        assertNull(d.nextState().lastObservedAt(), "a degraded observation must not advance the watermark");
    }

    @Test
    void goodFreshObservationStillQualifiesRecovery() {
        var expr = ThresholdExprV1.missing("miss", "m", 60, 1800);
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(expr,
                ctx(sample(GOOD, START.minusSeconds(10)), EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, d.outcome());
        assertTrue(d.recoveryQualified());
        assertEquals(START.minusSeconds(10), d.nextState().lastObservedAt());
    }

    // Failing-first independent safety probe: an inapplicable business-time child must not
    // become a qualified operational clear via an AND composite, especially with degraded evidence.
    @ParameterizedTest
    @EnumSource(Path.class)
    void compositeExpectedStateAndDegradedMissingMustNotResolveAtCountOne(Path path) throws Exception {
        var held = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
                {
                  "expr_id": "hold",
                  "kind": "BUSINESS_TIME",
                  "calendar_id": "00000000-0000-0001-0000-000000000007",
                  "calendar_version_no": 1,
                  "applicability": "OUTSIDE_WINDOW",
                  "gap_behavior": "OUTSIDE_WINDOW",
                  "fold_behavior": "EARLIER_OFFSET",
                  "timezone": "UTC",
                  "child": {
                    "expr_id": "held-missing",
                    "kind": "MISSING",
                    "input_ref": "cpu.utilization",
                    "expected_cadence_seconds": 60,
                    "freshness_deadline_seconds": 300
                  }
                }
                """, ThresholdExprV1.class);
        var missing = ThresholdExprV1.missing("missing", METRIC, 60, 300);
        var root = ThresholdExprV1.composite("and", "AND", List.of(missing, held));
        Fixture f = new Fixture(1, root);
        // START is noon UTC: outside-window policy is inapplicable (EXPECTED_STATE).
        // There is no GOOD sample for any leaf. Neither UNKNOWN nor hold may establish restoration.
        f.evaluate(START, DEGRADED, START, path).expectOpenWithCount(0);
    }

    // ---- Service level: the Codex F1-01 sequence ---------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Path.class)
    void twoDegradedObservationsNeverResolveAnOpenMissingAlertAtCountTwo(Path path) {
        Fixture f = new Fixture(2);
        f.evaluate(START, DEGRADED, START, path).expectOpenWithCount(0);
        f.evaluate(START.plusSeconds(60), DEGRADED, START.plusSeconds(60), path).expectOpenWithCount(0);
        f.evaluate(START.plusSeconds(120), DEGRADED, START.plusSeconds(120), path).expectOpenWithCount(0);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aDegradedObservationNeverResolvesAnOpenMissingAlertAtCountOne(Path path) {
        new Fixture(1).evaluate(START, DEGRADED, START, path).expectOpenWithCount(0);
        new Fixture(null).evaluate(START, DEGRADED, START, path).expectOpenWithCount(0);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void goodObservationsStillResolveAtTheSecondDistinctClear(Path path) {
        Fixture f = new Fixture(2);
        f.evaluate(START, GOOD, START, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), GOOD, START.plusSeconds(60), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aGoodObservationStillResolvesAtCountOne(Path path) {
        new Fixture(1).evaluate(START, GOOD, START, path).expectResolved();
        new Fixture(null).evaluate(START, GOOD, START, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aDegradedCycleBreaksTheStreakAndTwoMoreGoodClearsAreNeeded(Path path) {
        Fixture f = new Fixture(2);
        f.evaluate(START, GOOD, START, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), DEGRADED, START.plusSeconds(60), path).expectOpenWithCount(0);
        f.evaluate(START.plusSeconds(120), GOOD, START.plusSeconds(120), path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(180), GOOD, START.plusSeconds(180), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void degradedObservationsBetweenGoodClearsNeverCompleteTheStreak(Path path) {
        Fixture f = new Fixture(2);
        f.evaluate(START, GOOD, START, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), DEGRADED, START.plusSeconds(60), path).expectOpenWithCount(0);
        f.evaluate(START.plusSeconds(120), DEGRADED, START.plusSeconds(120), path).expectOpenWithCount(0);
        f.evaluate(START.plusSeconds(180), GOOD, START.plusSeconds(180), path).expectOpenWithCount(1);
    }

    private record Tick(int resolved, EvalStateSnapshot state, AlertCurrent alert,
                        List<AlertLifecycleEvent> events) {
        void expectOpenWithCount(int count) {
            assertEquals(0, resolved, "no recovery without the configured number of GOOD clears");
            assertFalse("RESOLVED".equals(alert.lifecycleState()), "persisted alert must remain open");
            assertEquals(0L, events.stream().filter(e -> "RESOLVED".equals(e.toState())).count(),
                    "no recovery event without the configured number of GOOD clears");
            assertEquals(count, state.consecutiveClearCount(), "persisted recovery streak");
        }

        void expectResolved() {
            assertEquals(1, resolved, "the decisive GOOD clear must resolve the one existing alert");
            assertEquals("RESOLVED", alert.lifecycleState(), "persisted alert lifecycle");
            assertEquals(1L, events.stream().filter(e -> "RESOLVED".equals(e.toState())).count(),
                    "exactly one recovery event");
        }
    }

    /**
     * Storage seam copied from WpF1RecoveryStabilityTest: each new service instance reads the exact state last passed
     * to the repository. Differences: the root is a MISSING expression and the sample quality is a parameter
     * (the shared fixture hardcodes quality 1, which is why it could not see this defect).
     */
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
                "STALE", "CRITICAL", "MEDIUM", "ACKNOWLEDGED", null, null, null, List.of(), 1,
                START.minusSeconds(600), START.minusSeconds(120), "fixture-before", null, 1L, START, START);

        Fixture(Integer count) {
            this(count, ThresholdExprV1.missing("missing-cpu", METRIC, 60, 300));
        }

        Fixture(Integer count, ThresholdExprV1 root) {
            var definition = new AlertPolicyDefinitionV1("1.0",
                    new SubjectSelectorV1("TENANT", null, METRIC, null, false), "CPU", root, null,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                    new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, count), "f1-test", Map.of());
            AlertPolicyValidator.validateOrThrow(TENANT, definition);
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

        Tick evaluate(Instant now, int quality, Instant observedAt, Path path) {
            var service = new AlertGenerationService(tenants, entities, policies, alerts, lifecycle, evidence,
                    telemetry, collectors, memberships, maintenance, null, null, null,
                    Clock.fixed(now, ZoneOffset.UTC));
            when(collectors.assessEntities(eq(TENANT), any(), eq(now))).thenReturn(Map.of(ENTITY,
                    new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "fixture-agent", now)));
            Map<UUID, EntityTelemetrySnapshot> snapshots = Map.of(ENTITY,
                    new EntityTelemetrySnapshot(ENTITY, 1, observedAt, quality, "fixture-agent", "AGENT",
                            Map.of(METRIC, 20.0), Map.of(METRIC, quality), Map.of(), Map.of(METRIC, observedAt)));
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
