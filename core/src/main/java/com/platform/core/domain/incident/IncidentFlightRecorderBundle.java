package com.platform.core.domain.incident;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.health.CollectorHealthAssessment;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bounded, provenance-tagged Incident Flight Recorder bundle per Platform_19 §3.6 & §6.2.
 * Missing optional telemetry/change/packet feeds degrade {@link #state()} to {@code PARTIAL}
 * with explicit {@link #missingSources()} rather than fabricating completeness.
 */
public record IncidentFlightRecorderBundle(
        UUID evidenceWindowId,
        UUID tenantId,
        UUID incidentId,
        String triggerType,
        String requestedBy,
        Instant windowStart,
        Instant windowEnd,
        String state,
        int completenessScore,
        List<String> missingSources,
        Incident incident,
        List<IncidentEvent> incidentEvents,
        List<AlertCurrent> linkedAlerts,
        List<AlertLifecycleEvent> alertLifecycleEvents,
        List<EntityDependencyEdge> freshTopologyEdges,
        List<EntityDependencyEdge> staleOrInactiveTopologyEdges,
        Map<UUID, CollectorHealthAssessment> collectorHealthByEntity,
        List<Map<String, Object>> impactedServices,
        RcaRevision latestRcaRevision,
        List<RcaFeedback> rcaFeedback,
        List<ExternalChangeFact> changeFacts,
        List<TimelineEntry> timeline,
        Instant capturedAt
) {
    /**
     * Normalized chronological flight-recorder timeline entry carrying source provenance and quality.
     */
    public record TimelineEntry(
            Instant occurredAt,
            String stream,
            String sourceRef,
            String summary,
            String provenance,
            String quality
    ) {
    }
}
