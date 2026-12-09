package com.platform.core.domain.incident;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded Incident Flight Recorder assembler per Platform_19 §3.6, §5 & §17.1.
 * Collects tenant-scoped incident events, alert lifecycle history, temporal topology, collector posture,
 * service impact, latest RCA revision + feedback, and optional external change facts without duplicating
 * canonical storage or exposing credentials.
 */
@Service
public class IncidentFlightRecorderService {

    public static final int MAX_EVIDENCE_ITEMS = 500;
    public static final int MAX_CHANGE_FACTS = 50;
    private static final Duration DEFAULT_PRE_WINDOW = Duration.ofMinutes(15);
    private static final Duration DEFAULT_POST_WINDOW = Duration.ofMinutes(15);

    private final TenantService tenants;
    private final IncidentRepository incidentRepo;
    private final AlertCurrentRepository alertRepo;
    private final AlertLifecycleEventRepository alertEventRepo;
    private final TopologyDependencyRepository topologyRepo;
    private final RcaRepository rcaRepo;
    private final CollectorHealthPort collectorPort;
    private final ServiceImpactService serviceImpactService;
    private final ChangeIntelligencePort changePort;
    private final Clock clock;

    @Autowired
    public IncidentFlightRecorderService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            TopologyDependencyRepository topologyRepo,
            RcaRepository rcaRepo,
            CollectorHealthPort collectorPort,
            ServiceImpactService serviceImpactService,
            @Nullable ChangeIntelligencePort changePort
    ) {
        this(tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, serviceImpactService, changePort, Clock.systemUTC());
    }

    public IncidentFlightRecorderService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            TopologyDependencyRepository topologyRepo,
            RcaRepository rcaRepo,
            CollectorHealthPort collectorPort,
            ServiceImpactService serviceImpactService,
            @Nullable ChangeIntelligencePort changePort,
            Clock clock
    ) {
        this.tenants = tenants;
        this.incidentRepo = incidentRepo;
        this.alertRepo = alertRepo;
        this.alertEventRepo = alertEventRepo;
        this.topologyRepo = topologyRepo;
        this.rcaRepo = rcaRepo;
        this.collectorPort = collectorPort;
        this.serviceImpactService = serviceImpactService;
        this.changePort = changePort;
        this.clock = clock;
    }

    public IncidentFlightRecorderBundle captureIncidentWindow(
            UUID tenantId,
            UUID incidentId,
            String triggerType,
            String requestedBy
    ) {
        tenants.requireExists(tenantId);
        Instant now = Instant.now(clock);
        Incident incident = incidentRepo.findByTenantAndId(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("INCIDENT_NOT_FOUND", "Incident not found"));

        Instant windowStart = incident.openedAt().minus(DEFAULT_PRE_WINDOW);
        Instant baselineEnd = incident.resolvedAt() != null ? incident.resolvedAt() : now;
        Instant windowEnd = baselineEnd.plus(DEFAULT_POST_WINDOW);

        List<IncidentEvent> incEvents = boundedSlice(incidentRepo.listEvents(tenantId, incidentId), MAX_EVIDENCE_ITEMS);
        List<UUID> linkedAlertIds = incidentRepo.listLinkedAlertIds(tenantId, incidentId);
        List<AlertCurrent> linkedAlerts = new ArrayList<>();
        Set<UUID> linkedAlertIdSet = new HashSet<>();
        Set<UUID> entitySet = new HashSet<>();
        for (UUID aid : linkedAlertIds) {
            linkedAlertIdSet.add(aid);
            alertRepo.findByTenantAndId(tenantId, aid).ifPresent(a -> {
                linkedAlerts.add(a);
                entitySet.add(a.entityId());
            });
        }
        if (incident.rootScope() != null && incident.rootScope().get("rootEntityId") != null) {
            try {
                entitySet.add(UUID.fromString(incident.rootScope().get("rootEntityId").toString()));
            } catch (IllegalArgumentException ignored) {
            }
        }

        List<AlertLifecycleEvent> alertEvents = new ArrayList<>();
        if (!linkedAlertIdSet.isEmpty() && alertEventRepo != null) {
            for (AlertLifecycleEvent ev : alertEventRepo.listByTenant(tenantId, MAX_EVIDENCE_ITEMS)) {
                if (linkedAlertIdSet.contains(ev.alertId())
                        && !ev.occurredAt().isBefore(windowStart)
                        && !ev.occurredAt().isAfter(windowEnd)) {
                    alertEvents.add(ev);
                }
            }
        }

        List<EntityDependencyEdge> allEdges = topologyRepo.listActiveEdges(tenantId);
        List<EntityDependencyEdge> freshEdges = new ArrayList<>();
        List<EntityDependencyEdge> staleEdges = new ArrayList<>();
        for (EntityDependencyEdge e : allEdges) {
            boolean touches = entitySet.isEmpty()
                    || entitySet.contains(e.srcEntityId())
                    || entitySet.contains(e.dstEntityId());
            if (!touches) {
                continue;
            }
            if (e.isFreshAt(baselineEnd) && !"LOW".equalsIgnoreCase(e.confidence())) {
                freshEdges.add(e);
            } else {
                staleEdges.add(e);
            }
        }

        Map<UUID, CollectorHealthAssessment> collectorHealth = entitySet.isEmpty() || collectorPort == null
                ? Map.of()
                : collectorPort.assessEntities(tenantId, List.copyOf(entitySet), now);

        List<Map<String, Object>> impactedServices = serviceImpactService.assessImpactedServices(tenantId, entitySet);

        Optional<RcaInvestigation> invOpt = rcaRepo.findByTenantAndIncident(tenantId, incidentId);
        RcaRevision latestRevision = null;
        List<RcaFeedback> feedback = List.of();
        if (invOpt.isPresent()) {
            List<RcaRevision> revs = rcaRepo.listRevisions(tenantId, invOpt.get().rcaId());
            if (!revs.isEmpty()) {
                latestRevision = revs.get(0);
            }
            feedback = boundedSlice(rcaRepo.listFeedback(tenantId, invOpt.get().rcaId()), 100);
        }

        List<String> missingSources = new ArrayList<>();
        List<ExternalChangeFact> changes = List.of();
        if (changePort == null) {
            missingSources.add("external_change_intelligence:PORT_UNATTACHED");
        } else {
            List<ExternalChangeFact> queried = changePort.findRelevantChanges(
                    tenantId, entitySet, windowStart, windowEnd, MAX_CHANGE_FACTS);
            changes = queried == null ? List.of() : boundedSlice(queried, MAX_CHANGE_FACTS);
        }
        if (linkedAlerts.isEmpty()) {
            missingSources.add("alerts:NONE_LINKED");
        }
        if (!staleEdges.isEmpty()) {
            missingSources.add("topology:STALE_OR_LOW_CONFIDENCE_EDGES:" + staleEdges.size());
        }
        boolean hasDegradedCollector = collectorHealth.values().stream()
                .anyMatch(c -> !CollectorHealthAssessment.HEALTHY.equals(c.status()));
        if (hasDegradedCollector) {
            missingSources.add("collector_health:DEGRADED_OR_OFFLINE_ENTITIES");
        }
        if (latestRevision == null) {
            missingSources.add("rca:NO_REVISION_EVALUATED");
        }

        List<IncidentFlightRecorderBundle.TimelineEntry> timeline = buildTimeline(
                incEvents, alertEvents, changes, latestRevision);

        int penalty = 0;
        if (changePort == null) {
            penalty += 15;
        }
        if (linkedAlerts.isEmpty()) {
            penalty += 30;
        }
        if (!staleEdges.isEmpty()) {
            penalty += 15;
        }
        if (hasDegradedCollector) {
            penalty += 20;
        }
        if (latestRevision == null) {
            penalty += 20;
        }
        int completenessScore = Math.max(0, 100 - penalty);
        String bundleState = missingSources.isEmpty() ? "COMPLETE" : "PARTIAL";

        Map<UUID, CollectorHealthAssessment> immutableCollectorHealth = new LinkedHashMap<>(collectorHealth);
        return new IncidentFlightRecorderBundle(
                UuidV7.generate(),
                tenantId,
                incidentId,
                (triggerType == null || triggerType.isBlank()) ? "ON_DEMAND" : triggerType.trim(),
                (requestedBy == null || requestedBy.isBlank()) ? "system" : requestedBy.trim(),
                windowStart,
                windowEnd,
                bundleState,
                completenessScore,
                List.copyOf(missingSources),
                incident,
                incEvents,
                List.copyOf(linkedAlerts),
                List.copyOf(alertEvents),
                List.copyOf(freshEdges),
                List.copyOf(staleEdges),
                Map.copyOf(immutableCollectorHealth),
                List.copyOf(impactedServices),
                latestRevision,
                feedback,
                changes,
                timeline,
                now
        );
    }

    private static List<IncidentFlightRecorderBundle.TimelineEntry> buildTimeline(
            List<IncidentEvent> incEvents,
            List<AlertLifecycleEvent> alertEvents,
            List<ExternalChangeFact> changes,
            RcaRevision latestRevision
    ) {
        List<IncidentFlightRecorderBundle.TimelineEntry> entries = new ArrayList<>();
        for (IncidentEvent ev : incEvents) {
            entries.add(new IncidentFlightRecorderBundle.TimelineEntry(
                    ev.occurredAt(),
                    "INCIDENT_EVENT",
                    "incident_event:" + ev.eventId(),
                    ev.type() + (ev.reason() == null || ev.reason().isBlank() ? "" : ": " + ev.reason()),
                    "POSTGRES_INCIDENT_LEDGER",
                    "GOOD"
            ));
        }
        for (AlertLifecycleEvent ev : alertEvents) {
            entries.add(new IncidentFlightRecorderBundle.TimelineEntry(
                    ev.occurredAt(),
                    "ALERT_LIFECYCLE",
                    "alert_event:" + ev.eventId(),
                    ev.fromState() + "->" + ev.toState()
                            + (ev.reason() == null || ev.reason().isBlank() ? "" : ": " + ev.reason()),
                    "POSTGRES_ALERT_LEDGER",
                    "GOOD"
            ));
        }
        for (ExternalChangeFact ch : changes) {
            entries.add(new IncidentFlightRecorderBundle.TimelineEntry(
                    ch.eventTime() != null ? ch.eventTime() : ch.ingestTime(),
                    "EXTERNAL_CHANGE",
                    ch.normalizedEvidenceRef(),
                    ch.changeType() + " result=" + ch.result() + " (temporal context only)",
                    ch.provenance() == null ? ch.sourceType() : ch.provenance(),
                    ch.quality() == null ? "UNKNOWN" : ch.quality()
            ));
        }
        if (latestRevision != null && latestRevision.createdAt() != null) {
            entries.add(new IncidentFlightRecorderBundle.TimelineEntry(
                    latestRevision.createdAt(),
                    "RCA_REVISION",
                    "rca:" + latestRevision.rcaId() + ":rev=" + latestRevision.revisionNo(),
                    latestRevision.outcome() + " confidence=" + latestRevision.confidence(),
                    latestRevision.engineVersion(),
                    "INCONCLUSIVE".equals(latestRevision.outcome()) ? "PARTIAL" : "GOOD"
            ));
        }
        entries.sort(Comparator.comparing(
                IncidentFlightRecorderBundle.TimelineEntry::occurredAt,
                Comparator.nullsLast(Comparator.naturalOrder())
        ).thenComparing(IncidentFlightRecorderBundle.TimelineEntry::sourceRef));
        return boundedSlice(entries, MAX_EVIDENCE_ITEMS);
    }

    private static <T> List<T> boundedSlice(List<T> items, int max) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        if (items.size() <= max) {
            return List.copyOf(items);
        }
        return List.copyOf(items.subList(0, max));
    }
}
