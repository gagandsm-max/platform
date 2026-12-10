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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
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

    private final TenantService tenants;
    private final IncidentRepository incidentRepo;
    private final AlertCurrentRepository alertRepo;
    private final RcaRepository rcaRepo;
    private final TopologyDependencyRepository topologyRepo;
    private final CollectorHealthPort collectorPort;
    private final ServiceImpactService serviceImpactService;
    private final Clock clock;

    @Autowired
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
                serviceImpactService, Clock.systemUTC());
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
        this.tenants = tenants;
        this.incidentRepo = incidentRepo;
        this.alertRepo = alertRepo;
        this.rcaRepo = rcaRepo;
        this.topologyRepo = topologyRepo;
        this.collectorPort = collectorPort;
        this.serviceImpactService = serviceImpactService;
        this.clock = clock;
    }

    @Transactional("transactionManager")
    public RcaRevision evaluateIncidentRca(UUID tenantId, UUID incidentId, String actorId) {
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
        List<EntityDependencyEdge> freshEdges = topologyRepo.listActiveEdges(tenantId).stream()
                .filter(e -> e.isFreshAt(now) && !"LOW".equals(e.confidence()))
                .toList();
        List<Map<String, Object>> impactedServices = serviceImpactService.assessImpactedServices(tenantId, entitySet);

        List<String> supportingRefs = new ArrayList<>();
        List<String> contradictingRefs = new ArrayList<>();
        List<String> missingRefs = new ArrayList<>();
        for (AlertCurrent a : linkedAlerts) {
            supportingRefs.add(a.evidenceRef());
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

        // Topology scoring: score each entity hypothesis by upstream precedence + severity + counterfactual downstream fit.
        Map<UUID, List<UUID>> downstreamByParent = new HashMap<>();
        for (EntityDependencyEdge e : freshEdges) {
            if ("DEPENDS_ON".equals(e.relationship()) || "HOSTED_ON".equals(e.relationship())) {
                downstreamByParent.computeIfAbsent(e.dstEntityId(), k -> new ArrayList<>()).add(e.srcEntityId());
            } else if ("UPSTREAM_OF".equals(e.relationship()) || "SERVES".equals(e.relationship())) {
                downstreamByParent.computeIfAbsent(e.srcEntityId(), k -> new ArrayList<>()).add(e.dstEntityId());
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
            for (AlertCurrent a : linkedAlerts) {
                byEntity.computeIfAbsent(a.entityId(), k -> new ArrayList<>()).add(a);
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
            for (ScoredCandidate cand : scored) {
                boolean isPrimary = cand.entityId().equals(primaryEntity);
                String role = isPrimary ? "PRIMARY_CAUSE"
                        : (downstreamByParent.getOrDefault(primaryEntity, List.of()).contains(cand.entityId())
                        ? "SYMPTOM"
                        : "CONTRIBUTING_CAUSE");
                if (cand.missingDownstreamEffects() > 0 && isPrimary && scored.size() == 1) {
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

        String outcome;
        String confidence;
        Map<String, Object> likelyCause;
        if (linkedAlerts.isEmpty() || hypotheses.isEmpty()
                || "MONITORING_FAILURE".equals(hypotheses.get(0).get("causalRole"))
                || !contradictingRefs.isEmpty()
                || !missingRefs.isEmpty()) {
            outcome = "INCONCLUSIVE";
            confidence = missingRefs.isEmpty() && contradictingRefs.isEmpty() ? "LOW" : "UNKNOWN";
            likelyCause = hypotheses.isEmpty() ? null : Map.of(
                    "entityId", hypotheses.get(0).get("candidateEntityId"),
                    "causalRole", hypotheses.get(0).get("causalRole"),
                    "summary", "Inconclusive due to collector health degradation, missing signals, or contradictory effects"
            );
        } else {
            outcome = "CONCLUDED";
            confidence = "HIGH";
            likelyCause = Map.of(
                    "entityId", hypotheses.get(0).get("candidateEntityId"),
                    "causalRole", hypotheses.get(0).get("causalRole"),
                    "summary", "Evidenced upstream/primary fault corroborated by incident telemetry"
            );
        }

        List<String> alertStateDigest = linkedAlerts.stream()
                .map(a -> a.alertId() + ":" + a.lifecycleState() + ":" + a.semanticState())
                .sorted()
                .toList();
        List<String> collectorDigest = collectorMap.entrySet().stream()
                .map(e -> e.getKey() + ":" + e.getValue().status())
                .sorted()
                .toList();
        byte[] evidenceHash = sha256(
                incidentId + "|" + supportingRefs + "|" + contradictingRefs + "|"
                        + missingRefs + "|" + alertStateDigest + "|" + collectorDigest);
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
