package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthDataQuality;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridItemDto;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * DAF-HLT operational health query service (Platform_17 §15.7, Platform_22 §5).
 * Evaluates collector health and telemetry quality BEFORE target state, preserves semantic
 * distinction across DOWN/DEGRADED/MONITORING_DEGRADED/STALE/UNKNOWN/NO_DATA/EXPECTED_STATE,
 * and never invents UP/DOWN when sources are empty or unreachable.
 */
@Service
public class HealthQueryService {

    public static final String SEMANTIC_UP = "UP";
    public static final String SEMANTIC_DOWN = "DOWN";
    public static final String SEMANTIC_DEGRADED = "DEGRADED";
    public static final String SEMANTIC_UNKNOWN = "UNKNOWN";
    public static final String SEMANTIC_NO_DATA = "NO_DATA";
    public static final String SEMANTIC_STALE = "STALE";
    public static final String SEMANTIC_MONITORING_DEGRADED = "MONITORING_DEGRADED";
    public static final String SEMANTIC_REDUNDANCY_LOST = "REDUNDANCY_LOST";
    public static final String SEMANTIC_SLA_DEGRADED = "SLA_DEGRADED";
    public static final String SEMANTIC_EXPECTED_STATE = "EXPECTED_STATE";

    public static final String COLLECTOR_UNKNOWN = CollectorHealthAssessment.UNKNOWN;
    public static final String FRESHNESS_FRESH = "FRESH";
    public static final String FRESHNESS_STALE = "STALE";
    public static final String FRESHNESS_MISSING = "MISSING";
    public static final String FRESHNESS_HISTORICAL = "HISTORICAL";
    public static final String FRESHNESS_MIXED = "MIXED";

    public static final String COVERAGE_FULL = "FULL";
    public static final String COVERAGE_PARTIAL = "PARTIAL";
    public static final String COVERAGE_NONE = "NONE";

    public static final String REASON_ALERT_EVIDENCE_UNAVAILABLE = "ALERT_EVIDENCE_UNAVAILABLE";
    public static final String REASON_TELEMETRY_EVALUATED = "TELEMETRY_EVALUATED";
    public static final String REASON_PARTIAL_TELEMETRY_COVERAGE = "PARTIAL_TELEMETRY_COVERAGE";
    public static final String REASON_TELEMETRY_SOURCE_UNAVAILABLE = "TELEMETRY_SOURCE_UNAVAILABLE";
    public static final String REASON_HISTORICAL_WINDOW_EVALUATED = "HISTORICAL_WINDOW_EVALUATED";
    public static final String REASON_EMPTY_SCOPE = "EMPTY_SCOPE";

    private static final int MAX_TOP_RISKS = 10;
    private static final Duration TELEMETRY_LOOKBACK = Duration.ofHours(24);
    private static final Set<String> NETWORK_TYPES = Set.of(
            "network_device", "network", "router", "switch", "firewall", "load_balancer", "wireless_controller");
    private static final Set<String> INFRA_TYPES = Set.of(
            "host", "server", "vm", "hypervisor", "storage", "database", "container", "infrastructure");

    private final TenantService tenants;
    private final EntityService entities;
    private final AlertCurrentRepository alerts;
    private final TelemetryHealthEvidencePort telemetryPort;
    private final CollectorHealthPort collectorHealthPort;
    private final MembershipRepository memberships;
    private final TopologyDependencyRepository topologyRepo;
    private final AlertPolicyRepository policyRepo;
    private final Clock clock;
    private final Duration freshnessThreshold;

    /** Legacy compatibility constructor when telemetry/alert stores are not injected. */
    public HealthQueryService(TenantService tenants, EntityService entities) {
        this(tenants, entities, null, null, null, null, Clock.systemUTC(), 300L, null, null);
    }

    public HealthQueryService(
            TenantService tenants,
            EntityService entities,
            AlertCurrentRepository alerts,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorHealthPort,
            MembershipRepository memberships,
            long freshnessSeconds
    ) {
        this(tenants, entities, alerts, telemetryPort, collectorHealthPort, memberships,
                Clock.systemUTC(), freshnessSeconds, null, null);
    }

