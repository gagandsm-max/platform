package com.platform.core.domain.alert;

import com.platform.core.domain.health.CollectorHealthAssessment;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic threshold & rule evaluator enforcing Platform_22 §4–6:
 * <ul>
 *   <li>Collector health evaluated before operational failure (OFFLINE/DEGRADED → MONITORING_DEGRADED, never DOWN).</li>
 *   <li>Tri-state Kleene evaluation (TRUE / FALSE / UNKNOWN — no silent coercion of UNKNOWN to DOWN/OK).</li>
 *   <li>Exact unsigned BigInteger Counter64 delta and wrap handling before float rate division.</li>
 *   <li>Hysteresis clear, duration pause grace, consecutive streaks, maintenance/dependency overlays, and flapping.</li>
 * </ul>
 */
public final class ThresholdEvaluator {

    private static final BigInteger UINT64_MODULUS = BigInteger.ONE.shiftLeft(64);
    private static final long FLAP_WINDOW_SECONDS = 1800L;
    private static final int FLAP_TRANSITION_THRESHOLD = 4;

    private ThresholdEvaluator() {
    }

    public static EvaluationDecision evaluatePolicy(
            ThresholdExprV1 root,
            SeverityMappingV1 severityMapping,
            String evidenceClass,
            EvaluationContext ctx
    ) {
        // 1. Maintenance expected state overrides noisy alerting without dropping truth.
        if (ctx.maintenanceExpectedState()) {
            return new EvaluationDecision(
                    TriState.FALSE,
                    "EXPECTED_STATE",
                    severityMapping.onTrue(),
                    "HIGH",
                    null,
                    "Active maintenance window marks entity in EXPECTED_STATE",
                    ctx.evalState(),
                    List.of("MAINTENANCE_EXPECTED_STATE"),
                    true
            );
        }

        // 2. Collector health gate BEFORE all operational assertions including MISSING (Platform_22 §5).
        String kind = root == null ? "" : root.kind();
        CollectorHealthAssessment collector = ctx.collectorHealth();
        if (collector != null
                && (CollectorHealthAssessment.OFFLINE.equals(collector.status())
                || CollectorHealthAssessment.DEGRADED.equals(collector.status()))) {
            return new EvaluationDecision(
                    TriState.UNKNOWN,
                    "MONITORING_DEGRADED",
                    "WARNING",
                    "LOW",
                    null,
                    "Collector health is " + collector.status() + " (" + collector.reason() + "); blocking target assertion",
                    ctx.evalState(),
                    List.of("COLLECTOR_" + collector.status()),
                    false
            );
        }

        // 3. Evaluate root threshold tree.
        EvaluationDecision raw = evaluateNode(root, ctx);

        // 4. Flapping detection across state flip window, preserving duration/consecutive/rate nextState.
        EvalStateSnapshot updated = updateFlapState(raw.nextState(), raw.outcome(), ctx.evaluatedAt());
        List<String> flags = new ArrayList<>(raw.overlayFlags());
        if (updated.flapping() && !flags.contains("FLAPPING")) {
            flags.add("FLAPPING");
        }
        if (ctx.maintenanceSuppressAlerting() && !flags.contains("SUPPRESSED_MAINTENANCE")) {
            flags.add("SUPPRESSED_MAINTENANCE");
        }

        // 5. Translate outcome + evidence class into canonical SemanticState + Confidence (distinct from Severity!).
        String semanticState;
        String confidence;
        if ("MISSING".equals(kind)) {
            if (raw.outcome() == TriState.TRUE) {
                boolean seenBefore = ctx.evalState().lastObservedAt() != null
                        || (ctx.samples() != null && !ctx.samples().isEmpty());
                semanticState = seenBefore ? "STALE" : "NO_DATA";
                confidence = "MEDIUM";
            } else if (raw.outcome() == TriState.FALSE) {
                semanticState = "UP";
                confidence = "HIGH";
            } else {
                semanticState = "UNKNOWN";
                confidence = "UNKNOWN";
            }
            return new EvaluationDecision(
                    raw.outcome(), semanticState, severityMapping.onTrue(), confidence,
                    raw.measuredValue(), raw.reason(), updated, List.copyOf(flags),
                    raw.outcome() == TriState.FALSE && raw.recoveryQualified() && !raw.pending(), raw.pending());
        }

        if (raw.outcome() == TriState.TRUE) {
            // POC WP-A2F (LEAD-AUTHORED, NOT_CERTIFIED): this evaluator has no qualified, independent
            // evidence input (Platform_02 s20, Platform_22 s4/s5/s6.1.1). Neither a policy label nor an
            // expression shape (COMPOSITE) is corroboration, so it can never assert DOWN by itself.
            semanticState = semanticFromEvidenceClass(evidenceClass, severityMapping.onTrue());
            confidence = raw.overlayFlags().contains("SUPPRESSED_DEPENDENCY") ? "MEDIUM" : "HIGH";
        } else if (raw.outcome() == TriState.FALSE) {
            semanticState = "UP";
            confidence = "HIGH";
        } else {
            semanticState = raw.semanticState() != null ? raw.semanticState() : "UNKNOWN";
            confidence = "LOW";
        }

        return new EvaluationDecision(
                raw.outcome(),
                semanticState,
                severityMapping.onTrue(),
                confidence,
                raw.measuredValue(),
                raw.reason(),
                updated,
                List.copyOf(flags),
                // FALSE while a temporal breach is accumulating is not qualified recovery.
                raw.outcome() == TriState.FALSE && raw.recoveryQualified(),
                raw.pending()
        );
    }

