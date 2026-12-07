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

        // Tick 3 at T0+130s: breach resumes -> total breach span exceeds 120s -> FIRES TRUE
        EvaluationDecision d3 = ThresholdEvaluator.evaluateNode(duration,
                ctxWithSample("cpu.utilization", 91.0, T0.plusSeconds(130), d2.nextState()));
        assertEquals(TriState.TRUE, d3.outcome());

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