    @Autowired
    public HealthQueryService(
            TenantService tenants,
            EntityService entities,
            AlertCurrentRepository alerts,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorHealthPort,
            MembershipRepository memberships,
            @Nullable TopologyDependencyRepository topologyRepo,
            @Nullable AlertPolicyRepository policyRepo,
            @Value("${platform.telemetry.read.freshness-threshold-seconds:300}") long freshnessSeconds
    ) {
        this(tenants, entities, alerts, telemetryPort, collectorHealthPort, memberships,
                Clock.systemUTC(), freshnessSeconds, topologyRepo, policyRepo);
    }

    HealthQueryService(
            TenantService tenants,
            EntityService entities,
            AlertCurrentRepository alerts,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorHealthPort,
            MembershipRepository memberships,
            Clock clock,
            long freshnessSeconds
    ) {
        this(tenants, entities, alerts, telemetryPort, collectorHealthPort, memberships,
                clock, freshnessSeconds, null, null);
    }

    HealthQueryService(
            TenantService tenants,
            EntityService entities,
            AlertCurrentRepository alerts,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorHealthPort,
            MembershipRepository memberships,
            Clock clock,
            long freshnessSeconds,
            @Nullable TopologyDependencyRepository topologyRepo
    ) {
        this(tenants, entities, alerts, telemetryPort, collectorHealthPort, memberships,
                clock, freshnessSeconds, topologyRepo, null);
    }

    HealthQueryService(
            TenantService tenants,
            EntityService entities,
            AlertCurrentRepository alerts,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorHealthPort,
            MembershipRepository memberships,
            Clock clock,
            long freshnessSeconds,
            @Nullable TopologyDependencyRepository topologyRepo,
            @Nullable AlertPolicyRepository policyRepo
    ) {
        this.tenants = Objects.requireNonNull(tenants, "tenants");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.alerts = alerts;
        this.telemetryPort = telemetryPort;
        this.collectorHealthPort = collectorHealthPort;
        this.memberships = memberships;
        this.topologyRepo = topologyRepo;
        this.policyRepo = policyRepo;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.freshnessThreshold = Duration.ofSeconds(Math.max(1L, freshnessSeconds));
    }

    public HealthSummaryDto summary(
            UUID tenantId,
            String siteId,
            String groupId,
            String serviceId,
            String regionId,
            Instant asOf
    ) {
        tenants.requireExists(tenantId);
        Instant evaluatedAt = Instant.now(clock);
        Instant effectiveAsOf = validateAsOf(asOf, evaluatedAt);
        String scopeId = resolveScopeId(tenantId, siteId, groupId, serviceId, regionId);

        if (isLegacyUnwired()) {
            return new HealthSummaryDto(
                    scopeId,
                    SEMANTIC_NO_DATA,
                    Map.of(),
                    List.of(),
                    legacyUnavailableQuality(evaluatedAt, effectiveAsOf)
            );
        }

        List<Entity> allEntities = new ArrayList<>();
        for (int p = 1; p <= 10; p++) {
            PageResult<Entity> pageResult = entities.list(tenantId, p, PageResult.MAX_LIMIT);
            allEntities.addAll(pageResult.items());
            if (!pageResult.hasMore() || pageResult.items().isEmpty()) {
                break;
            }
        }
        List<Entity> scoped = filterByScope(tenantId, allEntities, siteId, groupId, serviceId, null);
        EvaluationOutcome outcome = evaluateEntities(tenantId, scoped, evaluatedAt, effectiveAsOf);

        if (scoped.isEmpty()) {
            return new HealthSummaryDto(
                    scopeId,
                    SEMANTIC_NO_DATA,
                    Map.of(),
                    List.of(),
                    new HealthDataQuality(
                            COVERAGE_NONE,
                            REASON_EMPTY_SCOPE,
                            evaluatedAt.toString(),
                            effectiveAsOf == null ? null : effectiveAsOf.toString(),
                            FRESHNESS_MISSING
                    )
            );
        }

        Map<String, Long> countsByState = new LinkedHashMap<>();
        for (EvaluatedEntity eval : outcome.entities()) {
            countsByState.merge(eval.gridItem().semanticState(), 1L, Long::sum);
        }

        String worstState = worstScopeSemanticState(outcome.entities());
        List<Map<String, Object>> topRisks = buildTopRisks(outcome.entities());
        HealthDataQuality quality = summarizeQuality(outcome, evaluatedAt, effectiveAsOf);

        return new HealthSummaryDto(
                scopeId,
                worstState,
                countsByState,
                topRisks,
                quality
        );
    }

