package com.platform.core.domain.onboarding;

import java.time.Instant;
import java.util.UUID;

public record OnboardingCandidate(UUID candidateId, UUID tenantId, String sourceType, String sourceRef,
        String dedupeKey, UUID discoveryCandidateId, String targetAddress, UUID entityId,
        String lifecycleState, String identityConflictState, String discoveredName,
        String proposedDisplayName, UUID proposedSiteId, long revision, Instant firstSeenAt, Instant lastSeenAt) {}
