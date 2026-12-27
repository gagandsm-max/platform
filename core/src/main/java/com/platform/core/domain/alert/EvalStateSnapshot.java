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
        boolean flapping,
        Instant recoveryLastObservedAt
) {
    /** Compatibility constructor defaulting dedicated recovery watermark to {@code null}. */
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
        this(consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, null);
    }

    public static EvalStateSnapshot initial() {
        return new EvalStateSnapshot(0, 0, null, null, TriState.UNKNOWN, null, null, null, 0, null, false, null);
    }

    public EvalStateSnapshot withCounterSample(Instant observedAt, String counterValue) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, observedAt, counterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, recoveryLastObservedAt
        );
    }

    public EvalStateSnapshot withLastObserved(Instant observedAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, observedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, recoveryLastObservedAt
        );
    }

    public EvalStateSnapshot withConsecutiveTrueCount(int count) {
        return new EvalStateSnapshot(
                count, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, recoveryLastObservedAt
        );
    }

    public EvalStateSnapshot withConsecutiveClearCount(int count) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, count, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, recoveryLastObservedAt
        );
    }

    /** Returns an updated snapshot with the recovery-owned proof consumption timestamp. */
    public EvalStateSnapshot withRecoveryLastObserved(Instant recoveryObservedAt) {
        return new EvalStateSnapshot(
                consecutiveTrueCount, consecutiveClearCount, conditionStartedAt, lastUnknownAt,
                lastEvalResult, lastObservedAt, lastCounterValue, lastNumericValue,
                flapTransitions, flapWindowStartedAt, flapping, recoveryObservedAt
        );
    }
}
