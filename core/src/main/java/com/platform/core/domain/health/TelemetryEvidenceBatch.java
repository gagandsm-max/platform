package com.platform.core.domain.health;

import java.util.Map;
import java.util.UUID;

/**
 * Bounded batch read outcome from the telemetry analytical store.
 * {@code storeAvailable=false} keeps source unavailability distinct from empty telemetry.
 */
public record TelemetryEvidenceBatch(
        boolean storeAvailable,
        Map<UUID, EntityTelemetrySnapshot> snapshotsByEntity
) {
    public TelemetryEvidenceBatch {
        snapshotsByEntity = snapshotsByEntity == null ? Map.of() : Map.copyOf(snapshotsByEntity);
    }
}
