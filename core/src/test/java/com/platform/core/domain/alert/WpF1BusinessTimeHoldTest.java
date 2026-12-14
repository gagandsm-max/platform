package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP-F1-BT / Codex finding D-F1-05 (LEAD-AUTHORED by Claude, NOT_CERTIFIED, needs an independent audit).
 *
 * A BUSINESS_TIME node outside its applicability window is HELD: the wrapped condition is eligible neither to fire
 * nor to clear (Platform_22 s6.1.10), so the node supplies no evidence either way. It used to return a firm,
 * recovery-qualified FALSE, which an open alert read as a clear (at the root, and under AND, OR, DURATION and
 * CONSECUTIVE) and, under NOT, as a firing TRUE. These tests pin the held node to UNKNOWN in every shape named by the
 * independent Codex report POC_CODEX_REPORT_20261213T1301Z (the oracle for the expectations), through the real
 * {@code AlertGenerationService} on the live and the scheduled path.
 *
 * Clock arithmetic: START is noon UTC. {@code OUTSIDE_WINDOW} applicability is a hold at noon (the evaluator's window
 * is 08:00-18:00 in the node's zone); {@code IN_WINDOW} is applicable at noon and a hold at 20:00.
 */
class WpF1BusinessTimeHoldTest {

    private static final Instant START = Instant.parse("2026-12-12T12:00:00Z");
    private static final UUID TENANT = new UUID(1, 1);
    private static final UUID POLICY = new UUID(1, 2);
    private static final UUID ENTITY = new UUID(1, 3);
    private static final UUID ALERT = new UUID(1, 4);
    private static final String KEY = "policy:" + POLICY + "|entity:" + ENTITY;
    private static final String METRIC = "cpu.utilization";
    private static final String XREF = "memory.utilization";
    private static final int GOOD = 1;
    private static final int DEGRADED = 2;
    private static final double X_HEALTHY = 50.0;
    private static final double X_BREACHING = 95.0;
    private static final ObjectMapper JSON = new ObjectMapper();

    enum Path { LIVE, SCHEDULED }

    // ---- Expression builders -----------------------------------------------------------------------------------

    private static final String MISSING_CHILD = """
            {
              "expr_id": "%s",
              "kind": "MISSING",
              "input_ref": "cpu.utilization",
              "expected_cadence_seconds": 60,
              "freshness_deadline_seconds": 300
            }
            """;

    private static ThresholdExprV1 parse(String json) {
        try {
            return JSON.readValue(json, ThresholdExprV1.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** BUSINESS_TIME wrapping a MISSING child on the cpu metric. */
    private static ThresholdExprV1 businessTime(String id, String applicability) {
        return parse("""
                {
                  "expr_id": "%s",
                  "kind": "BUSINESS_TIME",
                  "calendar_id": "00000000-0000-0001-0000-000000000007",
                  "calendar_version_no": 1,
                  "applicability": "%s",
                  "gap_behavior": "OUTSIDE_WINDOW",
                  "fold_behavior": "EARLIER_OFFSET",
                  "timezone": "UTC",
                  "child": %s
                }
                """.formatted(id, applicability, MISSING_CHILD.formatted(id + "-child")));
    }

    /** BUSINESS_TIME wrapping a DURATION that wraps a MISSING child. */
    private static ThresholdExprV1 businessTimeAroundDuration(String id, String applicability) {
        return parse("""
                {
                  "expr_id": "%s",
                  "kind": "BUSINESS_TIME",
                  "calendar_id": "00000000-0000-0001-0000-000000000007",
                  "calendar_version_no": 1,
                  "applicability": "%s",
                  "gap_behavior": "OUTSIDE_WINDOW",
                  "fold_behavior": "EARLIER_OFFSET",
                  "timezone": "UTC",
                  "child": {
                    "expr_id": "%s-duration",
                    "kind": "DURATION",
                    "duration_seconds": 300,
                    "unknown_behavior": "RESET",
                    "unknown_grace_seconds": 0,
                    "child": %s
                  }
                }
                """.formatted(id, applicability, id, MISSING_CHILD.formatted(id + "-child")));
    }

    private static ThresholdExprV1 hold(String id) {
        return businessTime(id, "OUTSIDE_WINDOW");
    }

    private static ThresholdExprV1 missing(String id) {
        return ThresholdExprV1.missing(id, METRIC, 60, 300);
    }

    private static ThresholdExprV1 staticX(String id) {
        return ThresholdExprV1.staticExpr(id, XREF,
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
    }

    private static ThresholdExprV1 and(String id, ThresholdExprV1... children) {
        return ThresholdExprV1.composite(id, "AND", List.of(children));
    }

    private static ThresholdExprV1 or(String id, ThresholdExprV1... children) {
        return ThresholdExprV1.composite(id, "OR", List.of(children));
    }

    private static ThresholdExprV1 not(String id, ThresholdExprV1 child) {
        return ThresholdExprV1.composite(id, "NOT", List.of(child));
    }

    /** Every shape of the Codex wrapper table (c) that the policy validator admits, keyed by a readable name. */
    private static Map<String, ThresholdExprV1> heldShapes() {
        Map<String, ThresholdExprV1> shapes = new LinkedHashMap<>();
        shapes.put("ROOT hold", hold("hold"));
        shapes.put("NOT(hold)", not("not", hold("hold")));
        shapes.put("OR(hold, hold)", or("or", hold("hold-a"), hold("hold-b")));
        shapes.put("OR(hold, healthy STATIC)", or("or", hold("hold"), staticX("x")));
        shapes.put("OR(hold, GOOD MISSING)", or("or", hold("hold"), missing("m")));
        shapes.put("DURATION(hold)", ThresholdExprV1.duration("duration", hold("hold"), 300, "RESET", 0));
        shapes.put("CONSECUTIVE(hold)", ThresholdExprV1.consecutive("consecutive", hold("hold"), 2, "RESET"));
        shapes.put("BUSINESS_TIME(DURATION(MISSING)) hold", businessTimeAroundDuration("hold", "OUTSIDE_WINDOW"));
        // Duet P40 item 3 (d): GROUP(BT OUT) resolved an open alert on the unfixed baseline.
        shapes.put("GROUP(hold)", ThresholdExprV1.group("group", new SubjectSelectorV1("TENANT", null, METRIC, null, false),
                hold("hold"), "ANY", 1, null, null, 300, 0));
        return shapes;
    }

    static Stream<String> heldShapeNames() {
        return heldShapes().keySet().stream();
    }

    static Stream<Arguments> heldShapeByPath() {
        List<Arguments> args = new ArrayList<>();
        for (String name : heldShapes().keySet()) {
            for (Path path : Path.values()) {
                args.add(Arguments.of(name, path));
            }
        }
        return args.stream();
    }

    /** A null recovery_stability_count behaves as 1. */
    private static int effective(Integer count) {
        return count == null ? 1 : count;
    }

    // ---- Evaluator level ---------------------------------------------------------------------------------------

    private static EvaluationContext ctx(Instant now, int missingQuality, double xValue, EvalStateSnapshot state) {
        Instant at = now.minusSeconds(5);
        return new EvaluationContext(TENANT, ENTITY, now,
                Map.of(METRIC, new MetricSample(METRIC, 20.0, null, missingQuality, at, null),
                        XREF, new MetricSample(XREF, xValue, null, GOOD, at, null)),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", now), null, state);
    }

    private static EvaluationDecision policyDecision(ThresholdExprV1 root, EvaluationContext ctx) {
        return ThresholdEvaluator.evaluatePolicy(root,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU", ctx);
    }

    @Test
    void anInapplicableWindowIsAnUnknownHoldAndLeavesTheStateUntouched() {
        EvalStateSnapshot state = EvalStateSnapshot.initial();
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(hold("hold"), ctx(START, GOOD, X_HEALTHY, state));
        assertEquals(TriState.UNKNOWN, d.outcome(), "a held node supplies no evidence: never a firm FALSE");
        assertFalse(d.recoveryQualified(), "a held node must not qualify recovery");
        assertTrue(d.overlayFlags().contains("BUSINESS_TIME_HOLD"), "the hold stays auditable");
        assertEquals(state, d.nextState(), "a held node returns the evaluation state unchanged (no proof time lent)");
    }

    @Test
    void anApplicableWindowDelegatesToItsChild() {
        ThresholdExprV1 node = businessTime("in", "IN_WINDOW");
        EvaluationDecision good = ThresholdEvaluator.evaluateNode(node,
                ctx(START, GOOD, X_HEALTHY, EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, good.outcome());
        assertTrue(good.recoveryQualified());
        EvaluationDecision degraded = ThresholdEvaluator.evaluateNode(node,
                ctx(START, DEGRADED, X_HEALTHY, EvalStateSnapshot.initial()));
        assertEquals(TriState.UNKNOWN, degraded.outcome(), "the applicable window must not launder a degraded child");
    }

    @ParameterizedTest
    @MethodSource("heldShapeNames")
    void aHeldNodeNeverBecomesAFirmFalseOrATrueInAnyWrapper(String name) {
        EvaluationDecision d = policyDecision(heldShapes().get(name),
                ctx(START, GOOD, X_HEALTHY, EvalStateSnapshot.initial()));
        assertEquals(TriState.UNKNOWN, d.outcome(), name + ": a hold must stay UNKNOWN (never clear, never fire)");
        assertFalse(d.recoveryQualified(), name + ": a hold must not qualify recovery");
    }

    @Test
    void aGenuinelyQualifiedSiblingStillDecidesWhereKleeneLogicAllows() {
        EvaluationDecision clear = policyDecision(and("and", hold("hold"), staticX("x")),
                ctx(START, GOOD, X_HEALTHY, EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, clear.outcome(), "a firm FALSE sibling decides an AND");
        assertTrue(clear.recoveryQualified(), "that clear is proven by the sibling, not by the hold");

        EvaluationDecision fire = policyDecision(or("or", hold("hold"), staticX("x")),
                ctx(START, GOOD, X_BREACHING, EvalStateSnapshot.initial()));
        assertEquals(TriState.TRUE, fire.outcome(), "a firm TRUE sibling decides an OR");

        EvaluationDecision stillBreaching = policyDecision(and("and", hold("hold"), staticX("x")),
                ctx(START, GOOD, X_BREACHING, EvalStateSnapshot.initial()));
        assertEquals(TriState.UNKNOWN, stillBreaching.outcome(),
                "a hold must never turn an AND with a breaching sibling into a firm FALSE");
        assertFalse(stillBreaching.recoveryQualified());
    }

    // ---- Service level -----------------------------------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("heldShapeByPath")
    void aHeldNodeNeverResolvesNorTouchesAnOpenAlertAtAnyCount(String name, Path path) {
        for (Integer count : new Integer[]{1, null, 2}) {
            Fixture f = new Fixture(count, heldShapes().get(name));
            Tick tick = f.evaluate(START, GOOD, X_HEALTHY, path);
            tick.expectOpenWithCount(0);
            tick.expectUntouched();
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aHoldNeverResolvesAnAlertWhoseOtherConditionIsStillBreaching(Path path) {
        // Duet P40 item 3 (b): on the unfixed baseline count 1 resolved on tick 1 and count 2 resolved on tick 3.
        for (Integer count : new Integer[]{1, null, 2, 3}) {
            Fixture f = new Fixture(count, and("and", hold("hold"), staticX("x")));
            for (int cycle = 0; cycle <= effective(count) + 1; cycle++) {
                Tick tick = f.evaluate(START.plusSeconds(60L * cycle), GOOD, X_BREACHING, path);
                tick.expectOpenWithCount(0);
                tick.expectUntouched();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void theCodexThreeChildSequenceNeverResolvesAtAnyCount(Path path) {
        // AND(MISSING m, BUSINESS_TIME hold, STATIC x): m degraded every cycle, x breaching every cycle. The only
        // FALSE child used to be the hold, whose copied watermark was counted as a distinct clear: N+1 cycles resolved.
        for (int count = 2; count <= 3; count++) {
            Fixture f = new Fixture(count, and("and", missing("m"), hold("hold"), staticX("x")));
            for (int cycle = 0; cycle <= count + 1; cycle++) {
                Tick tick = f.evaluate(START.plusSeconds(60L * cycle), DEGRADED, X_BREACHING, path);
                tick.expectOpenWithCount(0);
                tick.expectUntouched();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void anInsideWindowNodeHeldAfterHoursNeverResolvesABreachingAlert(Path path) {
        // Duet P40 item 3 (f): IN_WINDOW is a hold at 20:00 UTC (the window is 08:00-18:00); a breaching sibling must not
        // be turned into a firm FALSE by it. The unfixed baseline resolved this at count 1 on both paths.
        Instant afterHours = START.plus(Duration.ofHours(8));
        for (Integer count : new Integer[]{1, null, 2, 3}) {
            Fixture f = new Fixture(count, and("and", businessTime("in", "IN_WINDOW"), staticX("x")));
            for (int cycle = 0; cycle <= effective(count) + 1; cycle++) {
                Tick tick = f.evaluate(afterHours.plusSeconds(60L * cycle), GOOD, X_BREACHING, path);
                tick.expectOpenWithCount(0);
                tick.expectUntouched();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aHoldBesideADegradedMissingNeverResolves(Path path) {
        // Duet P40 item 2 cross-reference: AND(MISSING quality 2, BUSINESS_TIME hold) resolved at count 1 with no GOOD
        // sample on the unfixed baseline.
        for (Integer count : new Integer[]{1, null, 2, 3}) {
            Fixture f = new Fixture(count, and("and", missing("m"), hold("hold")));
            for (int cycle = 0; cycle <= effective(count) + 1; cycle++) {
                Tick tick = f.evaluate(START.plusSeconds(60L * cycle), DEGRADED, X_HEALTHY, path);
                tick.expectOpenWithCount(0);
                tick.expectUntouched();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aHoldNeverFiresANewAlertThroughANot(Path path) {
        // Duet P40 item 3 (c): with NO open alert, NOT(BT OUT) and AND(breaching, NOT(BT OUT)) created a NEW alert from a hold.
        Map<String, ThresholdExprV1> shapes = new LinkedHashMap<>();
        shapes.put("NOT(hold)", not("not", hold("hold")));
        shapes.put("AND(breaching STATIC, NOT(hold))", and("and", staticX("x"), not("not", hold("hold"))));
        for (Map.Entry<String, ThresholdExprV1> shape : shapes.entrySet()) {
            for (Integer count : new Integer[]{1, null, 2}) {
                Fixture f = new Fixture(count, shape.getValue(), false);
                Tick tick = f.evaluate(START, GOOD, X_BREACHING, path);
                assertEquals(0, tick.created(), shape.getKey() + ": a hold must never create an alert");
                assertEquals("RESOLVED", tick.alert().lifecycleState(), shape.getKey() + ": no alert may be opened");
                assertTrue(tick.events().isEmpty(), shape.getKey() + ": no lifecycle event may be appended");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void theNoOpenAlertFixtureCanObserveACreation(Path path) {
        // Negative control for the test above: a firm TRUE sibling beside a hold DOES fire a new alert, so a zero in the
        // previous test is a real absence and not a fixture that cannot create.
        Fixture f = new Fixture(1, or("or", hold("hold"), staticX("x")), false);
        Tick tick = f.evaluate(START, GOOD, X_BREACHING, path);
        assertEquals(1, tick.created(), "a firm TRUE sibling must still fire");
        assertFalse("RESOLVED".equals(tick.alert().lifecycleState()), "the created alert is open");
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aQualifiedSiblingStillResolvesAtTheConfiguredCountWhileTheWindowIsHeld(Path path) {
        new Fixture(1, and("and", hold("hold"), staticX("x"))).evaluate(START, GOOD, X_HEALTHY, path)
                .expectResolved();
        Fixture f = new Fixture(2, and("and", hold("hold"), staticX("x")));
        f.evaluate(START, GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), GOOD, X_HEALTHY, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void anApplicableWindowResolvesLikeAnyOtherQualifiedClear(Path path) {
        new Fixture(1, businessTime("in", "IN_WINDOW")).evaluate(START, GOOD, X_HEALTHY, path).expectResolved();
        Fixture f = new Fixture(2, businessTime("in", "IN_WINDOW"));
        f.evaluate(START, GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(60), GOOD, X_HEALTHY, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aHoldBreaksTheStreakAndGenuineRecoveryResumesWhenTheWindowReopens(Path path) {
        Fixture f = new Fixture(2, businessTime("in", "IN_WINDOW"));
        f.evaluate(START, GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        // 20:00 UTC: outside 08:00-18:00, the window is closed, the node is held, the streak restarts
        f.evaluate(START.plus(Duration.ofHours(8)), GOOD, X_HEALTHY, path).expectOpenWithCount(0);
        // the next day at noon the window is open again: two GOOD clears are needed again
        f.evaluate(START.plus(Duration.ofHours(24)), GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluate(START.plus(Duration.ofHours(24)).plusSeconds(60), GOOD, X_HEALTHY, path).expectResolved();
    }

    // Failing-first: D-F1-05's UNKNOWN outcome must not lend an inherited timestamp
    // to the proof calculation of a decisive sibling under a negated composite.
    @ParameterizedTest
    @EnumSource(Path.class)
    void heldLeafCannotMakeOneBreachingSiblingObservationCountTwiceUnderNotOr(Path path) {
        var root = not("not", or("or", hold("hold"), staticX("x")));
        Fixture f = new Fixture(2, root);
        Tick seed = f.evaluate(START, GOOD, X_HEALTHY, path);
        seed.expectOpenWithCount(0);
        seed.expectUntouched();
        assertEquals(START, seed.state().lastObservedAt(), "seed a real prior evaluation watermark");

        Instant proof = START.plusSeconds(60);
        Tick first = f.evaluate(proof, GOOD, X_BREACHING, path);
        first.expectOpenWithCount(1);
        assertEquals(proof, first.state().lastObservedAt(), "decisive sibling watermark");

        // Exact same observations, still fresh. No new recovery proof.
        Tick replay = f.evaluateObservedAt(START.plusSeconds(120), proof, GOOD, X_BREACHING, path);
        Tick genuinelyNew = f.evaluate(START.plusSeconds(180), GOOD, X_BREACHING, path);
        org.junit.jupiter.api.Assertions.assertAll("one observation is one recovery count",
                () -> assertEquals(proof, first.state().lastUnknownAt(), "marker must identify actual proof"),
                () -> replay.expectOpenWithCount(1),
                genuinelyNew::expectResolved);
    }

    // ---- WP-F1-06 additions (LEAD-AUTHORED, NOT_CERTIFIED), next to the ChatGPT failing-first test above -------------

    @ParameterizedTest
    @EnumSource(Path.class)
    void aGenuinelyNewObservationStillCountsUnderNotOr(Path path) {
        // Control for the failing-first test: the earliest LEGITIMATE resolution at count 2 is the second distinct
        // decisive observation, so the proof rule must not have become so strict that it never resolves.
        Fixture f = new Fixture(2, not("not", or("or", hold("hold"), staticX("x"))));
        f.evaluate(START, GOOD, X_HEALTHY, path).expectOpenWithCount(0);
        f.evaluate(START.plusSeconds(60), GOOD, X_BREACHING, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(120), GOOD, X_BREACHING, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void anExactReplayNeverAdvancesTheStreakAtCountThree(Path path) {
        Fixture f = new Fixture(3, not("not", or("or", hold("hold"), staticX("x"))));
        f.evaluate(START, GOOD, X_HEALTHY, path).expectOpenWithCount(0);
        Instant proof = START.plusSeconds(60);
        f.evaluate(proof, GOOD, X_BREACHING, path).expectOpenWithCount(1);
        for (int replay = 1; replay <= 3; replay++) {
            f.evaluateObservedAt(proof.plusSeconds(60L * replay), proof, GOOD, X_BREACHING, path).expectOpenWithCount(1);
        }
        f.evaluate(proof.plusSeconds(240), GOOD, X_BREACHING, path).expectOpenWithCount(2);
        f.evaluate(proof.plusSeconds(300), GOOD, X_BREACHING, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aDegradedMissingSiblingCannotLendItsWatermarkUnderNotOrEither(Path path) {
        // Same defect class without BUSINESS_TIME: an UNKNOWN node (here a quality-2 MISSING) returns the state it was
        // given, so its lastObservedAt is a copy of an earlier watermark and must not become the proof time.
        Fixture f = new Fixture(2, not("not", or("or", missing("m"), staticX("x"))));
        f.evaluate(START, DEGRADED, X_HEALTHY, path).expectOpenWithCount(0);
        Instant proof = START.plusSeconds(60);
        f.evaluate(proof, DEGRADED, X_BREACHING, path).expectOpenWithCount(1);
        f.evaluateObservedAt(START.plusSeconds(120), proof, DEGRADED, X_BREACHING, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(180), DEGRADED, X_BREACHING, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void aReplayedDecidingChildCannotBeLiftedByAHeldOrDegradedSiblingUnderAnd(Path path) {
        // Existing AND rule kept: the freshest FIRM FALSE child proves; a held sibling is UNKNOWN and lends nothing.
        // AND(hold, healthy STATIC) is FALSE through the STATIC child alone; replaying its sample must not count twice.
        Fixture f = new Fixture(2, and("and", hold("hold"), staticX("x")));
        Instant proof = START;
        f.evaluate(proof, GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluateObservedAt(START.plusSeconds(60), proof, GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluate(START.plusSeconds(120), GOOD, X_HEALTHY, path).expectResolved();
    }


    // Platform_22 §6.1.3, lines 238–244: only qualified continuous time advances DURATION.
    // §6.1.10, lines 366–376: a closed applicability window cannot fire or clear.
    private static final Instant WINDOW_CLOSE = Instant.parse("2026-12-12T18:00:00Z");
    private static final Instant WINDOW_REOPEN = Instant.parse("2026-12-13T08:00:00Z");

    private static ThresholdExprV1 windowOver(String id, String childJson, String zone,
                                              String calendarId, String foldBehavior) {
        return parse("""
                {
                  "expr_id": "%s", "kind": "BUSINESS_TIME", "calendar_id": "%s",
                  "calendar_version_no": 1, "applicability": "IN_WINDOW",
                  "gap_behavior": "OUTSIDE_WINDOW", "fold_behavior": "%s",
                  "timezone": "%s", "child": %s
                }
                """.formatted(id, calendarId, foldBehavior, zone, childJson));
    }

    private static final String STATIC_WINDOW_CHILD = """
            {
              "expr_id": "window-static", "kind": "STATIC", "input_ref": "memory.utilization",
              "fire": {"operator": "GT", "threshold": 90.0, "unit": "%"},
              "clear": {"operator": "LE", "threshold": 75.0, "unit": "%"}
            }
            """;

    private static ThresholdExprV1 staticWindow() {
        return windowOver("window", STATIC_WINDOW_CHILD, "UTC",
                "00000000-0000-0001-0000-000000000007", "EARLIER_OFFSET");
    }

    private static EvaluationDecision breachCycle(ThresholdExprV1 root, Instant at, EvalStateSnapshot previous) {
        return ThresholdEvaluator.evaluateNode(root, ctx(at, GOOD, X_BREACHING, previous));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"PAUSE", "RESET"})
    void durationCannotCountWallTimeSpentInAHeldChild(String behavior) {
        var root = ThresholdExprV1.duration("duration", staticWindow(), 300, behavior,
                "PAUSE".equals(behavior) ? 51_000 : 0);
        var start = breachCycle(root, WINDOW_CLOSE.minusSeconds(120), EvalStateSnapshot.initial());
        var accumulated = breachCycle(root, WINDOW_CLOSE.minusSeconds(60), start.nextState());
        assertTrue(accumulated.pending(), "the pre-hold qualified minute is below the threshold");
        assertEquals(2, accumulated.nextState().consecutiveTrueCount(), "require populated pre-hold state");
        var held = breachCycle(root, WINDOW_CLOSE, accumulated.nextState());
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertFalse(held.recoveryQualified());
        assertEquals("PAUSE".equals(behavior) ? 2 : 0, held.nextState().consecutiveTrueCount());
        var resumed = breachCycle(root, WINDOW_REOPEN, held.nextState());
        var eventually = breachCycle(root, WINDOW_REOPEN.plusSeconds(300), resumed.nextState());
        org.junit.jupiter.api.Assertions.assertAll("only qualified elapsed time can advance the threshold",
                () -> assertEquals(TriState.FALSE, resumed.outcome(), "held wall time cannot fire a duration threshold"),
                () -> assertTrue(resumed.pending(), "reopen must resume accumulation, not meet the threshold"),
                () -> assertEquals(TriState.TRUE, eventually.outcome(), "fresh qualifying time must still eventually fire"));
    }

    @Test
    void durationPauseAfterGraceMustNotReuseTheOldClockOnTheFirstResumedSample() {
        var root = ThresholdExprV1.duration("duration", staticWindow(), 300, "PAUSE", 120);
        var first = breachCycle(root, WINDOW_CLOSE.minusSeconds(120), EvalStateSnapshot.initial());
        var populated = breachCycle(root, WINDOW_CLOSE.minusSeconds(60), first.nextState());
        var held = breachCycle(root, WINDOW_CLOSE, populated.nextState());
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertEquals(2, held.nextState().consecutiveTrueCount());
        // No intervening evaluation after grace expired: the first resumed observation must check the grace too.
        var resumed = breachCycle(root, WINDOW_REOPEN, held.nextState());
        org.junit.jupiter.api.Assertions.assertAll("expired grace cannot reuse pre-hold duration",
                () -> assertTrue(resumed.pending()),
                () -> assertEquals(WINDOW_REOPEN, resumed.nextState().conditionStartedAt()),
                () -> assertEquals(1, resumed.nextState().consecutiveTrueCount()));
    }

    // Platform_22 §6.1.4, lines 246–253: SKIP preserves populated count but does not increment it.
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SKIP", "RESET"})
    void populatedConsecutiveCounterCannotAdvanceDuringHeldChild(String behavior) {
        var root = ThresholdExprV1.consecutive("counter", staticWindow(), 3, behavior);
        var first = breachCycle(root, WINDOW_CLOSE.minusSeconds(120), EvalStateSnapshot.initial());
        var second = breachCycle(root, WINDOW_CLOSE.minusSeconds(60), first.nextState());
        assertTrue(second.pending());
        assertEquals(2, second.nextState().consecutiveTrueCount());
        var held = breachCycle(root, WINDOW_CLOSE, second.nextState());
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertFalse(held.recoveryQualified());
        assertEquals("SKIP".equals(behavior) ? 2 : 0, held.nextState().consecutiveTrueCount());
        var resumed = breachCycle(root, WINDOW_REOPEN, held.nextState());
        assertEquals("SKIP".equals(behavior) ? TriState.TRUE : TriState.FALSE, resumed.outcome());
        assertEquals("SKIP".equals(behavior) ? 3 : 1, resumed.nextState().consecutiveTrueCount());
    }

    @Test
    void businessTimeOverConsecutiveHoldsPopulatedChildUntilWindowReopens() {
        var root = windowOver("window", """
                {
                  "expr_id": "consecutive", "kind": "CONSECUTIVE", "required_true_count": 3,
                  "unknown_behavior": "SKIP", "child": %s
                }
                """.formatted(STATIC_WINDOW_CHILD), "UTC",
                "00000000-0000-0001-0000-000000000007", "EARLIER_OFFSET");
        var first = breachCycle(root, WINDOW_CLOSE.minusSeconds(120), EvalStateSnapshot.initial());
        var second = breachCycle(root, WINDOW_CLOSE.minusSeconds(60), first.nextState());
        assertTrue(second.pending());
        assertEquals(2, second.nextState().consecutiveTrueCount());
        var held = breachCycle(root, WINDOW_CLOSE, second.nextState());
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertFalse(held.recoveryQualified());
        assertEquals(second.nextState(), held.nextState(), "held wrapper cannot consume the third breach");
        var resumed = breachCycle(root, WINDOW_REOPEN, held.nextState());
        assertEquals(TriState.TRUE, resumed.outcome(), "only a new applicable breach can be the third count");
        assertEquals(3, resumed.nextState().consecutiveTrueCount());
    }

    private static ThresholdExprV1 dependency(String childJson) {
        return parse("""
                {
                  "expr_id": "dependency", "kind": "DEPENDENCY",
                  "dependency_relationship_id": "00000000-0000-0001-0000-000000000009",
                  "dependency_max_age_seconds": 300, "dependency_min_confidence": "HIGH",
                  "dependency_semantic_states": ["DOWN"], "dependency_combine": "ANY",
                  "dependency_action": "SUPPRESS", "child": %s
                }
                """.formatted(childJson));
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void dependencyWrappingHeldChildCannotSupplyAnyOfThreeRecoveryProofs(Path path) {
        // Platform_22 §§6.1.9–10 (307, 368–376): dependency never proves child health.
        var root = dependency(JSON.valueToTree(businessTime("window", "IN_WINDOW")).toString());
        Fixture f = new Fixture(3, root);
        f.evaluate(WINDOW_CLOSE.minusSeconds(120), GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluate(WINDOW_CLOSE.minusSeconds(60), GOOD, X_HEALTHY, path).expectOpenWithCount(2);
        for (int cycle = 0; cycle < 4; cycle++) {
            Tick held = f.evaluate(WINDOW_CLOSE.plusSeconds(60L * cycle), GOOD, X_HEALTHY, path);
            held.expectOpenWithCount(0);
            held.expectUntouched();
        }
        f.evaluate(WINDOW_REOPEN, GOOD, X_HEALTHY, path).expectOpenWithCount(1);
        f.evaluate(WINDOW_REOPEN.plusSeconds(60), GOOD, X_HEALTHY, path).expectOpenWithCount(2);
        f.evaluate(WINDOW_REOPEN.plusSeconds(120), GOOD, X_HEALTHY, path).expectResolved();
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void anOpaqueDependencyWrapperCannotCountANewerNonProvingSibling(Path path) {
        var cpu = ThresholdExprV1.staticExpr("cpu", METRIC,
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
        var root = dependency(JSON.valueToTree(and("and", cpu, staticX("x"))).toString());
        for (int count : new int[]{2, 3}) {
            Fixture f = new Fixture(count, root);
            f.evaluate(START, GOOD, X_BREACHING, path).expectOpenWithCount(1);
            Instant later = START.plusSeconds(60);
            Tick replay = f.evaluateSampleTimes(later, START, later, GOOD, X_BREACHING, path);
            int required = count;
            org.junit.jupiter.api.Assertions.assertAll("count " + required + ": technical evidence from the deciding child",
                    () -> replay.expectOpenWithCount(1),
                    () -> assertEquals(START, replay.state().lastUnknownAt(), "replayed CPU must remain the only proof"));
        }
    }

    @Test
    void CHARACTERIZATION_calendarIdentityAndFoldAreNotAQualificationReceipt() {
        // Observed implementation only, not a calendar/DST oracle: there is no actual calendar in this fixture.
        // Platform_22 §6.1.10 lines 370–376 require a bound calendar and persisted DST policy in real acceptance.
        Instant fold = Instant.parse("2026-11-01T06:30:00Z");
        var earlier = windowOver("window", STATIC_WINDOW_CHILD, "America/New_York",
                "00000000-0000-0001-0000-000000000007", "EARLIER_OFFSET");
        var later = windowOver("window", STATIC_WINDOW_CHILD, "America/New_York",
                "00000000-0000-0001-0000-000000000008", "LATER_OFFSET");
        var first = breachCycle(earlier, fold, EvalStateSnapshot.initial());
        var second = breachCycle(later, fold, EvalStateSnapshot.initial());
        assertEquals(first.outcome(), second.outcome(), "characterizes this implementation, not correct fold semantics");
        assertEquals(first.overlayFlags(), second.overlayFlags());
    }

    private static ThresholdExprV1 wrapApplicable(String id, ThresholdExprV1 child) {
        return windowOver(id, JSON.valueToTree(child).toString(), "UTC",
                "00000000-0000-0001-0000-000000000007", "EARLIER_OFFSET");
    }

    private static ThresholdExprV1 cpuStatic() {
        return ThresholdExprV1.staticExpr("cpu", METRIC,
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void applicableWrappersUseDecisiveChildProofAndNeverCountReplay(Path path) {
        // Platform_22 §§6.1.8–10: a non-proving sibling cannot establish recovery.
        var composite = and("and", cpuStatic(), staticX("x"));
        for (var root : List.of(wrapApplicable("window", composite),
                dependency(JSON.valueToTree(wrapApplicable("window", composite)).toString()),
                ThresholdExprV1.duration("duration", composite, 120, "RESET", 0),
                ThresholdExprV1.consecutive("consecutive", composite, 3, "RESET"))) {
            for (int count : new int[]{2, 3}) {
                Fixture f = new Fixture(count, root);
                f.evaluate(START, GOOD, X_BREACHING, path).expectOpenWithCount(1);
                var replay = f.evaluateSampleTimes(START.plusSeconds(60), START,
                        START.plusSeconds(60), GOOD, X_BREACHING, path);
                replay.expectOpenWithCount(1);
                assertEquals(START, replay.state().lastUnknownAt(), root.kind());
                for (int n = 2; n <= count; n++) {
                    var tick = f.evaluate(START.plusSeconds(60L * n), GOOD, X_BREACHING, path);
                    if (n == count) tick.expectResolved();
                    else tick.expectOpenWithCount(n);
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void dependencyUnderNotUsesOnlyBreachingOrChildAsClearProof(Path path) {
        var root = not("not", dependency(JSON.valueToTree(or("or", cpuStatic(), staticX("x"))).toString()));
        for (int count : new int[]{2, 3}) {
            Fixture f = new Fixture(count, root);
            f.evaluate(START, GOOD, X_BREACHING, path).expectOpenWithCount(1);
            var replay = f.evaluateSampleTimes(START.plusSeconds(60), START.plusSeconds(60),
                    START, GOOD, X_BREACHING, path);
            replay.expectOpenWithCount(1);
            assertEquals(START, replay.state().lastUnknownAt());
            for (int n = 2; n <= count; n++) {
                var tick = f.evaluate(START.plusSeconds(60L * n), GOOD, X_BREACHING, path);
                if (n == count) tick.expectResolved();
                else tick.expectOpenWithCount(n);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void dependencyOverHeldCompositeCannotResolveBeforeWindowReopens(Path path) {
        var root = dependency(JSON.valueToTree(wrapApplicable("window",
                and("and", cpuStatic(), staticX("x")))).toString());
        for (int count : new int[]{2, 3}) {
            Fixture f = new Fixture(count, root);
            for (int n = 0; n <= count; n++) {
                var tick = f.evaluate(WINDOW_CLOSE.plusSeconds(60L * n), GOOD, X_BREACHING, path);
                tick.expectOpenWithCount(0);
                tick.expectUntouched();
            }
            for (int n = 1; n <= count; n++) {
                var tick = f.evaluate(WINDOW_REOPEN.plusSeconds(60L * n), GOOD, X_BREACHING, path);
                if (n == count) tick.expectResolved();
                else tick.expectOpenWithCount(n);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void rootOrHealthyStaticAndHeldBusinessTimeRequiresAllFalseD_F1_06(Path path) {
        // Platform_22 §§6.1.8, 6.1.10: FALSE OR UNKNOWN is UNKNOWN, not a clear.
        var root = or("or", staticX("x"), businessTime("window", "IN_WINDOW"));
        for (int count : new int[]{2, 3}) {
            Fixture f = new Fixture(count, root);
            for (int n = 0; n <= count; n++) {
                Instant at = WINDOW_CLOSE.plusSeconds(60L * n);
                var raw = policyDecision(root, ctx(at, GOOD, X_HEALTHY, f.persisted));
                assertEquals(TriState.UNKNOWN, raw.outcome());
                assertFalse(raw.recoveryQualified());
                var tick = f.evaluate(at, GOOD, X_HEALTHY, path);
                tick.expectOpenWithCount(0);
                tick.expectUntouched();
            }
            for (int n = 1; n <= count; n++) {
                var tick = f.evaluate(WINDOW_REOPEN.plusSeconds(60L * n), GOOD, X_HEALTHY, path);
                if (n == count) tick.expectResolved();
                else tick.expectOpenWithCount(n);
            }
        }
    }

    @Test
    void qualifiedActiveSuppressDoesNotCreateOrEraseTechnicalEvidence() {
        // Platform_22 §6.1.9: suppression overlays, but independent child clear still qualifies.
        var root = dependency(JSON.valueToTree(staticX("x")).toString());
        for (double value : new double[]{X_HEALTHY, X_BREACHING}) {
            var original = ctx(START, GOOD, value, EvalStateSnapshot.initial());
            var active = new EvaluationContext(TENANT, ENTITY, START, original.samples(),
                    original.collectorHealth(), null, original.evalState(), Map.of(), true, true, false, false);
            var unqualified = new EvaluationContext(TENANT, ENTITY, START, original.samples(),
                    original.collectorHealth(), null, original.evalState(), Map.of(), true, false, false, false);
            var child = ThresholdEvaluator.evaluateNode(root.child(), original);
            var suppressed = ThresholdEvaluator.evaluateNode(root, active);
            assertEquals(child.outcome(), suppressed.outcome());
            assertEquals(child.semanticState(), suppressed.semanticState());
            assertEquals(child.recoveryQualified(), suppressed.recoveryQualified());
            assertEquals(child.nextState(), suppressed.nextState());
            assertTrue(suppressed.overlayFlags().contains("SUPPRESSED_DEPENDENCY"));
            assertEquals(child, ThresholdEvaluator.evaluateNode(root, unqualified));
            assertEquals(child, ThresholdEvaluator.evaluateNode(root, original));
        }
    }

    private static EvaluationDecision durationTick(ThresholdExprV1 root, Instant at, Double value,
                                                     EvalStateSnapshot previous) {
        Map<String, MetricSample> samples = value == null ? Map.of() :
                Map.of(XREF, new MetricSample(XREF, value, null, GOOD, at, "%"));
        var context = new EvaluationContext(TENANT, ENTITY, at, samples,
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", at), null, previous);
        return ThresholdEvaluator.evaluateNode(root, context);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 60, 61})
    void durationGraceBoundaryExcludesUnknownInterval(int held) {
        // Platform_22 §6.1.3 and Platform_17 DurationThresholdV1: <= grace preserves elapsed.
        var root = ThresholdExprV1.duration("duration", staticX("x"), 120, "PAUSE", 60);
        var start = durationTick(root, START, X_BREACHING, EvalStateSnapshot.initial());
        var pause = durationTick(root, START.plusSeconds(40), null, start.nextState());
        assertEquals(TriState.UNKNOWN, pause.outcome());
        Instant resumeAt = START.plusSeconds(40 + held);
        var resumed = durationTick(root, resumeAt, X_BREACHING, pause.nextState());
        assertEquals(TriState.FALSE, resumed.outcome());
        assertTrue(resumed.pending());
        assertEquals(held <= 60 ? START.plusSeconds(held) : resumeAt, resumed.nextState().conditionStartedAt());
        assertEquals(held <= 60 ? 2 : 1, resumed.nextState().consecutiveTrueCount());
        int remaining = held <= 60 ? 80 : 120;
        var before = durationTick(root, resumeAt.plusSeconds(remaining - 1), X_BREACHING, resumed.nextState());
        assertTrue(before.pending());
        assertEquals(TriState.TRUE, durationTick(root, resumeAt.plusSeconds(remaining), X_BREACHING,
                before.nextState()).outcome());
    }

    @Test
    void durationFalseAfterPauseResetsBeforeNextTrue() {
        var root = ThresholdExprV1.duration("duration", staticX("x"), 120, "PAUSE", 60);
        var start = durationTick(root, START, X_BREACHING, EvalStateSnapshot.initial());
        var pause = durationTick(root, START.plusSeconds(40), null, start.nextState());
        var clear = durationTick(root, START.plusSeconds(60), X_HEALTHY, pause.nextState());
        assertEquals(TriState.FALSE, clear.outcome());
        assertTrue(clear.recoveryQualified());
        org.junit.jupiter.api.Assertions.assertNull(clear.nextState().conditionStartedAt());
        var resumed = durationTick(root, START.plusSeconds(120), X_BREACHING, clear.nextState());
        assertTrue(resumed.pending());
        assertEquals(START.plusSeconds(120), resumed.nextState().conditionStartedAt());
        assertEquals(1, resumed.nextState().consecutiveTrueCount());
    }

    @Test
    void businessTimeOverDurationCannotUseIneligibleWallTimeToFire() {
        // §§6.1.3, 6.1.10: duration requires continuous qualified TRUE time, not closed-window time.
        var duration = ThresholdExprV1.duration("duration", staticX("x"), 300, "PAUSE", 51_000);
        var root = wrapApplicable("window", duration);
        var definition = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("TENANT", null, METRIC, null, false), "CPU", root, null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, 2), "f1-test", Map.of());
        AlertPolicyValidator.validateOrThrow(TENANT, definition);
        var first = breachCycle(root, WINDOW_CLOSE.minusSeconds(120), EvalStateSnapshot.initial());
        var second = breachCycle(root, WINDOW_CLOSE.minusSeconds(60), first.nextState());
        assertTrue(second.pending());
        var held = breachCycle(root, WINDOW_CLOSE, second.nextState());
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertFalse(held.recoveryQualified());
        var resumed = breachCycle(root, WINDOW_REOPEN, held.nextState());
        assertEquals(TriState.FALSE, resumed.outcome(), "closed-window time cannot satisfy duration");
        assertTrue(resumed.pending());
    }

    private static List<ThresholdExprV1> durationWindowShapes(String behavior) {
        var duration = ThresholdExprV1.duration("duration", staticX("x"), 300, behavior,
                "PAUSE".equals(behavior) ? 51_000 : 0);
        var window = wrapApplicable("window", duration);
        return List.of(window,
                wrapApplicable("window", dependency(JSON.valueToTree(duration).toString())),
                dependency(JSON.valueToTree(window).toString()),
                ThresholdExprV1.group("group", new SubjectSelectorV1("TENANT", null, METRIC, null, false),
                        window, "ANY", 1, null, null, 300, 0));
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void observedClosedWindowNeverFiresAndFreshDurationCanFireAfterReopen(Path path) {
        // Platform_22 §§6.1.3, 6.1.10: no firing during an ineligible interval.
        // Full post-reopen duration is the conservative F1-09 restart policy.
        for (String behavior : List.of("PAUSE", "RESET")) {
            for (var root : durationWindowShapes(behavior)) {
                for (int count : new int[]{2, 3}) {
                    Fixture f = new Fixture(count, root, false);
                    assertEquals(0, f.evaluate(WINDOW_CLOSE.minusSeconds(120), GOOD, X_BREACHING, path).created());
                    var pre = f.evaluate(WINDOW_CLOSE.minusSeconds(60), GOOD, X_BREACHING, path);
                    assertEquals(0, pre.created());
                    assertEquals(2, pre.state().consecutiveTrueCount());
                    var held = f.evaluate(WINDOW_CLOSE, GOOD, X_BREACHING, path);
                    assertEquals(0, held.created());
                    assertTrue(held.events().isEmpty());
                    var resumed = f.evaluate(WINDOW_REOPEN, GOOD, X_BREACHING, path);
                    assertEquals(0, resumed.created(), root.kind());
                    assertEquals(0, resumed.resolved());
                    for (int n = 1; n <= 4; n++) {
                        assertEquals(0, f.evaluate(WINDOW_REOPEN.plusSeconds(60L * n),
                                GOOD, X_BREACHING, path).created());
                    }
                    var fired = f.evaluate(WINDOW_REOPEN.plusSeconds(300), GOOD, X_BREACHING, path);
                    assertEquals(1, fired.created(), root.kind());
                    assertEquals(1L, fired.events().stream().filter(e -> "NEW".equals(e.toState())).count());
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void missedClosedWindowEvaluationCannotMakeIneligibleDurationFire(Path path) {
        // §6.1.3/6.1.10: a scheduler interruption cannot turn a known ineligible interval
        // into continuous qualified TRUE time. RESET is explicit, no ambiguity about PAUSE grace.
        var duration = ThresholdExprV1.duration("duration", staticX("x"), 300, "RESET", 0);
        var root = wrapApplicable("window", duration);
        for (int count : new int[]{2, 3}) {
            Fixture f = new Fixture(count, root, false);
            var first = f.evaluate(WINDOW_CLOSE.minusSeconds(120), GOOD, X_BREACHING, path);
            assertEquals(0, first.created());
            var pre = f.evaluate(WINDOW_CLOSE.minusSeconds(60), GOOD, X_BREACHING, path);
            assertEquals(0, pre.created());
            assertEquals(2, pre.state().consecutiveTrueCount());
            // Deliberately no evaluation at all during the closed window.
            var resumed = f.evaluate(WINDOW_REOPEN, GOOD, X_BREACHING, path);
            assertEquals(0, resumed.created(), "unobserved closed window cannot satisfy a duration");
            assertTrue(resumed.events().isEmpty());
            assertEquals(WINDOW_REOPEN, resumed.state().conditionStartedAt());
            for (int n = 1; n <= 4; n++) {
                assertEquals(0, f.evaluate(WINDOW_REOPEN.plusSeconds(60L * n),
                        GOOD, X_BREACHING, path).created());
            }
            assertEquals(1, f.evaluate(WINDOW_REOPEN.plusSeconds(300), GOOD, X_BREACHING, path).created());
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void durationWindowHoldPreservesOpenAlertAndRequiresNewClearStreak(Path path) {
        var duration = ThresholdExprV1.duration("duration", staticX("x"), 300, "RESET", 0);
        var root = wrapApplicable("window", duration);
        for (int count : new int[]{2, 3}) {
            Fixture f = new Fixture(count, root);
            var before = f.evaluate(WINDOW_CLOSE.minusSeconds(60), GOOD, X_HEALTHY, path);
            before.expectOpenWithCount(1);
            before.expectUntouched();
            assertEquals(WINDOW_CLOSE.minusSeconds(60), before.state().lastUnknownAt());
            var held = f.evaluate(WINDOW_CLOSE, GOOD, X_HEALTHY, path);
            held.expectOpenWithCount(0);
            held.expectUntouched();
            assertEquals(before.state().lastUnknownAt(), held.state().lastUnknownAt(),
                    "hold must not discard the recovery replay floor");
            var old = f.evaluateObservedAt(WINDOW_REOPEN, WINDOW_CLOSE.minusSeconds(60),
                    GOOD, X_HEALTHY, path);
            old.expectOpenWithCount(0);
            old.expectUntouched();
            for (int n = 1; n <= count; n++) {
                var tick = f.evaluate(WINDOW_REOPEN.plusSeconds(60L * n), GOOD, X_HEALTHY, path);
                if (n == count) tick.expectResolved();
                else tick.expectOpenWithCount(n);
            }
        }
    }

    @Test
    void durationWindowHoldWithNoRunningClockDoesNotAlterPopulatedState() {
        var root = wrapApplicable("window", ThresholdExprV1.duration("duration", staticX("x"), 300, "RESET", 0));
        var state = new EvalStateSnapshot(0, 2, null, WINDOW_CLOSE.minusSeconds(60),
                TriState.FALSE, WINDOW_CLOSE.minusSeconds(60), "123456", 42.5,
                5, WINDOW_CLOSE.minusSeconds(120), true);
        var held = ThresholdEvaluator.evaluateNode(root, ctx(WINDOW_CLOSE, GOOD, X_BREACHING, state));
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertFalse(held.recoveryQualified());
        assertEquals(state, held.nextState());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"RESET", "SKIP"})
    void outerBusinessTimeConsecutiveHonorsConfiguredUnknownBehavior(String behavior) {
        // D-F1-07 Lead adjudication, Platform_22 §§6.1.4,6.1.10; Platform_17 ConsecutiveThresholdV1.
        var root = wrapApplicable("window", ThresholdExprV1.consecutive("consecutive", staticX("x"), 3, behavior));
        var first = breachCycle(root, WINDOW_CLOSE.minusSeconds(120), EvalStateSnapshot.initial());
        var second = breachCycle(root, WINDOW_CLOSE.minusSeconds(60), first.nextState());
        assertTrue(second.pending());
        assertEquals(2, second.nextState().consecutiveTrueCount());
        var held = breachCycle(root, WINDOW_CLOSE, second.nextState());
        assertEquals(TriState.UNKNOWN, held.outcome());
        assertFalse(held.recoveryQualified());
        boolean reset = "RESET".equals(behavior);
        assertEquals(reset ? 0 : 2, held.nextState().consecutiveTrueCount(),
                "outer hold must honor configured RESET/SKIP");
        var reopened = breachCycle(root, WINDOW_REOPEN, held.nextState());
        assertEquals(reset ? TriState.FALSE : TriState.TRUE, reopened.outcome());
        assertEquals(reset ? 1 : 3, reopened.nextState().consecutiveTrueCount());
        if (reset) {
            assertTrue(reopened.pending());
            var next = breachCycle(root, WINDOW_REOPEN.plusSeconds(60), reopened.nextState());
            assertTrue(next.pending());
            assertEquals(2, next.nextState().consecutiveTrueCount());
            var third = breachCycle(root, WINDOW_REOPEN.plusSeconds(120), next.nextState());
            assertEquals(TriState.TRUE, third.outcome());
            assertEquals(3, third.nextState().consecutiveTrueCount());
        }
    }

    private static ThresholdExprV1 durationForGap(String behavior, int grace, int seconds) {
        return ThresholdExprV1.duration("duration", staticX("x"), seconds, behavior, grace);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void collectorOutageCannotAdvanceRunningDuration(Path path) {
        // Platform_22 §§5,6.1.3: collector UNKNOWN interrupts qualified TRUE time.
        for (String status : List.of("OFFLINE", "DEGRADED")) {
            for (int grace : new int[]{0, 60, 600, 51_000}) {
                String behavior = grace == 0 ? "RESET" : "PAUSE";
                for (int outage : new int[]{60, 120, 600}) {
                    Fixture f = new Fixture(2, durationForGap(behavior, grace, 300));
                    f.evaluate(START, GOOD, X_BREACHING, path).expectOpenWithCount(0);
                    f.evaluate(START.plusSeconds(60), GOOD, X_BREACHING, path).expectOpenWithCount(0);
                    f.collectorStatus = status;
                    Instant onset = START.plusSeconds(120);
                    var unavailable = f.evaluate(onset, GOOD, X_BREACHING, path);
                    assertEquals(0, unavailable.resolved());
                    assertEquals(TriState.UNKNOWN, unavailable.state().lastEvalResult());
                    if (grace == 0) org.junit.jupiter.api.Assertions.assertNull(unavailable.state().conditionStartedAt());
                    else assertEquals(onset, unavailable.state().lastUnknownAt());
                    f.collectorStatus = "HEALTHY";
                    Instant resume = onset.plusSeconds(outage);
                    var resumed = f.evaluate(resume, GOOD, X_BREACHING, path);
                    resumed.expectOpenWithCount(0);
                    boolean keep = grace > 0 && outage <= grace;
                    assertEquals(keep ? START.plusSeconds(outage) : resume, resumed.state().conditionStartedAt());
                    assertEquals(keep ? 3 : 1, resumed.state().consecutiveTrueCount());
                    // No target firing at resume: collector diagnostic may update the existing alert.
                    assertEquals(0, resumed.created());
                    int remaining = keep ? 180 : 300;
                    var fired = f.evaluate(resume.plusSeconds(remaining), GOOD, X_BREACHING, path);
                    assertEquals(TriState.TRUE, fired.state().lastEvalResult());
                    assertEquals("DEGRADED", fired.alert().semanticState());
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void collectorOutageWithNoDurationClockCannotInventClearProof(Path path) {
        for (String status : List.of("OFFLINE", "DEGRADED")) {
            Fixture f = new Fixture(2, durationForGap("PAUSE", 600, 300));
            var before = f.evaluate(START, GOOD, X_HEALTHY, path);
            before.expectOpenWithCount(1);
            f.collectorStatus = status;
            var blocked = f.evaluate(START.plusSeconds(60), GOOD, X_HEALTHY, path);
            blocked.expectOpenWithCount(0);
            assertEquals(before.state().lastUnknownAt(), blocked.state().lastUnknownAt());
            assertEquals(before.state().lastObservedAt(), blocked.state().lastObservedAt());
            org.junit.jupiter.api.Assertions.assertNull(blocked.state().conditionStartedAt());
            f.collectorStatus = "HEALTHY";
            f.evaluate(START.plusSeconds(120), GOOD, X_HEALTHY, path).expectOpenWithCount(1);
            f.evaluate(START.plusSeconds(180), GOOD, X_HEALTHY, path).expectResolved();
        }
    }

    @Test
    void fractionalUnknownGraceAndDurationBoundariesAreExact() {
        var root = durationForGap("PAUSE", 60, 300);
        var first = durationTick(root, START, X_BREACHING, EvalStateSnapshot.initial());
        var pause = durationTick(root, START.plusSeconds(120), null, first.nextState());
        assertEquals(TriState.UNKNOWN, pause.outcome());
        var exact = durationTick(root, START.plusSeconds(180), X_BREACHING, pause.nextState());
        assertTrue(exact.pending());
        assertEquals(START.plusSeconds(60), exact.nextState().conditionStartedAt());
        for (int millis : new int[]{1, 900}) {
            Instant at = START.plusSeconds(180).plusMillis(millis);
            var expired = durationTick(root, at, X_BREACHING, pause.nextState());
            assertTrue(expired.pending());
            assertEquals(at, expired.nextState().conditionStartedAt());
            assertEquals(1, expired.nextState().consecutiveTrueCount());
        }
        var before = durationTick(root, START.plusSeconds(360).minusMillis(1), X_BREACHING, exact.nextState());
        assertTrue(before.pending());
        assertEquals(TriState.TRUE, durationTick(root, START.plusSeconds(360), X_BREACHING,
                before.nextState()).outcome());
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void longObservationGapUsesDeclaredDurationPauseOrReset(Path path) {
        for (int grace : new int[]{0, 60, 51_000}) {
            Fixture f = new Fixture(2, durationForGap(grace == 0 ? "RESET" : "PAUSE", grace, 300), false);
            assertEquals(0, f.evaluate(START, GOOD, X_BREACHING, path).created());
            assertEquals(0, f.evaluate(START.plusSeconds(60), GOOD, X_BREACHING, path).created());
            Instant resumedAt = START.plusSeconds(660);
            var resumed = f.evaluate(resumedAt, GOOD, X_BREACHING, path);
            assertEquals(0, resumed.created());
            boolean keep = grace == 51_000;
            assertEquals(keep ? START.plusSeconds(600) : resumedAt, resumed.state().conditionStartedAt());
            int remaining = keep ? 240 : 300;
            for (int elapsed = 60; elapsed < remaining; elapsed += 60)
                assertEquals(0, f.evaluate(resumedAt.plusSeconds(elapsed), GOOD, X_BREACHING, path).created());
            assertEquals(1, f.evaluate(resumedAt.plusSeconds(remaining), GOOD, X_BREACHING, path).created());
        }
    }

    @Test
    void CHARACTERIZATION_bridgeUsesConfiguredObservationAgeBound() {
        // The +interval heuristic is not itself a normative contract; distinguish boundary from acceptance.
        var root = durationForGap("RESET", 0, 300);
        var state = new EvalStateSnapshot(2, 0, START, null, TriState.TRUE, START.plusSeconds(60),
                null, 95.0, 0, null, false);
        for (int bound : new int[]{180, 360, 660}) {
            assertEquals(state, ThresholdEvaluator.bridgeObservationGap(root, state,
                    state.lastObservedAt().plusSeconds(bound), bound));
            var bridged = ThresholdEvaluator.bridgeObservationGap(root, state,
                    state.lastObservedAt().plusSeconds(bound + 1), bound);
            assertEquals(TriState.UNKNOWN, bridged.lastEvalResult());
            assertEquals(state.lastObservedAt(), bridged.lastUnknownAt());
        }
        assertEquals(state, ThresholdEvaluator.bridgeObservationGap(staticX("x"), state, START.plusSeconds(900), 360));
        var noClock = new EvalStateSnapshot(0, 1, null, START, TriState.FALSE, START,
                null, 50.0, 0, null, false);
        assertEquals(noClock, ThresholdEvaluator.bridgeObservationGap(root, noClock, START.plusSeconds(900), 360));
        assertEquals(state, ThresholdEvaluator.bridgeObservationGap(root, state, START, 360));
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void shorterUnobservedInterruptionCannotSatisfyDuration(Path path) {
        // No evaluations for five cadence intervals: fresh endpoints do not prove uninterrupted TRUE.
        Fixture f = new Fixture(2, durationForGap("RESET", 0, 300), false);
        assertEquals(0, f.evaluate(START, GOOD, X_BREACHING, path).created());
        assertEquals(0, f.evaluate(START.plusSeconds(60), GOOD, X_BREACHING, path).created());
        var resumed = f.evaluate(START.plusSeconds(360), GOOD, X_BREACHING, path);
        assertEquals(0, resumed.created(), "unobserved cadence intervals cannot establish continuous TRUE");
    }

    private static List<ThresholdExprV1> steadyDurationRoots() {
        var cpuBreach = ThresholdExprV1.staticExpr("cpu", METRIC,
                ComparisonV1.simple("LT", 30.0, "%"), ComparisonV1.simple("GE", 40.0, "%"));
        return List.of(durationForGap("RESET", 0, 900),
                ThresholdExprV1.duration("duration", and("and", cpuBreach, staticX("x")), 900, "RESET", 0));
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void steadyQualifiedDurationFiresAtThresholdWithLaggedAndSlowSamples(Path path) {
        for (var root : steadyDurationRoots()) {
            for (int lag : new int[]{0, 200, 290, -1}) {
                Fixture f = new Fixture(2, root, false);
                for (int elapsed = 0; elapsed <= 900; elapsed += 60) {
                    Instant now = START.plusSeconds(elapsed);
                    Instant observed = lag < 0 ? START.plusSeconds((elapsed / 300) * 300L) : now.minusSeconds(lag);
                    var tick = f.evaluateObservedAt(now, observed, GOOD, X_BREACHING, path);
                    assertEquals(elapsed == 900 ? 1 : 0, tick.created(), root.kind() + ", lag " + lag);
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void validNearStaleSamplesWithCadenceJitterMustNotStarveDuration(Path path) {
        for (var root : steadyDurationRoots()) {
            Fixture f = new Fixture(2, root, false);
            // Every sample is fresh (age 290 <= 300), but previous sample is age 370
            // at an 80s tick. Scheduled path admits >=60s intervals. Alternate 60/80.
            int elapsed = 0;
            int created = 0;
            for (int n = 0; elapsed < 1040; n++) {
                Instant now = START.plusSeconds(elapsed);
                var tick = f.evaluateObservedAt(now, now.minusSeconds(290), GOOD, X_BREACHING, path);
                created += tick.created();
                if (elapsed < 900) assertEquals(0, created);
                if (elapsed >= 900) break;
                elapsed += n % 2 == 0 ? 80 : 60;
            }
            assertEquals(1, created, "qualified steady-state duration cannot be starved by cadence jitter");
        }
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void expectedStateDoesNotCreditSuppressedTechnicalEvaluation(Path path) {
        Fixture f = new Fixture(2, durationForGap("RESET", 0, 300), false);
        assertEquals(0, f.evaluate(START, GOOD, X_BREACHING, path).created());
        assertEquals(0, f.evaluate(START.plusSeconds(60), GOOD, X_BREACHING, path).created());
        f.maintenanceEffect = "EXPECTED_STATE";
        f.evaluate(START.plusSeconds(120), GOOD, X_BREACHING, path);
        f.evaluate(START.plusSeconds(180), GOOD, X_BREACHING, path);
        f.evaluate(START.plusSeconds(240), GOOD, X_BREACHING, path);
        f.maintenanceEffect = null;
        var resume = f.evaluate(START.plusSeconds(300), GOOD, X_BREACHING, path);
        assertEquals(0, resume.created(), "expected-state interval was not evaluated as qualified TRUE");
    }

    private record Tick(int resolved, int created, EvalStateSnapshot state, AlertCurrent alert,
                        List<AlertLifecycleEvent> events) {
        void expectOpenWithCount(int count) {
            assertEquals(0, resolved, "no recovery without the configured number of qualified clears");
            assertFalse("RESOLVED".equals(alert.lifecycleState()), "persisted alert must remain open");
            assertEquals(0L, events.stream().filter(e -> "RESOLVED".equals(e.toState())).count(),
                    "no recovery event without the configured number of qualified clears");
            assertEquals(count, state.consecutiveClearCount(), "persisted recovery streak");
        }

        /** A held (UNKNOWN) evaluation must not write the alert row nor append any lifecycle event. */
        void expectUntouched() {
            assertEquals(1L, (long) alert.version(), "a held evaluation must not write the alert");
            assertEquals("ACKNOWLEDGED", alert.lifecycleState(), "a held evaluation must preserve the alert state");
            assertEquals(1, (int) alert.occurrenceCount(), "a held evaluation must not count as another firing");
            assertTrue(events.isEmpty(), "a held evaluation must not append a lifecycle event");
        }

        void expectResolved() {
            assertEquals(1, resolved, "the decisive qualified clear must resolve the one existing alert");
            assertEquals("RESOLVED", alert.lifecycleState(), "persisted alert lifecycle");
            assertEquals(1L, events.stream().filter(e -> "RESOLVED".equals(e.toState())).count(),
                    "exactly one recovery event");
        }
    }

    /**
     * Storage seam copied from WpF1MissingQualityTest (itself copied from WpF1RecoveryStabilityTest): each new
     * service instance reads the exact state last passed to the repository. Differences: the root is a parameter, the
     * definition goes through {@code AlertPolicyValidator} (so only shapes the platform admits are exercised), and the
     * snapshot carries two metrics (the MISSING input and a STATIC input) with independent quality.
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

        private int created;
        private String collectorStatus = "HEALTHY";
        private String maintenanceEffect;

        Fixture(Integer count, ThresholdExprV1 root) {
            this(count, root, true);
        }

        /** {@code openAlert=false} starts with a RESOLVED alert, so the policy has no open alert to preserve or resolve. */
        Fixture(Integer count, ThresholdExprV1 root, boolean openAlert) {
            this(count, root, openAlert, 300);
        }

        Fixture(Integer count, ThresholdExprV1 root, boolean openAlert, int maxStale) {
            if (!openAlert) {
                alert = new AlertCurrent(ALERT, TENANT, KEY, ENTITY, POLICY, 1,
                        "UP", "CRITICAL", "HIGH", "RESOLVED", null, null, null, List.of(), 1,
                        START.minusSeconds(900), START.minusSeconds(800), "fixture-before", null, 1L, START, START);
            }
            var definition = new AlertPolicyDefinitionV1("1.0",
                    new SubjectSelectorV1("TENANT", null, METRIC, null, false), "CPU", root, null,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                    new EvaluationCadenceV1("FIXED_INTERVAL", 60, maxStale, count), "f1-test", Map.of());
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
            when(alerts.insertIfNoOpenConflict(any())).thenAnswer(call -> {
                alert = call.getArgument(0);
                created++;
                return true;
            });
            when(lifecycle.nextSeqForAlert(TENANT, ALERT)).thenAnswer(call -> (long) events.size() + 1L);
            doAnswer(call -> {
                events.add(call.getArgument(0));
                return null;
            }).when(lifecycle).append(any(AlertLifecycleEvent.class));
        }

        /** One cycle at {@code now}: the MISSING input has the given quality, the STATIC input is GOOD at the given value. */
        Tick evaluate(Instant now, int missingQuality, double xValue, Path path) {
            return evaluateObservedAt(now, now, missingQuality, xValue, path);
        }

        Tick evaluateObservedAt(Instant now, Instant observedAt, int missingQuality, double xValue, Path path) {
            return evaluateSampleTimes(now, observedAt, observedAt, missingQuality, xValue, path);
        }

        Tick evaluateSampleTimes(Instant now, Instant cpuAt, Instant memoryAt, int missingQuality, double xValue, Path path) {
            Instant observedAt = cpuAt.isAfter(memoryAt) ? cpuAt : memoryAt;
            var service = new AlertGenerationService(tenants, entities, policies, alerts, lifecycle, evidence,
                    telemetry, collectors, memberships, maintenance, null, null, null,
                    Clock.fixed(now, ZoneOffset.UTC));
            when(collectors.assessEntities(eq(TENANT), any(), eq(now))).thenReturn(Map.of(ENTITY,
                    new CollectorHealthAssessment(collectorStatus, "AGENT_ACTIVE", "fixture-agent", now)));
            when(maintenance.listByTenant(TENANT, null)).thenReturn(maintenanceEffect == null ? List.of()
                    : List.of(new MaintenanceWindow(new UUID(1, 7), TENANT, Map.of("entityId", ENTITY.toString()),
                            "UTC", null, now.minusSeconds(1), now.plusSeconds(30), maintenanceEffect, "ACTIVE",
                            "fixture", null, null, 1L, now, now, "fixture")));
            Map<UUID, EntityTelemetrySnapshot> snapshots = Map.of(ENTITY,
                    new EntityTelemetrySnapshot(ENTITY, 1, observedAt, missingQuality, "fixture-agent", "AGENT",
                            Map.of(METRIC, 20.0, XREF, xValue),
                            Map.of(METRIC, missingQuality, XREF, GOOD),
                            Map.of(),
                            Map.of(METRIC, cpuAt, XREF, memoryAt)));
            when(telemetry.readLatestForEntities(eq(TENANT), any(), any(), eq(now)))
                    .thenReturn(new TelemetryEvidenceBatch(true, snapshots));
            int resolved;
            int createdNow;
            if (path == Path.LIVE) {
                var summary = service.evaluatePolicy(TENANT, POLICY, now, null, null, null, "f1-test");
                resolved = summary.alertsResolved();
                createdNow = summary.alertsCreated();
            } else {
                var summary = service.evaluateTenantPolicies(TENANT, now, "f1-test", 10, true);
                resolved = summary.alertsResolved();
                createdNow = summary.alertsCreated();
            }
            assertEquals(now, savedAt, "policy/entity must actually evaluate and save its state");
            return new Tick(resolved, createdNow, persisted, alert, List.copyOf(events));
        }
    }
}