    public static EvaluationDecision evaluateNode(ThresholdExprV1 expr, EvaluationContext ctx) {
        if (expr == null || expr.kind() == null) {
            return unknown("Missing threshold expression", ctx.evalState());
        }
        return switch (expr.kind()) {
            case "STATIC" -> evalStatic(expr, ctx);
            case "DURATION" -> evalDuration(expr, ctx);
            case "CONSECUTIVE" -> evalConsecutive(expr, ctx);
            case "RATE" -> evalRate(expr, ctx);
            case "MISSING" -> evalMissing(expr, ctx);
            case "BASELINE" -> evalBaseline(expr, ctx);
            case "COMPOSITE" -> evalComposite(expr, ctx);
            case "DEPENDENCY" -> evalDependency(expr, ctx);
            case "BUSINESS_TIME" -> evalBusinessTime(expr, ctx);
            case "GROUP" -> evaluateNode(expr.child(), ctx);
            default -> unknown("Unsupported kind " + expr.kind(), ctx.evalState());
        };
    }

    private static EvaluationDecision evalStatic(ThresholdExprV1 expr, EvaluationContext ctx) {
        MetricSample sample = ctx.samples() == null ? null : ctx.samples().get(expr.inputRef());
        if (sample == null || sample.quality() == 0) {
            return new EvaluationDecision(TriState.UNKNOWN, "UNKNOWN", null, "LOW", null,
                    "Missing or UNKNOWN quality sample for " + expr.inputRef(), ctx.evalState(), List.of(), false);
        }
        if (sample.quality() == 2) {
            return new EvaluationDecision(TriState.UNKNOWN, "MONITORING_DEGRADED", null, "LOW", null,
                    "Degraded telemetry quality (2) for " + expr.inputRef(), ctx.evalState(), List.of(), false);
        }
        if (sample.observedAt() == null) {
            return unknown("Missing observation timestamp for " + expr.inputRef(), ctx.evalState());
        }
        if (ctx.evalState().lastObservedAt() != null
                && sample.observedAt().isBefore(ctx.evalState().lastObservedAt())) {
            return unknown("Out-of-order observation for " + expr.inputRef(), ctx.evalState());
        }
        Double value = sample.numericValue();
        if (value == null && sample.counterValue() != null) {
            value = Double.parseDouble(sample.counterValue());
        }
        if (value == null) {
            return unknown("No numeric value for " + expr.inputRef(), ctx.evalState());
        }
        EvalStateSnapshot observedState = withObservedValue(ctx.evalState(), sample.observedAt(), value);
        boolean fireMatches = matchesComparison(expr.fire(), value);
        boolean currentlyActive = ctx.priorAlertState() != null
                && !"CLOSED".equalsIgnoreCase(ctx.priorAlertState().lifecycleState())
                && !"RESOLVED".equalsIgnoreCase(ctx.priorAlertState().lifecycleState());

        if (fireMatches) {
            return new EvaluationDecision(TriState.TRUE, "DEGRADED", null, "HIGH", value,
                    expr.inputRef() + "=" + value + " matched fire condition", observedState, List.of(), false);
        }
        if (currentlyActive && expr.clear() != null) {
            boolean clearMatches = matchesComparison(expr.clear(), value);
            if (!clearMatches) {
                // Inside hysteresis band: preserve firing rather than flapping prematurely.
                return new EvaluationDecision(TriState.TRUE, "DEGRADED", null, "HIGH", value,
                        expr.inputRef() + "=" + value + " inside hysteresis band (clear condition not met)",
                        observedState, List.of("HYSTERESIS_HOLD"), false);
            }
        }
        return new EvaluationDecision(TriState.FALSE, "UP", null, "HIGH", value,
                expr.inputRef() + "=" + value + " healthy", observedState, List.of(), true);
    }

    private static EvalStateSnapshot withObservedValue(EvalStateSnapshot state, Instant observedAt, Double value) {
        return new EvalStateSnapshot(state.consecutiveTrueCount(), state.consecutiveClearCount(),
                state.conditionStartedAt(), state.lastUnknownAt(), state.lastEvalResult(), observedAt,
                state.lastCounterValue(), value, state.flapTransitions(), state.flapWindowStartedAt(),
                state.flapping());
    }

