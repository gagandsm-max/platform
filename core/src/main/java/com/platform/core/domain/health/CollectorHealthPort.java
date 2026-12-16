package com.platform.core.domain.health;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Resolves Sensor/Agent collector health before target health evaluation.
 */
public interface CollectorHealthPort {

    Map<UUID, CollectorHealthAssessment> assessEntities(
            UUID tenantId,
            List<UUID> entityIds,
            Instant evaluatedAt
    );
}