    public HealthGridPage grid(
            UUID tenantId,
            String siteId,
            String groupId,
            String serviceId,
            String regionId,
            String domain,
            String cursor,
            Integer limit,
            Instant asOf
    ) {
        tenants.requireExists(tenantId);
        Instant evaluatedAt = Instant.now(clock);
        Instant effectiveAsOf = validateAsOf(asOf, evaluatedAt);
        resolveScopeId(tenantId, siteId, groupId, serviceId, regionId);

        int page = decodeCursor(cursor);
        int pageLimit = PageResult.normalizeLimit(limit);
        PageResult<Entity> pageResult = entities.list(tenantId, page, pageLimit);

        String normalizedDomain = domain == null || domain.isBlank()
                ? null
                : domain.trim().toLowerCase(Locale.ROOT);
        if (normalizedDomain != null
                && !normalizedDomain.equals("network")
                && !normalizedDomain.equals("infra")
                && !normalizedDomain.equals("infrastructure")) {
            throw new DomainException("VALIDATION_FAILED", "domain must be network or infra when provided");
        }

        List<Entity> scoped = filterByScope(tenantId, pageResult.items(), siteId, groupId, serviceId, normalizedDomain);
        if (isLegacyUnwired()) {
            List<HealthGridItemDto> legacyItems = scoped.stream()
                    .map(entity -> new HealthGridItemDto(
                            entity.entityId().toString(),
                            entity.displayName(),
                            SEMANTIC_NO_DATA,
                            null,
                            null,
                            COLLECTOR_UNKNOWN,
                            FRESHNESS_MISSING
                    ))
                    .toList();
            String nextCursor = pageResult.hasMore() ? encodeCursor(page + 1) : null;
            return new HealthGridPage(
                    legacyItems,
                    nextCursor,
                    pageLimit,
                    pageResult.hasMore(),
                    legacyUnavailableQuality(evaluatedAt, effectiveAsOf)
            );
        }

        EvaluationOutcome outcome = evaluateEntities(tenantId, scoped, evaluatedAt, effectiveAsOf);
        List<HealthGridItemDto> items = outcome.entities().stream()
                .map(EvaluatedEntity::gridItem)
                .toList();
        String nextCursor = pageResult.hasMore() ? encodeCursor(page + 1) : null;
        return new HealthGridPage(
                items,
                nextCursor,
                pageLimit,
                pageResult.hasMore(),
                summarizeQuality(outcome, evaluatedAt, effectiveAsOf)
        );
    }

    private boolean isLegacyUnwired() {
        return alerts == null || telemetryPort == null || collectorHealthPort == null;
    }

