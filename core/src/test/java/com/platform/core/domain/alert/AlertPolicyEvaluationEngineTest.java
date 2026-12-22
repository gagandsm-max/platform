package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.health.CollectorHealthAssessment;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FAIL-FIRST specification for Slice 2:
 * AlertPolicyDefinitionV1 recursive validation, collector-health-first threshold evaluation,
 * duration/consecutive/rate/composite/missing rules, and policy promotion gate.
 */
class AlertPolicyEvaluationEngineTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final Instant T0 = Instant.parse("2026-12-07T12:00:00Z");

    @Test
    void recursiveNestedGroupRejectedWithPath() {
        ThresholdExprV1 innerGroup = ThresholdExprV1.group(
                "inner-group",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                ThresholdExprV1.staticExpr("cpu-check", "cpu.utilization",
                        ComparisonV1.simple("GT", 80.0, "%"), null),
                "ANY", 1, null, null, 60, 10
        );
        ThresholdExprV1 compositeWrapper = ThresholdExprV1.composite("comp-1", "AND", List.of(
                innerGroup,
                ThresholdExprV1.staticExpr("mem-check", "mem.utilization",
                        ComparisonV1.simple("GT", 85.0, "%"), null)
        ));
        ThresholdExprV1 outerGroup = ThresholdExprV1.group(
                "outer-group",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                compositeWrapper,
                "ALL", 1, null, null, 120, 10
        );
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU",
                outerGroup,
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1",
                Map.of()
        );

        DomainException ex = assertThrows(DomainException.class,
                () -> AlertPolicyValidator.validateOrThrow(TENANT, def));
        assertEquals("NESTED_GROUP_NOT_SUPPORTED_V1", ex.getCode());
        assertTrue(ex.getFieldErrors().containsKey("root_condition.child.children[0]"),
                "Expected path root_condition.child.children[0], got " + ex.getFieldErrors());
    }

    @Test
    void collectorHealthOfflinePreventsDownAndProducesMonitoringDegraded() {
        ThresholdExprV1 cpuHigh = ThresholdExprV1.staticExpr(
                "cpu-hi", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"),
                ComparisonV1.simple("LE", 80.0, "%")
        );
        EvaluationContext ctx = new EvaluationContext(
                TENANT,
                ENTITY,
                T0,
                Map.of("cpu.utilization", new MetricSample("cpu.utilization", 95.0, null, 1, T0, "%")),
                new CollectorHealthAssessment("OFFLINE", "SENSOR_WATERMARK_STALE", "sensor-1", T0.minusSeconds(900)),
                null,
                EvalStateSnapshot.initial()
        );

        EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(
                cpuHigh,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                "DEVICE_DOWN",
                ctx
        );
        assertEquals(TriState.UNKNOWN, decision.outcome());
        assertEquals("MONITORING_DEGRADED", decision.semanticState());
        assertEquals("WARNING", decision.severity());
        assertEquals("LOW", decision.confidence());
        assertFalse("DOWN".equalsIgnoreCase(decision.semanticState()));
    }

    @Test
    void durationAndConsecutiveStateMachinesHonorPauseGraceAndUnknownReset() {
        ThresholdExprV1 baseStatic = ThresholdExprV1.staticExpr(
                "cpu-hi", "cpu.utilization", ComparisonV1.simple("GT", 80.0, "%"), null);
        ThresholdExprV1 duration = ThresholdExprV1.duration(
                "dur-1", baseStatic, 120, "PAUSE", 60);

        // Tick 1 at T0: breach starts
        EvalStateSnapshot s0 = EvalStateSnapshot.initial();
        EvaluationDecision d1 = ThresholdEvaluator.evaluateNode(duration,
                ctxWithSample("cpu.utilization", 88.0, T0, s0));
        assertEquals(TriState.FALSE, d1.outcome());

        // Tick 2 at T0+40s: brief UNKNOWN within 60s grace -> PAUSED, preserves start T0
        EvaluationDecision d2 = ThresholdEvaluator.evaluateNode(duration,
                ctxWithSample("cpu.utilization", null, T0.plusSeconds(40), d1.nextState()));
        assertEquals(TriState.UNKNOWN, d2.outcome());

        // TEST_CHANGE (Lead, WP-F1-08; for independent audit): this test used to resume at T0+130s and expect TRUE
        // because the wall-clock span T0..T0+130 exceeded 120s. Platform_22 s6.1.3 and Platform_17 DurationThresholdV1
        // say UNKNOWN time does not advance the clock and PAUSE preserves elapsed time only while the UNKNOWN
        // interval is <= the grace (here 60s); a 90s UNKNOWN (T0+40..T0+130) exceeds it, so the clock must restart.

        // Tick 3 at T0+90s: breach resumes after a 50s UNKNOWN, inside the 60s grace. The 50s is not counted: 40s
        // of qualified TRUE time (T0..T0+40) has elapsed, not 90s, so the 120s threshold has not been met.
        EvaluationDecision d3 = ThresholdEvaluator.evaluateNode(duration,
                ctxWithSample("cpu.utilization", 91.0, T0.plusSeconds(90), d2.nextState()));
        assertEquals(TriState.FALSE, d3.outcome());
        assertTrue(d3.pending());
        assertEquals(T0.plusSeconds(50), d3.nextState().conditionStartedAt());

        // Tick 4 at T0+170s: 40s before the gap + 80s after it = 120s of qualified TRUE time -> FIRES TRUE
        EvaluationDecision d4 = ThresholdEvaluator.evaluateNode(duration,
                ctxWithSample("cpu.utilization", 92.0, T0.plusSeconds(170), d3.nextState()));
        assertEquals(TriState.TRUE, d4.outcome());

        // A 90s UNKNOWN exceeds the 60s grace: resuming at T0+130s restarts the clock, although no UNKNOWN
        // evaluation happened to observe the grace expire.
        EvaluationDecision expired = ThresholdEvaluator.evaluateNode(duration,
                ctxWithSample("cpu.utilization", 91.0, T0.plusSeconds(130), d2.nextState()));
        assertEquals(TriState.FALSE, expired.outcome());
        assertTrue(expired.pending());
        assertEquals(T0.plusSeconds(130), expired.nextState().conditionStartedAt());
        assertEquals(1, expired.nextState().consecutiveTrueCount());

        // Consecutive 3 with RESET on UNKNOWN
        ThresholdExprV1 consec = ThresholdExprV1.consecutive("consec-1", baseStatic, 3, "RESET");
        EvaluationDecision c1 = ThresholdEvaluator.evaluateNode(consec,
                ctxWithSample("cpu.utilization", 85.0, T0, EvalStateSnapshot.initial()));
        assertEquals(1, c1.nextState().consecutiveTrueCount());
        EvaluationDecision c2 = ThresholdEvaluator.evaluateNode(consec,
                ctxWithSample("cpu.utilization", null, T0.plusSeconds(30), c1.nextState()));
        assertEquals(0, c2.nextState().consecutiveTrueCount());
    }

    @Test
    void rateUsesExactCounter64DeltaBeforeFloatDivisionEvenAcrossUint64Wrap() {
        ThresholdExprV1 rateExpr = ThresholdExprV1.rate(
                "if-octets-rate",
                "if.in_octets",
                ComparisonV1.simple("GT", 100.0, "bytes/s"),
                10
        );
        BigInteger prev = new BigInteger("18446744073709551000"); // UINT64_MAX - 615
        BigInteger curr = new BigInteger("1400"); // wrapped by ~2016 bytes in 10s -> 201.6 bytes/s
        EvalStateSnapshot prevState = EvalStateSnapshot.initial()
                .withCounterSample(T0.minusSeconds(10), prev.toString());

        EvaluationContext ctx = new EvaluationContext(
                TENANT,
                ENTITY,
                T0,
                Map.of("if.in_octets", new MetricSample("if.in_octets", null, curr.toString(), 1, T0, "bytes")),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0),
                null,
                prevState
        );
        EvaluationDecision decision = ThresholdEvaluator.evaluateNode(rateExpr, ctx);
        assertEquals(TriState.TRUE, decision.outcome());
        assertTrue(decision.measuredValue() > 200.0 && decision.measuredValue() < 205.0);
    }

    @Test
    void compositeKleeneTruthTableAndMissingNeverProduceDeviceDown() {
        ThresholdExprV1 tStatic = ThresholdExprV1.staticExpr("a", "cpu.utilization", ComparisonV1.simple("GT", 50.0, "%"), null);
        ThresholdExprV1 mStatic = ThresholdExprV1.staticExpr("b", "mem.utilization", ComparisonV1.simple("GT", 90.0, "%"), null);
        ThresholdExprV1 andExpr = ThresholdExprV1.composite("and-1", "AND", List.of(tStatic, mStatic));

        // TRUE AND UNKNOWN -> UNKNOWN (never silently coerced to TRUE/FALSE)
        EvaluationContext ctx = new EvaluationContext(
                TENANT, ENTITY, T0,
                Map.of("cpu.utilization", new MetricSample("cpu.utilization", 75.0, null, 1, T0, "%")),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0),
                null,
                EvalStateSnapshot.initial()
        );
        EvaluationDecision andDecision = ThresholdEvaluator.evaluateNode(andExpr, ctx);
        assertEquals(TriState.UNKNOWN, andDecision.outcome());

        // MISSING expression fires TRUE when deadlined, but semantic state is STALE / NO_DATA — never DOWN
        ThresholdExprV1 missing = ThresholdExprV1.missing("miss-1", "cpu.utilization", 60, 180);
        EvaluationDecision missDecision = ThresholdEvaluator.evaluatePolicy(
                missing,
                new SeverityMappingV1("WARNING", "CLEAR", "NO_FIRE"),
                "TELEMETRY_MISSING",
                new EvaluationContext(
                        TENANT, ENTITY, T0,
                        Map.of(),
                        new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0),
                        null,
                        EvalStateSnapshot.initial().withLastObserved(T0.minusSeconds(300))
                )
        );
        assertEquals(TriState.TRUE, missDecision.outcome());
        assertEquals("STALE", missDecision.semanticState());
        assertFalse("DOWN".equalsIgnoreCase(missDecision.semanticState()));
    }

    @Test
    void evaluatePolicyPreservesConsecutiveAndFlappingStateAcrossTicksAndBlocksMissingOnCollectorOffline() {
        ThresholdExprV1 base = ThresholdExprV1.staticExpr(
                "cpu-hi", "cpu.utilization", ComparisonV1.simple("GT", 80.0, "%"), null);
        ThresholdExprV1 consec2 = ThresholdExprV1.consecutive("consec-2", base, 2, "RESET");
        SeverityMappingV1 sev = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");

        // Multi-tick through evaluatePolicy (not evaluateNode directly) to verify raw.nextState() preservation
        EvaluationDecision p1 = ThresholdEvaluator.evaluatePolicy(
                consec2, sev, "DEVICE_DOWN", ctxWithSample("cpu.utilization", 92.0, T0, EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, p1.outcome());
        assertEquals(1, p1.nextState().consecutiveTrueCount());
        assertEquals(TriState.FALSE, p1.nextState().lastEvalResult());

        EvaluationDecision p2 = ThresholdEvaluator.evaluatePolicy(
                consec2, sev, "DEVICE_DOWN", ctxWithSample("cpu.utilization", 95.0, T0.plusSeconds(30), p1.nextState()));
        assertEquals(TriState.TRUE, p2.outcome());
        assertEquals(2, p2.nextState().consecutiveTrueCount());
        assertEquals(TriState.TRUE, p2.nextState().lastEvalResult());
        // Single-metric DEVICE_DOWN must NOT assert bare DOWN without corroboration
        assertEquals("DEGRADED", p2.semanticState());

        // Flapping across ticks updates flapTransitions & triggers FLAPPING overlay at threshold 4
        EvalStateSnapshot state = p2.nextState();
        for (int i = 1; i <= 4; i++) {
            double val = (i % 2 == 1) ? 40.0 : 95.0;
            EvaluationDecision step = ThresholdEvaluator.evaluatePolicy(
                    base, sev, "CPU", ctxWithSample("cpu.utilization", val, T0.plusSeconds(60L * i), state));
            state = step.nextState();
        }
        assertTrue(state.flapping());
        assertTrue(state.flapTransitions() >= 4);

        // M1: Never-observed entity -> NO_DATA; collector OFFLINE -> MONITORING_DEGRADED even for MISSING rules
        ThresholdExprV1 missing = ThresholdExprV1.missing("miss-1", "cpu.utilization", 60, 180);
        EvaluationDecision neverSeen = ThresholdEvaluator.evaluatePolicy(
                missing, sev, "TELEMETRY_MISSING",
                new EvaluationContext(
                        TENANT, ENTITY, T0, Map.of(),
                        new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", T0),
                        null, EvalStateSnapshot.initial()));
        assertEquals("NO_DATA", neverSeen.semanticState());

        EvaluationDecision collectorDownMissing = ThresholdEvaluator.evaluatePolicy(
                missing, sev, "TELEMETRY_MISSING",
                new EvaluationContext(
                        TENANT, ENTITY, T0, Map.of(),
                        new CollectorHealthAssessment("OFFLINE", "SENSOR_OFFLINE", "s1", T0.minusSeconds(600)),
                        null, EvalStateSnapshot.initial()));
        assertEquals("MONITORING_DEGRADED", collectorDownMissing.semanticState());
        assertEquals(TriState.UNKNOWN, collectorDownMissing.outcome());
    }

    @Test
    void staticPolicyPersistsActualObservationTimeForClearAndBreach() {
        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
        Instant observedAt = T0.minusSeconds(7);
        for (double value : new double[]{20.0, 95.0}) {
            EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(expr,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU",
                    observationContext(value, 1, observedAt, EvalStateSnapshot.initial()));
            assertEquals(value > 90 ? TriState.TRUE : TriState.FALSE, result.outcome());
            assertEquals(observedAt, result.nextState().lastObservedAt());
            assertEquals(value, result.nextState().lastNumericValue());
            assertFalse(T0.equals(result.nextState().lastObservedAt()), "Evaluation time is not observation time");
            assertEquals(result.outcome(), result.nextState().lastEvalResult());
        }
    }

    @Test
    void staticHysteresisRetainsTheEvaluatedSampleTime() {
        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
        AlertCurrent active = org.mockito.Mockito.mock(AlertCurrent.class);
        org.mockito.Mockito.when(active.lifecycleState()).thenReturn("OPEN");
        Instant observedAt = T0.minusSeconds(7);
        EvaluationContext input = observationContext(85.0, 1, observedAt, EvalStateSnapshot.initial());
        EvaluationContext context = new EvaluationContext(TENANT, ENTITY, T0, input.samples(),
                input.collectorHealth(), active, input.evalState());
        EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(expr,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU", context);
        assertEquals(TriState.TRUE, result.outcome());
        assertTrue(result.overlayFlags().contains("HYSTERESIS_HOLD"));
        assertEquals(observedAt, result.nextState().lastObservedAt());
    }

    @Test
    void baselinePolicyPersistsActualObservationTimeForClearAndBreach() throws Exception {
        ThresholdExprV1 expr = baselineObservationFixture();
        Instant observedAt = T0.minusSeconds(7);
        for (double value : new double[]{10.0, 30.0}) {
            EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(expr,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU",
                    observationContext(value, 1, observedAt, EvalStateSnapshot.initial()));
            assertEquals(value > 15 ? TriState.TRUE : TriState.FALSE, result.outcome());
            assertEquals(observedAt, result.nextState().lastObservedAt());
            assertEquals(value, result.nextState().lastNumericValue());
            assertEquals(result.outcome(), result.nextState().lastEvalResult());
        }
    }

    @Test
    void unknownAndDegradedSamplesCannotAdvanceStaticOrBaselineCoverage() throws Exception {
        ThresholdExprV1 stat = ThresholdExprV1.staticExpr("cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), null);
        Instant previousTime = T0.minusSeconds(20);
        EvalStateSnapshot previous = EvalStateSnapshot.initial().withLastObserved(previousTime);
        for (ThresholdExprV1 expr : List.of(stat, baselineObservationFixture())) {
            for (int quality : new int[]{0, 2}) {
                EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(expr,
                        new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU",
                        observationContext(95.0, quality, T0.minusSeconds(7), previous));
                assertEquals(TriState.UNKNOWN, result.outcome());
                assertEquals(quality == 2 ? "MONITORING_DEGRADED" : "UNKNOWN", result.semanticState());
                assertEquals(previousTime, result.nextState().lastObservedAt());
                assertFalse(result.recoveryQualified());
            }
        }
    }

    @Test
    void absentOrOlderObservationTimeCannotInventFreshnessOrClearNewerState() throws Exception {
        ThresholdExprV1 stat = ThresholdExprV1.staticExpr("cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), null);
        Instant previousTime = T0.minusSeconds(10);
        EvalStateSnapshot previous = new EvalStateSnapshot(0, 0, null, null, TriState.TRUE,
                previousTime, null, 95.0, 0, null, false);
        for (ThresholdExprV1 expr : List.of(stat, baselineObservationFixture())) {
            for (Instant observedAt : java.util.Arrays.asList(null, T0.minusSeconds(30))) {
                EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(expr,
                        new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU",
                        observationContext(10.0, 1, observedAt, previous));
                assertEquals(TriState.UNKNOWN, result.outcome());
                assertEquals(previousTime, result.nextState().lastObservedAt());
                assertEquals(TriState.TRUE, result.nextState().lastEvalResult(), "Late input cannot clear newer state");
                assertFalse(result.recoveryQualified());
            }
            EvaluationDecision neverObserved = ThresholdEvaluator.evaluatePolicy(expr,
                    new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU",
                    observationContext(10.0, 1, null, EvalStateSnapshot.initial()));
            assertEquals(TriState.UNKNOWN, neverObserved.outcome());
            assertEquals(null, neverObserved.nextState().lastObservedAt());
        }
    }

    @Test
    void qualifiedCompositeChildrenRetainObservationProvenance() throws Exception {
        ThresholdExprV1 expr = ThresholdExprV1.composite("both", "AND", List.of(
                ThresholdExprV1.staticExpr("cpu", "cpu.utilization", ComparisonV1.simple("GT", 90.0, "%"), null),
                baselineObservationFixture()));
        Instant observedAt = T0.minusSeconds(7);
        EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(expr,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "CPU",
                observationContext(10.0, 1, observedAt, EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, result.outcome());
        assertEquals(observedAt, result.nextState().lastObservedAt());
    }

    @Test
    void trailingUnknownCompositeChildDoesNotClobberSiblingObservationTime() {
        ThresholdExprV1 expr = ThresholdExprV1.composite("and", "AND", List.of(
                ThresholdExprV1.staticExpr("cpu", "cpu.utilization", ComparisonV1.simple("GT", 90.0, "%"), null),
                ThresholdExprV1.staticExpr("mem", "mem.utilization", ComparisonV1.simple("GT", 90.0, "%"), null)));
        Instant observedAt = T0.minusSeconds(11);
        EvaluationContext ctx = new EvaluationContext(
                TENANT, ENTITY, T0,
                Map.of("cpu.utilization", new MetricSample("cpu.utilization", 10.0, null, 1, observedAt, "%")),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0),
                null, EvalStateSnapshot.initial());
        EvaluationDecision result = ThresholdEvaluator.evaluateNode(expr, ctx);
        assertEquals(TriState.FALSE, result.outcome(), "healthy cpu + missing mem = FALSE under Kleene AND");
        assertEquals(observedAt, result.nextState().lastObservedAt(),
                "Trailing missing sibling must not erase the decisive child's observation time");
    }

    @Test
    void temporalWrappersPreserveChildObservationTimeAndNeverMintItOnUnknown() {
        ThresholdExprV1 leaf = ThresholdExprV1.staticExpr("cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), null);
        for (ThresholdExprV1 expr : List.of(ThresholdExprV1.duration("duration", leaf, 120, "PAUSE", 60),
                ThresholdExprV1.consecutive("consecutive", leaf, 3, "RESET"))) {
            Instant observedAt = T0.minusSeconds(7);
            EvaluationDecision first = ThresholdEvaluator.evaluateNode(expr,
                    observationContext(95.0, 1, observedAt, EvalStateSnapshot.initial()));
            assertEquals(observedAt, first.nextState().lastObservedAt());
            EvaluationContext missing = new EvaluationContext(TENANT, ENTITY, T0.plusSeconds(30), Map.of(),
                    new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0.plusSeconds(30)),
                    null, first.nextState());
            EvaluationDecision gap = ThresholdEvaluator.evaluateNode(expr, missing);
            assertEquals(TriState.UNKNOWN, gap.outcome());
            assertEquals(observedAt, gap.nextState().lastObservedAt(), "A missing sample cannot mint observation time");
            assertFalse(gap.recoveryQualified());
            EvaluationContext clearInput = observationContext(20.0, 1, T0.plusSeconds(45), gap.nextState());
            EvaluationContext clearContext = new EvaluationContext(TENANT, ENTITY, T0.plusSeconds(60),
                    clearInput.samples(), new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0.plusSeconds(60)),
                    null, gap.nextState());
            EvaluationDecision cleared = ThresholdEvaluator.evaluateNode(expr, clearContext);
            assertEquals(TriState.FALSE, cleared.outcome());
            assertEquals(T0.plusSeconds(45), cleared.nextState().lastObservedAt());
        }
    }

    @Test
    void repeatedQualifiedObservationIsNotMadeOutOfOrderByTemporalEvaluationTime() {
        ThresholdExprV1 leaf = ThresholdExprV1.staticExpr("cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), null);
        for (ThresholdExprV1 expr : List.of(ThresholdExprV1.duration("duration", leaf, 120, "PAUSE", 60),
                ThresholdExprV1.consecutive("consecutive", leaf, 3, "RESET"))) {
            Instant observedAt = T0.minusSeconds(7);
            EvaluationDecision first = ThresholdEvaluator.evaluateNode(expr,
                    observationContext(95.0, 1, observedAt, EvalStateSnapshot.initial()));
            EvaluationContext input = observationContext(95.0, 1, observedAt, first.nextState());
            EvaluationContext later = new EvaluationContext(TENANT, ENTITY, T0.plusSeconds(10), input.samples(),
                    input.collectorHealth(), null, input.evalState());
            EvaluationDecision repeated = ThresholdEvaluator.evaluateNode(expr, later);
            assertFalse(repeated.outcome() == TriState.UNKNOWN);
            assertEquals(observedAt, repeated.nextState().lastObservedAt());
        }
    }

    // POC / NOT_CERTIFIED; Platform_02 section 20 and Platform_22 sections 4, 5, 6.1.1.
    @Test
    void AVL_T1_labelCannotSupplyQualifiedCorroboration() {
        ThresholdExprV1 leaf = ThresholdExprV1.staticExpr("poc-t1-leaf", "cpu.utilization",
                ComparisonV1.simple("GT", 80.0, "%"), null);
        ThresholdExprV1 streak = ThresholdExprV1.consecutive("poc-t1-streak", leaf, 3, "RESET");
        SeverityMappingV1 severity = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");
        EvalStateSnapshot state = EvalStateSnapshot.initial();
        EvaluationDecision result = null;
        for (int i = 0; i < 3; i++) {
            EvaluationContext context = ctxWithSample("cpu.utilization", 95.0, T0.plusSeconds(30L * i), state);
            if (i == 2) {
                assertEquals(TriState.TRUE, ThresholdEvaluator.evaluateNode(streak, context).outcome(),
                        "positive control: the third raw metric condition qualifies its configured streak");
            }
            result = ThresholdEvaluator.evaluatePolicy(streak, severity, "DEVICE_DOWN_CORROBORATED", context);
            state = result.nextState();
        }
        // Three actual observations of a single metric are not independent qualified failure evidence.
        assertFalse("DOWN".equals(result.semanticState()), "AVL-T1: policy label alone cannot authorize DOWN");
    }

    // Platform_02 section 20; Platform_22 sections 4, 5, 6.1.1: expression shape is not corroboration.
    @Test
    void AVL_T2_compositeTrueWithoutQualifiedIndependentEvidenceCannotAssertDown() {
        ThresholdExprV1 first = ThresholdExprV1.staticExpr("poc-t2-first", "cpu.utilization",
                ComparisonV1.simple("GT", 80.0, "%"), null);
        ThresholdExprV1 missing = ThresholdExprV1.staticExpr("poc-t2-missing", "mem.utilization",
                ComparisonV1.simple("GT", 80.0, "%"), null);
        ThresholdExprV1 root = ThresholdExprV1.composite("poc-t2-or", "OR", List.of(first, missing));
        EvaluationContext context = ctxWithSample("cpu.utilization", 95.0, T0, EvalStateSnapshot.initial());
        assertEquals(TriState.TRUE, ThresholdEvaluator.evaluateNode(root, context).outcome(),
                "Positive control: one raw metric condition really evaluates TRUE");
        EvaluationDecision result = ThresholdEvaluator.evaluatePolicy(root,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"), "DEVICE_DOWN", context);
        assertFalse("DOWN".equals(result.semanticState()), "AVL-T2: OR with a missing second source cannot authorize DOWN");
    }

    // Platform_02 section 20 plus POC P-04: at least three distinct qualified failed cycles; no silent DOWN.
    @Test
    void AVL_T3_twoDistinctCyclesAndRepeatedObservationCannotAssertDown() {
        ThresholdExprV1 leaf = ThresholdExprV1.staticExpr("poc-t3-leaf", "cpu.utilization",
                ComparisonV1.simple("GT", 80.0, "%"), null);
        ThresholdExprV1 streak = ThresholdExprV1.consecutive("poc-t3-streak", leaf, 3, "RESET");
        SeverityMappingV1 severity = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");
        for (String label : List.of("DEVICE_DOWN", "DEVICE_DOWN_CORROBORATED")) {
            EvaluationDecision first = ThresholdEvaluator.evaluatePolicy(streak, severity, label,
                    ctxWithSample("cpu.utilization", 95.0, T0, EvalStateSnapshot.initial()));
            assertFalse("DOWN".equals(first.semanticState()), "one failed cycle: " + label);
            EvaluationContext secondInput = ctxWithSample("cpu.utilization", 96.0,
                    T0.plusSeconds(30), first.nextState());
            EvaluationDecision second = ThresholdEvaluator.evaluatePolicy(streak, severity, label, secondInput);
            assertFalse("DOWN".equals(second.semanticState()), "two failed cycles: " + label);
            assertEquals(T0.plusSeconds(30), second.nextState().lastObservedAt(), "positive control: second distinct observation consumed");
            EvaluationContext replay = new EvaluationContext(TENANT, ENTITY, T0.plusSeconds(60),
                    secondInput.samples(), secondInput.collectorHealth(), null, second.nextState());
            EvaluationDecision repeated = ThresholdEvaluator.evaluatePolicy(streak, severity, label, replay);
            assertFalse("DOWN".equals(repeated.semanticState()), "AVL-T3: reevaluation of the second observation is not a third failed cycle: " + label);
        }
    }

    private static ThresholdExprV1 baselineObservationFixture() throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
                {"expr_id":"baseline","kind":"BASELINE","input_ref":"cpu.utilization",
                 "aggregation":"AVG","minimum_qualified_samples":3,"deviation_mode":"ABSOLUTE",
                 "deviation_comparison":"ABOVE","deviation_threshold":5.0}
                """, ThresholdExprV1.class);
    }

    private static EvaluationContext observationContext(double value, int quality, Instant observedAt,
                                                         EvalStateSnapshot previous) {
        return new EvaluationContext(TENANT, ENTITY, T0,
                Map.of("cpu.utilization", new MetricSample("cpu.utilization", value, null, quality, observedAt, "%")),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", T0), null,
                previous, Map.of("cpu.utilization", List.of(10.0, 10.0, 10.0)), false, false, false, false);
    }

    private static EvaluationContext ctxWithSample(String metricId, Double val, Instant ts, EvalStateSnapshot state) {
        Map<String, MetricSample> samples = val == null
                ? Map.of()
                : Map.of(metricId, new MetricSample(metricId, val, null, 1, ts, "%"));
        return new EvaluationContext(
                TENANT, ENTITY, ts, samples,
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", ts),
                null,
                state
        );
    }
}
