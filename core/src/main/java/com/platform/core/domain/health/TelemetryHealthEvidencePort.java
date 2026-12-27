package com.platform.core.domain.health;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read port for health-qualification telemetry snapshots from ClickHouse canonical views.
 */
public interface TelemetryHealthEvidencePort {

    TelemetryEvidenceBatch readLatestForEntities(
            UUID tenantId,
            List<UUID> entityIds,
            Instant fromInclusive,
            Instant toExclusive
    );
}