    private EvaluationOutcome evaluateEntities(
            UUID tenantId,
            List<Entity> entityList,
            Instant evaluatedAt,
            Instant asOf
    ) {
        if (entityList.isEmpty()) {
            return new EvaluationOutcome(List.of(), true, true);
        }

        List<UUID> entityIds = entityList.stream().map(Entity::entityId).toList();
        Instant windowEnd = asOf != null ? asOf : evaluatedAt;
        Instant windowStart = windowEnd.minus(TELEMETRY_LOOKBACK);
        boolean historicalWindow = isHistoricalWindow(asOf, evaluatedAt);

        // 1. Collector health is evaluated BEFORE operational failure.
        Map<UUID, CollectorHealthAssessment> collectorMap = collectorHealthPort.assessEntities(tenantId, entityIds, windowEnd);

        // 2. Resolved/closed alerts are history; their former UP result cannot override current policy evidence.
        boolean alertStoreAvailable = true;
        Map<UUID, List<AlertCurrent>> alertsByEntity = new HashMap<>();
        try {
            for (int p = 0; p < 10; p++) {
                List<AlertCurrent> tenantAlerts = alerts.listFiltered(
                        tenantId, null, null, null, null, null, null, null,
                        PageResult.MAX_LIMIT, (long) p * PageResult.MAX_LIMIT);
                for (AlertCurrent alert : tenantAlerts) {
                    if (!"CLOSED".equalsIgnoreCase(alert.lifecycleState())
                            && !"RESOLVED".equalsIgnoreCase(alert.lifecycleState())) {
                        alertsByEntity.computeIfAbsent(alert.entityId(), k -> new ArrayList<>()).add(alert);
                    }
                }
                if (tenantAlerts.size() < PageResult.MAX_LIMIT) {
                    break;
                }
            }
        } catch (DataAccessException ex) {
            alertStoreAvailable = false;
        }

        // 3. Query bounded ClickHouse snapshots via canonical FINAL views.
        TelemetryEvidenceBatch batch = telemetryPort.readLatestForEntities(tenantId, entityIds, windowStart, windowEnd);
        boolean telemetryStoreAvailable = batch != null && batch.storeAvailable();
        Map<UUID, EntityTelemetrySnapshot> snapshots = telemetryStoreAvailable ? batch.snapshotsByEntity() : Map.of();

        // 4. Read active policy eval states when wired so GOOD telemetry quality never masks TRUE/UNKNOWN evaluations.
        Map<UUID, List<EvalStateSnapshot>> activeEvalStates = policyRepo == null
                ? Map.of()
                : safeEvalMap(policyRepo.listActivePolicyEvalStatesByEntity(tenantId, entityIds));

        List<EvaluatedEntity> results = new ArrayList<>(entityList.size());
        for (Entity entity : entityList) {
            UUID eid = entity.entityId();
            CollectorHealthAssessment collector = collectorMap.getOrDefault(
                    eid, CollectorHealthAssessment.unknown("NO_COLLECTOR_RECORD"));
            EntityTelemetrySnapshot snapshot = snapshots.get(eid);
            List<AlertCurrent> openAlerts = alertsByEntity.getOrDefault(eid, List.of());
            List<EvalStateSnapshot> entityEvals = activeEvalStates.getOrDefault(eid, List.of());

            EvaluatedEntity evaluated = evaluateSingle(
                    entity, collector, snapshot, openAlerts, entityEvals,
                    alertStoreAvailable, telemetryStoreAvailable, windowEnd, historicalWindow);
            results.add(evaluated);
        }

        return new EvaluationOutcome(results, telemetryStoreAvailable, alertStoreAvailable);
    }

