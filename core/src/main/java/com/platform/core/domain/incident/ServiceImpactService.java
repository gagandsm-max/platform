package com.platform.core.domain.incident;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.persistence.AlertCurrentRepository;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Evaluates service-level dependency health, redundancy posture, and evidence-grounded
 * restoration per Platform_22 §15.8:
 * <ul>
 *   <li>OI6-01: Absence of open alerts (including never-monitored or closed-alert-only entities)
 *       never counts as healthy or verified restoration; requires collector {@code HEALTHY} PLUS
 *       fresh, good-quality telemetry evidence.</li>
 *   <li>OI6-02: Distinguishes proven service insufficiency ({@code healthy + unevaluated < minHealthy})
 *       from possible insufficiency ({@code healthy < minHealthy <= healthy + unevaluated}) while
 *       preserving proven component faults separately.</li>
 * </ul>
 */
@Service
public class ServiceImpactService {

    private static final Duration TELEMETRY_LOOKBACK = Duration.ofHours(24);
    private static final long DEFAULT_FRESHNESS_SECONDS = 300L;

    private final TopologyDependencyRepository topologyRepo;
    private final AlertCurrentRepository alertRepo;
    private final CollectorHealthPort collectorPort;
    private final TelemetryHealthEvidencePort telemetryPort;
    private final Duration freshnessThreshold;
    private final Clock clock;

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo
    ) {
        this(topologyRepo, alertRepo, null, null, DEFAULT_FRESHNESS_SECONDS, Clock.systemUTC());
    }

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort
    ) {
        this(topologyRepo, alertRepo, collectorPort, null, DEFAULT_FRESHNESS_SECONDS, Clock.systemUTC());
    }

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort
    ) {
        this(topologyRepo, alertRepo, collectorPort, telemetryPort, DEFAULT_FRESHNESS_SECONDS, Clock.systemUTC());
    }

    @Autowired
    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
            @Value("${platform.telemetry.read.freshness-threshold-seconds:300}") long freshnessSeconds
    ) {
        this(topologyRepo, alertRepo, collectorPort, telemetryPort, freshnessSeconds, Clock.systemUTC());
    }

    ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            Clock clock
    ) {
        this(topologyRepo, alertRepo, collectorPort, null, DEFAULT_FRESHNESS_SECONDS, clock);
    }

    ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            @Nullable TelemetryHealthEvidencePort telemetryPort,
            long freshnessSeconds,
            Clock clock
    ) {
        this.topologyRepo = topologyRepo;
        this.alertRepo = alertRepo;
        this.collectorPort = collectorPort;
        this.telemetryPort = telemetryPort;
        this.freshnessThreshold = Duration.ofSeconds(Math.max(1L, freshnessSeconds));
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public List<Map<String, Object>> assessImpactedServices(UUID tenantId, Set<UUID> affectedEntities) {
        if (affectedEntities == null || affectedEntities.isEmpty()) {
            return List.of();
        }
        Instant now = Instant.now(clock);
        List<ServiceDefinition> services = topologyRepo.listServices(tenantId);
        List<Map<String, Object>> impacts = new ArrayList<>();

        for (ServiceDefinition svc : services) {
            List<ServiceMember> members = topologyRepo.listServiceMembers(tenantId, svc.serviceId());
            if (members.isEmpty()) {
                continue;
            }
            boolean touchesService = members.stream().anyMatch(m -> affectedEntities.contains(m.entityId()));
            if (!touchesService) {
                continue;
            }

            List<UUID> memberIds = members.stream().map(ServiceMember::entityId).distinct().toList();
            Map<UUID, CollectorHealthAssessment> memberCollectors = Map.of();
            if (collectorPort != null) {
                Map<UUID, CollectorHealthAssessment> assessed = collectorPort.assessEntities(tenantId, memberIds, now);
                if (assessed != null) {
                    memberCollectors = assessed;
                }
            }

            TelemetryEvidenceBatch telemetryBatch = telemetryPort == null
                    ? null
                    : telemetryPort.readLatestForEntities(tenantId, memberIds, now.minus(TELEMETRY_LOOKBACK), now);
            boolean telemetryStoreAvailable = telemetryBatch != null && telemetryBatch.storeAvailable();
            Map<UUID, EntityTelemetrySnapshot> snapshots = telemetryStoreAvailable
                    ? telemetryBatch.snapshotsByEntity()
                    : Map.of();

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
                boolean impaired = memberAlerts.stream().anyMatch(a ->
                        !"CLOSED".equalsIgnoreCase(a.lifecycleState())
                        && !"RESOLVED".equalsIgnoreCase(a.lifecycleState())
                        && !"EXPECTED_STATE".equalsIgnoreCase(a.semanticState())
                        && ("DOWN".equals(a.semanticState())
                            || "DEGRADED".equals(a.semanticState())
                            || "SLA_DEGRADED".equals(a.semanticState())
                            || "REDUNDANCY_LOST".equals(a.semanticState())));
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
                        && "EXPECTED_STATE".equalsIgnoreCase(a.semanticState()));

                if (impaired) {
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

                // OI6-01: absence of alerts (or closed/resolved alerts alone) is never sufficient;
                // require collector HEALTHY AND positive fresh GOOD telemetry snapshot.
                CollectorHealthAssessment ch = memberCollectors.get(member.entityId());
                boolean collectorHealthy = collectorPort != null
                        && ch != null
                        && CollectorHealthAssessment.HEALTHY.equals(ch.status());
                EntityTelemetrySnapshot snapshot = snapshots.get(member.entityId());
                boolean telemetryFreshAndGood = telemetryStoreAvailable
                        && snapshot != null
                        && snapshot.sampleCount() > 0
                        && snapshot.latestTimestamp() != null
                        && !snapshot.latestTimestamp().isAfter(now)
                        && Duration.between(snapshot.latestTimestamp(), now).compareTo(freshnessThreshold) <= 0
                        && snapshot.worstQuality() == 1;

                if (collectorHealthy && telemetryFreshAndGood) {
                    healthyCount++;
                } else {
                    unevaluatedCount++;
                    unevaluatedEntityIds.add(member.entityId().toString());
                }
            }

            int maxPossibleHealthy = healthyCount + unevaluatedCount;
            boolean hasProvenFault = impactedPrimaryCount > 0 || impactedRedundantCount > 0;
            boolean insufficiencyProven = maxPossibleHealthy < svc.minHealthyMembers();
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
                // OI6-02: unknown/unevaluated members could satisfy minHealthyMembers; preserve proven
                // component faults without falsely asserting SLA_DEGRADED / SERVICE_IMPACT.
                redundancyStatus = hasProvenFault
                        ? "COMPONENT_FAILURE_SERVICE_IMPACT_UNVERIFIED"
                        : "MONITORING_DEGRADED";
                serviceSemanticState = "MONITORING_DEGRADED";
            } else if (hasProvenFault) {
                if (hasRedundantMembers && impactedRedundantCount == 0 && unevaluatedCount == 0) {
                    redundancyStatus = "COMPONENT_FAILURE_REDUNDANCY_HEALTHY";
                } else if (hasRedundantMembers && impactedRedundantCount == 0) {
                    redundancyStatus = "COMPONENT_FAILURE_REDUNDANCY_UNVERIFIED";
                } else {
                    redundancyStatus = "COMPONENT_FAILURE_REDUNDANCY_DEGRADED";
                }
                serviceSemanticState = "REDUNDANCY_LOST";
            } else if (unevaluatedCount > 0) {
                redundancyStatus = "MONITORING_DEGRADED_REDUNDANCY_UNVERIFIED";
                serviceSemanticState = "MONITORING_DEGRADED";
            } else {
                redundancyStatus = "HEALTHY";
                serviceSemanticState = "UP";
            }

            boolean restorationVerified = healthyCount >= svc.minHealthyMembers()
                    && impactedEntityIds.isEmpty()
                    && unevaluatedCount == 0
                    && expectedStateCount == 0;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("serviceId", svc.serviceId().toString());
            item.put("name", svc.name());
            item.put("criticality", svc.criticality());
            item.put("redundancyStatus", redundancyStatus);
            item.put("semanticState", serviceSemanticState);
            item.put("healthyMembers", healthyCount);
            item.put("unevaluatedMembers", unevaluatedCount);
            item.put("requiredMinHealthy", svc.minHealthyMembers());
            item.put("maxPossibleHealthyMembers", maxPossibleHealthy);
            item.put("componentFaultsPresent", hasProvenFault);
            item.put("serviceInsufficiencyProven", insufficiencyProven);
            item.put("serviceInsufficiencyPossible", insufficiencyPossible);
            item.put("restorationVerified", restorationVerified);
            item.put("impactedEntityIds", List.copyOf(impactedEntityIds));
            item.put("unevaluatedEntityIds", List.copyOf(unevaluatedEntityIds));
            impacts.add(item);
        }
        return impacts;
    }
}
