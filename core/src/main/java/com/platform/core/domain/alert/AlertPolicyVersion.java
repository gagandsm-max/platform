package com.platform.core.domain.alert;

import java.time.Instant;
import java.util.UUID;

public record AlertPolicyVersion(
        UUID policyId,
        UUID tenantId,
        int versionNo,
        AlertPolicyDefinitionV1 definition,
        String evidenceContractRef,
        byte[] contentHash,
        String stateAtCreation,
        String backtestRef,
        String shadowRef,
        Instant activatedAt,
        String activatedBy,
        Instant createdAt
) {
}
