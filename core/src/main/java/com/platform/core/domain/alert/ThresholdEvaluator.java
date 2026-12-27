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
        return evaluatePolicy(root, null, severityMapping, evidenceClass, ctx);
    }

    public static EvaluationDecision evaluatePolicy(
            ThresholdExprV1 root,
            ThresholdExprV1 recoveryCondition,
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
            EvalStateSnapshot collectorState = ctx.evalState();
            if (recoveryCondition != null
                    && collectorState.consecutiveClearCount() > 0
                    && (collectorState.recoveryLastObservedAt() == null
                    || !isSupportedRecoveryCondition(recoveryCondition)
                    || ("CONSECUTIVE".equals(recoveryCondition.kind())
                    && "RESET".equals(recoveryCondition.unknownBehavior())))) {
                collectorState = collectorState.withConsecutiveClearCount(0);
            }
            return new EvaluationDecision(
                    TriState.UNKNOWN,
                    "MONITORING_DEGRADED",
                    "WARNING",
                    "LOW",
                    null,
                    "Collector health is " + collector.status() + " (" + collector.reason() + "); blocking target assertion",
                    collectorState,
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

        // 4b. Evaluate explicit recovery_condition (e.g. P-05 consecutive good cycles) without borrowing fire state.
        boolean recoveryQualified = raw.outcome() == TriState.FALSE;
        if (recoveryCondition != null) {
            if (!isSupportedRecoveryCondition(recoveryCondition)) {
                recoveryQualified = false;
                updated = updated.withConsecutiveClearCount(0);
            } else if (raw.outcome() == TriState.TRUE) {
                recoveryQualified = false;
                updated = updated.withConsecutiveClearCount(0);
            } else {
                ThresholdExprV1 coreExpr = "CONSECUTIVE".equals(recoveryCondition.kind())
                        ? recoveryCondition.child()
                        : recoveryCondition;
                Instant recoveryWatermark = ctx.evalState().recoveryLastObservedAt();
                // Fail closed on upgraded/legacy rows with count > 0 and NULL recovery_last_observed_at (R450-UPGRADE-01).
                int priorClearCount = recoveryWatermark == null ? 0 : ctx.evalState().consecutiveClearCount();
                EvalStateSnapshot recoveryState = new EvalStateSnapshot(
                        priorClearCount,
                        0,
                        null,
                        null,
                        TriState.UNKNOWN,
                        recoveryWatermark,
                        null,
                        null,
                        0,
                        null,
                        false,
                        recoveryWatermark
                );
                EvaluationContext recoveryCtx = ctx.withEvalState(recoveryState);
                EvaluationDecision recCore = evaluateNode(coreExpr, recoveryCtx);
                if (recCore.outcome() == TriState.TRUE) {
                    Instant consumedAt = freshProofTimestamp(coreExpr, TriState.TRUE, recoveryCtx, recoveryWatermark);
                    if (consumedAt != null) {
                        int nextClearCount = priorClearCount + 1;
                        int required = "CONSECUTIVE".equals(recoveryCondition.kind())
                                ? recoveryCondition.requiredTrueCount()
                                : 1;
                        recoveryQualified = nextClearCount >= required;
                        updated = updated
                                .withConsecutiveClearCount(nextClearCount)
                                .withRecoveryLastObserved(consumedAt);
                    } else {
                        recoveryQualified = false;
                        updated = updated.withConsecutiveClearCount(priorClearCount);
                    }
                } else if (recCore.outcome() == TriState.FALSE) {
                    recoveryQualified = false;
                    updated = updated.withConsecutiveClearCount(0);
                } else {
                    recoveryQualified = false;
                    int nextClearCount = "CONSECUTIVE".equals(recoveryCondition.kind())
                            && "SKIP".equals(recoveryCondition.unknownBehavior())
                            ? priorClearCount
                            : 0;
                    updated = updated.withConsecutiveClearCount(nextClearCount);
                }
            }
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
                    raw.measuredValue(), raw.reason(), updated, List.copyOf(flags), recoveryQualified);
        }

        if (raw.outcome() == TriState.TRUE) {
            boolean corroboratedMultiSource = "COMPOSITE".equals(kind)
                    || (evidenceClass != null && evidenceClass.toUpperCase(Locale.ROOT).contains("CORROBORATED"));
            semanticState = semanticFromEvidenceClass(evidenceClass, severityMapping.onTrue(), corroboratedMultiSource);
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
                recoveryQualified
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
                state.flapping(), state.recoveryLastObservedAt());
    }

    private static EvaluationDecision evalDuration(ThresholdExprV1 expr, EvaluationContext ctx) {
        EvaluationDecision childDecision = evaluateNode(expr.child(), ctx);
        EvalStateSnapshot state = ctx.evalState();
        Instant now = ctx.evaluatedAt();
        Instant observedAt = childDecision.nextState().lastObservedAt();
        long requiredSeconds = expr.durationSeconds();

        if (childDecision.outcome() == TriState.TRUE) {
            Instant startedAt = state.conditionStartedAt() != null ? state.conditionStartedAt() : now;
            // Subtract grace only via boundary check: if previously PAUSED within grace, preserve startedAt.
            long elapsed = Duration.between(startedAt, now).getSeconds();
            EvalStateSnapshot next = new EvalStateSnapshot(
                    state.consecutiveTrueCount() + 1, 0, startedAt, null, TriState.TRUE,
                    observedAt, state.lastCounterValue(), childDecision.measuredValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                    state.recoveryLastObservedAt());
            if (elapsed >= requiredSeconds) {
                return new EvaluationDecision(TriState.TRUE, childDecision.semanticState(), null, "HIGH",
                        childDecision.measuredValue(),
                        "Duration breached for " + elapsed + "s >= " + requiredSeconds + "s",
                        next, List.of(), false);
            }
            return new EvaluationDecision(TriState.FALSE, "UP", null, "MEDIUM",
                    childDecision.measuredValue(),
                    "Duration accumulating (" + elapsed + "s/" + requiredSeconds + "s)",
                    next, List.of(), false);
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
                            state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                            state.recoveryLastObservedAt());
                    return new EvaluationDecision(TriState.UNKNOWN, childDecision.semanticState(), null, "LOW",
                            null, "Duration PAUSED during bounded UNKNOWN grace", next, List.of(), false);
                }
            }
            EvalStateSnapshot reset = new EvalStateSnapshot(
                    0, 0, null, now, TriState.UNKNOWN, state.lastObservedAt(),
                    state.lastCounterValue(), state.lastNumericValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                    state.recoveryLastObservedAt());
            return new EvaluationDecision(TriState.UNKNOWN, childDecision.semanticState(), null, "LOW",
                    null, "Duration reset on UNKNOWN/expired grace", reset, List.of(), false);
        }
        EvalStateSnapshot cleared = new EvalStateSnapshot(
                0, state.consecutiveClearCount() + 1, null, null, TriState.FALSE, observedAt,
                state.lastCounterValue(), childDecision.measuredValue(),
                state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                state.recoveryLastObservedAt());
        return new EvaluationDecision(TriState.FALSE, "UP", null, "HIGH",
                childDecision.measuredValue(), "Duration reset by healthy sample", cleared, List.of(), true);
    }

    private static EvaluationDecision evalConsecutive(ThresholdExprV1 expr, EvaluationContext ctx) {
        EvaluationDecision child = evaluateNode(expr.child(), ctx);
        EvalStateSnapshot state = ctx.evalState();
        Instant now = ctx.evaluatedAt();
        Instant observedAt = child.nextState().lastObservedAt();
        int required = expr.requiredTrueCount();

        if (child.outcome() == TriState.TRUE) {
            int count = state.consecutiveTrueCount() + 1;
            EvalStateSnapshot next = new EvalStateSnapshot(
                    count, 0, state.conditionStartedAt() != null ? state.conditionStartedAt() : now, null,
                    TriState.TRUE, observedAt, state.lastCounterValue(), child.measuredValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                    state.recoveryLastObservedAt());
            if (count >= required) {
                return new EvaluationDecision(TriState.TRUE, child.semanticState(), null, "HIGH",
                        child.measuredValue(), "Consecutive streak " + count + "/" + required + " met",
                        next, List.of(), false);
            }
            return new EvaluationDecision(TriState.FALSE, "UP", null, "MEDIUM",
                    child.measuredValue(), "Consecutive streak accumulating (" + count + "/" + required + ")",
                    next, List.of(), false);
        }
        if (child.outcome() == TriState.UNKNOWN) {
            int preservedCount = "SKIP".equals(expr.unknownBehavior()) ? state.consecutiveTrueCount() : 0;
            EvalStateSnapshot next = new EvalStateSnapshot(
                    preservedCount, 0, "SKIP".equals(expr.unknownBehavior()) ? state.conditionStartedAt() : null,
                    now, TriState.UNKNOWN, state.lastObservedAt(), state.lastCounterValue(), state.lastNumericValue(),
                    state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                    state.recoveryLastObservedAt());
            return new EvaluationDecision(TriState.UNKNOWN, child.semanticState(), null, "LOW",
                    null, "Consecutive UNKNOWN (" + expr.unknownBehavior() + ")", next, List.of(), false);
        }
        EvalStateSnapshot cleared = new EvalStateSnapshot(
                0, state.consecutiveClearCount() + 1, null, null, TriState.FALSE, observedAt,
                state.lastCounterValue(), child.measuredValue(),
                state.flapTransitions(), state.flapWindowStartedAt(), state.flapping(),
                state.recoveryLastObservedAt());
        return new EvaluationDecision(TriState.FALSE, "UP", null, "HIGH",
                child.measuredValue(), "Consecutive streak reset by healthy sample", cleared, List.of(), true);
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
                    ctx.evalState(), List.of(), false);
        }
        long ageSeconds = Duration.between(lastSeen, ctx.evaluatedAt()).getSeconds();
        if (ageSeconds > expr.freshnessDeadlineSeconds()) {
            return new EvaluationDecision(TriState.TRUE, "STALE", null, "MEDIUM", (double) ageSeconds,
                    "Telemetry age " + ageSeconds + "s exceeds deadline " + expr.freshnessDeadlineSeconds() + "s",
                    ctx.evalState(), List.of(), false);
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
        return new EvaluationDecision(
                combined,
                combined == TriState.TRUE ? "DEGRADED" : (combined == TriState.FALSE ? "UP" : "UNKNOWN"),
                null,
                combined == TriState.UNKNOWN ? "LOW" : "HIGH",
                null,
                "Composite " + expr.operator() + " evaluated to " + combined,
                state,
                List.of(),
                combined == TriState.FALSE
        );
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
                child.recoveryQualified()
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
                return new EvaluationDecision(TriState.FALSE, "EXPECTED_STATE", null, "HIGH",
                        null, "Outside configured business-time applicability window (" + zone + ")",
                        ctx.evalState(), List.of("BUSINESS_TIME_HOLD"), true);
            }
            return evaluateNode(expr.child(), ctx);
        } catch (Exception ex) {
            return unknown("Invalid timezone/calendar " + tz, ctx.evalState());
        }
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
                    prev.flapping(),
                    prev.recoveryLastObservedAt()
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
                flapping,
                prev.recoveryLastObservedAt()
        );
    }

    private static String semanticFromEvidenceClass(String evidenceClass, String severity, boolean corroboratedMultiSource) {
        if (evidenceClass == null) {
            return "DEGRADED";
        }
        String upper = evidenceClass.toUpperCase(Locale.ROOT);
        if (upper.contains("DEVICE_DOWN") && "CRITICAL".equalsIgnoreCase(severity)) {
            return corroboratedMultiSource ? "DOWN" : "DEGRADED";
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

    /** Shared error descriptor for validator/runtime recovery-condition alignment. */
    public record RecoveryConditionError(String path, String message) {
    }

    /**
     * Single source-of-truth predicate shared by {@link AlertPolicyValidator} and runtime
     * {@link #evaluatePolicy}: admits stateless expressions ({@code STATIC} / {@code COMPOSITE})
     * or a single top-level {@code CONSECUTIVE} wrapping a stateless expression.
     */
    public static boolean isSupportedRecoveryCondition(ThresholdExprV1 expr) {
        return findUnsupportedRecoveryConditionError(expr, "recovery_condition") == null;
    }

    public static RecoveryConditionError findUnsupportedRecoveryConditionError(ThresholdExprV1 expr, String path) {
        if (expr == null || expr.kind() == null) {
            return new RecoveryConditionError(path + ".kind", "recovery_condition kind is required");
        }
        if ("CONSECUTIVE".equals(expr.kind())) {
            return findUnsupportedStatelessRecoveryError(expr.child(), path + ".child");
        }
        return findUnsupportedStatelessRecoveryError(expr, path);
    }

    private static RecoveryConditionError findUnsupportedStatelessRecoveryError(ThresholdExprV1 expr, String path) {
        if (expr == null || expr.kind() == null) {
            return new RecoveryConditionError(path + ".kind", "recovery_condition child kind is required");
        }
        return switch (expr.kind()) {
            case "STATIC" -> null;
            case "COMPOSITE" -> {
                if (expr.children() == null || expr.children().isEmpty()) {
                    yield new RecoveryConditionError(path + ".children",
                            "COMPOSITE recovery_condition requires non-empty children");
                }
                if ("NOT".equals(expr.operator())) {
                    if (expr.children().size() != 1) {
                        yield new RecoveryConditionError(path + ".children",
                                "NOT recovery_condition requires exactly 1 child");
                    }
                    yield findUnsupportedStatelessRecoveryError(expr.children().get(0), path + ".children[0]");
                }
                if (!"AND".equals(expr.operator()) && !"OR".equals(expr.operator())) {
                    yield new RecoveryConditionError(path + ".operator",
                            "Unsupported COMPOSITE operator in recovery_condition: " + expr.operator());
                }
                for (int i = 0; i < expr.children().size(); i++) {
                    RecoveryConditionError err = findUnsupportedStatelessRecoveryError(
                            expr.children().get(i), path + ".children[" + i + "]");
                    if (err != null) {
                        yield err;
                    }
                }
                yield null;
            }
            case "CONSECUTIVE" -> new RecoveryConditionError(path + ".kind",
                    "CONSECUTIVE is only supported at top level in V1 recovery_condition");
            default -> new RecoveryConditionError(path + ".kind",
                    "Unsupported V1 recovery_condition kind " + expr.kind()
                            + " (dedicated recovery temporal state is out of V1 scope)");
        };
    }

    private static Instant freshProofTimestamp(
            ThresholdExprV1 expr,
            TriState expectedOutcome,
            EvaluationContext ctx,
            Instant watermark
    ) {
        if (expr == null || expr.kind() == null) {
            return null;
        }
        return switch (expr.kind()) {
            case "STATIC" -> {
                EvaluationDecision leaf = evalStatic(expr, ctx);
                if (leaf.outcome() != expectedOutcome) {
                    yield null;
                }
                MetricSample sample = ctx.samples() == null ? null : ctx.samples().get(expr.inputRef());
                yield (sample != null
                        && sample.observedAt() != null
                        && (watermark == null || sample.observedAt().isAfter(watermark)))
                        ? sample.observedAt()
                        : null;
            }
            case "COMPOSITE" -> {
                if (expr.children() == null || expr.children().isEmpty()) {
                    yield null;
                }
                String op = expr.operator();
                if ("NOT".equals(op)) {
                    TriState flipped = expectedOutcome == TriState.TRUE ? TriState.FALSE : TriState.TRUE;
                    yield freshProofTimestamp(expr.children().get(0), flipped, ctx, watermark);
                }
                boolean requireAll = ("AND".equals(op) && expectedOutcome == TriState.TRUE)
                        || ("OR".equals(op) && expectedOutcome == TriState.FALSE);
                Instant latest = null;
                for (ThresholdExprV1 child : expr.children()) {
                    Instant childTs = freshProofTimestamp(child, expectedOutcome, ctx, watermark);
                    if (requireAll && childTs == null) {
                        yield null;
                    }
                    if (childTs != null && (latest == null || childTs.isAfter(latest))) {
                        latest = childTs;
                    }
                }
                yield latest;
            }
            default -> null;
        };
    }
}
