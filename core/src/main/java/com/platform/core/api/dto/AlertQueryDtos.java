package com.platform.core.api.dto;

import java.util.List;

/**
 * Platform_17 §15.4 OP-ALERT-LIST/GET projections ({@code AlertCurrent}).
 * {@code storeAvailable=false} means source unavailable — never treat as authoritative empty.
 * Source alerts remain distinct from correlated incidents ({@code incidentId} null until BUILD-084).
 */
public final class AlertQueryDtos {

    private AlertQueryDtos() {
    }

    public record AlertDataQuality(
            String coverage,
            String reason,
            String evaluatedAt,
            String freshness,
            boolean correlationAvailable,
            boolean sourceEventStoreAvailable,
            boolean storeAvailable
    ) {
    }

    /**
     * API projection of {@code alert_current}. Field names follow Platform_17 camelCase JSON.
     */
    public record AlertCurrentDto(
            String alertId,
            String alertKey,
            String entityId,
            String policyId,
            Integer policyVersionNo,
            String semanticState,
            String severity,
            String confidence,
            String lifecycleState,
            String assigneeRef,
            List<String> overlayFlags,
            Integer occurrenceCount,
            String firstFiredAt,
            String lastEvaluatedAt,
            String evidenceRef,
            String incidentId,
            /** Stable identity class: always ALERT_CURRENT for this projection. */
            String sourceKind,
            long version
    ) {
    }

    public record AlertListPage(
            List<AlertCurrentDto> items,
            String nextCursor,
            int limit,
            boolean truncated,
            AlertDataQuality dataQuality,
            /** Membership-sensitive opaque revision for list ETag (count+maxVersion+maxUpdatedAt). */
            String collectionRevision
    ) {
    }
}
