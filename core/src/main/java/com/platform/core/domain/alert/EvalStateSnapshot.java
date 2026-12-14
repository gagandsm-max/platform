package com.platform.core.domain.alert;

import java.time.Instant;

/**
 * Immutable snapshot of per-(tenant, policy, entity) temporal evaluation state.
 *
 * <p>{@code lastEvaluatedAt} (POC WP-F1-12 redesign, 14 Dec 2026; LEAD-AUTHORED, NOT_CERTIFIED) is the time of the
 * evaluation that produced the state. It is not stored in its own column: the service stamps it just before the save
 * and the repository reads it back from {@code alert_policy_eval_state.updated_at}, which that same save writes (no
 * schema change). It is {@code null} for an initial, hand-built or legacy state, which means "unknown" and is never
 * treated as a gap. Evaluators construct their next state without it; the service stamps it.
 */
public record EvalStateSnapshot(
        int consecutiveTrueCount,
        int consecutiveClearCount,
        Instant conditionStartedAt,
        Instant lastUnknownAt,
        TriState lastEvalResult,
        Instant lastObservedAt,
        String lastCounterValue,
        Double lastNumericValue,
        int flapTransitions,
        Instant flapWindowStartedAt,
        boolean flapping,
        Instant lastEvaluatedAt
) {
    /** Source-compatible constructor for every state built without an evaluation time ({@code lastEvaluatedAt} null). */
    public EvalStateSnapshot(
            int consecutiveTrueCount,
            int consecutiveClearCount,
            Instant conditionStartedAt,
            Instant lastUnknownAt,
            TriState lastEvalResult,
            Instant lastObservedAt,
            String lastCounterValue,
            Double lastNumericValue,
            int flapTransitions,
            Instant flapWindowStartedAt,
            boolean flapping
    ) {
        this(consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt, lastEvalResult,
                lastObservedAt, lastCounterValue, lastNumericValue, flapTransitions, flapWindowStartedAt, flapping,
                null);
    }

    public static EvalStateSnapshot initial() {
        return new EvalStateSnapshot(0, 0, null, null, TriState.UNKNOWN, null, null, null, 0, null, false);
    }

    public EvalStateSnapshot withCounterSample(Instant observedAt, String counterValue) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, observedAt, counterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, lastEvaluatedAt
        );
    }

    public EvalStateSnapshot withLastObserved(Instant observedAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, observedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, lastEvaluatedAt
        );
    }

    /** POC WP-F1: copy with lastUnknownAt replaced (the replay floor carried across a streak reset). */
    public EvalStateSnapshot withLastUnknown(Instant unknownAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, unknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, lastEvaluatedAt
        );
    }

    /** POC WP-F1: copy with the recovery-stability streak replaced; every other field is preserved. */
    public EvalStateSnapshot withConsecutiveClearCount(int clearCount) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, clearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, lastEvaluatedAt
        );
    }

    /**
     * POC WP-F1: copy with the recovery streak and, when the streak is positive, its proof marker. The marker
     * (observation time of the evidence that proved the last counted clear) reuses {@code lastUnknownAt}, which
     * no evaluator path reads while a clear streak is positive (no schema change; backlog: a dedicated column).
     */
    public EvalStateSnapshot withClearStreak(int clearCount, Instant proofMarker) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, clearCount, conditionStartedAt,
                clearCount > 0 && proofMarker != null ? proofMarker : lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, lastEvaluatedAt
        );
    }

    /** POC WP-F1-12: copy stamped with the time of the evaluation that produced it (see the record comment). */
    public EvalStateSnapshot withLastEvaluatedAt(Instant evaluatedAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, evaluatedAt
        );
    }
}
