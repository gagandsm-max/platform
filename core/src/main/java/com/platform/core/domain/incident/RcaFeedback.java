package com.platform.core.domain.incident;

import java.time.Instant;
import java.util.UUID;

public record RcaFeedback(
        UUID feedbackId,
        UUID tenantId,
        UUID rcaId,
        int revisionNo,
        String verdict,
        String reasonCode,
        String note,
        String actorId,
        Instant createdAt
) {
}
