package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OnboardingPolicyTest {
    @Test void reasonIsMandatory() {
        assertThrows(DomainException.class, () -> OnboardingPolicy.transition("PENDING_APPROVAL", "NONE", "APPROVE", " "));
    }
    @Test void approvalNeverActivatesBeforePreflight() {
        assertEquals("PROVISIONING", OnboardingPolicy.transition("PENDING_APPROVAL", "NONE", "APPROVE", "Reviewed evidence"));
    }
    @Test void identityConflictBlocksApproval() {
        assertThrows(DomainException.class, () -> OnboardingPolicy.transition("PENDING_APPROVAL", "REVIEW_REQUIRED", "APPROVE", "Reviewed"));
    }
    @Test void excludedCandidateCannotBeApprovedOrUnmanaged() {
        for (String decision : new String[]{"APPROVE", "UNMANAGED", "REJECT", "EXCLUDE"})
            assertThrows(DomainException.class, () -> OnboardingPolicy.transition("EXCLUDED", "NONE", decision, "Reviewed"));
    }
    @Test void onlyExplicitReopenRemovesExclusion() {
        assertEquals("PENDING_APPROVAL", OnboardingPolicy.transition("EXCLUDED", "NONE", "REOPEN", "Authorized exclusion reversal"));
    }
    @Test void rejectsUnknownDecisionAndActiveRedisposition() {
        assertThrows(DomainException.class, () -> OnboardingPolicy.transition("PENDING_APPROVAL", "NONE", "ACTIVATE", "Reviewed"));
        assertThrows(DomainException.class, () -> OnboardingPolicy.transition("ACTIVE", "NONE", "REJECT", "Reviewed"));
    }
}
