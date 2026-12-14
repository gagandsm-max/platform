package com.platform.core.domain.alert;

import java.util.List;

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
        // POC WP-A2N (LEAD-AUTHORED, NOT_CERTIFIED): true when the outcome is a temporal breach
        // still accumulating (or derived from one). Such an outcome is never a qualified recovery.
        boolean pending
) {
    public EvaluationDecision(TriState outcome, String semanticState, String severity, String confidence,
                              Double measuredValue, String reason, EvalStateSnapshot nextState,
                              List<String> overlayFlags, boolean recoveryQualified) {
        this(outcome, semanticState, severity, confidence, measuredValue, reason, nextState,
                overlayFlags, recoveryQualified, false);
    }
}
