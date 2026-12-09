package com.platform.core.domain.incident;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Evaluates service-level dependency health and redundancy posture per Platform_22 §15.8:
 * distinguishes {@code COMPONENT_FAILURE_REDUNDANCY_HEALTHY}, {@code COMPONENT_FAILURE_REDUNDANCY_DEGRADED},
 * {@code FAILOVER_FAILURE}, {@code SERVICE_IMPACT}, and {@code MONITORING_DEGRADED}.
 * Never classifies a silent member as healthy or verified-restored when its collector is OFFLINE/DEGRADED.
 */
@Service
public class ServiceImpactService {

    private final TopologyDependencyRepository topologyRepo;
    private final AlertCurrentRepository alertRepo;
    private final CollectorHealthPort collectorPort;
    private final Clock clock;

    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo
    ) {
        this(topologyRepo, alertRepo, null, Clock.systemUTC());
    }

    @Autowired
    public ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort
    ) {
        this(topologyRepo, alertRepo, collectorPort, Clock.systemUTC());
    }

    ServiceImpactService(
            TopologyDependencyRepository topologyRepo,
            AlertCurrentRepository alertRepo,
            @Nullable CollectorHealthPort collectorPort,
            Clock clock
    ) {
        this.topologyRepo = topologyRepo;
        this.alertRepo = alertRepo;
        this.collectorPort = collectorPort;
        this.clock = clock;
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

            Map<UUID, CollectorHealthAssessment> memberCollectors = Map.of();
            if (collectorPort != null) {
                List<UUID> memberIds = members.stream().map(ServiceMember::entityId).distinct().toList();
                Map<UUID, CollectorHealthAssessment> assessed = collectorPort.assessEntities(tenantId, memberIds, now);
                if (assessed != null) {
                    memberCollectors = assessed;
                }
            }

            int healthyCount = 0;
            int unevaluatedCount = 0;
            int impactedPrimaryCount = 0;
            int impactedRedundantCount = 0;
            List<String> impactedEntityIds = new ArrayList<>();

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
                boolean monitoringGap = !impaired && memberAlerts.stream().anyMatch(a ->
                        !"CLOSED".equalsIgnoreCase(a.lifecycleState())
                        && !"RESOLVED".equalsIgnoreCase(a.lifecycleState())
                        && ("MONITORING_DEGRADED".equals(a.semanticState())
                            || "STALE".equals(a.semanticState())
                            || "UNKNOWN".equals(a.semanticState())
                            || "NO_DATA".equals(a.semanticState())));
                CollectorHealthAssessment ch = memberCollectors.get(member.entityId());
                boolean collectorUnverified = ch != null && (CollectorHealthAssessment.OFFLINE.equals(ch.status())
                        || CollectorHealthAssessment.DEGRADED.equals(ch.status()));
                if (impaired) {
                    impactedEntityIds.add(member.entityId().toString());
                    if ("REDUNDANT".equals(member.role())) {
                        impactedRedundantCount++;
                    } else {
                        impactedPrimaryCount++;
                    }
                } else if (monitoringGap || collectorUnverified) {
                    unevaluatedCount++;
                } else {
                    healthyCount++;
                }
            }

            String redundancyStatus;
            String serviceSemanticState;
            if (healthyCount < svc.minHealthyMembers()) {
                if (impactedPrimaryCount == 0 && impactedRedundantCount == 0 && unevaluatedCount > 0) {
                    redundancyStatus = "MONITORING_DEGRADED";
                    serviceSemanticState = "MONITORING_DEGRADED";
                } else {
                    redundancyStatus = impactedPrimaryCount > 0 && impactedRedundantCount > 0
                            ? "FAILOVER_FAILURE"
                            : "SERVICE_IMPACT";
                    serviceSemanticState = "SLA_DEGRADED";
                }
            } else if (impactedRedundantCount > 0 || impactedPrimaryCount > 0) {
                redundancyStatus = members.stream().anyMatch(m -> "REDUNDANT".equals(m.role()))
                        && impactedRedundantCount == 0
                        ? "COMPONENT_FAILURE_REDUNDANCY_HEALTHY"
                        : "COMPONENT_FAILURE_REDUNDANCY_DEGRADED";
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
                    && unevaluatedCount == 0;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("serviceId", svc.serviceId().toString());
            item.put("name", svc.name());
            item.put("criticality", svc.criticality());
            item.put("redundancyStatus", redundancyStatus);
            item.put("semanticState", serviceSemanticState);
            item.put("healthyMembers", healthyCount);
            item.put("unevaluatedMembers", unevaluatedCount);
            item.put("requiredMinHealthy", svc.minHealthyMembers());
            item.put("restorationVerified", restorationVerified);
            item.put("impactedEntityIds", impactedEntityIds);
            impacts.add(item);
        }
        return impacts;
    }
}
