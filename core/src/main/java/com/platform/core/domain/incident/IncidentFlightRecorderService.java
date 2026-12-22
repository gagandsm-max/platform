package com.platform.core.domain.incident;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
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
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded Incident Flight Recorder assembler & durable manifest pinner per Platform_19 §3.6, §5 & §17.1.
 * <p>
 * OI7-01 / OI7-02 hardening:
 * <ul>
 *   <li>Queries alert lifecycle events scoped strictly to incident alerts within {@code [windowStart, windowEnd]}
 *       via {@link AlertLifecycleEventRepository#listForAlertsInWindow} rather than a global tenant slice.</li>
 *   <li>Queries topology edges scoped strictly to incident entities via
 *       {@link TopologyDependencyRepository#listActiveEdgesForEntities} with an explicit budget.</li>
 *   <li>Caps linked alerts, events, edges, feedback, changes, and timeline deterministically; any overflow sets
 *       {@code state = "PARTIAL"} with explicit {@code evidence_truncated:*} entries in {@code missingSources}.</li>
 * </ul>
 */
@Service
public class IncidentFlightRecorderService {

    public static final int MAX_EVIDENCE_ITEMS = 500;
    public static final int MAX_LINKED_ALERTS = 200;
    public static final int MAX_CHANGE_FACTS = 50;
    public static final int MAX_FEEDBACK_ITEMS = 100;
    public static final int MAX_RCA_REVISIONS = 50;
    public static final int MAX_PINNED_WINDOWS = 50;
    public static final int MAX_PIN_SNAPSHOT_BYTES = 512 * 1024;
    public static final String EVENT_PINNED = "FLIGHT_RECORDER_PINNED";
    private static final Duration DEFAULT_PRE_WINDOW = Duration.ofMinutes(15);
    private static final Duration DEFAULT_POST_WINDOW = Duration.ofMinutes(15);
    // Register explicit Java modules only so Kafka's transitive DefaultScalaModule never intercepts Java Lists/Maps.
    private static final ObjectMapper CANONICAL_MAPPER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .addModule(new Jdk8Module())
            .addModule(new ParameterNamesModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
            .build();

    private final TenantService tenants;
    private final IncidentRepository incidentRepo;
    private final AlertCurrentRepository alertRepo;
    private final AlertLifecycleEventRepository alertEventRepo;
    private final TopologyDependencyRepository topologyRepo;
    private final RcaRepository rcaRepo;
    private final CollectorHealthPort collectorPort;
    private final TelemetryHealthEvidencePort telemetryPort;
    private final ServiceImpactService serviceImpactService;
    private final ChangeIntelligencePort changePort;
    private final Clock clock;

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
        this(tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, null, serviceImpactService, changePort, clock);
    }

    @Autowired
    public IncidentFlightRecorderService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            TopologyDependencyRepository topologyRepo,
            RcaRepository rcaRepo,
            CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
            ServiceImpactService serviceImpactService,
            @Nullable ChangeIntelligencePort changePort
    ) {
        this(tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, telemetryPort, serviceImpactService, changePort, Clock.systemUTC());
    }

    IncidentFlightRecorderService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            TopologyDependencyRepository topologyRepo,
            RcaRepository rcaRepo,
            CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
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
        this.telemetryPort = telemetryPort;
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

        List<String> missingSources = new ArrayList<>();

        List<IncidentEvent> rawIncEvents = incidentRepo.listEventsBounded(tenantId, incidentId, MAX_EVIDENCE_ITEMS + 1);
        boolean incEventsTruncated = rawIncEvents != null && rawIncEvents.size() > MAX_EVIDENCE_ITEMS;
        List<IncidentEvent> incEvents = boundedSlice(rawIncEvents, MAX_EVIDENCE_ITEMS).stream()
                .map(IncidentFlightRecorderService::stripEmbeddedSnapshot)
                .toList();
        if (incEventsTruncated) {
            missingSources.add("evidence_truncated:incident_events");
        }

        List<UUID> rawAlertIds = incidentRepo.listLinkedAlertIdsBounded(tenantId, incidentId, MAX_LINKED_ALERTS + 1);
        boolean alertsTruncated = rawAlertIds != null && rawAlertIds.size() > MAX_LINKED_ALERTS;
        List<UUID> boundedAlertIds = boundedSlice(rawAlertIds, MAX_LINKED_ALERTS);
        if (alertsTruncated) {
            missingSources.add("evidence_truncated:linked_alerts");
        }

        List<AlertCurrent> linkedAlerts = new ArrayList<>();
        Set<UUID> entitySet = new HashSet<>();
        for (UUID aid : boundedAlertIds) {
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

        List<AlertLifecycleEvent> alertEvents = List.of();
        if (!boundedAlertIds.isEmpty() && alertEventRepo != null) {
            List<AlertLifecycleEvent> queriedEvents = alertEventRepo.listForAlertsInWindow(
                    tenantId, boundedAlertIds, windowStart, windowEnd, MAX_EVIDENCE_ITEMS + 1);
            if (queriedEvents != null) {
                if (queriedEvents.size() > MAX_EVIDENCE_ITEMS) {
                    missingSources.add("evidence_truncated:alert_lifecycle_events");
                }
                alertEvents = boundedSlice(queriedEvents, MAX_EVIDENCE_ITEMS);
            }
        }

        List<EntityDependencyEdge> rawEdges = entitySet.isEmpty()
                ? List.of()
                : topologyRepo.listActiveEdgesForEntities(tenantId, entitySet, MAX_EVIDENCE_ITEMS + 1);
        if (rawEdges != null && rawEdges.size() > MAX_EVIDENCE_ITEMS) {
            missingSources.add("evidence_truncated:topology_edges");
        }
        List<EntityDependencyEdge> boundedEdges = boundedSlice(rawEdges, MAX_EVIDENCE_ITEMS);
        List<EntityDependencyEdge> freshEdges = new ArrayList<>();
        List<EntityDependencyEdge> staleEdges = new ArrayList<>();
        for (EntityDependencyEdge e : boundedEdges) {
            if (e.isFreshAt(baselineEnd) && !"LOW".equalsIgnoreCase(e.confidence())) {
                freshEdges.add(e);
            } else {
                staleEdges.add(e);
            }
        }

        Map<UUID, CollectorHealthAssessment> collectorHealth = entitySet.isEmpty() || collectorPort == null
                ? Map.of()
                : collectorPort.assessEntities(tenantId, List.copyOf(entitySet), now);

        Map<UUID, EntityTelemetrySnapshot> telemetrySnapshots = new LinkedHashMap<>();
        boolean telemetryAvailable = false;
        if (!entitySet.isEmpty() && telemetryPort != null) {
            TelemetryEvidenceBatch batch = telemetryPort.readLatestForEntities(
                    tenantId, List.copyOf(entitySet), windowStart, windowEnd);
            if (batch != null && batch.storeAvailable()) {
                telemetryAvailable = true;
                telemetrySnapshots.putAll(batch.snapshotsByEntity());
            }
        }

        ServiceImpactService.ServiceImpactAssessmentResult impactResult =
                serviceImpactService.assessImpactedServicesBounded(tenantId, entitySet, null);
        List<Map<String, Object>> impactedServices = impactResult.impactedServices();
        boolean servicesTruncated = impactResult.servicesTruncated() || impactResult.membersTruncated()
                || impactedServices.stream().anyMatch(m ->
                Boolean.TRUE.equals(m.get("servicesTruncated")) || Boolean.TRUE.equals(m.get("membersTruncated")));
        if (servicesTruncated) {
            missingSources.add("evidence_truncated:impacted_services");
        }

        Optional<RcaInvestigation> invOpt = rcaRepo.findByTenantAndIncident(tenantId, incidentId);
        RcaRevision latestRevision = null;
        List<RcaFeedback> feedback = List.of();
        if (invOpt.isPresent()) {
            List<RcaRevision> revs = rcaRepo.listRevisionsBounded(
                    tenantId, invOpt.get().rcaId(), MAX_RCA_REVISIONS + 1);
            if (revs != null && revs.size() > MAX_RCA_REVISIONS) {
                missingSources.add("evidence_truncated:rca_revisions");
            }
            if (revs != null && !revs.isEmpty()) {
                latestRevision = revs.get(0);
            }
            List<RcaFeedback> rawFeedback = rcaRepo.listFeedbackBounded(
                    tenantId, invOpt.get().rcaId(), MAX_FEEDBACK_ITEMS + 1);
            if (rawFeedback != null && rawFeedback.size() > MAX_FEEDBACK_ITEMS) {
                missingSources.add("evidence_truncated:rca_feedback");
            }
            feedback = boundedSlice(rawFeedback, MAX_FEEDBACK_ITEMS);
        }

        List<ExternalChangeFact> changes = List.of();
        if (changePort == null) {
            missingSources.add("external_change_intelligence:PORT_UNATTACHED");
        } else {
            List<ExternalChangeFact> queried = changePort.findRelevantChanges(
                    tenantId, entitySet, windowStart, windowEnd, MAX_CHANGE_FACTS + 1);
            if (queried != null && queried.size() > MAX_CHANGE_FACTS) {
                missingSources.add("evidence_truncated:change_facts");
            }
            changes = boundedSlice(queried, MAX_CHANGE_FACTS);
        }
        if (telemetryPort == null || (!entitySet.isEmpty() && !telemetryAvailable)) {
            missingSources.add("telemetry_health_port:UNAVAILABLE");
        }
        if (linkedAlerts.isEmpty()) {
            missingSources.add("alerts:NONE_LINKED");
        } else if (alertEvents.isEmpty() && alertEventRepo != null) {
            missingSources.add("alert_lifecycle_events:NONE_IN_WINDOW");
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

        TimelineBuild timelineResult = buildTimeline(incEvents, alertEvents, changes, latestRevision);
        if (timelineResult.truncated()) {
            missingSources.add("evidence_truncated:timeline");
        }

        int penalty = 0;
        if (changePort == null) {
            penalty += 15;
        }
        if (telemetryPort == null || (!entitySet.isEmpty() && !telemetryAvailable)) {
            penalty += 15;
        }
        if (linkedAlerts.isEmpty()) {
            penalty += 25;
        } else if (alertEvents.isEmpty()) {
            penalty += 5;
        }
        if (!staleEdges.isEmpty()) {
            penalty += 10;
        }
        if (hasDegradedCollector) {
            penalty += 20;
        }
        if (latestRevision == null) {
            penalty += 15;
        }
        boolean anyTruncated = missingSources.stream().anyMatch(m -> m.startsWith("evidence_truncated:"));
        if (anyTruncated) {
            penalty += 15;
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
                Map.copyOf(telemetrySnapshots),
                List.copyOf(impactedServices),
                latestRevision,
                feedback,
                changes,
                timelineResult.entries(),
                now
        );
    }

    /**
     * Durably pins an immutable bounded Incident Flight Recorder snapshot into PostgreSQL
     * {@code platform.incident_event} ledger with deterministic canonical content SHA-256 digest (OI9-03).
     */
    @Transactional("transactionManager")
    public IncidentFlightRecorderBundle.PinnedManifest pinIncidentWindow(
            UUID tenantId,
            UUID incidentId,
            String triggerType,
            String requestedBy
    ) {
        IncidentFlightRecorderBundle bundle = captureIncidentWindow(tenantId, incidentId, triggerType, requestedBy);
        Instant now = Instant.now(clock);
        Map<String, Object> snapshotMap = canonicalSnapshotMap(bundle);
        byte[] canonicalBytes = canonicalJsonBytes(snapshotMap);
        if (canonicalBytes.length > MAX_PIN_SNAPSHOT_BYTES) {
            throw new DomainException("QUERY_LIMITED",
                    "Pinned flight recorder snapshot size exceeds " + MAX_PIN_SNAPSHOT_BYTES + " byte limit");
        }
        String manifestHash = sha256BytesHex(canonicalBytes);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("evidenceWindowId", bundle.evidenceWindowId().toString());
        detail.put("manifestHash", manifestHash);
        detail.put("snapshotBytes", canonicalBytes.length);
        detail.put("state", bundle.state());
        detail.put("completenessScore", bundle.completenessScore());
        detail.put("missingSources", bundle.missingSources());
        detail.put("windowStart", bundle.windowStart().toString());
        detail.put("windowEnd", bundle.windowEnd().toString());
        detail.put("timelineCount", bundle.timeline().size());
        detail.put("telemetryEntityCount", bundle.telemetrySnapshotsByEntity().size());
        detail.put("snapshot", snapshotMap);

        UUID eventId = UuidV7.generate();
        long seq = incidentRepo.nextSeqForIncident(tenantId, incidentId);
        incidentRepo.appendEvent(new IncidentEvent(
                eventId,
                tenantId,
                incidentId,
                seq,
                EVENT_PINNED,
                (requestedBy == null || requestedBy.isBlank()) ? "system" : requestedBy.trim(),
                "Pinned flight recorder window " + bundle.evidenceWindowId(),
                Map.copyOf(detail),
                now
        ));

        return new IncidentFlightRecorderBundle.PinnedManifest(
                bundle.evidenceWindowId(),
                eventId,
                manifestHash,
                bundle.state(),
                bundle.completenessScore(),
                bundle.missingSources(),
                bundle
        );
    }

    public IncidentFlightRecorderBundle.PinnedManifest getPinnedWindow(
            UUID tenantId,
            UUID incidentId,
            UUID evidenceWindowId
    ) {
        tenants.requireExists(tenantId);
        incidentRepo.findByTenantAndId(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("INCIDENT_NOT_FOUND", "Incident not found"));
        Optional<IncidentEvent> directHit = incidentRepo.findPinnedEventByWindowId(
                tenantId, incidentId, evidenceWindowId);
        List<IncidentEvent> candidates = directHit.map(List::of).orElseGet(() ->
                incidentRepo.listPinnedEventsBounded(tenantId, incidentId, MAX_PINNED_WINDOWS));
        if (candidates != null) {
            for (IncidentEvent ev : candidates) {
                Map<String, Object> detail = ev.detail();
                if (detail == null || !EVENT_PINNED.equals(ev.type())) {
                    continue;
                }
                Object idVal = detail.get("evidenceWindowId");
                if (idVal == null || !evidenceWindowId.toString().equals(String.valueOf(idVal))) {
                    continue;
                }
                Object rawSnapshot = detail.get("snapshot");
                Object rawHash = detail.get("manifestHash");
                if (!(rawSnapshot instanceof Map<?, ?>) || rawHash == null) {
                    throw new DomainException("DATA_INTEGRITY_ERROR",
                            "Pinned flight recorder entry has missing immutable snapshot payload");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> snapshotMap = (Map<String, Object>) rawSnapshot;
                String recomputed = sha256BytesHex(canonicalJsonBytes(snapshotMap));
                if (!recomputed.equals(String.valueOf(rawHash))) {
                    throw new DomainException("DATA_INTEGRITY_ERROR",
                            "Pinned flight recorder snapshot failed digest verification");
                }
                IncidentFlightRecorderBundle restored;
                try {
                    restored = CANONICAL_MAPPER.convertValue(snapshotMap, IncidentFlightRecorderBundle.class);
                } catch (RuntimeException ex) {
                    throw new DomainException("DATA_INTEGRITY_ERROR",
                            "Pinned flight recorder snapshot could not be deserialized");
                }
                if (restored.evidenceWindowId() == null
                        || !evidenceWindowId.equals(restored.evidenceWindowId())
                        || restored.tenantId() == null
                        || !tenantId.equals(restored.tenantId())
                        || restored.incidentId() == null
                        || !incidentId.equals(restored.incidentId())
                        || restored.windowStart() == null
                        || restored.windowEnd() == null
                        || restored.windowEnd().isBefore(restored.windowStart())
                        || restored.capturedAt() == null
                        || restored.triggerType() == null
                        || !Set.of("COMPLETE", "PARTIAL").contains(restored.state() == null ? "" : restored.state())
                        // Optional historical score: omitted or explicit JSON null both mean unavailable.
                        // Bound-check only a present numeric score; never fabricate zero for absence.
                        || (restored.completenessScore() != null
                            && (restored.completenessScore() < 0 || restored.completenessScore() > 100))
                        || restored.incident() == null
                        || !tenantId.equals(restored.incident().tenantId())
                        || !incidentId.equals(restored.incident().incidentId())
                        || restored.missingSources() == null
                        || restored.incidentEvents() == null
                        || restored.linkedAlerts() == null
                        || restored.alertLifecycleEvents() == null
                        || restored.freshTopologyEdges() == null
                        || restored.staleOrInactiveTopologyEdges() == null
                        || restored.collectorHealthByEntity() == null
                        || restored.impactedServices() == null
                        || restored.rcaFeedback() == null
                        || restored.changeFacts() == null
                        || restored.timeline() == null) {
                    throw new DomainException("DATA_INTEGRITY_ERROR",
                            "Pinned flight recorder snapshot is missing mandatory evidence fields");
                }
                return new IncidentFlightRecorderBundle.PinnedManifest(
                        restored.evidenceWindowId(),
                        ev.eventId(),
                        String.valueOf(rawHash),
                        restored.state(),
                        restored.completenessScore(),
                        restored.missingSources(),
                        restored
                );
            }
        }
        throw new DomainException("RESOURCE_NOT_FOUND", "Pinned flight recorder window not found");
    }

    public static IncidentEvent stripEmbeddedSnapshot(IncidentEvent ev) {
        if (ev == null || ev.detail() == null || !ev.detail().containsKey("snapshot")) {
            return ev;
        }
        Map<String, Object> stripped = new LinkedHashMap<>(ev.detail());
        stripped.remove("snapshot");
        return new IncidentEvent(
                ev.eventId(), ev.tenantId(), ev.incidentId(), ev.seq(),
                ev.type(), ev.actor(), ev.reason(), Map.copyOf(stripped), ev.occurredAt());
    }

    public List<IncidentEvent> listPinnedWindows(UUID tenantId, UUID incidentId) {
        tenants.requireExists(tenantId);
        incidentRepo.findByTenantAndId(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("INCIDENT_NOT_FOUND", "Incident not found"));
        List<IncidentEvent> events = incidentRepo.listPinnedEventsBounded(tenantId, incidentId, MAX_PINNED_WINDOWS);
        return events == null ? List.of() : events.stream().filter(ev -> EVENT_PINNED.equals(ev.type())).toList();
    }

    private record TimelineBuild(List<IncidentFlightRecorderBundle.TimelineEntry> entries, boolean truncated) {
    }

    private static TimelineBuild buildTimeline(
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
                    (ch.changeType() == null ? "CHANGE" : ch.changeType())
                            + " result=" + (ch.result() == null ? "UNKNOWN" : ch.result())
                            + " (temporal context only)",
                    ch.provenance() == null ? (ch.sourceType() == null ? "EXTERNAL" : ch.sourceType()) : ch.provenance(),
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
        boolean truncated = entries.size() > MAX_EVIDENCE_ITEMS;
        return new TimelineBuild(boundedSlice(entries, MAX_EVIDENCE_ITEMS), truncated);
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

    private static Map<String, Object> canonicalSnapshotMap(IncidentFlightRecorderBundle bundle) {
        return CANONICAL_MAPPER.convertValue(bundle, new TypeReference<>() {});
    }

    private static byte[] canonicalJsonBytes(Map<String, Object> snapshotMap) {
        try {
            return CANONICAL_MAPPER.writeValueAsBytes(snapshotMap);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize canonical flight recorder snapshot", ex);
        }
    }

    private static String sha256BytesHex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
