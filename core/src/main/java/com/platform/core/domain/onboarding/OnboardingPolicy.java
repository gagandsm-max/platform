package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import java.util.Set;

/** Review authorization does not imply entitlement, preflight or monitoring activation. */
public final class OnboardingPolicy {
    private OnboardingPolicy() {}
    public static String transition(String state, String conflict, String decision, String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 1000)
            throw new DomainException("VALIDATION_FAILED", "Decision reason must contain 1..1000 characters");
        if ("REOPEN".equals(decision)) {
            if (!Set.of("EXCLUDED", "REJECTED", "UNMANAGED").contains(state))
                throw new DomainException("INVALID_TRANSITION", "Only a closed review can be reopened");
            return "PENDING_APPROVAL";
        }
        if (!"PENDING_APPROVAL".equals(state))
            throw new DomainException("INVALID_TRANSITION", "Candidate is not pending approval");
        if ("APPROVE".equals(decision) && !"NONE".equals(conflict))
            throw new DomainException("IDENTITY_CONFLICT_REVIEW_REQUIRED", "Identity reconciliation is required before approval");
        return switch (decision == null ? "" : decision) {
            case "APPROVE" -> "PROVISIONING";
            case "UNMANAGED" -> "UNMANAGED";
            case "REJECT" -> "REJECTED";
            case "EXCLUDE" -> "EXCLUDED";
            default -> throw new DomainException("VALIDATION_FAILED", "Unsupported onboarding decision");
        };
    }
}