    private EvaluatedEntity evaluateSingle(
            Entity entity,
            CollectorHealthAssessment collector,
            EntityTelemetrySnapshot snapshot,
            List<AlertCurrent> openAlerts,
            List<EvalStateSnapshot> entityEvals,
            boolean alertStoreAvailable,
            boolean telemetryStoreAvailable,
            Instant windowEnd,
            boolean historicalWindow
    ) {
        String collectorStatus = collector == null ? COLLECTOR_UNKNOWN : collector.status();
        Integer openAlertCount = alertStoreAvailable ? openAlerts.size() : null;
        Integer openIncidentCount = alertStoreAvailable ? countDistinctIncidents(openAlerts) : null;

        String freshness;
        if (!telemetryStoreAvailable || snapshot == null || snapshot.sampleCount() == 0 || snapshot.latestTimestamp() == null) {
            freshness = FRESHNESS_MISSING;
        } else if (snapshot.latestTimestamp().isAfter(windowEnd)) {
            freshness = FRESHNESS_MISSING;
        } else if (historicalWindow) {
            freshness = FRESHNESS_HISTORICAL;
        } else {
            Duration age = Duration.between(snapshot.latestTimestamp(), windowEnd);
            freshness = age.compareTo(freshnessThreshold) > 0 ? FRESHNESS_STALE : FRESHNESS_FRESH;
        }

        boolean hasMonitoredValues = snapshot != null
                && (!snapshot.numericMetrics().isEmpty() || !snapshot.counterMetrics().isEmpty());
        boolean anyMetricDegradedQuality = snapshot != null
                && snapshot.metricQualities().values().stream().anyMatch(q -> q != null && q == 2);
        boolean anyMetricUnknownQuality = snapshot != null
                && snapshot.metricQualities().values().stream().anyMatch(q -> q == null || q == 0);
        boolean anyPolicyBreached = entityEvals.stream().anyMatch(es -> es.lastEvalResult() == TriState.TRUE);
        boolean anyPolicyUnknownOrStale = snapshot != null && entityEvals.stream().anyMatch(es ->
                es.lastEvalResult() == TriState.UNKNOWN
                || es.lastObservedAt() == null
                || snapshot.latestTimestamp() == null
                || es.lastObservedAt().isAfter(windowEnd)
                || es.lastObservedAt().isBefore(snapshot.latestTimestamp()));

        // Current state derived from current evidence only (never from alert history).
        String derivedState;
        if (!telemetryStoreAvailable) {
            derivedState = SEMANTIC_NO_DATA;
        } else if (snapshot == null || snapshot.sampleCount() == 0) {
            if (CollectorHealthAssessment.OFFLINE.equals(collectorStatus)
                    || CollectorHealthAssessment.DEGRADED.equals(collectorStatus)) {
                derivedState = SEMANTIC_MONITORING_DEGRADED;
            } else {
                derivedState = SEMANTIC_NO_DATA;
            }
        } else if (snapshot.worstQuality() == 2
                || anyMetricDegradedQuality
                || CollectorHealthAssessment.OFFLINE.equals(collectorStatus)
                || CollectorHealthAssessment.DEGRADED.equals(collectorStatus)) {
            derivedState = SEMANTIC_MONITORING_DEGRADED;
        } else if (snapshot.worstQuality() == 0 || anyMetricUnknownQuality || !hasMonitoredValues) {
            // Good telemetry quality alone without monitored metric values never establishes UP.
            derivedState = SEMANTIC_UNKNOWN;
        } else if (FRESHNESS_STALE.equals(freshness)) {
            derivedState = SEMANTIC_STALE;
        } else if (!CollectorHealthAssessment.HEALTHY.equals(collectorStatus)
                || !FRESHNESS_FRESH.equals(freshness)) {
            derivedState = SEMANTIC_UNKNOWN;
        } else if (anyPolicyBreached) {
            derivedState = SEMANTIC_DEGRADED;
        } else if (anyPolicyUnknownOrStale) {
            derivedState = SEMANTIC_UNKNOWN;
        } else {
            derivedState = SEMANTIC_UP;
        }

        // Open-alert semantic state takes precedence when persisted alerts exist, without collapsing
        // degraded/stale states to generic DOWN. POC WP-A2F (LEAD-AUTHORED, NOT_CERTIFIED;
        // Platform_02 s20, Platform_22 s4/s5/s6.1.1): a historical DOWN alert stays open and visible,
        // but it must not assert DOWN as the CURRENT state while current evidence is stale, unknown,
        // missing or monitoring-degraded.
        String semanticState;
        String topSeverity = null;
        if (!openAlerts.isEmpty()) {
            AlertCurrent dominant = openAlerts.stream()
                    .max(Comparator.comparingInt((AlertCurrent a) -> semanticRank(a.semanticState()))
                            .thenComparingInt(a -> severityRank(a.severity())))
                    .orElse(openAlerts.get(0));
            topSeverity = dominant.severity();
            // Until qualified availability evidence is wired, an open DOWN alone is history,
            // not a current failure assertion. A fresh unrelated metric is not qualified recovery.
            if (SEMANTIC_DOWN.equals(dominant.semanticState())) {
                semanticState = SEMANTIC_UP.equals(derivedState) ? SEMANTIC_UNKNOWN : derivedState;
            } else {
                semanticState = dominant.semanticState();
            }
        } else {
            semanticState = derivedState;
        }

        HealthGridItemDto item = new HealthGridItemDto(
                entity.entityId().toString(),
                entity.displayName(),
                semanticState,
                openAlertCount,
                openIncidentCount,
                collectorStatus,
                freshness
        );
        return new EvaluatedEntity(item, topSeverity, collector == null ? null : collector.reason());
    }

