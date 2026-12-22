package com.platform.core.domain.alert;

import java.time.Instant;

/**
 * Immutable snapshot of per-(tenant, policy, entity) temporal evaluation state.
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
        boolean flapping
) {
    public static EvalStateSnapshot initial() {
        return new EvalStateSnapshot(0, 0, null, null, TriState.UNKNOWN, null, null, null, 0, null, false);
    }

    public EvalStateSnapshot withCounterSample(Instant observedAt, String counterValue) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, observedAt, counterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping
        );
    }

    public EvalStateSnapshot withLastObserved(Instant observedAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, observedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping
        );
    }

    /** POC WP-F1: copy with lastUnknownAt replaced (the replay floor carried across a streak reset). */
    public EvalStateSnapshot withLastUnknown(Instant unknownAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, unknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping
        );
    }

    /** POC WP-F1: copy with the recovery-stability streak replaced; every other field is preserved. */
    public EvalStateSnapshot withConsecutiveClearCount(int clearCount) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, clearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping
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
                flapTransitions, flapWindowStartedAt, flapping
        );
    }
}
