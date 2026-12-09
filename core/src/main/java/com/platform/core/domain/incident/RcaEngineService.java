package com.platform.core.domain.incident;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertCurrentRepository;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic evidence-grounded RCA engine (Platform_22 §15.8).
 * Produces immutable revisions with hypotheses, causal roles, counterfactual checks,
 * contradictions, missing evidence, redundancy-aware service impact, and {@code INCONCLUSIVE} support.
 */
@Service
public class RcaEngineService {

    private static final String ENGINE_VERSION = "ag-deterministic-rca-1.0";
    private static final String RULE_SET_VERSION = "rules-p22-v1";
    private static final Duration TEMPORAL_CAUSAL_TOLERANCE = Duration.ofSeconds(60);
    private static final Duration CHANGE_LOOKBACK = Duration.ofHours(2);

    private final TenantService tenants;
    private final IncidentRepository incidentRepo;
    private final AlertCurrentRepository alertRepo;
    private final RcaRepository rcaRepo;
    private final TopologyDependencyRepository topologyRepo;
    private final CollectorHealthPort collectorPort;
    private final ServiceImpactService serviceImpactService;
    private final ChangeIntelligencePort changePort;
    private final Clock clock;

    @Autowired
    public RcaEngineService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            RcaRepository rcaRepo,
            TopologyDependencyRepository topologyRepo,
            CollectorHealthPort collectorPort,
            ServiceImpactService serviceImpactService,
            @Nullable ChangeIntelligencePort changePort
    ) {
        this(tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort,
                serviceImpactService, changePort, Clock.systemUTC());
    }

    public RcaEngineService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            RcaRepository rcaRepo,
            TopologyDependencyRepository topologyRepo,
            CollectorHealthPort collectorPort,
            ServiceImpactService serviceImpactService
    ) {
        this(tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort,
                serviceImpactService, null, Clock.systemUTC());
    }

    RcaEngineService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            RcaRepository rcaRepo,
            TopologyDependencyRepository topologyRepo,
            CollectorHealthPort collectorPort,
            ServiceImpactService serviceImpactService,
            Clock clock
    ) {
        this(tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort,
                serviceImpactService, null, clock);
    }

    RcaEngineService(
            TenantService tenants,
            IncidentRepository incidentRepo,
            AlertCurrentRepository alertRepo,
            RcaRepository rcaRepo,
            TopologyDependencyRepository topologyRepo,
            CollectorHealthPort collectorPort,
            ServiceImpactService serviceImpactService,
            @Nullable ChangeIntelligencePort changePort,
            Clock clock
    ) {
        this.tenants = tenants;
        this.incidentRepo = incidentRepo;
        this.alertRepo = alertRepo;
        this.rcaRepo = rcaRepo;
        this.topologyRepo = topologyRepo;
        this.collectorPort = collectorPort;
        this.serviceImpactService = serviceImpactService;
        this.changePort = changePort;
        this.clock = clock;
    }

    public ServiceImpactService.PrefetchedServiceImpactEvidence prefetchServiceImpact(UUID tenantId, Instant now) {
        return serviceImpactService.prefetchImpactEvidence(tenantId, now);
    }

    @Transactional("transactionManager")
    public RcaRevision evaluateIncidentRca(UUID tenantId, UUID incidentId, String actorId) {
        return evaluateIncidentRca(tenantId, incidentId, actorId, null);
    }

    @Transactional("transactionManager")
    public RcaRevision evaluateIncidentRca(
            UUID tenantId,
            UUID incidentId,
            String actorId,
            @Nullable ServiceImpactService.PrefetchedServiceImpactEvidence prefetchedImpact
    ) {
        tenants.requireExists(tenantId);
        Instant now = Instant.now(clock);
        Incident incident = incidentRepo.findByTenantAndIdForUpdate(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("INCIDENT_NOT_FOUND", "Incident not found"));

        List<UUID> alertIds = incidentRepo.listLinkedAlertIds(tenantId, incidentId);
        List<AlertCurrent> linkedAlerts = new ArrayList<>();
        Set<UUID> entitySet = new HashSet<>();
        for (UUID aid : alertIds) {
            alertRepo.findByTenantAndId(tenantId, aid).ifPresent(a -> {
                linkedAlerts.add(a);
                entitySet.add(a.entityId());
            });
        }

        List<UUID> entityIds = List.copyOf(entitySet);
        Map<UUID, CollectorHealthAssessment> collectorMap = entityIds.isEmpty()
                ? Map.of()
                : collectorPort.assessEntities(tenantId, entityIds, now);
        List<EntityDependencyEdge> allEdges = topologyRepo.listActiveEdges(tenantId);
        List<EntityDependencyEdge> freshEdges = new ArrayList<>();
        List<String> supportingRefs = new ArrayList<>();
        List<String> contradictingRefs = new ArrayList<>();
        List<String> missingRefs = new ArrayList<>();
        for (EntityDependencyEdge e : allEdges) {
            boolean touchesIncident = entitySet.contains(e.srcEntityId()) || entitySet.contains(e.dstEntityId());
            if (e.isFreshAt(now) && !"LOW".equals(e.confidence())) {
                freshEdges.add(e);
            } else if (touchesIncident) {
                missingRefs.add("topology:stale_or_low_confidence:" + e.edgeId());
            }
        }
        List<Map<String, Object>> impactedServices = prefetchedImpact != null
                ? serviceImpactService.assessImpactedServices(tenantId, entitySet, prefetchedImpact)
                : serviceImpactService.assessImpactedServices(tenantId, entitySet);

        for (AlertCurrent a : linkedAlerts) {
            supportingRefs.add(a.evidenceRef());
            if (a.overlayFlags() != null && a.overlayFlags().contains("MAINTENANCE_EXPECTED_STATE")) {
                contradictingRefs.add("maintenance:expected_state:" + a.alertId());
            }
        }

        // Check collector degradation / missing evidence first (Platform_22: collector failure != device fault).
        long monitoringFailureCount = linkedAlerts.stream().filter(a ->
                "MONITORING_DEGRADED".equals(a.semanticState())
                || "STALE".equals(a.semanticState())
                || "NO_DATA".equals(a.semanticState())
                || "UNKNOWN".equals(a.semanticState())).count();

        boolean anyCollectorOffline = collectorMap.values().stream()
                .anyMatch(c -> CollectorHealthAssessment.OFFLINE.equals(c.status())
                        || CollectorHealthAssessment.DEGRADED.equals(c.status()));
        if (anyCollectorOffline) {
            for (Map.Entry<UUID, CollectorHealthAssessment> entry : collectorMap.entrySet()) {
                if (!CollectorHealthAssessment.HEALTHY.equals(entry.getValue().status())) {
                    missingRefs.add("collector:" + entry.getKey() + ":" + entry.getValue().reason());
                }
            }
        }

        List<ExternalChangeFact> relevantChanges = List.of();
        if (changePort != null && !entitySet.isEmpty()) {
            Instant earliestAlertAt = linkedAlerts.stream()
                    .map(AlertCurrent::firstFiredAt)
                    .filter(t -> t != null)
                    .min(Comparator.naturalOrder())
                    .orElse(incident.openedAt());
            List<ExternalChangeFact> queried = changePort.findRelevantChanges(
                    tenantId, entitySet, earliestAlertAt.minus(CHANGE_LOOKBACK), now, 25);
            if (queried != null && !queried.isEmpty()) {
                relevantChanges = queried;
                for (ExternalChangeFact ch : queried) {
                    supportingRefs.add(ch.normalizedEvidenceRef());
                }
            }
        }

        // Topology scoring: score each entity hypothesis by upstream precedence + severity + counterfactual downstream fit.
        Map<UUID, List<UUID>> downstreamByParent = new HashMap<>();
        Set<String> directedPairs = new HashSet<>();
        int touchingFreshEdgeCount = 0;
        for (EntityDependencyEdge e : freshEdges) {
            if (entitySet.contains(e.srcEntityId()) || entitySet.contains(e.dstEntityId())) {
                touchingFreshEdgeCount++;
            }
            UUID parent = null;
            UUID child = null;
            if ("DEPENDS_ON".equals(e.relationship()) || "HOSTED_ON".equals(e.relationship())) {
                parent = e.dstEntityId();
                child = e.srcEntityId();
            } else if ("UPSTREAM_OF".equals(e.relationship()) || "SERVES".equals(e.relationship())) {
                parent = e.srcEntityId();
                child = e.dstEntityId();
            }
            if (parent != null && child != null) {
                downstreamByParent.computeIfAbsent(parent, k -> new ArrayList<>()).add(child);
                directedPairs.add(parent + "->" + child);
                if (directedPairs.contains(child + "->" + parent)
                        && (entitySet.contains(parent) || entitySet.contains(child))) {
                    contradictingRefs.add("topology:bidirectional_dependency:" + parent + ":" + child);
                }
            }
        }

        List<Map<String, Object>> hypotheses = new ArrayList<>();
        if (linkedAlerts.isEmpty()) {
            missingRefs.add("incident:no_linked_alerts");
        } else if (monitoringFailureCount == linkedAlerts.size() || (anyCollectorOffline && monitoringFailureCount > 0)) {
            for (AlertCurrent a : linkedAlerts) {
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("hypothesisId", UuidV7.generate().toString());
                h.put("incidentId", incidentId.toString());
                h.put("candidateEntityId", a.entityId().toString());
                h.put("causalRole", "MONITORING_FAILURE");
                h.put("status", "INCONCLUSIVE");
                h.put("confidence", "LOW");
                h.put("supportingEvidenceRefs", List.of(a.evidenceRef()));
                h.put("contradictingEvidenceRefs", List.of());
                h.put("missingExpectedEvidence", List.copyOf(missingRefs));
                h.put("expectedEffects", List.of("telemetry_gap_on_collector"));
                h.put("ruleSetVersion", RULE_SET_VERSION);
                h.put("evaluatedAt", now.toString());
                hypotheses.add(h);
            }
        } else {
            // Rank entity candidates deterministically.
            Map<UUID, List<AlertCurrent>> byEntity = new LinkedHashMap<>();
            Map<UUID, Instant> earliestAlertByEntity = new HashMap<>();
            for (AlertCurrent a : linkedAlerts) {
                byEntity.computeIfAbsent(a.entityId(), k -> new ArrayList<>()).add(a);
                if (a.firstFiredAt() != null) {
                    earliestAlertByEntity.merge(a.entityId(), a.firstFiredAt(),
                            (x, y) -> x.isBefore(y) ? x : y);
                }
            }
            if (byEntity.size() > 1 && touchingFreshEdgeCount == 0) {
                missingRefs.add("topology:no_fresh_edges_for_multi_entity_incident");
            }

            List<ScoredCandidate> scored = new ArrayList<>();
            for (Map.Entry<UUID, List<AlertCurrent>> entry : byEntity.entrySet()) {
                UUID eid = entry.getKey();
                List<UUID> downstreamChildren = downstreamByParent.getOrDefault(eid, List.of());
                long observedDownstreamImpact = downstreamChildren.stream().filter(entitySet::contains).count();
                long missingExpected = downstreamChildren.stream().filter(c -> !entitySet.contains(c)).count();
                int score = (int) (observedDownstreamImpact * 100 + severityWeight(entry.getValue()));
                scored.add(new ScoredCandidate(eid, entry.getValue(), score, observedDownstreamImpact, missingExpected));
            }
            scored.sort(Comparator.comparingInt(ScoredCandidate::score).reversed()
                    .thenComparing(s -> s.entityId().toString()));

            UUID primaryEntity = scored.get(0).entityId();
            Instant primaryFirstFired = earliestAlertByEntity.get(primaryEntity);
            for (UUID downstreamId : downstreamByParent.getOrDefault(primaryEntity, List.of())) {
                Instant childFirstFired = earliestAlertByEntity.get(downstreamId);
                if (primaryFirstFired != null && childFirstFired != null
                        && childFirstFired.plus(TEMPORAL_CAUSAL_TOLERANCE).isBefore(primaryFirstFired)) {
                    contradictingRefs.add("temporal:upstream_fired_after_downstream:" + primaryEntity + ":" + downstreamId);
                }
            }

            for (ScoredCandidate cand : scored) {
                boolean isPrimary = cand.entityId().equals(primaryEntity);
                String role = isPrimary ? "PRIMARY_CAUSE"
                        : (downstreamByParent.getOrDefault(primaryEntity, List.of()).contains(cand.entityId())
                        ? "SYMPTOM"
                        : "CONTRIBUTING_CAUSE");
                if (cand.missingDownstreamEffects() > 0 && isPrimary) {
                    contradictingRefs.add("counterfactual:healthy_downstream_members:" + cand.missingDownstreamEffects());
                }
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("hypothesisId", UuidV7.generate().toString());
                h.put("incidentId", incidentId.toString());
                h.put("candidateEntityId", cand.entityId().toString());
                h.put("causalRole", role);
                h.put("status", isPrimary && contradictingRefs.isEmpty() ? "ACCEPTED" : "ACTIVE");
                h.put("confidence", isPrimary && contradictingRefs.isEmpty() ? "HIGH" : "MEDIUM");
                h.put("supportingEvidenceRefs", cand.alerts().stream().map(AlertCurrent::evidenceRef).toList());
                h.put("contradictingEvidenceRefs", isPrimary ? List.copyOf(contradictingRefs) : List.of());
                h.put("missingExpectedEvidence", List.copyOf(missingRefs));
                h.put("expectedEffects", downstreamByParent.getOrDefault(cand.entityId(), List.of())
                        .stream().map(UUID::toString).toList());
                h.put("ruleSetVersion", RULE_SET_VERSION);
                h.put("evaluatedAt", now.toString());
                hypotheses.add(h);
            }
        }

        List<Map<String, Object>> advisorySimilar = findAdvisorySimilarIncidents(tenantId, incidentId, entitySet, now);
        String outcome;
        String confidence;
        Map<String, Object> likelyCause;
        if (linkedAlerts.isEmpty() || hypotheses.isEmpty()
                || "MONITORING_FAILURE".equals(hypotheses.get(0).get("causalRole"))
                || !contradictingRefs.isEmpty()
                || !missingRefs.isEmpty()) {
            outcome = "INCONCLUSIVE";
            confidence = missingRefs.isEmpty() && contradictingRefs.isEmpty() ? "LOW" : "UNKNOWN";
            if (hypotheses.isEmpty()) {
                likelyCause = null;
            } else {
                Map<String, Object> lc = new LinkedHashMap<>();
                lc.put("entityId", hypotheses.get(0).get("candidateEntityId"));
                lc.put("causalRole", hypotheses.get(0).get("causalRole"));
                lc.put("summary", "Inconclusive due to collector health degradation, missing signals, or contradictory effects");
                if (!advisorySimilar.isEmpty()) {
                    lc.put("advisorySimilarIncidents", advisorySimilar);
                }
                if (!relevantChanges.isEmpty()) {
                    lc.put("supportingChangeFacts", summarizeChanges(relevantChanges));
                }
                likelyCause = Map.copyOf(lc);
            }
        } else {
            outcome = "CONCLUDED";
            confidence = "HIGH";
            Map<String, Object> lc = new LinkedHashMap<>();
            lc.put("entityId", hypotheses.get(0).get("candidateEntityId"));
            lc.put("causalRole", hypotheses.get(0).get("causalRole"));
            lc.put("summary", "Evidenced upstream/primary fault corroborated by incident telemetry");
            if (!advisorySimilar.isEmpty()) {
                lc.put("advisorySimilarIncidents", advisorySimilar);
            }
            if (!relevantChanges.isEmpty()) {
                lc.put("supportingChangeFacts", summarizeChanges(relevantChanges));
            }
            likelyCause = Map.copyOf(lc);
        }

        List<String> alertStateDigest = linkedAlerts.stream()
                .map(a -> a.alertId() + ":" + a.lifecycleState() + ":" + a.semanticState())
                .sorted()
                .toList();
        List<String> collectorDigest = collectorMap.entrySet().stream()
                .map(e -> e.getKey() + ":" + e.getValue().status())
                .sorted()
                .toList();
        List<String> freshEdgeDigest = freshEdges.stream()
                .map(e -> e.edgeId() + ":" + e.observedAt() + ":" + e.confidence())
                .sorted()
                .toList();
        List<String> impactDigest = impactedServices.stream()
                .map(m -> m.get("serviceId") + ":" + m.get("semanticState") + ":" + m.get("redundancyStatus"))
                .sorted()
                .toList();
        List<String> similarDigest = advisorySimilar.stream()
                .map(m -> m.get("incidentId") + ":" + m.get("similarityScore") + ":" + m.get("rcaStatus"))
                .sorted()
                .toList();
        byte[] evidenceHash = sha256(
                incidentId + "|" + supportingRefs + "|" + contradictingRefs + "|"
                        + missingRefs + "|" + alertStateDigest + "|" + collectorDigest
                        + "|" + freshEdgeDigest + "|" + impactDigest + "|" + similarDigest);
        Optional<RcaInvestigation> existingInv = rcaRepo.findByTenantAndIncident(tenantId, incidentId);
        if (existingInv.isPresent()) {
            List<RcaRevision> priorRevs = rcaRepo.listRevisions(tenantId, existingInv.get().rcaId());
            for (RcaRevision prior : priorRevs) {
                if (RULE_SET_VERSION.equals(prior.ruleSetVersion())
                        && Arrays.equals(prior.evidenceSetHash(), evidenceHash)) {
                    return prior;
                }
            }
        }
        UUID rcaId = existingInv.map(RcaInvestigation::rcaId).orElseGet(UuidV7::generate);
        int nextRev = existingInv.map(i -> (i.currentRevisionNo() == null ? 0 : i.currentRevisionNo()) + 1).orElse(1);

        if (existingInv.isEmpty()) {
            rcaRepo.insertInvestigation(new RcaInvestigation(
                    rcaId, tenantId, incidentId, outcome, nextRev, 1L, now, now));
        } else {
            rcaRepo.updateInvestigation(tenantId, rcaId, outcome, nextRev, now);
        }

        RcaRevision revision = new RcaRevision(
                rcaId, tenantId, nextRev, outcome, likelyCause, confidence,
                hypotheses, supportingRefs, contradictingRefs, missingRefs,
                impactedServices, ENGINE_VERSION, RULE_SET_VERSION, evidenceHash, now);
        rcaRepo.insertRevision(revision);

        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, null, null, null,
                "CONCLUDED".equals(outcome) ? "CONCLUDED" : "INCONCLUSIVE",
                null, null, incident.version(), now);
        return revision;
    }

    @Transactional
    public RcaRevision rerunByRcaId(UUID tenantId, UUID rcaId, String actorId) {
        tenants.requireExists(tenantId);
        RcaInvestigation inv = rcaRepo.findByTenantAndId(tenantId, rcaId)
                .orElseThrow(() -> new DomainException("RCA_NOT_FOUND", "RCA investigation not found"));
        return evaluateIncidentRca(tenantId, inv.incidentId(), actorId);
    }

    public RcaInvestigation getByIncident(UUID tenantId, UUID incidentId) {
        tenants.requireExists(tenantId);
        return rcaRepo.findByTenantAndIncident(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("RCA_NOT_FOUND", "RCA investigation not found for incident"));
    }

    public List<RcaRevision> listRevisions(UUID tenantId, UUID rcaId) {
        tenants.requireExists(tenantId);
        return rcaRepo.listRevisions(tenantId, rcaId);
    }

    public RcaRevision getRevision(UUID tenantId, UUID rcaId, int revisionNo) {
        tenants.requireExists(tenantId);
        return rcaRepo.findRevision(tenantId, rcaId, revisionNo)
                .orElseThrow(() -> new DomainException("RCA_NOT_FOUND", "RCA revision not found"));
    }

    @Transactional
    public RcaFeedback submitFeedback(
            UUID tenantId,
            UUID rcaId,
            int revisionNo,
            String verdict,
            String reasonCode,
            String note,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        getRevision(tenantId, rcaId, revisionNo);
        RcaFeedback fb = new RcaFeedback(
                UuidV7.generate(), tenantId, rcaId, revisionNo, verdict, reasonCode, note,
                actorId == null ? "system" : actorId, Instant.now(clock));
        rcaRepo.saveFeedback(fb);
        return fb;
    }

    /**
     * Strictly advisory Similar Incident Memory lookup per Platform_19 PRD-OIV-007:
     * historical matches score entity/root overlap + concluded RCA quality and exclude rejected
     * causal history, never acting as current causal authority.
     */
    private static final Duration SIMILAR_LOOKBACK = Duration.ofDays(90);

    private List<Map<String, Object>> findAdvisorySimilarIncidents(
            UUID tenantId,
            UUID currentIncidentId,
            Set<UUID> entitySet,
            Instant now
    ) {
        if (entitySet.isEmpty()) {
            return List.of();
        }
        List<Incident> candidates = incidentRepo.listByTenant(tenantId, null, null, null, 50, 0L);
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        Instant freshnessCutoff = now.minus(SIMILAR_LOOKBACK);
        List<Map<String, Object>> matches = new ArrayList<>();
        for (Incident hist : candidates) {
            if (currentIncidentId.equals(hist.incidentId())) {
                continue;
            }
            if (!"RESOLVED".equals(hist.state()) && !"CLOSED".equals(hist.state())) {
                continue;
            }
            Instant histTimestamp = hist.resolvedAt() != null ? hist.resolvedAt() : hist.updatedAt();
            if (histTimestamp != null && histTimestamp.isBefore(freshnessCutoff)) {
                continue;
            }
            Optional<RcaInvestigation> histInv = rcaRepo.findByTenantAndIncident(tenantId, hist.incidentId());
            if (histInv.isPresent()) {
                List<RcaFeedback> histFb = rcaRepo.listFeedback(tenantId, histInv.get().rcaId());
                if (histFb != null && !histFb.isEmpty()
                        && histFb.stream().anyMatch(f -> "REJECT".equalsIgnoreCase(f.verdict()))
                        && histFb.stream().noneMatch(f -> "ACCEPT".equalsIgnoreCase(f.verdict()))) {
                    continue;
                }
            }
            List<UUID> histAlerts = incidentRepo.listLinkedAlertIds(tenantId, hist.incidentId());
            int overlap = 0;
            for (UUID aid : histAlerts) {
                Optional<AlertCurrent> alert = alertRepo.findByTenantAndId(tenantId, aid);
                if (alert.isPresent() && entitySet.contains(alert.get().entityId())) {
                    overlap++;
                }
            }
            boolean rootMatch = false;
            if (hist.correlationKey() != null && hist.correlationKey().startsWith("root:")) {
                try {
                    UUID rootId = UUID.fromString(hist.correlationKey().substring("root:".length()));
                    if (entitySet.contains(rootId)) {
                        rootMatch = true;
                        if (overlap == 0) {
                            overlap = 1;
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (overlap > 0) {
                List<String> factors = new ArrayList<>();
                int score = Math.min(60, overlap * 30);
                factors.add("entity_overlap:" + overlap);
                if (rootMatch) {
                    score += 20;
                    factors.add("root_entity_match");
                }
                if ("CONCLUDED".equals(hist.rcaStatus())) {
                    score += 20;
                    factors.add("concluded_historical_rca");
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("incidentId", hist.incidentId().toString());
                item.put("state", hist.state());
                item.put("rcaStatus", hist.rcaStatus());
                item.put("matchedEntityCount", overlap);
                item.put("similarityScore", Math.min(100, score));
                item.put("matchingFactors", List.copyOf(factors));
                if (hist.resolvedAt() != null && hist.openedAt() != null && !hist.resolvedAt().isBefore(hist.openedAt())) {
                    item.put("restorationTimeSeconds", Duration.between(hist.openedAt(), hist.resolvedAt()).getSeconds());
                }
                item.put("advisoryOnly", true);
                item.put("causalAuthority", false);
                matches.add(item);
            }
        }
        matches.sort(Comparator.<Map<String, Object>>comparingInt(
                m -> ((Number) m.getOrDefault("similarityScore", 0)).intValue()).reversed()
                .thenComparing(m -> String.valueOf(m.get("incidentId"))));
        if (matches.size() > 5) {
            return List.copyOf(matches.subList(0, 5));
        }
        return List.copyOf(matches);
    }

    private static List<Map<String, Object>> summarizeChanges(List<ExternalChangeFact> changes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ExternalChangeFact ch : changes) {
            if (ch == null || ch.changeId() == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("changeId", ch.changeId().toString());
            row.put("sourceType", ch.sourceType() != null && !ch.sourceType().isBlank() ? ch.sourceType() : "EXTERNAL");
            row.put("changeType", ch.changeType() != null && !ch.changeType().isBlank() ? ch.changeType() : "UNKNOWN");
            row.put("result", ch.result() != null && !ch.result().isBlank() ? ch.result() : "UNKNOWN");
            if (ch.eventTime() != null) {
                row.put("eventTime", ch.eventTime().toString());
            }
            if (ch.quality() != null && !ch.quality().isBlank()) {
                row.put("quality", ch.quality());
            }
            row.put("temporalCorrelationOnly", true);
            row.put("causalProof", false);
            out.add(Map.copyOf(row));
            if (out.size() >= 5) {
                break;
            }
        }
        return List.copyOf(out);
    }

    private static int severityWeight(List<AlertCurrent> list) {
        int max = 0;
        for (AlertCurrent a : list) {
            int w = switch (a.severity()) {
                case "CRITICAL" -> 50;
                case "MAJOR" -> 30;
                case "MINOR" -> 20;
                case "WARNING" -> 10;
                default -> 5;
            };
            max = Math.max(max, w);
        }
        return max;
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record ScoredCandidate(
            UUID entityId,
            List<AlertCurrent> alerts,
            int score,
            long observedDownstreamImpact,
            long missingDownstreamEffects
    ) {
    }
}
