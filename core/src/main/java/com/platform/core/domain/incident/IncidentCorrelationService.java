package com.platform.core.domain.incident;

import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic alert correlation, incident grouping, deduplication, and full OP-INC-* lifecycle service
 * (Platform_17 §15.4, Platform_22 §4.1 & §15.8).
 */
@Service
public class IncidentCorrelationService {

    private static final Duration REOPEN_MAX_AGE = Duration.ofDays(7);
    private static final Set<String> VALID_PRIORITIES = Set.of("P1", "P2", "P3", "P4");

    private final TenantService tenants;
    private final AlertCurrentRepository alertRepo;
    private final IncidentRepository incidentRepo;
    private final TopologyDependencyRepository topologyRepo;
    private final Clock clock;

    @Autowired
    public IncidentCorrelationService(
            TenantService tenants,
            AlertCurrentRepository alertRepo,
            IncidentRepository incidentRepo,
            TopologyDependencyRepository topologyRepo
    ) {
        this(tenants, alertRepo, incidentRepo, topologyRepo, Clock.systemUTC());
    }

    IncidentCorrelationService(
            TenantService tenants,
            AlertCurrentRepository alertRepo,
            IncidentRepository incidentRepo,
            TopologyDependencyRepository topologyRepo,
            Clock clock
    ) {
        this.tenants = tenants;
        this.alertRepo = alertRepo;
        this.incidentRepo = incidentRepo;
        this.topologyRepo = topologyRepo;
        this.clock = clock;
    }

    /**
     * Deterministically correlates unlinked open alerts across topology/dependency edges and
     * entity scope, grouping symptoms with upstream root candidates into deduplicated incidents.
     */
    private static final int MAX_CORRELATION_PAGES = 10;

