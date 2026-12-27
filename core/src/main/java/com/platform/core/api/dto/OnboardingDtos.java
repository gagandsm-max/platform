package com.platform.core.api.dto;

import java.time.Instant;
import java.util.UUID;

public final class OnboardingDtos {
    private OnboardingDtos() {}
    public record DecideRequest(String decision, long expectedRevision, String reason, String displayName) {}
    public record CandidateResponse(UUID candidateId, UUID tenantId, String sourceType, String sourceRef,
            UUID entityId, String lifecycleState, String identityConflictState, String discoveredName,
            String proposedDisplayName, UUID proposedSiteId, long revision, Instant firstSeenAt, Instant lastSeenAt,UUID discoveryCandidateId,String targetAddress,String dedupeKey) {
        public CandidateResponse(UUID candidateId,UUID tenantId,String sourceType,String sourceRef,UUID entityId,String lifecycleState,String identityConflictState,String discoveredName,String proposedDisplayName,UUID proposedSiteId,long revision,Instant firstSeenAt,Instant lastSeenAt){this(candidateId,tenantId,sourceType,sourceRef,entityId,lifecycleState,identityConflictState,discoveredName,proposedDisplayName,proposedSiteId,revision,firstSeenAt,lastSeenAt,null,null,null);}
    }
    public record DecisionResult(UUID decisionId, UUID candidateId, String decision, long afterRevision,
            String lifecycleState, UUID entityId, String provisioningStatus) {}
}
