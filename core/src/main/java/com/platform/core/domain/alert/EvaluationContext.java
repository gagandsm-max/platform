package com.platform.core.domain.alert;

import com.platform.core.domain.health.CollectorHealthAssessment;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic inputs to single-entity policy evaluation.
 */
public record EvaluationContext(
        UUID tenantId,
        UUID entityId,
        Instant evaluatedAt,
        Map<String, MetricSample> samples,
        CollectorHealthAssessment collectorHealth,
        AlertCurrent priorAlertState,
        EvalStateSnapshot evalState,
        Map<String, List<Double>> baselineHistories,
        boolean dependencyConditionActive,
        boolean dependencyEvidenceQualified,
        boolean maintenanceExpectedState,
        boolean maintenanceSuppressAlerting,
        long maxEvidenceAgeSeconds,
        boolean referenceTargetHealthy,
        String referenceConfidence,
        boolean sharedFailureDomainSuspect
) {
    public static final long DEFAULT_MAX_EVIDENCE_AGE_SECONDS = 90L;

    public EvaluationContext(
            UUID tenantId,
            UUID entityId,
            Instant evaluatedAt,
            Map<String, MetricSample> samples,
            CollectorHealthAssessment collectorHealth,
            AlertCurrent priorAlertState,
            EvalStateSnapshot evalState
    ) {
        this(tenantId, entityId, evaluatedAt, samples, collectorHealth, priorAlertState,
                evalState, Map.of(), false, false, false, false,
                DEFAULT_MAX_EVIDENCE_AGE_SECONDS, true, "HIGH", false);
    }

    public EvaluationContext(
            UUID tenantId,
            UUID entityId,
            Instant evaluatedAt,
            Map<String, MetricSample> samples,
            CollectorHealthAssessment collectorHealth,
            AlertCurrent priorAlertState,
            EvalStateSnapshot evalState,
            Map<String, List<Double>> baselineHistories,
            boolean dependencyConditionActive,
            boolean dependencyEvidenceQualified,
            boolean maintenanceExpectedState,
            boolean maintenanceSuppressAlerting
    ) {
        this(tenantId, entityId, evaluatedAt, samples, collectorHealth, priorAlertState,
                evalState, baselineHistories, dependencyConditionActive, dependencyEvidenceQualified,
                maintenanceExpectedState, maintenanceSuppressAlerting,
                DEFAULT_MAX_EVIDENCE_AGE_SECONDS, true, "HIGH", false);
    }

    public EvaluationContext withEvalState(EvalStateSnapshot nextEvalState) {
        return new EvaluationContext(tenantId, entityId, evaluatedAt, samples, collectorHealth,
                priorAlertState, nextEvalState, baselineHistories, dependencyConditionActive,
                dependencyEvidenceQualified, maintenanceExpectedState, maintenanceSuppressAlerting,
                maxEvidenceAgeSeconds, referenceTargetHealthy, referenceConfidence, sharedFailureDomainSuspect);
    }
}
