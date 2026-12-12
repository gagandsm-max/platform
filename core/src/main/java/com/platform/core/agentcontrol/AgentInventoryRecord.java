package com.platform.core.agentcontrol;

import java.time.Instant;
import java.util.UUID;

/** Persisted control inventory only. ACTIVE control identity is not monitoring or host health. */
public record AgentInventoryRecord(
        String agentId,
        UUID tenantId,
        UUID siteId,
        String controlStatus,
        UUID entityId,
        String bindingState,
        String systemName,
        Instant firstEnrolledAt,
        Instant lastHeartbeatAt,
        String sensorId,
        Long assignmentGeneration,
        String assignmentStatus
) {
}
