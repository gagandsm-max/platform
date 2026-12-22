package com.platform.core.api.dto;

import java.util.List;
import java.util.Map;

/**
 * Platform_17 §15.7 OP-DAF-HLT-SUMMARY / OP-DAF-HLT-GRID projections.
 * Counts and states are evidence-derived only — never fabricated UP/DOWN.
 */
public final class HealthQueryDtos {

    private HealthQueryDtos() {
    }

    public record HealthDataQuality(
            String coverage,
            String reason,
            String evaluatedAt,
            String asOf,
            String freshness
    ) {
    }

    public record HealthSummaryDto(
            String scopeId,
            String semanticState,
            Map<String, Long> countsByState,
            List<Map<String, Object>> topRisks,
            HealthDataQuality dataQuality
    ) {
    }

    public record HealthGridItemDto(
            String id,
            String name,
            String semanticState,
            Integer openAlerts,
            Integer openIncidents,
            String collectorHealth,
            String freshness
    ) {
    }

    public record HealthGridPage(
            List<HealthGridItemDto> items,
            String nextCursor,
            int limit,
            boolean truncated,
            HealthDataQuality dataQuality
    ) {
    }
}