    private static Map<UUID, List<EvalStateSnapshot>> safeEvalMap(Map<UUID, List<EvalStateSnapshot>> raw) {
        return raw == null ? Map.of() : raw;
    }

    private List<Entity> filterByScope(
            UUID tenantId,
            List<Entity> candidates,
            String siteId,
            String groupId,
            String serviceId,
            String normalizedDomain
    ) {
        UUID siteFilter = notBlank(siteId) ? parseUuid(siteId, "site_id") : null;
        Set<UUID> groupMembers = null;
        if (notBlank(groupId)) {
            UUID groupUuid = parseUuid(groupId, "group_id");
            if (memberships != null) {
                groupMembers = new HashSet<>(memberships.listEntityIdsInGroup(tenantId, groupUuid));
            }
        }
        Set<UUID> serviceMembers = null;
        if (notBlank(serviceId)) {
            UUID serviceUuid = parseUuid(serviceId, "service_id");
            if (topologyRepo == null) {
                throw new DomainException("VALIDATION_FAILED", "service_id scope filtering requires topology repository");
            }
            serviceMembers = new HashSet<>();
            for (ServiceMember member : topologyRepo.listServiceMembers(tenantId, serviceUuid)) {
                serviceMembers.add(member.entityId());
            }
        }
        List<Entity> filtered = new ArrayList<>();
        for (Entity entity : candidates) {
            if (!matchesDomain(entity.entityType(), normalizedDomain)) {
                continue;
            }
            if (siteFilter != null && (entity.siteId() == null || !siteFilter.equals(entity.siteId()))) {
                continue;
            }
            if (groupMembers != null && !groupMembers.contains(entity.entityId())) {
                continue;
            }
            if (serviceMembers != null && !serviceMembers.contains(entity.entityId())) {
                continue;
            }
            filtered.add(entity);
        }
        return filtered;
    }

    private static HealthDataQuality summarizeQuality(
            EvaluationOutcome outcome,
            Instant evaluatedAt,
            Instant effectiveAsOf
    ) {
        List<EvaluatedEntity> evaluated = outcome.entities();
        boolean historical = effectiveAsOf != null
                && effectiveAsOf.isBefore(evaluatedAt.minusSeconds(1));

        if (!outcome.telemetryStoreAvailable()) {
            String coverage = evaluated.stream().anyMatch(e -> e.gridItem().openAlerts() != null && e.gridItem().openAlerts() > 0)
                    ? COVERAGE_PARTIAL
                    : COVERAGE_NONE;
            return new HealthDataQuality(
                    coverage,
                    REASON_TELEMETRY_SOURCE_UNAVAILABLE,
                    evaluatedAt.toString(),
                    effectiveAsOf == null ? null : effectiveAsOf.toString(),
                    FRESHNESS_MISSING
            );
        }

        long total = evaluated.size();
        long upOrAlerted = 0L;
        long missingOrUnknownOrStale = 0L;
        Set<String> freshnessValues = new HashSet<>();
        for (EvaluatedEntity entry : evaluated) {
            HealthGridItemDto item = entry.gridItem();
            freshnessValues.add(item.freshness());
            String state = item.semanticState();
            if (SEMANTIC_NO_DATA.equals(state) || SEMANTIC_UNKNOWN.equals(state)
                    || SEMANTIC_STALE.equals(state) || SEMANTIC_MONITORING_DEGRADED.equals(state)) {
                missingOrUnknownOrStale++;
            } else {
                upOrAlerted++;
            }
        }

        String coverage;
        String reason;
        if (total == 0) {
            coverage = COVERAGE_NONE;
            reason = REASON_EMPTY_SCOPE;
        } else if (missingOrUnknownOrStale == 0 && upOrAlerted == total) {
            coverage = COVERAGE_FULL;
            reason = historical ? REASON_HISTORICAL_WINDOW_EVALUATED : REASON_TELEMETRY_EVALUATED;
        } else if (upOrAlerted > 0 || evaluated.stream().anyMatch(e -> !SEMANTIC_NO_DATA.equals(e.gridItem().semanticState()))) {
            coverage = COVERAGE_PARTIAL;
            reason = historical ? REASON_HISTORICAL_WINDOW_EVALUATED : REASON_PARTIAL_TELEMETRY_COVERAGE;
        } else {
            coverage = COVERAGE_NONE;
            reason = REASON_PARTIAL_TELEMETRY_COVERAGE;
        }

        String overallFreshness;
        if (freshnessValues.isEmpty()) {
            overallFreshness = FRESHNESS_MISSING;
        } else if (freshnessValues.size() == 1) {
            overallFreshness = freshnessValues.iterator().next();
        } else {
            overallFreshness = FRESHNESS_MIXED;
        }

        return new HealthDataQuality(
                coverage,
                reason,
                evaluatedAt.toString(),
                effectiveAsOf == null ? null : effectiveAsOf.toString(),
                overallFreshness
        );
    }

