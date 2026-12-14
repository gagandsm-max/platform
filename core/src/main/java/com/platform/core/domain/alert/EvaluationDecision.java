package com.platform.core.domain.alert;

import java.util.List;
import java.util.Map;

/**
 * Output of threshold or policy evaluation preserving impact (severity) vs trust (confidence).
 */
public record EvaluationDecision(
        TriState outcome,
        String semanticState,
        String severity,
        String confidence,
        Double measuredValue,
        String reason,
        EvalStateSnapshot nextState,
        List<String> overlayFlags,
        boolean recoveryQualified,
        Map<String, Object> qualificationDetail
) {
    public EvaluationDecision(
            TriState outcome,
            String semanticState,
            String severity,
            String confidence,
            Double measuredValue,
            String reason,
            EvalStateSnapshot nextState,
            List<String> overlayFlags,
            boolean recoveryQualified
    ) {
        this(outcome, semanticState, severity, confidence, measuredValue, reason,
                nextState, overlayFlags, recoveryQualified, Map.of());
    }

    public EvaluationDecision {
        qualificationDetail = qualificationDetail == null ? Map.of() : Map.copyOf(qualificationDetail);
    }
}
