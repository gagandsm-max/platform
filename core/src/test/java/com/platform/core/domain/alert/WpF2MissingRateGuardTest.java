package com.platform.core.domain.alert;

import com.platform.core.domain.health.CollectorHealthAssessment;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP-F2 review findings (ChatGPT 29A): MISSING and RATE must not accept inadmissible evidence. */
class WpF2MissingRateGuardTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

    private static EvaluationContext ctx(MetricSample s, EvalStateSnapshot state) {
        return new EvaluationContext(TENANT, ENTITY, NOW, Map.of("m", s),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW), null, state);
    }

    private static MetricSample sample(int quality, Instant at, String counter) {
        return new MetricSample("m", counter == null ? 1.0 : null, counter, quality, at, null);
    }

    @Test
    void missingWithStalenessDowngradedSampleIsUnknown() {
        var expr = ThresholdExprV1.missing("miss", "m", 60, 1800);
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(expr,
                ctx(sample(0, NOW.minusSeconds(900), null), EvalStateSnapshot.initial()));
        assertEquals(TriState.UNKNOWN, d.outcome());
        assertFalse(d.recoveryQualified(), "quality-0 presence must not qualify recovery");
    }

    @Test
    void missingWithFutureObservationIsUnknown() {
        var expr = ThresholdExprV1.missing("miss", "m", 60, 1800);
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(expr,
                ctx(sample(1, NOW.plusSeconds(60), null), EvalStateSnapshot.initial()));
        assertEquals(TriState.UNKNOWN, d.outcome());
        assertFalse(d.recoveryQualified());
    }

    @Test
    void missingWithFreshGoodSampleStillQualifiesRecovery() {
        var expr = ThresholdExprV1.missing("miss", "m", 60, 1800);
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(expr,
                ctx(sample(1, NOW.minusSeconds(10), null), EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, d.outcome());
        assertTrue(d.recoveryQualified());
    }

    @Test
    void rateWithNullObservationTimestampIsUnknownEvenWithPriorBaseline() {
        var expr = ThresholdExprV1.rate("rate", "m", ComparisonV1.simple("GT", 100.0, "/s"), 10);
        EvalStateSnapshot prior = EvalStateSnapshot.initial()
                .withCounterSample(NOW.minusSeconds(60), "1000");
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(expr, ctx(sample(1, null, "5000"), prior));
        assertEquals(TriState.UNKNOWN, d.outcome());
        assertFalse(d.recoveryQualified());
    }

    @Test
    void policyLevelMissingProjectionPreservesLeafRecoveryQualification() {
        var expr = ThresholdExprV1.missing("miss", "m", 60, 1800);
        var sev = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");
        EvaluationDecision stale = ThresholdEvaluator.evaluatePolicy(expr, sev, "MISSING",
                ctx(sample(0, NOW.minusSeconds(900), null), EvalStateSnapshot.initial()));
        assertFalse(stale.recoveryQualified());
        assertEquals(TriState.UNKNOWN, stale.outcome());
        EvaluationDecision fresh = ThresholdEvaluator.evaluatePolicy(expr, sev, "MISSING",
                ctx(sample(1, NOW.minusSeconds(10), null), EvalStateSnapshot.initial()));
        assertEquals(TriState.FALSE, fresh.outcome());
        assertTrue(fresh.recoveryQualified());
    }
}