    private static List<Map<String, Object>> buildTopRisks(List<EvaluatedEntity> evaluated) {
        return evaluated.stream()
                .filter(e -> !SEMANTIC_UP.equals(e.gridItem().semanticState())
                        && (!SEMANTIC_NO_DATA.equals(e.gridItem().semanticState())
                            || (e.gridItem().openAlerts() != null && e.gridItem().openAlerts() > 0)
                            || (e.gridItem().openIncidents() != null && e.gridItem().openIncidents() > 0)))
                .sorted(Comparator
                        .comparingInt((EvaluatedEntity e) -> semanticRank(e.gridItem().semanticState())).reversed()
                        .thenComparing(Comparator.comparingInt((EvaluatedEntity e) ->
                                e.gridItem().openIncidents() == null ? 0 : e.gridItem().openIncidents()).reversed())
                        .thenComparing(Comparator.comparingInt((EvaluatedEntity e) ->
                                e.gridItem().openAlerts() == null ? 0 : e.gridItem().openAlerts()).reversed())
                        .thenComparing(e -> e.gridItem().name()))
                .limit(MAX_TOP_RISKS)
                .map(e -> {
                    HealthGridItemDto item = e.gridItem();
                    Map<String, Object> risk = new LinkedHashMap<>();
                    risk.put("entityId", item.id());
                    risk.put("name", item.name());
                    risk.put("semanticState", item.semanticState());
                    if (e.topSeverity() != null) {
                        risk.put("severity", e.topSeverity());
                    }
                    risk.put("openAlerts", item.openAlerts());
                    risk.put("openIncidents", item.openIncidents());
                    risk.put("collectorHealth", item.collectorHealth());
                    risk.put("freshness", item.freshness());
                    if (e.collectorReason() != null) {
                        risk.put("collectorReason", e.collectorReason());
                    }
                    return risk;
                })
                .toList();
    }

    private static String worstScopeSemanticState(List<EvaluatedEntity> entities) {
        return entities.stream()
                .map(e -> e.gridItem().semanticState())
                .max(Comparator.comparingInt(HealthQueryService::semanticRank))
                .orElse(SEMANTIC_NO_DATA);
    }

    private static int semanticRank(String state) {
        if (state == null) {
            return 0;
        }
        return switch (state) {
            case SEMANTIC_DOWN -> 90;
            case SEMANTIC_SLA_DEGRADED -> 80;
            case SEMANTIC_DEGRADED -> 70;
            case SEMANTIC_REDUNDANCY_LOST -> 60;
            case SEMANTIC_MONITORING_DEGRADED -> 50;
            case SEMANTIC_STALE -> 40;
            case SEMANTIC_UNKNOWN -> 30;
            case SEMANTIC_EXPECTED_STATE -> 20;
            case SEMANTIC_UP -> 10;
            default -> 0; // NO_DATA
        };
    }

