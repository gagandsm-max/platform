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
import com.platform.core.persistence.MembershipRepository;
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

class WpF1ProofAndActivationTest {

    private static final Instant START = Instant.parse("2026-12-12T12:00:00Z");
    private static final UUID TENANT = new UUID(1, 1);
    private static final UUID POLICY = new UUID(1, 2);
    private static final UUID ENTITY = new UUID(1, 3);
    private static final UUID ALERT = new UUID(1, 4);
    private static final String KEY = "policy:" + POLICY + "|entity:" + ENTITY;
    private static final String METRIC = "cpu.utilization";

    enum Path { LIVE, SCHEDULED }

    private static final String MEMORY = "memory.utilization";

    @ParameterizedTest
    @EnumSource(Path.class)
    void andReplayOfProvingChildDoesNotIncrementButLaterCpuClearResolves(Path path) {
        Fixture f = historyWithUnrelatedHighWater(path);
        f.evaluate(at(120), mixed(at(120), at(120)), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void andDistinctLaggedCpuProofIsNotBlockedByNonProvingMemoryHighWater(Path path) {
        Fixture f = historyWithUnrelatedHighWater(path);
        // CPU+30 is distinct from CPU+0 and still inside the 300s freshness window.
        // MEMORY stays breached: neither its +60 high-water nor its newer +120 sample proves a clear.
        f.evaluate(at(120), mixed(at(30), at(120)), path).expectResolved();
    }

    private static Fixture historyWithUnrelatedHighWater(Path path) {
        Fixture f = new Fixture(2, ThresholdExprV1.composite("cpu-and-memory", "AND",
                List.of(leaf(METRIC), leaf(MEMORY))));
        f.evaluate(at(0), mixed(at(0), at(0)), path).expectOpenWithCount(1);
        f.evaluate(at(60), mixed(at(0), at(60)), path).expectOpenWithCount(1);
        return f;
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void supportedRootDurationCountsEachDistinctClearOnce(Path path) {
        exerciseTemporal(path, ThresholdExprV1.duration("duration", leaf(METRIC), 120, "RESET", 0));
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void supportedRootConsecutiveCountsEachDistinctClearOnce(Path path) {
        exerciseTemporal(path, ThresholdExprV1.consecutive("consecutive", leaf(METRIC), 3, "RESET"));
    }

    private static void exerciseTemporal(Path path, ThresholdExprV1 root) {
        Fixture f = new Fixture(3, root);
        f.evaluate(at(0), clear(at(0)), path).expectOpenWithCount(1);
        f.evaluate(at(60), clear(at(0)), path).expectOpenWithCount(1);
        f.evaluate(at(120), clear(at(120)), path).expectOpenWithCount(2);
        f.evaluate(at(180), clear(at(180)), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void preActivationProofCannotBuildVersionTwoStreak(Path path) {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(-60), clear(at(-60)), path).expectOpenWithCount(1);
        if (path == Path.SCHEDULED) {
            // Prefetch under v1, activate v2 before consumption, explicitly disable cadence.
            var prefetched = f.prefetch(at(0), clear(at(0)));
            f.activate(2, at(1));
            f.consume(at(1), prefetched).expectOpenWithCount(0);
        } else {
            f.activate(2, at(1));
            f.evaluate(at(1), clear(at(0)), path).expectOpenWithCount(0);
        }
        f.evaluate(at(61), clear(at(61)), path).expectOpenWithCount(1);
        f.evaluate(at(121), clear(at(121)), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void unchangedVersionCountsSameFreshProof(Path path) {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(-60), clear(at(-60)), path).expectOpenWithCount(1);
        if (path == Path.SCHEDULED) {
            f.consume(at(1), f.prefetch(at(0), clear(at(0)))).expectResolved();
        } else {
            f.evaluate(at(1), clear(at(0)), path).expectResolved();
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void siblingPostActivationWriteCannotBlessTargetPreActivationStreak(Path path) {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(-60), clear(at(-60)), path).expectOpenWithCount(1);
        f.activate(2, at(1));
        // Model MAX(updated_at) after a sibling saved under v2 but before this target was
        // evaluated again. This target still reloads precisely its persisted v1 snapshot.
        f.siblingSavedAt = at(30);
        f.evaluate(at(61), clear(at(61)), path).expectOpenWithCount(1);
        f.evaluate(at(121), clear(at(121)), path).expectResolved();
    }

    private record Observation(double value, Instant at) {}

    private static Instant at(long seconds) {
        return START.plusSeconds(seconds);
    }

    private static Map<String, Observation> clear(Instant observedAt) {
        return Map.of(METRIC, new Observation(20.0, observedAt));
    }

    private static Map<String, Observation> mixed(Instant cpuAt, Instant memoryAt) {
        return Map.of(METRIC, new Observation(20.0, cpuAt), MEMORY, new Observation(97.0, memoryAt));
    }

    private static ThresholdExprV1 leaf(String input) {
        return ThresholdExprV1.staticExpr(input, input,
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
        private final AlertPolicyDefinitionV1 definition;
        private AlertPolicy active;
        private Instant siblingSavedAt;
        private final List<AlertLifecycleEvent> events = new ArrayList<>();
        private EvalStateSnapshot persisted = EvalStateSnapshot.initial();
        private Instant savedAt;
        private AlertCurrent alert = new AlertCurrent(ALERT, TENANT, KEY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null, List.of(), 1,
                START.minusSeconds(600), START.minusSeconds(120), "fixture-before", null, 1L, START, START);

        Fixture(Integer count, ThresholdExprV1 root) {
            definition = new AlertPolicyDefinitionV1("1.0",
                    new SubjectSelectorV1("TENANT", null, METRIC, null, false), "CPU", root, null,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                    new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, count), "f1-test", Map.of());
            activate(1, at(-300));
            var entity = new Entity(ENTITY, TENANT, "server", "fixture", null, null,
                    LifecycleState.ACTIVE, null, null, null, null, null, START, START,
                    "fixture", START, START);
            when(entities.list(eq(TENANT), eq(1), anyInt()))
                    .thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
            when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenAnswer(call -> List.of(active));
            when(policies.findPolicy(TENANT, POLICY)).thenAnswer(call -> Optional.of(active));
            when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenAnswer(call -> persisted);
            when(policies.latestEvalUpdatedAtForPolicy(TENANT, POLICY)).thenAnswer(call -> Optional.ofNullable(
                    siblingSavedAt != null && (savedAt == null || siblingSavedAt.isAfter(savedAt))
                            ? siblingSavedAt : savedAt));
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

        void activate(int version, Instant activatedAt) {
            active = new AlertPolicy(POLICY, TENANT, "f1", "CPU", Map.of(), "ACTIVE", version, 3L,
                    at(-300), activatedAt, "fixture");
            var revision = new AlertPolicyVersion(POLICY, TENANT, version, definition, "f1-test",
                    new byte[]{1, (byte) version}, "ACTIVE", "bt-1", "sh-1", activatedAt, "fixture", activatedAt);
            when(policies.findVersion(TENANT, POLICY, version)).thenReturn(Optional.of(revision));
        }

        private AlertGenerationService service(Instant now) {
            when(collectors.assessEntities(eq(TENANT), any(), eq(now))).thenReturn(Map.of(ENTITY,
                    new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "fixture-agent", now)));
            return new AlertGenerationService(tenants, entities, policies, alerts, lifecycle, evidence,
                    telemetry, collectors, memberships, Clock.fixed(now, ZoneOffset.UTC));
        }

        private void arrangeTelemetry(Instant now, Map<String, Observation> observations) {
            var values = new java.util.HashMap<String, Double>();
            var qualities = new java.util.HashMap<String, Integer>();
            var timestamps = new java.util.HashMap<String, Instant>();
            observations.forEach((key, observation) -> {
                values.put(key, observation.value());
                qualities.put(key, 1);
                timestamps.put(key, observation.at());
            });
            Instant latest = timestamps.values().stream().max(Instant::compareTo).orElseThrow();
            EntityTelemetrySnapshot snapshot = new EntityTelemetrySnapshot(ENTITY, 1, latest, 1,
                    "fixture-agent", "AGENT", values, qualities, Map.of(), timestamps);
            when(telemetry.readLatestForEntities(eq(TENANT), any(), any(), eq(now))).thenReturn(
                    new TelemetryEvidenceBatch(true, Map.of(ENTITY, snapshot)));
        }

        AlertGenerationService.PrefetchedTenantTelemetry prefetch(Instant now, Map<String, Observation> observations) {
            arrangeTelemetry(now, observations);
            return service(now).prefetchTenantTelemetry(TENANT, now, 10, false);
        }

        Tick consume(Instant now, AlertGenerationService.PrefetchedTenantTelemetry prefetched) {
            var result = service(now).evaluateTenantPoliciesWithPrefetched(TENANT, now, "f1-probe", 10, false, prefetched);
            return tick(now, result.summary().alertsResolved());
        }

        Tick evaluate(Instant now, Map<String, Observation> observations, Path path) {
            arrangeTelemetry(now, observations);
            var runner = service(now);
            int resolved = path == Path.LIVE
                    ? runner.evaluatePolicy(TENANT, POLICY, now, null, null, null, "f1-probe").alertsResolved()
                    : runner.evaluateTenantPolicies(TENANT, now, "f1-probe", 10, false).alertsResolved();
            return tick(now, resolved);
        }

        private Tick tick(Instant now, int resolved) {
            assertEquals(now, savedAt, "policy/entity must actually evaluate and save its state");
            return new Tick(resolved, persisted, alert, List.copyOf(events));
        }
    }
}