    private static EvaluationDecision evalDuration(ThresholdExprV1 expr, EvaluationContext ctx) {
        EvaluationDecision childDecision = evaluateNode(expr.child(), ctx);
        EvalStateSnapshot state = ctx.evalState();
        Instant now = ctx.evaluatedAt();
        Instant observedAt = childDecision.nextState().lastObservedAt();
        long requiredSeconds = expr.durationSeconds();

        if (childDecision.outcome() == TriState.TRUE) {
            Instant startedAt = state.conditionStartedAt() != null ? state.conditionStartedAt() : now;
            int priorTrueCount = state.consecutiveTrueCount();
            // POC WP-F1-08 (LEAD-AUTHORED, NOT_CERTIFIED; Platform_22 s6.1.3 and Platform_17 DurationThresholdV1):
            // the previous evaluation was a PAUSED UNKNOWN (conditionStartedAt kept, lastUnknownAt = when the UNKNOWN
            // began, lastEvalResult = UNKNOWN). UNKNOWN time does not advance the clock, so a resume within the grace
            // moves the start forward by the UNKNOWN interval (the pre-hold elapsed is kept, the hold is not counted);
            // a resume after the grace has passed restarts the clock, even when no UNKNOWN evaluation happened to
            // observe the grace expiring (a hold can end on the first resumed sample).
            if (state.conditionStartedAt() != null && state.lastUnknownAt() != null
                    && state.lastEvalResult() == TriState.UNKNOWN) {
                long heldSeconds = Math.max(0L, Duration.between(state.lastUnknownAt(), now).getSeconds());
                long graceSeconds = expr.unknownGraceSeconds() == null ? 0L : expr.unknownGraceSeconds();
                if ("PAUSE".equals(expr.unknownBehavior()) && heldSeconds <= graceSeconds) {
                    startedAt = startedAt.plusSeconds(heldSeconds);
                    if (startedAt.isAfter(now)) {
                        startedAt = now; // a stale or odd marker can never put the start in the future
                    }
                } else {
                    startedAt = now;
                    priorTrueCount = 0;
                }
            }
            long elapsed = Duration.between(startedAt, now).getSeconds();
            EvalStateSnapshot next = new EvalStateSnapshot(
                    priorTrueCount + 1, 0, startedAt, null, TriState.TRUE,
                    observedAt, state.lastCounterValue(), childDecision.measuredValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
            if (elapsed >= requiredSeconds) {
                return new EvaluationDecision(TriState.TRUE, childDecision.semanticState(), null, "HIGH",
                        childDecision.measuredValue(),
                        "Duration breached for " + elapsed + "s >= " + requiredSeconds + "s",
                        next, List.of(), false, childDecision.pending());
            }
            return new EvaluationDecision(TriState.FALSE, "UP", null, "MEDIUM",
                    childDecision.measuredValue(),
                    "Duration accumulating (" + elapsed + "s/" + requiredSeconds + "s)",
                    next, List.of(), false, true);
        }
        if (childDecision.outcome() == TriState.UNKNOWN) {
            if ("PAUSE".equals(expr.unknownBehavior()) && state.conditionStartedAt() != null) {
                Instant unknownSince = state.lastUnknownAt() != null ? state.lastUnknownAt() : now;
                long unknownElapsed = Duration.between(unknownSince, now).getSeconds();
                long grace = expr.unknownGraceSeconds() == null ? 0L : expr.unknownGraceSeconds();
                if (unknownElapsed <= grace) {
                    EvalStateSnapshot next = new EvalStateSnapshot(
                            state.consecutiveTrueCount(), 0, state.conditionStartedAt(), unknownSince,
                            TriState.UNKNOWN, state.lastObservedAt(), state.lastCounterValue(), state.lastNumericValue(),
                            state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
                    return new EvaluationDecision(TriState.UNKNOWN, childDecision.semanticState(), null, "LOW",
                            null, "Duration PAUSED during bounded UNKNOWN grace", next, List.of(), false);
                }
            }
            EvalStateSnapshot reset = new EvalStateSnapshot(
                    0, 0, null, now, TriState.UNKNOWN, state.lastObservedAt(),
                    state.lastCounterValue(), state.lastNumericValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
            return new EvaluationDecision(TriState.UNKNOWN, childDecision.semanticState(), null, "LOW",
                    null, "Duration reset on UNKNOWN/expired grace", reset, List.of(), false);
        }
        EvalStateSnapshot cleared = new EvalStateSnapshot(
                0, state.consecutiveClearCount() + 1, null, null, TriState.FALSE, observedAt,
                state.lastCounterValue(), childDecision.measuredValue(),
                state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
        return new EvaluationDecision(TriState.FALSE, "UP", null, "HIGH",
                childDecision.measuredValue(), "Duration reset by healthy sample", cleared, List.of(),
                !childDecision.pending(), childDecision.pending());
    }

    private static EvaluationDecision evalConsecutive(ThresholdExprV1 expr, EvaluationContext ctx) {
        EvaluationDecision child = evaluateNode(expr.child(), ctx);
        EvalStateSnapshot state = ctx.evalState();
        Instant now = ctx.evaluatedAt();
        Instant observedAt = child.nextState().lastObservedAt();
        int required = expr.requiredTrueCount();

        if (child.outcome() == TriState.TRUE) {
            // POC WP-A2F: a cycle is a distinct observation. Re-evaluating an observation that was
            // already consumed must not advance the streak (P-04: distinct failed cycles).
            boolean replayOfConsumedObservation = observedAt != null
                    && observedAt.equals(state.lastObservedAt())
                    && state.consecutiveTrueCount() > 0;
            int count = replayOfConsumedObservation
                    ? state.consecutiveTrueCount()
                    : state.consecutiveTrueCount() + 1;
            EvalStateSnapshot next = new EvalStateSnapshot(
                    count, 0, state.conditionStartedAt() != null ? state.conditionStartedAt() : now, null,
                    TriState.TRUE, observedAt, state.lastCounterValue(), child.measuredValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
            if (count >= required) {
                return new EvaluationDecision(TriState.TRUE, child.semanticState(), null, "HIGH",
                        child.measuredValue(), "Consecutive streak " + count + "/" + required + " met",
                        next, List.of(), false, child.pending());
            }
            return new EvaluationDecision(TriState.FALSE, "UP", null, "MEDIUM",
                    child.measuredValue(), "Consecutive streak accumulating (" + count + "/" + required + ")",
                    next, List.of(), false, true);
        }
        if (child.outcome() == TriState.UNKNOWN) {
            int preservedCount = "SKIP".equals(expr.unknownBehavior()) ? state.consecutiveTrueCount() : 0;
            EvalStateSnapshot next = new EvalStateSnapshot(
                    preservedCount, 0, "SKIP".equals(expr.unknownBehavior()) ? state.conditionStartedAt() : null,
                    now, TriState.UNKNOWN, state.lastObservedAt(), state.lastCounterValue(), state.lastNumericValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
            return new EvaluationDecision(TriState.UNKNOWN, child.semanticState(), null, "LOW",
                    null, "Consecutive UNKNOWN (" + expr.unknownBehavior() + ")", next, List.of(), false);
        }
        EvalStateSnapshot cleared = new EvalStateSnapshot(
                0, state.consecutiveClearCount() + 1, null, null, TriState.FALSE, observedAt,
                state.lastCounterValue(), child.measuredValue(),
                state.flapTransitions(), state.flapWindowStartedAt(), state.flapping());
        return new EvaluationDecision(TriState.FALSE, "UP", null, "HIGH",
                child.measuredValue(), "Consecutive streak reset by healthy sample", cleared, List.of(),
                !child.pending(), child.pending());
    }

    private static EvaluationDecision evalRate(ThresholdExprV1 expr, EvaluationContext ctx) {
        MetricSample sample = ctx.samples() == null ? null : ctx.samples().get(expr.inputRef());
        if (sample == null || sample.quality() == 0 || sample.counterValue() == null) {
            return unknown("Missing Counter64 sample for RATE " + expr.inputRef(), ctx.evalState());
        }
        if (sample.quality() == 2) {
            return new EvaluationDecision(TriState.UNKNOWN, "MONITORING_DEGRADED", null, "LOW",
                    null, "Degraded quality Counter64 sample", ctx.evalState(), List.of(), false);
        }
        if (sample.observedAt() == null) {
            return unknown("Missing observation timestamp for RATE " + expr.inputRef(), ctx.evalState());
        }
        EvalStateSnapshot prev = ctx.evalState();
        BigInteger currVal = new BigInteger(sample.counterValue());
        EvalStateSnapshot withCurrent = prev.withCounterSample(sample.observedAt(), currVal.toString());
        if (prev.lastCounterValue() == null || prev.lastObservedAt() == null) {
            return new EvaluationDecision(TriState.UNKNOWN, "UNKNOWN", null, "LOW",
                    null, "Initial Counter64 baseline sample recorded", withCurrent, List.of(), false);
        }
        long dtSeconds = Duration.between(prev.lastObservedAt(), sample.observedAt()).getSeconds();
        if (dtSeconds < expr.minimumIntervalSeconds()) {
            return new EvaluationDecision(TriState.UNKNOWN, "UNKNOWN", null, "LOW",
                    null, "Counter interval " + dtSeconds + "s below minimum " + expr.minimumIntervalSeconds() + "s",
                    prev, List.of(), false);
        }
        BigInteger prevVal = new BigInteger(prev.lastCounterValue());
        // Exact unsigned 64-bit delta before float rate division.
        BigInteger delta = currVal.compareTo(prevVal) >= 0
                ? currVal.subtract(prevVal)
                : UINT64_MODULUS.subtract(prevVal).add(currVal);
        double rate = delta.doubleValue() / (double) dtSeconds;
        boolean matches = matchesComparison(expr.comparison(), rate);
        return new EvaluationDecision(
                matches ? TriState.TRUE : TriState.FALSE,
                matches ? "DEGRADED" : "UP",
                null,
                "HIGH",
                rate,
                "Counter64 rate=" + rate + " (" + delta + " over " + dtSeconds + "s)",
                withCurrent,
                List.of(),
                !matches
        );
    }

    private static EvaluationDecision evalMissing(ThresholdExprV1 expr, EvaluationContext ctx) {
        MetricSample sample = ctx.samples() == null ? null : ctx.samples().get(expr.inputRef());
        Instant lastSeen = sample != null && sample.observedAt() != null
                ? sample.observedAt()
                : ctx.evalState().lastObservedAt();
        if (lastSeen == null) {
            return new EvaluationDecision(TriState.TRUE, "NO_DATA", null, "MEDIUM", null,
                    "No telemetry observed within freshness deadline " + expr.freshnessDeadlineSeconds() + "s",
                    ctx.evalState(), List.of(), false, true);
                    // WP-F2: absence-derived TRUE is not firm evidence; its negation must not qualify a recovery.
        }
        long ageSeconds = Duration.between(lastSeen, ctx.evaluatedAt()).getSeconds();
        if (ageSeconds < 0) {
            // WP-F2: a future-dated observation is not evidence of presence (zero clock-skew tolerance, POC).
            return unknown("Future-dated observation for " + expr.inputRef(), ctx.evalState());
        }
        if (ageSeconds > expr.freshnessDeadlineSeconds()) {
            return new EvaluationDecision(TriState.TRUE, "STALE", null, "MEDIUM", (double) ageSeconds,
                    "Telemetry age " + ageSeconds + "s exceeds deadline " + expr.freshnessDeadlineSeconds() + "s",
                    ctx.evalState(), List.of(), false, true);
                    // WP-F2: absence-derived TRUE is not firm evidence; its negation must not qualify a recovery.
        }
        // WP-F2 (review 34A): with no current sample, a saved observation time alone is not evidence of
        // presence (it may be older than the policy's max staleness): UNKNOWN, never a qualified clear.
        if (sample == null) {
            return unknown("No current sample for " + expr.inputRef() + "; saved observation is not current evidence",
                    ctx.evalState());
        }
        // WP-F2 (review 30A): a quality-UNKNOWN (including staleness-downgraded) sample is unusable evidence:
        // UNKNOWN, never a qualified clear (composite/temporal wrappers rebuild qualification from FALSE).
        if (sample != null && sample.quality() == 0) {
            return unknown("Unusable (quality UNKNOWN) observation for " + expr.inputRef(), ctx.evalState());
        }
        // WP-F1 (Codex F1-01): a degraded (quality 2) observation is not firm evidence of presence either. Static,
        // rate and baseline already refuse it; without this guard N distinct degraded observations counted as
        // N qualified clears and resolved an open MISSING alert. UNKNOWN: it neither fires, resolves, counts toward a
        // recovery streak, nor advances the watermark (the state is returned unchanged).
        if (sample.quality() == 2) {
            return unknown("Degraded (quality 2) observation for " + expr.inputRef() + "; not a qualified clear",
                    ctx.evalState());
        }
        return new EvaluationDecision(TriState.FALSE, "UP", null, "HIGH", (double) ageSeconds,
                "Telemetry present within deadline (" + ageSeconds + "s)", ctx.evalState().withLastObserved(lastSeen),
                List.of(), true);
    }

    private static EvaluationDecision evalBaseline(ThresholdExprV1 expr, EvaluationContext ctx) {
        MetricSample sample = ctx.samples() == null ? null : ctx.samples().get(expr.inputRef());
        List<Double> history = ctx.baselineHistories() == null ? List.of() : ctx.baselineHistories().getOrDefault(expr.inputRef(), List.of());
        if (sample == null) {
            return unknown("Missing baseline sample for " + expr.inputRef(), ctx.evalState());
        }
        if (sample.quality() == 0) {
            return unknown("UNKNOWN quality baseline sample for " + expr.inputRef(), ctx.evalState());
        }
        if (sample.quality() == 2) {
            return new EvaluationDecision(TriState.UNKNOWN, "MONITORING_DEGRADED", null, "LOW", null,
                    "Degraded telemetry quality (2) for " + expr.inputRef(), ctx.evalState(), List.of(), false);
        }
        if (sample.numericValue() == null || history.size() < expr.minimumQualifiedSamples()) {
            return unknown("Insufficient qualified baseline samples (" + history.size() + ")", ctx.evalState());
        }
        if (sample.observedAt() == null) {
            return unknown("Missing observation timestamp for " + expr.inputRef(), ctx.evalState());
        }
        if (ctx.evalState().lastObservedAt() != null
                && sample.observedAt().isBefore(ctx.evalState().lastObservedAt())) {
            return unknown("Out-of-order observation for " + expr.inputRef(), ctx.evalState());
        }
        double current = sample.numericValue();
        double baseline = computeBaselineCenter(history, expr.aggregation());
        double deviation = Math.abs(current - baseline);
        double pct = baseline == 0.0 ? 0.0 : (deviation / Math.abs(baseline)) * 100.0;
        double metricDelta = "RELATIVE_PERCENT".equals(expr.deviationMode()) ? pct : deviation;
        boolean breach = switch (expr.deviationComparison() == null ? "ABOVE" : expr.deviationComparison()) {
            case "ABOVE" -> current > baseline && metricDelta > expr.deviationThreshold();
            case "BELOW" -> current < baseline && metricDelta > expr.deviationThreshold();
            default -> metricDelta > expr.deviationThreshold();
        };
        return new EvaluationDecision(
                breach ? TriState.TRUE : TriState.FALSE,
                breach ? "DEGRADED" : "UP",
                null,
                "MEDIUM",
                current,
                "Baseline(" + expr.aggregation() + ")=" + baseline + " vs current=" + current,
                withObservedValue(ctx.evalState(), sample.observedAt(), current),
                List.of(),
                !breach
        );
    }

    private static EvaluationDecision evalComposite(ThresholdExprV1 expr, EvaluationContext ctx) {
        List<EvaluationDecision> childResults = new ArrayList<>();
        EvalStateSnapshot state = ctx.evalState();
        // Preserve max authentic child observation time so a trailing UNKNOWN/missing child
        // cannot clobber a decisive sibling's lastObservedAt (PG-RC-01 composite provenance).
        Instant bestObservedAt = ctx.evalState().lastObservedAt();
        for (ThresholdExprV1 child : expr.children()) {
            EvaluationDecision res = evaluateNode(child, ctx);
            childResults.add(res);
            Instant childObs = res.nextState().lastObservedAt();
            if (childObs != null && (bestObservedAt == null || childObs.isAfter(bestObservedAt))) {
                bestObservedAt = childObs;
            }
            state = res.nextState();
        }
        if (bestObservedAt != null
                && (state.lastObservedAt() == null || bestObservedAt.isAfter(state.lastObservedAt()))) {
            state = state.withLastObserved(bestObservedAt);
        }
        TriState combined = switch (expr.operator()) {
            case "NOT" -> switch (childResults.get(0).outcome()) {
                case TRUE -> TriState.FALSE;
                case FALSE -> TriState.TRUE;
                case UNKNOWN -> TriState.UNKNOWN;
            };
            case "AND" -> kleeneAnd(childResults);
            case "OR" -> kleeneOr(childResults);
            default -> TriState.UNKNOWN;
        };
        boolean pendingResult = compositePending(expr.operator(), combined, childResults);
        return new EvaluationDecision(
                combined,
                combined == TriState.TRUE ? "DEGRADED" : (combined == TriState.FALSE ? "UP" : "UNKNOWN"),
                null,
                combined == TriState.UNKNOWN ? "LOW" : "HIGH",
                null,
                "Composite " + expr.operator() + " evaluated to " + combined,
                state,
                List.of(),
                combined == TriState.FALSE && !pendingResult,
                pendingResult
        );
    }

    /**
     * POC WP-A2N: a composite result is "pending" when it depends on a temporal breach that is still
     * accumulating, so it is not a qualified clear (REQ-ALT-010). A firm child that alone decides the
     * result (a firm FALSE under AND, a firm TRUE under OR) keeps the result firm.
     */
    private static boolean compositePending(String operator, TriState combined, List<EvaluationDecision> children) {
        if (combined == TriState.UNKNOWN) {
            return false;
        }
        return switch (operator) {
            case "NOT" -> children.get(0).pending();
            case "AND" -> combined == TriState.FALSE
                    ? children.stream().noneMatch(d -> d.outcome() == TriState.FALSE && !d.pending())
                    : children.stream().anyMatch(EvaluationDecision::pending);
            case "OR" -> combined == TriState.TRUE
                    ? children.stream().noneMatch(d -> d.outcome() == TriState.TRUE && !d.pending())
                    : children.stream().anyMatch(EvaluationDecision::pending);
            default -> false;
        };
    }

    private static EvaluationDecision evalDependency(ThresholdExprV1 expr, EvaluationContext ctx) {
        EvaluationDecision child = evaluateNode(expr.child(), ctx);
        if (!ctx.dependencyEvidenceQualified()) {
            return child; // Unqualified dependency must never activate SUPPRESS/DEFER
        }
        if (!ctx.dependencyConditionActive()) {
            return child;
        }
        List<String> flags = new ArrayList<>(child.overlayFlags());
        if ("SUPPRESS".equals(expr.dependencyAction())) {
            flags.add("SUPPRESSED_DEPENDENCY");
        } else if ("DEFER".equals(expr.dependencyAction())) {
            flags.add("DEFERRED_DEPENDENCY");
        } else {
            flags.add("DEPENDENCY_ANNOTATED");
        }
        return new EvaluationDecision(
                child.outcome(),
                child.semanticState(),
                child.severity(),
                child.confidence(),
                child.measuredValue(),
                child.reason() + " [dependency=" + expr.dependencyAction() + "]",
                child.nextState(),
                List.copyOf(flags),
                child.recoveryQualified(),
                child.pending()
        );
    }

    private static EvaluationDecision evalBusinessTime(ThresholdExprV1 expr, EvaluationContext ctx) {
        String tz = expr.timezone() == null || expr.timezone().isBlank() ? "UTC" : expr.timezone();
        try {
            ZoneId zone = ZoneId.of(tz);
            ZonedDateTime local = ZonedDateTime.ofInstant(ctx.evaluatedAt(), zone);
            LocalDateTime ldt = local.toLocalDateTime();
            int hour = ldt.getHour();
            boolean inBusinessWindow = hour >= 8 && hour < 18;
            boolean applicable = "OUTSIDE_WINDOW".equals(expr.applicability()) ? !inBusinessWindow : inBusinessWindow;
            if (!applicable) {
                // POC WP-F1-BT (LEAD-AUTHORED, NOT_CERTIFIED; Codex D-F1-05; Platform_22 s6.1.10): outside its window the
                // wrapped condition is eligible neither to fire nor to clear, so this node supplies NO evidence either
                // way. It used to return a firm, recovery-qualified FALSE, which was read as a clear (at the root it is
                // remapped to UP; under AND/OR/DURATION/CONSECUTIVE it is a FALSE sibling) and, under NOT, as a TRUE. A
                // hold is UNKNOWN: it never fires, never resolves, never counts toward a recovery streak and leaves the
                // evaluation state unchanged. That state's lastObservedAt is an EARLIER watermark, not evidence of this
                // cycle, so the node must never be the source of a recovery proof time: the F1 gate takes proof only
                // from a node that has the wanted outcome (AlertGenerationService.proofObservedAt, F1-06; an earlier
                // version of this comment wrongly said a hold lends none, and the gate did take one). A genuinely
                // qualified sibling still decides wherever Kleene logic allows it (AND with a FALSE, OR with a TRUE).
                // At a root, UNKNOWN leaves an open alert untouched (HOLD_STATE: prior alert state is preserved).
                //
                // POC WP-F1-09 (LEAD-AUTHORED, NOT_CERTIFIED; Platform_22 s6.1.3 and s6.1.10): the one exception to
                // "leaves the evaluation state unchanged" is a DURATION clock that is running underneath this node.
                // A hold never evaluates the wrapped child, so a DURATION below it keeps conditionStartedAt with no
                // UNKNOWN marker, and the first applicable sample after the window reopens would measure
                // now - conditionStartedAt, counting the whole closed interval as continuous qualified TRUE time (found
                // by ChatGPT in PR #440, source-traced by the Lead). The closed window interrupts the continuous
                // interval, so the clock restarts: conditionStartedAt and the TRUE count are cleared and every other
                // field (clear streak, F1 marker and replay floor, lastEvalResult, watermark, counters, flap state) is
                // carried unchanged. Fails closed (a later fire, never an earlier one). CONSECUTIVE counts evaluations,
                // not wall time, and is NOT changed here (open question D-F1-07 for the auditors).
                EvalStateSnapshot held = ctx.evalState();
                if (held.conditionStartedAt() != null && containsKind(expr.child(), "DURATION")) {
                    held = new EvalStateSnapshot(0, held.consecutiveClearCount(), null, held.lastUnknownAt(),
                            held.lastEvalResult(), held.lastObservedAt(), held.lastCounterValue(),
                            held.lastNumericValue(), held.flapTransitions(), held.flapWindowStartedAt(),
                            held.flapping());
                }
                return new EvaluationDecision(TriState.UNKNOWN, "EXPECTED_STATE", null, "LOW",
                        null, "Outside configured business-time applicability window (" + zone + "); held, no evidence",
                        held, List.of("BUSINESS_TIME_HOLD"), false);
            }
            return evaluateNode(expr.child(), ctx);
        } catch (Exception ex) {
            return unknown("Invalid timezone/calendar " + tz, ctx.evalState());
        }
    }

    /** True when {@code node} or any descendant (via child or children) has the given kind. */
    private static boolean containsKind(ThresholdExprV1 node, String kind) {
        if (node == null) {
            return false;
        }
        if (kind.equals(node.kind())) {
            return true;
        }
        if (node.children() != null) {
            for (ThresholdExprV1 c : node.children()) {
                if (containsKind(c, kind)) {
                    return true;
                }
            }
        }
        return containsKind(node.child(), kind);
    }

    private static TriState kleeneAnd(List<EvaluationDecision> children) {
        boolean hasUnknown = false;
        for (EvaluationDecision d : children) {
            if (d.outcome() == TriState.FALSE) {
                return TriState.FALSE;
            }
            if (d.outcome() == TriState.UNKNOWN) {
                hasUnknown = true;
            }
        }
        return hasUnknown ? TriState.UNKNOWN : TriState.TRUE;
    }

    private static TriState kleeneOr(List<EvaluationDecision> children) {
        boolean hasUnknown = false;
        for (EvaluationDecision d : children) {
            if (d.outcome() == TriState.TRUE) {
                return TriState.TRUE;
            }
            if (d.outcome() == TriState.UNKNOWN) {
                hasUnknown = true;
            }
        }
        return hasUnknown ? TriState.UNKNOWN : TriState.FALSE;
    }

    static boolean matchesComparison(ComparisonV1 cmp, double value) {
        if (cmp == null || cmp.threshold() == null) {
            return false;
        }
        double low = cmp.threshold();
        return switch (cmp.operator()) {
            case "GT" -> value > low;
            case "GE" -> value >= low;
            case "LT" -> value < low;
            case "LE" -> value <= low;
            case "EQ" -> Double.compare(value, low) == 0;
            case "NE" -> Double.compare(value, low) != 0;
            case "INSIDE" -> {
                double high = cmp.thresholdHigh();
                boolean lowerOk = Boolean.TRUE.equals(cmp.lowerInclusive()) ? value >= low : value > low;
                boolean upperOk = Boolean.TRUE.equals(cmp.upperInclusive()) ? value <= high : value < high;
                yield lowerOk && upperOk;
            }
            case "OUTSIDE" -> {
                double high = cmp.thresholdHigh();
                boolean belowLow = Boolean.TRUE.equals(cmp.lowerInclusive()) ? value < low : value <= low;
                boolean aboveHigh = Boolean.TRUE.equals(cmp.upperInclusive()) ? value > high : value >= high;
                yield belowLow || aboveHigh;
            }
            default -> false;
        };
    }

    private static double computeBaselineCenter(List<Double> history, String agg) {
        List<Double> sorted = new ArrayList<>(history);
        Collections.sort(sorted);
        return switch (agg == null ? "MEAN" : agg) {
            case "MIN" -> sorted.get(0);
            case "MAX" -> sorted.get(sorted.size() - 1);
            case "MEDIAN", "P50" -> sorted.get(sorted.size() / 2);
            case "P95" -> sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1));
            case "P99" -> sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.99) - 1));
            default -> sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        };
    }

    private static EvalStateSnapshot updateFlapState(EvalStateSnapshot prev, TriState current, Instant now) {
        if (current == TriState.UNKNOWN) {
            return prev;
        }
        if (prev.lastEvalResult() == TriState.UNKNOWN || prev.lastEvalResult() == current) {
            return new EvalStateSnapshot(
                    prev.consecutiveTrueCount(),
                    prev.consecutiveClearCount(),
                    prev.conditionStartedAt(),
                    prev.lastUnknownAt(),
                    current,
                    prev.lastObservedAt(),
                    prev.lastCounterValue(),
                    prev.lastNumericValue(),
                    prev.flapTransitions(),
                    prev.flapWindowStartedAt(),
                    prev.flapping()
            );
        }
        Instant windowStart = prev.flapWindowStartedAt() == null
                || Duration.between(prev.flapWindowStartedAt(), now).getSeconds() > FLAP_WINDOW_SECONDS
                ? now
                : prev.flapWindowStartedAt();
        int transitions = prev.flapWindowStartedAt() != null && windowStart.equals(prev.flapWindowStartedAt())
                ? prev.flapTransitions() + 1
                : 1;
        boolean flapping = transitions >= FLAP_TRANSITION_THRESHOLD;
        return new EvalStateSnapshot(
                prev.consecutiveTrueCount(),
                prev.consecutiveClearCount(),
                prev.conditionStartedAt(),
                prev.lastUnknownAt(),
                current,
                prev.lastObservedAt(),
                prev.lastCounterValue(),
                prev.lastNumericValue(),
                transitions,
                windowStart,
                flapping
        );
    }

    private static String semanticFromEvidenceClass(String evidenceClass, String severity) {
        if (evidenceClass == null) {
            return "DEGRADED";
        }
        String upper = evidenceClass.toUpperCase(Locale.ROOT);
        if (upper.contains("DEVICE_DOWN") && "CRITICAL".equalsIgnoreCase(severity)) {
            return "DEGRADED"; // DOWN requires qualified corroborated evidence, which is not available here.
        }
        if (upper.contains("REDUNDANCY")) {
            return "REDUNDANCY_LOST";
        }
        if (upper.contains("SLA")) {
            return "SLA_DEGRADED";
        }
        if (upper.contains("MISSING") || upper.contains("STALE")) {
            return "STALE";
        }
        return "DEGRADED";
    }

    private static EvaluationDecision unknown(String reason, EvalStateSnapshot state) {
        return new EvaluationDecision(TriState.UNKNOWN, "UNKNOWN", null, "LOW", null, reason, state, List.of(), false);
    }
}
