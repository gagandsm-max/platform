package com.platform.core.domain.health;

import java.time.Instant;
import java.util.UUID;

/**
 * Non-blocking notification hook invoked after telemetry batches are durably persisted to ClickHouse.
 * Implementations must remain bounded, asynchronous/coalesced, and must never throw back into ingestion.
 */
public interface TelemetryArrivalListener {

    void onTelemetryPersisted(UUID tenantId, Instant observedAt);
}