    @Transactional("transactionManager")
    public List<Incident> correlateOpenAlerts(UUID tenantId, String actorId) {
        tenants.requireExists(tenantId);
        Instant now = Instant.now(clock);
        List<AlertCurrent> tenantAlerts = new ArrayList<>();
        for (int p = 0; p < MAX_CORRELATION_PAGES; p++) {
            long offset = (long) p * PageResult.MAX_LIMIT;
            List<AlertCurrent> slice = alertRepo.listFiltered(
                    tenantId, null, null, null, null, null, null, null, PageResult.MAX_LIMIT, offset);
            tenantAlerts.addAll(slice);
            if (slice.size() < PageResult.MAX_LIMIT) {
                break;
            }
        }

        List<AlertCurrent> activeAlerts = tenantAlerts.stream()
                .filter(a -> !"CLOSED".equalsIgnoreCase(a.lifecycleState())
                        && !"RESOLVED".equalsIgnoreCase(a.lifecycleState()))
                .toList();
        if (activeAlerts.isEmpty()) {
            return List.of();
        }

        List<EntityDependencyEdge> freshEdges = topologyRepo.listActiveEdges(tenantId).stream()
                .filter(e -> e.isFreshAt(now) && !"LOW".equals(e.confidence()))
                .toList();

        // Map dst(upstream) <- src(downstream) for DEPENDS_ON / HOSTED_ON; also UPSTREAM_OF means src -> dst.
        Map<UUID, Set<UUID>> upstreamByEntity = new HashMap<>();
        for (EntityDependencyEdge e : freshEdges) {
            if ("DEPENDS_ON".equals(e.relationship()) || "HOSTED_ON".equals(e.relationship())) {
                upstreamByEntity.computeIfAbsent(e.srcEntityId(), k -> new HashSet<>()).add(e.dstEntityId());
            } else if ("UPSTREAM_OF".equals(e.relationship()) || "SERVES".equals(e.relationship())) {
                upstreamByEntity.computeIfAbsent(e.dstEntityId(), k -> new HashSet<>()).add(e.srcEntityId());
            }
        }

        Set<UUID> alertedEntities = new HashSet<>();
        for (AlertCurrent a : activeAlerts) {
            alertedEntities.add(a.entityId());
        }

        // Resolve canonical root entity for each alerted entity within active fault subgraph,
        // separating pure monitoring/collector-gap alerts from operational fault clusters.
        Map<UUID, Instant> earliestOperationalByEntity = new HashMap<>();
        Set<UUID> operationalAlertedEntities = new HashSet<>();
        for (AlertCurrent a : activeAlerts) {
            if (!isMonitoringGapOrExpected(a)) {
                operationalAlertedEntities.add(a.entityId());
                earliestOperationalByEntity.merge(a.entityId(), a.firstFiredAt(),
                        (x, y) -> x.isBefore(y) ? x : y);
            }
        }
        Set<UUID> candidatePool = operationalAlertedEntities.isEmpty() ? alertedEntities : operationalAlertedEntities;

        Map<String, List<AlertCurrent>> grouped = new LinkedHashMap<>();
        for (AlertCurrent alert : activeAlerts) {
            if (alert.incidentId() != null) {
                continue; // Already correlated
            }
            boolean monitoringOnly = isMonitoringGap(alert)
                    && !operationalAlertedEntities.contains(alert.entityId());
            UUID rootEntity = resolveRootCandidate(
                    alert.entityId(), upstreamByEntity, candidatePool, earliestOperationalByEntity);
            String corrKey = (monitoringOnly ? "monitoring:" : "root:") + rootEntity;
            grouped.computeIfAbsent(corrKey, k -> new ArrayList<>()).add(alert);
        }

        List<Incident> touched = new ArrayList<>();
        for (Map.Entry<String, List<AlertCurrent>> group : grouped.entrySet()) {
            String corrKey = group.getKey();
            List<AlertCurrent> clusterAlerts = group.getValue();
            Optional<Incident> existing = incidentRepo.findOpenByCorrelationKeyForUpdate(tenantId, corrKey);

            Incident targetIncident;
            boolean mergedIntoExisting = false;
            if (existing.isPresent()) {
                targetIncident = existing.get();
                mergedIntoExisting = true;
            } else {
                UUID incId = UuidV7.generate();
                String priority = highestPriority(clusterAlerts);
                UUID rootEntity = UUID.fromString(corrKey.substring(corrKey.indexOf(':') + 1));
                String title = corrKey.startsWith("monitoring:")
                        ? "Monitoring gap incident on scope " + rootEntity
                        : "Correlated operational incident on scope " + rootEntity;
                Incident candidate = new Incident(
                        incId,
                        tenantId,
                        corrKey,
                        title,
                        "OPEN",
                        priority,
                        null,
                        Map.of("rootEntityId", rootEntity.toString(), "alertCount", clusterAlerts.size()),
                        "PENDING",
                        "NONE",
                        now,
                        null,
                        null,
                        null,
                        1L,
                        now,
                        now
                );
                if (incidentRepo.insertIfNoOpenConflict(candidate)) {
                    appendEvent(tenantId, incId, "CREATED", actorId, "Correlated " + clusterAlerts.size() + " alerts", now,
                            Map.of("correlationKey", corrKey));
                    targetIncident = candidate;
                } else {
                    targetIncident = incidentRepo.findOpenByCorrelationKeyForUpdate(tenantId, corrKey)
                            .orElseThrow(() -> new DomainException("RESOURCE_CONFLICT",
                                    "Concurrent incident correlation race unresolved for " + corrKey));
                    mergedIntoExisting = true;
                }
            }

            for (AlertCurrent alert : clusterAlerts) {
                linkAlertInternal(tenantId, targetIncident.incidentId(), alert.alertId(), actorId, now);
                if (mergedIntoExisting) {
                    appendEvent(tenantId, targetIncident.incidentId(), "ALERT_LINKED", actorId,
                            "Correlated alert " + alert.alertId(), now, Map.of("alertId", alert.alertId().toString()));
                }
            }
            if (mergedIntoExisting) {
                String clusterPrio = highestPriority(clusterAlerts);
                String upgradedPrio = higherPriority(targetIncident.priority(), clusterPrio);
                String priorityArg = upgradedPrio.equals(targetIncident.priority()) ? null : upgradedPrio;
                incidentRepo.updateIncidentStateWithVersionCheck(
                        tenantId, targetIncident.incidentId(), null, priorityArg, null,
                        "PENDING", null, null, targetIncident.version(), now);
                targetIncident = incidentRepo.findByTenantAndId(tenantId, targetIncident.incidentId())
                        .orElse(targetIncident);
            }
            touched.add(targetIncident);
        }
        return touched;
    }

