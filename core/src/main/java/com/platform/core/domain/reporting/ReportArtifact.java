package com.platform.core.domain.reporting;

import java.time.Instant;
import java.util.UUID;

public record ReportArtifact(
        UUID artifactId,
        UUID tenantId,
        UUID runId,
        String format,
        byte[] checksum,
        long sizeBytes,
        String storageRef,
        byte[] payloadBytes,
        String brandingRef,
        String state,
        Instant expiresAt,
        Instant createdAt
) {
}
