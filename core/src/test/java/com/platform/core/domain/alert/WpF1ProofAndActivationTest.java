package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.incident.ServiceDefinition;
import com.platform.core.domain.incident.ServiceImpactService;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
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
    void andRejectsLaggedCpuProofWithoutResolvingOrKeepingAStreak(Path path) {
        assertLaggedProofFailsClosed(historyWithUnrelatedHighWater(path), path);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void supportedGroupAndRejectsLaggedCpuProofWithoutResolvingOrKeepingAStreak(Path path) {
        assertLaggedProofFailsClosed(historyWithUnrelatedHighWater(path, groupAnd()), path);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void supportedGroupAndDoesNotCountReplayButAcceptsContemporaneousProof(Path path) {
        Fixture f = historyWithUnrelatedHighWater(path, groupAnd());
        f.evaluate(at(120), mixed(at(120), at(120)), path).expectResolved();
    }

    private static void assertLaggedProofFailsClosed(Fixture f, Path path) {
        // KNOWN_LIMITATION (D-F1-01 / WP-A2S): CPU@+30 is fresh and distinct from CPU@0,
        // but already below the entity-wide high-water (+60 from still-breached memory).
        // Liveness for this lagged clear awaits per-node state. UNKNOWN must reset without resolving.
        var observations = mixed(at(30), at(120));
        var samples = Map.of(
                METRIC, new MetricSample(METRIC, 20.0, null, 1, at(30), "%"),
                MEMORY, new MetricSample(MEMORY, 97.0, null, 1, at(120), "%"));
        var context = new EvaluationContext(TENANT, ENTITY, at(120), samples,
                new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "fixture-agent", at(120)),
                f.alert, f.persisted, Map.of(), false, false, false, false);
        var decision = ThresholdEvaluator.evaluatePolicy(
                f.definition.rootCondition(), f.definition.severityMapping(), f.definition.evidenceClass(), context);
        assertEquals(TriState.UNKNOWN, decision.outcome());
        f.evaluate(at(120), observations, path).expectOpenWithCount(0);
    }

    private static ThresholdExprV1 and() {
        return ThresholdExprV1.composite("cpu-and-memory", "AND", List.of(leaf(METRIC), leaf(MEMORY)));
    }

    private static ThresholdExprV1 groupAnd() {
        return ThresholdExprV1.group("group-and", new SubjectSelectorV1("TENANT", null, METRIC, null, false),
                and(), "ANY", 1, null, null, 300, 120);
    }

    private static Fixture historyWithUnrelatedHighWater(Path path) {
        return historyWithUnrelatedHighWater(path, and());
    }

    private static Fixture historyWithUnrelatedHighWater(Path path, ThresholdExprV1 root) {
        Fixture f = new Fixture(2, root);
        f.evaluate(at(0), mixed(at(0), at(0)), path).expectOpenWithCount(1);
        f.evaluate(at(60), mixed(at(0), at(60)), path).expectOpenWithCount(1);
        return f;
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void collectorOfflineResetCannotMakePreviouslyCountedClearNewAgain(Path path) {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(0), clear(at(0)), path).expectOpenWithCount(1);
        f.collectorStatus = "OFFLINE";
        f.evaluate(at(60), clear(at(0)), path).expectOpenWithCount(0);
        f.collectorStatus = "HEALTHY";
        Tick replay = f.evaluate(at(120), clear(at(0)), path);
        Tick firstNew = f.evaluate(at(180), clear(at(180)), path);
        Tick secondNew = f.evaluate(at(240), clear(at(240)), path);
        assertAll("replay after reset and earliest legitimate recovery",
                () -> replay.expectOpenWithCount(0),
                () -> firstNew.expectOpenWithCount(1),
                secondNew::expectResolved);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void literalUnknownCollectorDoesNotBlockGoodClearD_F1_03(Path path) {
        Fixture f = new Fixture(2, leaf(METRIC));
        // D-F1-03: UNKNOWN is not OFFLINE or DEGRADED; fresh GOOD evidence counts.
        f.collectorStatus = "UNKNOWN";
        f.evaluate(at(0), clear(at(0)), path).expectOpenWithCount(1);
        f.evaluate(at(60), clear(at(60)), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void absentCollectorRecordDoesNotBlockGoodClearD_F1_03(Path path) {
        Fixture f = new Fixture(2, leaf(METRIC));
        // D-F1-03: no assigned collector record does not disqualify a GOOD clear.
        f.collectorStatus = null;
        f.evaluate(at(0), clear(at(0)), path).expectOpenWithCount(1);
        f.evaluate(at(60), clear(at(60)), path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void staggeredQualifiedClearsPreserveWatermarkForRealComposedHealthAndServiceReaders(Path path) {
        Fixture f = new Fixture(2, ThresholdExprV1.composite("cpu-or-memory", "OR",
                List.of(leaf(METRIC), leaf(MEMORY))));
        // Use recent data within the real readers' public clock window. Both leaves are GOOD
        // on both cycles, distinct, and staggered ten seconds; neither second sample is out of order.
        Instant done = Instant.now().minusSeconds(1);
        Instant first = done.minusSeconds(60);
        f.evaluate(first, bothClear(first.minusSeconds(10), first), path).expectOpenWithCount(1);
        f.evaluate(done, bothClear(done.minusSeconds(10), done), path).expectResolved();
        f.expectCurrentProjectionHealthy(done);
    }


    enum ResetTick {
        COLLECTOR_DEGRADED, MUTED, MAINTENANCE_EXPECTED, MAINTENANCE_SUPPRESSED,
        TRUE, UNKNOWN, STALE
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> resetTicks() {
        return java.util.Arrays.stream(Path.values()).flatMap(path -> java.util.Arrays.stream(ResetTick.values())
                .map(reset -> org.junit.jupiter.params.provider.Arguments.of(path, reset)));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("resetTicks")
    void resetTickDoesNotLetAnOldClearCountAgain(Path path, ResetTick reset) {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(0), clear(at(0)), path).expectOpenWithCount(1);
        f.resetTick = reset;
        int resetAt = reset == ResetTick.STALE ? 360 : 60;
        var resetSamples = switch (reset) {
            case TRUE -> Map.of(METRIC, new Observation(97.0, at(resetAt)));
            case UNKNOWN -> Map.of(MEMORY, new Observation(97.0, at(resetAt)));
            default -> clear(at(0));
        };
        f.evaluate(at(resetAt), resetSamples, path).expectOpenWithCount(0);
        f.resetTick = null;
        Tick replay = f.evaluate(at(resetAt + 60), clear(at(0)), path);
        Tick firstNew = f.evaluate(at(resetAt + 120), clear(at(resetAt + 120)), path);
        Tick secondNew = f.evaluate(at(resetAt + 180), clear(at(resetAt + 180)), path);
        assertAll("reset must require two new clears",
                () -> replay.expectOpenWithCount(0), () -> firstNew.expectOpenWithCount(1),
                secondNew::expectResolved);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void newerNonProvingSiblingCannotRestartAResetStreak(Path path) {
        Fixture f = new Fixture(2, ThresholdExprV1.composite("cpu-and-memory", "AND",
                List.of(leaf(METRIC), leaf(MEMORY))));
        f.evaluate(at(0), mixed(at(0), at(0)), path).expectOpenWithCount(1);
        f.collectorStatus = "OFFLINE";
        f.evaluate(at(60), mixed(at(0), at(0)), path).expectOpenWithCount(0);
        f.collectorStatus = "HEALTHY";
        // The CPU proof is a replay at exactly the prior watermark, not a lagged new sample.
        // Only the memory sample advances and memory does not prove the AND clear.
        Tick replay = f.evaluate(at(120), mixed(at(0), at(120)), path);
        Tick firstNew = f.evaluate(at(180), mixed(at(180), at(180)), path);
        assertAll("a new non-proving sample must not admit an old proof",
                () -> replay.expectOpenWithCount(0),
                () -> firstNew.expectOpenWithCount(1));
    }

    @org.junit.jupiter.api.Test
    void scheduledRepeatOfFirstLiveClearDoesNotResolve() {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(0), clear(at(0)), Path.LIVE).expectOpenWithCount(1);
        f.evaluate(at(60), clear(at(0)), Path.SCHEDULED).expectOpenWithCount(1);
        f.evaluate(at(120), clear(at(120)), Path.SCHEDULED).expectResolved();
    }

    @org.junit.jupiter.api.Test
    void replayOfTheSamePreResetClearAcrossLiveAndScheduledDoesNotSeedStreak() {
        Fixture f = new Fixture(2, leaf(METRIC));
        f.evaluate(at(0), clear(at(0)), Path.LIVE).expectOpenWithCount(1);
        f.collectorStatus = "DEGRADED";
        f.evaluate(at(60), clear(at(0)), Path.SCHEDULED).expectOpenWithCount(0);
        f.collectorStatus = "HEALTHY";
        f.evaluate(at(120), clear(at(0)), Path.LIVE).expectOpenWithCount(0);
        f.evaluate(at(180), clear(at(0)), Path.SCHEDULED).expectOpenWithCount(0);
        f.evaluate(at(240), clear(at(240)), Path.SCHEDULED).expectOpenWithCount(1);
        f.evaluate(at(300), clear(at(300)), Path.SCHEDULED).expectResolved();
    }

    private static Map<String, Observation> bothClear(Instant cpuAt, Instant memoryAt) {
        return Map.of(METRIC, new Observation(20.0, cpuAt), MEMORY, new Observation(25.0, memoryAt));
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
        private final com.platform.core.persistence.MaintenanceWindowRepository maintenance = mock(com.platform.core.persistence.MaintenanceWindowRepository.class);
        private final com.platform.core.persistence.AlertMuteRepository mutes = mock(com.platform.core.persistence.AlertMuteRepository.class);
        private ResetTick resetTick;
        private final AlertPolicyDefinitionV1 definition;
        private AlertPolicy active;
        private Instant siblingSavedAt;
        private String collectorStatus = "HEALTHY";
        private EntityTelemetrySnapshot latestSnapshot;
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
            AlertPolicyValidator.validateOrThrow(TENANT, definition);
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
            when(collectors.assessEntities(eq(TENANT), any(), eq(now))).thenReturn(
                    collectorStatus == null ? Map.of() : Map.of(ENTITY,
                    new CollectorHealthAssessment(resetTick == ResetTick.COLLECTOR_DEGRADED ? "DEGRADED" : collectorStatus,
                            "UNKNOWN".equals(collectorStatus) ? "NO_ASSIGNED_COLLECTOR" : "AGENT_ACTIVE",
                            "fixture-agent", now)));
            when(mutes.listActive(TENANT, now)).thenReturn(resetTick == ResetTick.MUTED
                    ? List.of(new AlertMute(new UUID(1, 8), TENANT, "fixture", null, "ENTITY",
                            ENTITY.toString(), now.plusSeconds(30), "fixture", true, 1L, now, now))
                    : List.of());
            String effect = resetTick == ResetTick.MAINTENANCE_EXPECTED ? "EXPECTED_STATE"
                    : resetTick == ResetTick.MAINTENANCE_SUPPRESSED ? "SUPPRESS_ALERTING" : null;
            when(maintenance.listByTenant(TENANT, null)).thenReturn(effect == null ? List.of()
                    : List.of(new MaintenanceWindow(new UUID(1, 7), TENANT, Map.of("entityId", ENTITY.toString()),
                            "UTC", null, now.minusSeconds(1), now.plusSeconds(30), effect, "ACTIVE",
                            "fixture", null, null, 1L, now, now, "fixture")));
            return new AlertGenerationService(tenants, entities, policies, alerts, lifecycle, evidence,
                    telemetry, collectors, memberships, maintenance, mutes, null, null, Clock.fixed(now, ZoneOffset.UTC));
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
            latestSnapshot = new EntityTelemetrySnapshot(ENTITY, 1, latest, 1,
                    "fixture-agent", "AGENT", values, qualities, Map.of(), timestamps);
            when(telemetry.readLatestForEntities(eq(TENANT), any(), any(), eq(now))).thenReturn(
                    new TelemetryEvidenceBatch(true, Map.of(ENTITY, latestSnapshot)));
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

        // Composed candidate: exercise both real F3 readers with the same persisted row.
        void expectCurrentProjectionHealthy(Instant evaluatedAt) {
            var topology = mock(TopologyDependencyRepository.class);
            UUID serviceId = new UUID(1, 5);
            when(topology.listServicesForEntitiesBounded(
                    TENANT, Set.of(ENTITY), ServiceImpactService.MAX_IMPACTED_SERVICES + 1))
                    .thenReturn(List.of(new ServiceDefinition(serviceId, TENANT, "fixture-service",
                            "HIGH", 1, 1L, evaluatedAt, evaluatedAt)));
            when(topology.listServiceMembersBounded(TENANT, serviceId, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                    .thenReturn(List.of(new ServiceMember(serviceId, TENANT, ENTITY, "PRIMARY", 1, evaluatedAt)));
            // Both real readers consume the same row produced by the service and the same GOOD snapshot.
            when(policies.listActivePolicyEvalStatesByEntity(eq(TENANT), any()))
                    .thenAnswer(call -> Map.of(ENTITY, List.of(persisted)));
            when(policies.listActivePolicyEvalEvidenceByEntity(eq(TENANT), eq(List.of(ENTITY))))
                    .thenAnswer(call -> Map.of(ENTITY, List.of(
                            new AlertPolicyRepository.ActivePolicyEvalEvidence(POLICY, 1, persisted))));
            when(alerts.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), anyInt(), anyLong()))
                    .thenAnswer(call -> List.of(alert));
            when(telemetry.readLatestForEntities(eq(TENANT), any(), any(), any()))
                    .thenReturn(new TelemetryEvidenceBatch(true, Map.of(ENTITY, latestSnapshot)));
            when(collectors.assessEntities(eq(TENANT), any(), any())).thenAnswer(call -> Map.of(ENTITY,
                    new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "fixture-agent", call.getArgument(2))));

            var health = new HealthQueryService(tenants, entities, alerts, telemetry, collectors,
                    memberships, topology, policies, 300L);
            var item = health.grid(TENANT, null, null, null, null, null, null, 50, evaluatedAt).items().get(0);
            var serviceImpact = new ServiceImpactService(topology, alerts, collectors, telemetry, policies, 300L);
            var impact = serviceImpact.assessImpactedServices(TENANT, Set.of(ENTITY)).get(0);
            assertAll("both projections must accept the post-recovery evaluation watermark",
                    () -> assertEquals(evaluatedAt, persisted.lastObservedAt()),
                    () -> assertEquals("UP", item.semanticState()),
                    () -> assertEquals("FRESH", item.freshness()),
                    () -> assertEquals("UP", impact.get("semanticState")),
                    () -> assertEquals(1, impact.get("healthyMembers")),
                    () -> assertEquals(0, impact.get("unevaluatedMembers")),
                    () -> assertEquals(Boolean.TRUE, impact.get("restorationVerified")));
            org.mockito.Mockito.verify(policies).listActivePolicyEvalEvidenceByEntity(TENANT, List.of(ENTITY));

            // Withhold the actual persisted row, retaining the applicable ACTIVE policy.
            // Mirror the real repository's missing-row UNKNOWN sentinel (empty map means no applicable policy).
            var missing = new EvalStateSnapshot(0, 0, null, null, TriState.UNKNOWN, null,
                    null, null, 0, null, false);
            when(policies.listActivePolicyEvalEvidenceByEntity(eq(TENANT), eq(List.of(ENTITY))))
                    .thenReturn(Map.of(ENTITY, List.of(
                            new AlertPolicyRepository.ActivePolicyEvalEvidence(POLICY, 1, missing))));
            var withheld = serviceImpact.assessImpactedServices(TENANT, Set.of(ENTITY)).get(0);
            assertAll("applicable policy without persisted evidence must not verify restoration",
                    () -> assertEquals("MONITORING_DEGRADED", withheld.get("semanticState")),
                    () -> assertEquals(0, withheld.get("healthyMembers")),
                    () -> assertEquals(1, withheld.get("unevaluatedMembers")),
                    () -> assertEquals(Boolean.FALSE, withheld.get("restorationVerified")));

            when(policies.listActivePolicyEvalEvidenceByEntity(eq(TENANT), eq(List.of(ENTITY))))
                    .thenReturn(Map.of(ENTITY, List.of(new AlertPolicyRepository.ActivePolicyEvalEvidence(
                            POLICY, 1, persisted.withLastObserved(evaluatedAt.minusSeconds(10))))));
            var stale = serviceImpact.assessImpactedServices(TENANT, Set.of(ENTITY)).get(0);
            assertAll("stale evaluation watermark must not verify restoration",
                    () -> assertEquals("MONITORING_DEGRADED", stale.get("semanticState")),
                    () -> assertEquals(0, stale.get("healthyMembers")),
                    () -> assertEquals(1, stale.get("unevaluatedMembers")),
                    () -> assertEquals(Boolean.FALSE, stale.get("restorationVerified")));
        }

        private Tick tick(Instant now, int resolved) {
            assertEquals(now, savedAt, "policy/entity must actually evaluate and save its state");
            return new Tick(resolved, persisted, alert, List.copyOf(events));
        }
    }
}