    @Transactional("transactionManager")
    public Incident createManual(
            UUID tenantId,
            String title,
            String priority,
            List<UUID> linkedAlertIds,
            String reason,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        if (title == null || title.isBlank() || title.trim().length() > 240) {
            throw new DomainException("VALIDATION_FAILED", "title must be 1..240 characters");
        }
        String prio = normalizePriority(priority == null ? "P2" : priority);
        Instant now = Instant.now(clock);
        UUID incId = UuidV7.generate();
        Incident inc = new Incident(
                incId, tenantId, "manual:" + incId, title.trim(), "OPEN", prio,
                null, Map.of(), "PENDING", "NONE", now, null, null, null, 1L, now, now);
        incidentRepo.insert(inc);
        appendEvent(tenantId, incId, "CREATED", actorId, reason, now, Map.of("manual", true));
        long curVer = 1L;
        if (linkedAlertIds != null) {
            for (UUID aid : linkedAlertIds) {
                Incident afterLink = linkAlert(tenantId, incId, curVer, aid, actorId, reason);
                curVer = afterLink.version();
            }
        }
        return incidentRepo.findByTenantAndId(tenantId, incId).orElse(inc);
    }

    public Incident get(UUID tenantId, UUID incidentId) {
        tenants.requireExists(tenantId);
        return incidentRepo.findByTenantAndId(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("INCIDENT_NOT_FOUND", "Incident not found"));
    }

    public List<Incident> list(UUID tenantId, String state, String priority, String ownerRef, Integer limit, Integer page) {
        tenants.requireExists(tenantId);
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        return incidentRepo.listByTenant(tenantId, state, priority, ownerRef, normLimit, PageResult.offset(normPage, normLimit));
    }

    public List<IncidentEvent> listEvents(UUID tenantId, UUID incidentId) {
        tenants.requireExists(tenantId);
        get(tenantId, incidentId);
        return incidentRepo.listEvents(tenantId, incidentId).stream()
                .map(IncidentFlightRecorderService::stripEmbeddedSnapshot)
                .toList();
    }