    private static int severityRank(String severity) {
        if (severity == null) {
            return 0;
        }
        return switch (severity.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 5;
            case "MAJOR" -> 4;
            case "MINOR" -> 3;
            case "WARNING" -> 2;
            case "INFO" -> 1;
            default -> 0;
        };
    }

    private static int countDistinctIncidents(List<AlertCurrent> openAlerts) {
        Set<UUID> incidents = new HashSet<>();
        for (AlertCurrent alert : openAlerts) {
            if (alert.incidentId() != null) {
                incidents.add(alert.incidentId());
            }
        }
        return incidents.size();
    }

    private boolean isHistoricalWindow(Instant asOf, Instant evaluatedAt) {
        return asOf != null && asOf.isBefore(evaluatedAt.minus(freshnessThreshold));
    }

    private static HealthDataQuality legacyUnavailableQuality(Instant evaluatedAt, Instant asOf) {
        return new HealthDataQuality(
                COVERAGE_NONE,
                REASON_ALERT_EVIDENCE_UNAVAILABLE,
                evaluatedAt.toString(),
                asOf == null ? null : asOf.toString(),
                FRESHNESS_MISSING
        );
    }

    private static Instant validateAsOf(Instant asOf, Instant evaluatedAt) {
        if (asOf == null) {
            return null;
        }
        if (asOf.isAfter(evaluatedAt.plusSeconds(60))) {
            throw new DomainException("STALE_AS_OF", "as_of must not be in the future");
        }
        return asOf;
    }

    private static String resolveScopeId(
            UUID tenantId,
            String siteId,
            String groupId,
            String serviceId,
            String regionId
    ) {
        int provided = 0;
        String scopeId = tenantId.toString();
        if (notBlank(siteId)) {
            provided++;
            scopeId = parseUuid(siteId, "site_id").toString();
        }
        if (notBlank(groupId)) {
            provided++;
            scopeId = parseUuid(groupId, "group_id").toString();
        }
        if (notBlank(serviceId)) {
            provided++;
            scopeId = parseUuid(serviceId, "service_id").toString();
        }
        if (notBlank(regionId)) {
            throw new DomainException("VALIDATION_FAILED", "region_id scope filtering is not supported until region inventory is modeled");
        }
        if (provided > 1) {
            throw new DomainException("VALIDATION_FAILED", "provide at most one of site_id, group_id, service_id, region_id");
        }
        return scopeId;
    }

    private static boolean matchesDomain(String entityType, String domain) {
        if (domain == null) {
            return true;
        }
        String type = entityType == null ? "" : entityType.trim().toLowerCase(Locale.ROOT);
        if (domain.equals("network")) {
            return NETWORK_TYPES.contains(type) || type.contains("network") || type.contains("router")
                    || type.contains("switch") || type.contains("firewall");
        }
        return INFRA_TYPES.contains(type) || type.contains("host") || type.contains("server")
                || type.contains("vm") || type.contains("storage") || type.contains("database");
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 1;
        }
        try {
            int page = Integer.parseInt(cursor.trim());
            return PageResult.normalizePage(page);
        } catch (NumberFormatException ex) {
            throw new DomainException("CURSOR_INVALID", "cursor is invalid");
        } catch (DomainException ex) {
            throw new DomainException("QUERY_LIMITED", ex.getMessage());
        }
    }

    private static String encodeCursor(int page) {
        return Integer.toString(page);
    }

    private static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value.trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", field + " must be a UUID");
        }
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private record EvaluatedEntity(
            HealthGridItemDto gridItem,
            String topSeverity,
            String collectorReason
    ) {
    }

    private record EvaluationOutcome(
            List<EvaluatedEntity> entities,
            boolean telemetryStoreAvailable,
            boolean alertStoreAvailable
    ) {
    }
}
