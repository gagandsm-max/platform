package com.platform.core.domain.licensing.engineering;

import java.time.Instant;
import java.util.UUID;

/** Receipt returned by {@link EngineeringContextService#revokeContext}. */
public record ContextRevocationReceipt(
        UUID revocationId,
        UUID contextUuid,
        UUID deploymentId,
        UUID tenantId,
        long contextRevision,
        Instant revokedAt,
        boolean idempotentReplay
) {}