    @Transactional
    public Incident acknowledge(UUID tenantId, UUID incidentId, long expectedVersion, String actorId, String reason) {
        Incident current = requireForUpdate(tenantId, incidentId, expectedVersion);
        if ("CLOSED".equals(current.state()) || "RESOLVED".equals(current.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cannot acknowledge incident in state " + current.state());
        }
        Instant now = Instant.now(clock);
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, "ACKNOWLEDGED", null, null, null, null, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "ACKNOWLEDGED", actorId, reason, now, Map.of());
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional
    public Incident assign(UUID tenantId, UUID incidentId, long expectedVersion, String ownerRef, String actorId, String reason) {
        if (ownerRef == null || ownerRef.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "ownerRef is required");
        }
        Incident current = requireForUpdate(tenantId, incidentId, expectedVersion);
        if ("CLOSED".equals(current.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cannot assign CLOSED incident");
        }
        Instant now = Instant.now(clock);
        String nextState = "OPEN".equals(current.state()) ? "INVESTIGATING" : current.state();
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, nextState, null, ownerRef.trim(), null, null, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "ASSIGNED", actorId, reason, now, Map.of("ownerRef", ownerRef.trim()));
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional
    public Incident setPriority(UUID tenantId, UUID incidentId, long expectedVersion, String priority, String actorId, String reason) {
        String prio = normalizePriority(priority);
        Incident current = requireForUpdate(tenantId, incidentId, expectedVersion);
        if ("CLOSED".equals(current.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cannot change priority on CLOSED incident");
        }
        Instant now = Instant.now(clock);
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, null, prio, null, null, null, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "PRIORITY_CHANGED", actorId, reason, now, Map.of("priority", prio));
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional
    public Incident addNote(UUID tenantId, UUID incidentId, long expectedVersion, String note, String actorId) {
        if (note == null || note.isBlank() || note.trim().length() > 4000) {
            throw new DomainException("VALIDATION_FAILED", "note must be 1..4000 characters");
        }
        requireForUpdate(tenantId, incidentId, expectedVersion);
        Instant now = Instant.now(clock);
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, null, null, null, null, null, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "NOTE", actorId, note.trim(), now, Map.of());
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional("transactionManager")
    public Incident linkAlert(UUID tenantId, UUID incidentId, long expectedVersion, UUID alertId, String actorId, String reason) {
        Incident inc = requireForUpdate(tenantId, incidentId, expectedVersion);
        if ("CLOSED".equals(inc.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cannot link alerts to CLOSED incident");
        }
        Optional<UUID> existingInc = incidentRepo.findActiveIncidentForAlert(tenantId, alertId);
        if (existingInc.isPresent() && !existingInc.get().equals(incidentId)) {
            throw new DomainException("ALERT_ALREADY_LINKED_ELSEWHERE", "Alert is actively linked to another incident");
        }
        Instant now = Instant.now(clock);
        linkAlertInternal(tenantId, incidentId, alertId, actorId, now);
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, null, null, null, null, null, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "ALERT_LINKED", actorId, reason, now, Map.of("alertId", alertId.toString()));
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional("transactionManager")
    public Incident unlinkAlert(UUID tenantId, UUID incidentId, long expectedVersion, UUID alertId, String actorId, String reason) {
        requireForUpdate(tenantId, incidentId, expectedVersion);
        int removed = incidentRepo.unlinkAlert(tenantId, incidentId, alertId);
        if (removed == 0) {
            throw new DomainException("LINK_NOT_FOUND", "Active alert link not found on incident");
        }
        Instant now = Instant.now(clock);
        Optional<AlertCurrent> alertOpt = alertRepo.findByTenantAndIdForUpdate(tenantId, alertId);
        if (alertOpt.isPresent()) {
            AlertCurrent a = alertOpt.get();
            alertRepo.updateAlertWithExpectedVersion(new AlertCurrent(
                    a.alertId(), a.tenantId(), a.alertKey(), a.entityId(), a.policyId(), a.policyVersionNo(),
                    a.semanticState(), a.severity(), a.confidence(), a.lifecycleState(), a.assigneeRef(),
                    a.ackedBy(), a.ackedAt(), a.overlayFlags(), a.occurrenceCount(), a.firstFiredAt(),
                    a.lastEvaluatedAt(), a.evidenceRef(), null, a.version() + 1L, a.createdAt(), now
            ), a.version());
        }
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, null, null, null, null, null, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "ALERT_UNLINKED", actorId, reason, now, Map.of("alertId", alertId.toString()));
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional
    public Incident resolve(
            UUID tenantId,
            UUID incidentId,
            long expectedVersion,
            String actorId,
            String reason,
            boolean manualOverride,
            List<String> evidenceRefs
    ) {
        if (reason == null || reason.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "reason is required to resolve incident");
        }
        Incident current = requireForUpdate(tenantId, incidentId, expectedVersion);
        if ("CLOSED".equals(current.state())) {
            throw new DomainException("INVALID_TRANSITION", "CLOSED incident cannot transition to RESOLVED");
        }
        List<UUID> linked = incidentRepo.listLinkedAlertIds(tenantId, incidentId);
        if (!manualOverride) {
            for (UUID aid : linked) {
                Optional<AlertCurrent> a = alertRepo.findByTenantAndId(tenantId, aid);
                if (a.isPresent()
                        && !"RESOLVED".equals(a.get().lifecycleState())
                        && !"CLOSED".equals(a.get().lifecycleState())) {
                    throw new DomainException("RECOVERY_NOT_QUALIFIED",
                            "Linked alert " + aid + " has not recovered; provide manual override or await recovery");
                }
            }
        }
        Instant now = Instant.now(clock);
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, "RESOLVED", null, null, null, now, null, expectedVersion, now);
        appendEvent(tenantId, incidentId, "RESOLVED", actorId, reason.trim(), now,
                Map.of("manualOverride", manualOverride, "evidenceRefs", evidenceRefs == null ? List.of() : evidenceRefs));
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional
    public Incident close(UUID tenantId, UUID incidentId, long expectedVersion, String actorId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "reason is required to close incident");
        }
        Incident current = requireForUpdate(tenantId, incidentId, expectedVersion);
        if (!"RESOLVED".equals(current.state()) && !"CLOSED".equals(current.state())) {
            throw new DomainException("INVALID_TRANSITION", "Incident must be RESOLVED before CLOSE");
        }
        Instant now = Instant.now(clock);
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, incidentId, "CLOSED", null, null, null, null, now, expectedVersion, now);
        appendEvent(tenantId, incidentId, "CLOSED", actorId, reason.trim(), now, Map.of());
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional("transactionManager")
    public Incident reopen(UUID tenantId, UUID incidentId, long expectedVersion, String actorId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new DomainException("VALIDATION_FAILED", "reason is required to reopen incident");
        }
        Incident current = requireForUpdate(tenantId, incidentId, expectedVersion);
        if (!"RESOLVED".equals(current.state()) && !"CLOSED".equals(current.state())) {
            throw new DomainException("INVALID_TRANSITION", "Only RESOLVED or CLOSED incidents may be reopened");
        }
        Instant closedOrResolved = current.closedAt() != null ? current.closedAt() : current.resolvedAt();
        Instant now = Instant.now(clock);
        if (closedOrResolved != null && Duration.between(closedOrResolved, now).compareTo(REOPEN_MAX_AGE) > 0) {
            throw new DomainException("REOPEN_WINDOW_EXPIRED", "Incident reopen window of 7 days has expired");
        }
        try {
            incidentRepo.updateIncidentStateWithVersionCheck(
                    tenantId, incidentId, "INVESTIGATING", null, null, null, null, null, expectedVersion, now);
        } catch (DuplicateKeyException conflict) {
            throw new DomainException("RESOURCE_CONFLICT",
                    "An active incident with the same correlation key already exists");
        }
        appendEvent(tenantId, incidentId, "REOPENED", actorId, reason.trim(), now, Map.of());
        return incidentRepo.findByTenantAndId(tenantId, incidentId).orElseThrow();
    }

    @Transactional("transactionManager")
    public Incident merge(
            UUID tenantId,
            UUID survivorId,
            long expectedVersion,
            List<UUID> sourceIncidentIds,
            String actorId,
            String reason
    ) {
        if (sourceIncidentIds == null || sourceIncidentIds.isEmpty()) {
            throw new DomainException("VALIDATION_FAILED", "sourceIncidentIds is required");
        }
        Incident survivor = requireForUpdate(tenantId, survivorId, expectedVersion);
        if ("CLOSED".equals(survivor.state())) {
            throw new DomainException("INVALID_TRANSITION", "Survivor incident cannot be CLOSED");
        }
        Instant now = Instant.now(clock);
        for (UUID srcId : sourceIncidentIds) {
            if (srcId.equals(survivorId)) {
                throw new DomainException("MERGE_SOURCE_INVALID", "Cannot merge incident into itself");
            }
            Incident src = incidentRepo.findByTenantAndIdForUpdate(tenantId, srcId)
                    .orElseThrow(() -> new DomainException("MERGE_SOURCE_INVALID", "Source incident not found"));
            if ("CLOSED".equals(src.state())) {
                throw new DomainException("MERGE_SOURCE_INVALID", "Cannot merge already CLOSED incident");
            }
            List<UUID> srcAlerts = incidentRepo.listLinkedAlertIds(tenantId, srcId);
            for (UUID aid : srcAlerts) {
                incidentRepo.unlinkAlert(tenantId, srcId, aid);
                linkAlertInternal(tenantId, survivorId, aid, actorId, now);
            }
            incidentRepo.updateIncidentStateWithVersionCheck(
                    tenantId, srcId, "CLOSED", null, null, null, now, now, src.version(), now);
            appendEvent(tenantId, srcId, "MERGED_INTO", actorId, reason, now, Map.of("survivorId", survivorId.toString()));
        }
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, survivorId, null, null, null, "PENDING", null, null, expectedVersion, now);
        appendEvent(tenantId, survivorId, "MERGE_RECEIVED", actorId, reason, now, Map.of("mergedCount", sourceIncidentIds.size()));
        return incidentRepo.findByTenantAndId(tenantId, survivorId).orElseThrow();
    }

    @Transactional("transactionManager")
    public List<Incident> split(
            UUID tenantId,
            UUID survivorId,
            long expectedVersion,
            List<UUID> alertIdsToMove,
            String newTitle,
            String actorId,
            String reason
    ) {
        if (alertIdsToMove == null || alertIdsToMove.isEmpty()) {
            throw new DomainException("VALIDATION_FAILED", "alertIds is required for split");
        }
        Incident survivor = requireForUpdate(tenantId, survivorId, expectedVersion);
        Set<UUID> linked = new HashSet<>(incidentRepo.listLinkedAlertIds(tenantId, survivorId));
        for (UUID aid : alertIdsToMove) {
            if (!linked.contains(aid)) {
                throw new DomainException("SPLIT_ALERT_NOT_LINKED", "Alert " + aid + " is not linked to survivor");
            }
        }
        Instant now = Instant.now(clock);
        UUID splitId = UuidV7.generate();
        Incident created = new Incident(
                splitId, tenantId, "split:" + splitId,
                (newTitle == null || newTitle.isBlank()) ? survivor.title() + " (Split)" : newTitle.trim(),
                "OPEN", survivor.priority(), survivor.ownerRef(), Map.of("splitFrom", survivorId.toString()),
                "PENDING", "NONE", now, null, null, null, 1L, now, now);
        incidentRepo.insert(created);
        for (UUID aid : alertIdsToMove) {
            incidentRepo.unlinkAlert(tenantId, survivorId, aid);
            linkAlertInternal(tenantId, splitId, aid, actorId, now);
        }
        incidentRepo.updateIncidentStateWithVersionCheck(
                tenantId, survivorId, null, null, null, null, null, null, expectedVersion, now);
        appendEvent(tenantId, survivorId, "SPLIT_CREATED", actorId, reason, now, Map.of("createdIncidentId", splitId.toString()));
        appendEvent(tenantId, splitId, "CREATED_FROM_SPLIT", actorId, reason, now, Map.of("survivorId", survivorId.toString()));
        return List.of(incidentRepo.findByTenantAndId(tenantId, survivorId).orElse(survivor), created);
    }

    private void linkAlertInternal(UUID tenantId, UUID incidentId, UUID alertId, String actorId, Instant now) {
        incidentRepo.linkAlert(incidentId, alertId, tenantId, now, actorId == null ? "system" : actorId);
        alertRepo.findByTenantAndIdForUpdate(tenantId, alertId).ifPresent(a -> {
            AlertCurrent updated = new AlertCurrent(
                    a.alertId(), tenantId, a.alertKey(), a.entityId(), a.policyId(), a.policyVersionNo(),
                    a.semanticState(), a.severity(), a.confidence(), a.lifecycleState(), a.assigneeRef(),
                    a.ackedBy(), a.ackedAt(), a.overlayFlags(), a.occurrenceCount(), a.firstFiredAt(),
                    a.lastEvaluatedAt(), a.evidenceRef(), incidentId, a.version() + 1L, a.createdAt(), now);
            alertRepo.updateAlertWithExpectedVersion(updated, a.version());
        });
    }

    private UUID resolveRootCandidate(
            UUID entityId,
            Map<UUID, Set<UUID>> upstreamByEntity,
            Set<UUID> alertedEntities,
            Map<UUID, Instant> earliestByEntity
    ) {
        UUID current = entityId;
        Set<UUID> visited = new HashSet<>();
        visited.add(current);
        while (true) {
            Set<UUID> parents = upstreamByEntity.getOrDefault(current, Set.of());
            List<UUID> sortedParents = new ArrayList<>();
            for (UUID p : parents) {
                if (alertedEntities.contains(p) && !visited.contains(p)) {
                    sortedParents.add(p);
                }
            }
            if (sortedParents.isEmpty()) {
                return current;
            }
            sortedParents.sort(java.util.Comparator
                    .<UUID, Instant>comparing(p -> earliestByEntity.getOrDefault(p, Instant.MAX))
                    .thenComparing(UUID::toString));
            UUID nextAlerted = sortedParents.get(0);
            visited.add(nextAlerted);
            current = nextAlerted;
        }
    }

    private static boolean isMonitoringGap(AlertCurrent alert) {
        if (alert == null || alert.semanticState() == null) {
            return false;
        }
        return switch (alert.semanticState().toUpperCase(Locale.ROOT)) {
            case "MONITORING_DEGRADED", "STALE", "NO_DATA", "UNKNOWN" -> true;
            default -> false;
        };
    }

    private static boolean isMonitoringGapOrExpected(AlertCurrent alert) {
        return isMonitoringGap(alert)
                || (alert != null && "EXPECTED_STATE".equalsIgnoreCase(alert.semanticState()));
    }

    private Incident requireForUpdate(UUID tenantId, UUID incidentId, long expectedVersion) {
        tenants.requireExists(tenantId);
        Incident inc = incidentRepo.findByTenantAndIdForUpdate(tenantId, incidentId)
                .orElseThrow(() -> new DomainException("INCIDENT_NOT_FOUND", "Incident not found"));
        if (inc.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Incident version conflict");
        }
        return inc;
    }

    private void appendEvent(
            UUID tenantId,
            UUID incidentId,
            String type,
            String actor,
            String reason,
            Instant occurredAt,
            Map<String, Object> detail
    ) {
        long seq = incidentRepo.nextSeqForIncident(tenantId, incidentId);
        incidentRepo.appendEvent(new IncidentEvent(
                UuidV7.generate(), tenantId, incidentId, seq, type,
                actor == null ? "system" : actor, reason, detail, occurredAt));
    }

    private static String normalizePriority(String priority) {
        String p = priority == null ? "" : priority.trim().toUpperCase(Locale.ROOT);
        if (!VALID_PRIORITIES.contains(p)) {
            throw new DomainException("VALIDATION_FAILED", "priority must be P1, P2, P3, or P4");
        }
        return p;
    }

    private static String highestPriority(List<AlertCurrent> alerts) {
        boolean anyMajor = false;
        for (AlertCurrent a : alerts) {
            if ("EXPECTED_STATE".equalsIgnoreCase(a.semanticState())) {
                continue;
            }
            if ("CRITICAL".equalsIgnoreCase(a.severity())) {
                return "P1";
            }
            if ("MAJOR".equalsIgnoreCase(a.severity())) {
                anyMajor = true;
            }
        }
        return anyMajor ? "P2" : "P3";
    }

    private static String higherPriority(String a, String b) {
        return priorityRank(a) <= priorityRank(b) ? a : b;
    }

    private static int priorityRank(String p) {
        if (p == null) {
            return 9;
        }
        return switch (p.toUpperCase(Locale.ROOT)) {
            case "P1" -> 1;
            case "P2" -> 2;
            case "P3" -> 3;
            default -> 4;
        };
    }
}
