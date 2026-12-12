package com.platform.core.domain.incident;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.AlertPolicyRepository.ActivePolicyEvalEvidence;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Evaluates service-level dependency health, redundancy posture, and evidence-grounded
 * restoration per Platform_22 §15.8:
 * <ul>
 *   <li>OI6-01: Absence of open alerts (including never-monitored or closed-alert-only entities)
 *       never counts as healthy or verified restoration; requires collector {@code HEALTHY},
 *       fresh GOOD telemetry with actual monitored metric values (never empty snapshots), and
 *       no active policy {@code TRUE}/{@code UNKNOWN}/stale evaluation states.</li>
 *   <li>OI6-02: Distinguishes proven service insufficiency ({@code healthy + unevaluated < minHealthy})
 *       from possible insufficiency ({@code healthy < minHealthy <= healthy + unevaluated}) while
 *       preserving proven component faults separately.</li>
 * </ul>
 */
@Service
public class ServiceImpactService {

    public static final int MAX_IMPACTED_SERVICES = 20;
    public static final int MAX_MEMBERS_PER_SERVICE = 200;
    private static final Duration TELEMETRY_LOOKBACK = Duration.ofHours(24);
    private static final long DEFAULT_FRESHNESS_SECONDS = 300L;

    private final TopologyDependencyRepository topologyRepo;
    private final AlertCurrentRepository alertRepo;
    private final CollectorHealthPort collectorPort;
    private final TelemetryHealthEvidencePort telemetryPort;
    private final AlertPolicyRepository policyRepo;
    private final Duration freshnessThreshold;
    private final Clock clock;

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo
    ) {
        this(topologyRepo, alertRepo, null, null, null, DEFAULT_FRESHNESS_SECONDS, Clock.systemUTC());
    }

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort
    ) {
        this(topologyRepo, alertRepo, collectorPort, null, null, DEFAULT_FRESHNESS_SECONDS, Clock.systemUTC());
    }

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort
    ) {
        this(topologyRepo, alertRepo, collectorPort, telemetryPort, null, DEFAULT_FRESHNESS_SECONDS, Clock.systemUTC());
    }

    @Autowired
    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
            @Nullable AlertPolicyRepository policyRepo,
            @Value("${platform.telemetry.read.freshness-threshold-seconds:300}") long freshnessSeconds
    ) {
        this(topologyRepo, alertRepo, collectorPort, telemetryPort, policyRepo, freshnessSeconds, Clock.systemUTC());
    }

    ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            Clock clock
    ) {
        this(topologyRepo, alertRepo, collectorPort, null, null, DEFAULT_FRESHNESS_SECONDS, clock);
    }

    ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
            long freshnessSeconds,
            Clock clock
    ) {
        this(topologyRepo, alertRepo, collectorPort, telemetryPort, null, freshnessSeconds, clock);
    }

    ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
            @Nullable AlertPolicyRepository policyRepo,
            long freshnessSeconds,
            Clock clock
    ) {
        this.topologyRepo = topologyRepo;
        this.alertRepo = alertRepo;
        this.collectorPort = collectorPort;
        this.telemetryPort = telemetryPort;
        this.policyRepo = policyRepo;
        this.freshnessThreshold = Duration.ofSeconds(Math.max(1L, freshnessSeconds));
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Bounded pre-fetched collector & telemetry snapshot captured outside any PostgreSQL lock/transaction
     * so fenced RCA/pipeline cycles never invoke external ClickHouse HTTP reads while holding locks (OI9-04).
     */
    public record PrefetchedServiceImpactEvidence(
            Set<UUID> prefetchedEntityIds,
            Map<UUID, CollectorHealthAssessment> collectorsByEntity,
            @Nullable TelemetryEvidenceBatch telemetryBatch
    ) {
    }

    public record ServiceImpactAssessmentResult(
            List<Map<String, Object>> impactedServices,
            boolean servicesTruncated,
            boolean membersTruncated
    ) {
    }

    public record ScopedPrefetchResult(
            List<UUID> touchedServiceIds,
            Map<UUID, Set<UUID>> membersByService,
            boolean telemetryStoreAvailable,
            PrefetchedServiceImpactEvidence evidence
    ) {
    }

    public ScopedPrefetchResult prefetchImpactEvidenceForEntities(
            UUID tenantId,
            Set<UUID> affectedEntities,
            Instant asOf
    ) {
        if (affectedEntities == null || affectedEntities.isEmpty()) {
            return new ScopedPrefetchResult(
                    List.of(),
                    Map.of(),
                    true,
                    new PrefetchedServiceImpactEvidence(Set.of(), Map.of(), new TelemetryEvidenceBatch(true, Map.of())));
        }
        Instant now = asOf == null ? Instant.now(clock) : asOf;
        List<ServiceDefinition> services = topologyRepo.listServicesForEntitiesBounded(
                tenantId, affectedEntities, MAX_IMPACTED_SERVICES + 1);
        if (services == null || services.isEmpty()) {
            return new ScopedPrefetchResult(
                    List.of(),
                    Map.of(),
                    true,
                    new PrefetchedServiceImpactEvidence(Set.of(), Map.of(), new TelemetryEvidenceBatch(true, Map.of())));
        }
        int svcLimit = Math.min(MAX_IMPACTED_SERVICES, services.size());
        List<UUID> touchedServiceIds = new ArrayList<>(svcLimit);
        Map<UUID, Set<UUID>> membersByService = new LinkedHashMap<>();
        Set<UUID> memberIds = new LinkedHashSet<>();
        for (int i = 0; i < svcLimit; i++) {
            ServiceDefinition svc = services.get(i);
            touchedServiceIds.add(svc.serviceId());
            List<ServiceMember> rawMembers = topologyRepo.listServiceMembersBounded(
                    tenantId, svc.serviceId(), MAX_MEMBERS_PER_SERVICE + 1);
            Set<UUID> svcMemberIds = new LinkedHashSet<>();
            if (rawMembers != null) {
                int memLimit = Math.min(MAX_MEMBERS_PER_SERVICE, rawMembers.size());
                for (int m = 0; m < memLimit; m++) {
                    UUID eid = rawMembers.get(m).entityId();
                    svcMemberIds.add(eid);
                    memberIds.add(eid);
                }
            }
            membersByService.put(svc.serviceId(), Set.copyOf(svcMemberIds));
        }
        if (memberIds.isEmpty()) {
            return new ScopedPrefetchResult(
                    List.copyOf(touchedServiceIds),
                    Map.copyOf(membersByService),
                    true,
                    new PrefetchedServiceImpactEvidence(Set.of(), Map.of(), new TelemetryEvidenceBatch(true, Map.of())));
        }
        List<UUID> idList = List.copyOf(memberIds);
        Map<UUID, CollectorHealthAssessment> collectors = collectorPort == null
                ? Map.of()
                : safeCollectorMap(collectorPort.assessEntities(tenantId, idList, now));
        TelemetryEvidenceBatch batch;
        boolean storeAvailable;
        if (telemetryPort == null) {
            batch = null;
            storeAvailable = true;
        } else {
            batch = telemetryPort.readLatestForEntities(tenantId, idList, now.minus(TELEMETRY_LOOKBACK), now);
            storeAvailable = batch != null && batch.storeAvailable();
            if (!storeAvailable) {
                batch = new TelemetryEvidenceBatch(false, Map.of());
            }
        }
        return new ScopedPrefetchResult(
                List.copyOf(touchedServiceIds),
                Map.copyOf(membersByService),
                storeAvailable,
                new PrefetchedServiceImpactEvidence(Set.copyOf(memberIds), Map.copyOf(collectors), batch));
    }

    public PrefetchedServiceImpactEvidence prefetchImpactEvidence(UUID tenantId, Instant asOf) {
        Instant now = asOf == null ? Instant.now(clock) : asOf;
        List<ServiceDefinition> services = topologyRepo.listServicesBounded(tenantId, MAX_IMPACTED_SERVICES + 1);
        if (services == null || services.isEmpty()) {
            return new PrefetchedServiceImpactEvidence(Set.of(), Map.of(), new TelemetryEvidenceBatch(true, Map.of()));
        }
        Set<UUID> memberIds = new LinkedHashSet<>();
        int svcCount = Math.min(MAX_IMPACTED_SERVICES, services.size());
        for (int i = 0; i < svcCount; i++) {
            List<ServiceMember> rawMembers = topologyRepo.listServiceMembersBounded(
                    tenantId, services.get(i).serviceId(), MAX_MEMBERS_PER_SERVICE + 1);
            if (rawMembers == null) {
                continue;
            }
            int memCount = Math.min(MAX_MEMBERS_PER_SERVICE, rawMembers.size());
            for (int m = 0; m < memCount; m++) {
                memberIds.add(rawMembers.get(m).entityId());
            }
        }
        if (memberIds.isEmpty()) {
            return new PrefetchedServiceImpactEvidence(Set.of(), Map.of(), new TelemetryEvidenceBatch(true, Map.of()));
        }
        List<UUID> idList = List.copyOf(memberIds);
        Map<UUID, CollectorHealthAssessment> collectors = collectorPort == null
                ? Map.of()
                : safeCollectorMap(collectorPort.assessEntities(tenantId, idList, now));
        TelemetryEvidenceBatch batch = telemetryPort == null
                ? null
                : telemetryPort.readLatestForEntities(tenantId, idList, now.minus(TELEMETRY_LOOKBACK), now);
        return new PrefetchedServiceImpactEvidence(Set.copyOf(memberIds), Map.copyOf(collectors), batch);
    }

    public List<Map<String, Object>> assessImpactedServices(UUID tenantId, Set<UUID> affectedEntities) {
        return assessImpactedServices(tenantId, affectedEntities, null);
    }

    public List<Map<String, Object>> assessImpactedServices(
            UUID tenantId,
            Set<UUID> affectedEntities,
            @Nullable PrefetchedServiceImpactEvidence prefetched
    ) {
        return assessImpactedServicesBounded(tenantId, affectedEntities, prefetched).impactedServices();
    }

    public ServiceImpactAssessmentResult assessImpactedServicesBounded(
            UUID tenantId,
            Set<UUID> affectedEntities,
            @Nullable PrefetchedServiceImpactEvidence prefetched
    ) {
        if (affectedEntities == null || affectedEntities.isEmpty()) {
            return new ServiceImpactAssessmentResult(List.of(), false, false);
        }
        Instant now = Instant.now(clock);
        List<ServiceDefinition> services = topologyRepo.listServicesForEntitiesBounded(
                tenantId, affectedEntities, MAX_IMPACTED_SERVICES + 1);
        List<Map<String, Object>> impacts = new ArrayList<>();
        boolean servicesTruncated = services != null && services.size() > MAX_IMPACTED_SERVICES;
        boolean anyMembersTruncated = false;
        int svcLimit = services == null ? 0 : Math.min(MAX_IMPACTED_SERVICES, services.size());

        for (int sIdx = 0; sIdx < svcLimit; sIdx++) {
            ServiceDefinition svc = services.get(sIdx);
            List<ServiceMember> rawMembers = topologyRepo.listServiceMembersBounded(
                    tenantId, svc.serviceId(), MAX_MEMBERS_PER_SERVICE + 1);
            if (rawMembers == null || rawMembers.isEmpty()) {
                continue;
            }
            boolean membersTruncated = rawMembers.size() > MAX_MEMBERS_PER_SERVICE;
            if (membersTruncated) {
                anyMembersTruncated = true;
            }
            List<ServiceMember> members = membersTruncated ? rawMembers.subList(0, MAX_MEMBERS_PER_SERVICE) : rawMembers;

            List<UUID> memberIds = members.stream().map(ServiceMember::entityId).distinct().toList();
            Map<UUID, CollectorHealthAssessment> memberCollectors = Map.of();
            TelemetryEvidenceBatch telemetryBatch;
            if (prefetched != null) {
                memberCollectors = prefetched.collectorsByEntity();
                telemetryBatch = prefetched.telemetryBatch();
            } else {
                if (collectorPort != null) {
                    Map<UUID, CollectorHealthAssessment> assessed = collectorPort.assessEntities(tenantId, memberIds, now);
                    if (assessed != null) {
                        memberCollectors = assessed;
                    }
                }
                telemetryBatch = telemetryPort == null
                        ? null
                        : telemetryPort.readLatestForEntities(tenantId, memberIds, now.minus(TELEMETRY_LOOKBACK), now);
            }
            boolean telemetryStoreAvailable = telemetryBatch != null && telemetryBatch.storeAvailable();
            Map<UUID, EntityTelemetrySnapshot> snapshots = telemetryStoreAvailable
                    ? telemetryBatch.snapshotsByEntity()
                    : Map.of();

            Map<UUID, List<ActivePolicyEvalEvidence>> activeEvalStates = policyRepo == null
                    ? Map.of()
                    : safeEvalMap(policyRepo.listActivePolicyEvalEvidenceByEntity(tenantId, memberIds));

            int healthyCount = 0;
            int unevaluatedCount = 0;
            int expectedStateCount = 0;
            int impactedPrimaryCount = 0;
            int impactedRedundantCount = 0;
            List<String> impactedEntityIds = new ArrayList<>();
            List<String> unevaluatedEntityIds = new ArrayList<>();

            for (ServiceMember member : members) {
                List<AlertCurrent> memberAlerts = alertRepo.listFiltered(
                        tenantId, null, null, null, member.entityId(), null, null, null, 100, 0L);
                List<AlertCurrent> faultAlerts = memberAlerts.stream().filter(a ->
                        !"CLOSED".equalsIgnoreCase(a.lifecycleState())
                        && !"RESOLVED".equalsIgnoreCase(a.lifecycleState())
                        && !"EXPECTED_STATE".equalsIgnoreCase(a.semanticState())
                        && ("DOWN".equals(a.semanticState())
                            || "DEGRADED".equals(a.semanticState())
                            || "SLA_DEGRADED".equals(a.semanticState())
                            || "REDUNDANCY_LOST".equals(a.semanticState()))).toList();
                boolean impaired = !faultAlerts.isEmpty();
                boolean monitoringGapAlert = !impaired && memberAlerts.stream().anyMatch(a ->
                        !"CLOSED".equalsIgnoreCase(a.lifecycleState())
                        && !"RESOLVED".equalsIgnoreCase(a.lifecycleState())
                        && ("MONITORING_DEGRADED".equals(a.semanticState())
                            || "STALE".equals(a.semanticState())
                            || "UNKNOWN".equals(a.semanticState())
                            || "NO_DATA".equals(a.semanticState())));
                boolean expectedStateActive = !impaired && !monitoringGapAlert && memberAlerts.stream().anyMatch(a ->
                        !"CLOSED".equalsIgnoreCase(a.lifecycleState())
                        && !"RESOLVED".equalsIgnoreCase(a.lifecycleState())
                        && "EXPECTED_STATE".equals(a.semanticState()));

                // OI6-01 & "Good quality != healthy values":
                // Require collector HEALTHY, fresh GOOD telemetry WITH actual monitored metric values,
                // and no active policy evaluation showing TRUE (breaching) or UNKNOWN/stale.
                // If evaluated under pre-fetched cycle evidence, treat any un-prefetched member as unevaluated.
                boolean memberPrefetched = prefetched == null || prefetched.prefetchedEntityIds().contains(member.entityId());
                CollectorHealthAssessment ch = memberPrefetched ? memberCollectors.get(member.entityId()) : null;
                boolean collectorHealthy = collectorPort != null
                        && ch != null
                        && CollectorHealthAssessment.HEALTHY.equals(ch.status());
                EntityTelemetrySnapshot snapshot = memberPrefetched ? snapshots.get(member.entityId()) : null;
                boolean hasMonitoredValues = snapshot != null
                        && (!snapshot.numericMetrics().isEmpty() || !snapshot.counterMetrics().isEmpty());
                boolean allMetricQualitiesGood = snapshot != null
                        && snapshot.metricQualities().values().stream().allMatch(q -> q != null && q == 1);
                boolean telemetryFreshAndGood = telemetryStoreAvailable
                        && snapshot != null
                        && snapshot.sampleCount() > 0
                        && hasMonitoredValues
                        && allMetricQualitiesGood
                        && snapshot.latestTimestamp() != null
                        && !snapshot.latestTimestamp().isAfter(now)
                        && Duration.between(snapshot.latestTimestamp(), now).compareTo(freshnessThreshold) <= 0
                        && snapshot.worstQuality() == 1;

                List<ActivePolicyEvalEvidence> policyEvidence = activeEvalStates.getOrDefault(member.entityId(), List.of());
                // Historical alerts remain visible. Only a current TRUE belonging to this alert's
                // own active policy/version can prove it; neither unrelated CLEAR nor TRUE is authority.
                boolean provenOpenFault = impaired && collectorHealthy && telemetryFreshAndGood
                        && faultAlerts.stream().anyMatch(alert -> policyEvidence.stream().anyMatch(row ->
                                Objects.equals(alert.policyId(), row.policyId())
                                        && Objects.equals(alert.policyVersionNo(), row.activeVersionNo())
                                        && isCurrentBreach(row, now, freshnessThreshold)));
                if (impaired && !provenOpenFault) {
                    unevaluatedCount++;
                    unevaluatedEntityIds.add(member.entityId().toString());
                    continue;
                }
                if (provenOpenFault) {
                    impactedEntityIds.add(member.entityId().toString());
                    if ("REDUNDANT".equals(member.role())) {
                        impactedRedundantCount++;
                    } else {
                        impactedPrimaryCount++;
                    }
                    continue;
                }

                if (monitoringGapAlert) {
                    unevaluatedCount++;
                    unevaluatedEntityIds.add(member.entityId().toString());
                    continue;
                }

                if (expectedStateActive) {
                    expectedStateCount++;
                    unevaluatedCount++;
                    unevaluatedEntityIds.add(member.entityId().toString());
                    continue;
                }


                // Persisted TRUE counts only with current collector/telemetry authority and an evaluation that is
                // non-future and fresh in absolute terms (32A: not before freshness checks, not tied to other metrics).
                boolean anyPolicyBreached = collectorHealthy && telemetryFreshAndGood && policyEvidence.stream()
                        .anyMatch(row -> isCurrentBreach(row, now, freshnessThreshold));
                boolean anyPolicyUnverified = telemetryFreshAndGood && policyEvidence.stream().anyMatch(row -> {
                    EvalStateSnapshot state = row.state();
                    Instant observedAt = state.lastObservedAt();
                    return row.activeVersionNo() == null || state.lastEvalResult() == TriState.UNKNOWN
                            || observedAt == null || observedAt.isAfter(now)
                            || observedAt.isBefore(snapshot.latestTimestamp());
                });

                if (anyPolicyBreached) {
                    impactedEntityIds.add(member.entityId().toString());
                    if ("REDUNDANT".equals(member.role())) {
                        impactedRedundantCount++;
                    } else {
                        impactedPrimaryCount++;
                    }
                } else if (collectorHealthy && telemetryFreshAndGood && !anyPolicyUnverified) {
                    healthyCount++;
                } else {
                    unevaluatedCount++;
                    unevaluatedEntityIds.add(member.entityId().toString());
                }
            }

            int maxPossibleHealthy = healthyCount + unevaluatedCount;
            boolean hasProvenFault = impactedPrimaryCount > 0 || impactedRedundantCount > 0;
            boolean insufficiencyProven = !membersTruncated && maxPossibleHealthy < svc.minHealthyMembers();
            boolean insufficiencyPossible = healthyCount < svc.minHealthyMembers() && !insufficiencyProven;
            boolean hasRedundantMembers = members.stream().anyMatch(m -> "REDUNDANT".equals(m.role()));

            String redundancyStatus;
            String serviceSemanticState;
            if (insufficiencyProven) {
                if (hasProvenFault) {
                    redundancyStatus = (impactedPrimaryCount > 0 && impactedRedundantCount > 0)
                            ? "FAILOVER_FAILURE"
                            : "SERVICE_IMPACT";
                    serviceSemanticState = "SLA_DEGRADED";
                } else {
                    redundancyStatus = "INSUFFICIENT_QUALIFIED_MEMBERS";
                    serviceSemanticState = "MONITORING_DEGRADED";
                }
            } else if (insufficiencyPossible) {
                redundancyStatus = hasProvenFault
                        ? "COMPONENT_FAILURE_SERVICE_IMPACT_UNVERIFIED"
                        : "MONITORING_DEGRADED";
                serviceSemanticState = "MONITORING_DEGRADED";
            } else if (hasProvenFault) {
                if (hasRedundantMembers && impactedRedundantCount == 0 && unevaluatedCount == 0 && !membersTruncated) {
                    redundancyStatus = "COMPONENT_FAILURE_REDUNDANCY_HEALTHY";
                } else if (hasRedundantMembers && impactedRedundantCount == 0) {
                    redundancyStatus = "COMPONENT_FAILURE_REDUNDANCY_UNVERIFIED";
                } else {
                    redundancyStatus = "COMPONENT_FAILURE_REDUNDANCY_DEGRADED";
                }
                serviceSemanticState = "REDUNDANCY_LOST";
            } else if (unevaluatedCount > 0 || membersTruncated) {
                redundancyStatus = "MONITORING_DEGRADED_REDUNDANCY_UNVERIFIED";
                serviceSemanticState = "MONITORING_DEGRADED";
            } else {
                redundancyStatus = "HEALTHY";
                serviceSemanticState = "UP";
            }

            boolean restorationVerified = healthyCount >= svc.minHealthyMembers()
                    && impactedEntityIds.isEmpty()
                    && unevaluatedCount == 0
                    && expectedStateCount == 0
                    && !membersTruncated;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("serviceId", svc.serviceId().toString());
            item.put("name", svc.name());
            item.put("criticality", svc.criticality());
            item.put("redundancyStatus", redundancyStatus);
            item.put("semanticState", serviceSemanticState);
            item.put("healthyMembers", healthyCount);
            item.put("impactedMembers", impactedPrimaryCount + impactedRedundantCount);
            item.put("unevaluatedMembers", unevaluatedCount);
            item.put("requiredMinHealthy", svc.minHealthyMembers());
            item.put("maxPossibleHealthyMembers", membersTruncated ? null : maxPossibleHealthy);
            item.put("componentFaultsPresent", hasProvenFault);
            item.put("serviceInsufficiencyProven", insufficiencyProven);
            item.put("serviceInsufficiencyPossible", insufficiencyPossible);
            item.put("restorationVerified", restorationVerified);
            item.put("servicesTruncated", servicesTruncated);
            item.put("membersTruncated", membersTruncated);
            item.put("impactedEntityIds", List.copyOf(impactedEntityIds));
            item.put("unevaluatedEntityIds", List.copyOf(unevaluatedEntityIds));
            impacts.add(item);
        }
        return new ServiceImpactAssessmentResult(impacts, servicesTruncated, anyMembersTruncated);
    }

    private static boolean isCurrentBreach(ActivePolicyEvalEvidence row, Instant now, Duration freshness) {
        EvalStateSnapshot state = row.state();
        Instant observedAt = state.lastObservedAt();
        return row.activeVersionNo() != null && state.lastEvalResult() == TriState.TRUE
                && observedAt != null && !observedAt.isAfter(now)
                && Duration.between(observedAt, now).compareTo(freshness) <= 0;
    }

    private static Map<UUID, CollectorHealthAssessment> safeCollectorMap(Map<UUID, CollectorHealthAssessment> raw) {
        return raw == null ? Map.of() : raw;
    }

    private static Map<UUID, List<ActivePolicyEvalEvidence>> safeEvalMap(Map<UUID, List<ActivePolicyEvalEvidence>> raw) {
        return raw == null ? Map.of() : raw;
    }
}
