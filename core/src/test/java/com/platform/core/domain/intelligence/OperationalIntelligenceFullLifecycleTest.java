package com.platform.core.domain.intelligence;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.incident.ChangeIntelligencePort;
import com.platform.core.domain.incident.EntityDependencyEdge;
import com.platform.core.domain.incident.ExternalChangeFact;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentCorrelationService;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.IncidentFlightRecorderBundle;
import com.platform.core.domain.incident.IncidentFlightRecorderService;
import com.platform.core.domain.incident.RcaEngineService;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.incident.ServiceDefinition;
import com.platform.core.domain.incident.ServiceImpactService;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.AlertPolicyRepository.ActivePolicyEvalEvidence;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end Operational Intelligence lifecycle verification using real domain services:
 * Healthy Baseline (and No-Data / Good-Quality-Only non-UP guards)
 * -> Controlled Fault
 * -> Alert Qualification & Dependency Correlation
 * -> Evidence-Backed Deterministic RCA (INCONCLUSIVE on degraded collector -> CONCLUDED on recovery)
 * -> Incident Flight Recorder Pinning
 * -> Verified Restoration & Observed Value Analytics
 * -> Cross-Tenant Isolation.
 */
@ExtendWith(MockitoExtension.class)
class OperationalIntelligenceFullLifecycleTest {

    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ROUTER_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID SWITCH_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
    private static final UUID SERVICE_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000005001");
    private static final UUID POLICY_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000f001");

    @Mock private TenantService tenants;
    @Mock private EntityService entities;
    @Mock private MembershipRepository memberships;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private AlertLifecycleEventRepository alertEventRepo;
    @Mock private AlertPolicyRepository policyRepo;
    @Mock private IncidentRepository incidentRepo;
    @Mock private TopologyDependencyRepository topologyRepo;
    @Mock private RcaRepository rcaRepo;

    private final Map<UUID, AlertCurrent> alertsById = new LinkedHashMap<>();
    private final List<AlertLifecycleEvent> alertEvents = new ArrayList<>();
    private final Map<UUID, Incident> incidentsById = new LinkedHashMap<>();
    private final Map<UUID, List<UUID>> linkedAlerts = new HashMap<>();
    private final Map<UUID, List<IncidentEvent>> incEvents = new HashMap<>();
    private final Map<UUID, RcaInvestigation> rcaInvs = new LinkedHashMap<>();
    private final Map<UUID, List<RcaRevision>> rcaRevs = new HashMap<>();
    private final Map<UUID, List<RcaFeedback>> rcaFeedbacks = new HashMap<>();
    private final Map<UUID, List<EvalStateSnapshot>> activeEvalStates = new HashMap<>();
    private final AtomicReference<Map<UUID, CollectorHealthAssessment>> collectors = new AtomicReference<>(Map.of());
    private final AtomicReference<Map<UUID, EntityTelemetrySnapshot>> telemetry = new AtomicReference<>(Map.of());
    private final AtomicReference<List<ExternalChangeFact>> changes = new AtomicReference<>(List.of());

    private Instant baseTime;
    private HealthQueryService healthQueryService;
    private ServiceImpactService serviceImpactService;
    private IncidentCorrelationService correlationService;
    private RcaEngineService rcaEngineService;
    private IncidentFlightRecorderService flightRecorderService;
    private OperationalValueAnalyticsService valueAnalytics;

    @BeforeEach
    void setUp() {
        baseTime = Instant.now();
        alertsById.clear();
        alertEvents.clear();
        incidentsById.clear();
        linkedAlerts.clear();
        incEvents.clear();
        rcaInvs.clear();
        rcaRevs.clear();
        rcaFeedbacks.clear();
        activeEvalStates.clear();

        doNothing().when(tenants).requireExists(any());

        Entity router = new Entity(ROUTER_ID, TENANT_A, "router", "edge-rtr-01", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, baseTime, baseTime, "system", baseTime, baseTime);
        Entity sw = new Entity(SWITCH_ID, TENANT_A, "switch", "dist-sw-01", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, baseTime, baseTime, "system", baseTime, baseTime);

        lenient().when(entities.list(eq(TENANT_A), anyInt(), anyInt()))
                .thenReturn(new PageResult<>(List.of(router, sw), 1, PageResult.MAX_LIMIT, 2L, false));

        // Stateful repository stubs strictly scoped by tenantId
        lenient().when(alertRepo.listFiltered(any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), anyLong()))
                .thenAnswer(inv -> {
                    UUID tid = inv.getArgument(0);
                    UUID filterEntity = inv.getArgument(4);
                    long offset = inv.getArgument(9);
                    if (offset > 0) {
                        return List.of();
                    }
                    return alertsById.values().stream()
                            .filter(a -> tid.equals(a.tenantId()))
                            .filter(a -> filterEntity == null || filterEntity.equals(a.entityId()))
                            .toList();
                });
        lenient().when(alertRepo.findByTenantAndId(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID aid = inv.getArgument(1);
            AlertCurrent a = alertsById.get(aid);
            return a != null && tid.equals(a.tenantId()) ? Optional.of(a) : Optional.empty();
        });
        lenient().when(alertRepo.findByTenantAndIdForUpdate(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID aid = inv.getArgument(1);
            AlertCurrent a = alertsById.get(aid);
            return a != null && tid.equals(a.tenantId()) ? Optional.of(a) : Optional.empty();
        });
        lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(inv -> {
            AlertCurrent updated = inv.getArgument(0);
            long exp = inv.getArgument(1);
            AlertCurrent cur = alertsById.get(updated.alertId());
            if (cur == null || cur.version() != exp) {
                return 0;
            }
            alertsById.put(updated.alertId(), updated);
            return 1;
        });

        lenient().when(alertEventRepo.listForAlertsInWindow(any(), any(), any(), any(), anyInt()))
                .thenAnswer(inv -> {
                    UUID tid = inv.getArgument(0);
                    Collection<UUID> ids = inv.getArgument(1);
                    return alertEvents.stream()
                            .filter(e -> tid.equals(e.tenantId()) && ids.contains(e.alertId()))
                            .toList();
                });

        lenient().when(policyRepo.listActivePolicyEvalStatesByEntity(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            Collection<UUID> eids = inv.getArgument(1);
            if (!TENANT_A.equals(tid) || eids == null) {
                return Map.of();
            }
            Map<UUID, List<EvalStateSnapshot>> out = new HashMap<>();
            for (UUID eid : eids) {
                if (activeEvalStates.containsKey(eid)) {
                    out.put(eid, activeEvalStates.get(eid));
                }
            }
            return out;
        });
        lenient().when(policyRepo.listActivePolicyEvalEvidenceByEntity(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            Collection<UUID> eids = inv.getArgument(1);
            if (!TENANT_A.equals(tid) || eids == null) {
                return Map.of();
            }
            Map<UUID, List<ActivePolicyEvalEvidence>> out = new HashMap<>();
            for (UUID eid : eids) {
                if (activeEvalStates.containsKey(eid)) {
                    out.put(eid, activeEvalStates.get(eid).stream()
                            .map(state -> new ActivePolicyEvalEvidence(POLICY_ID, 1, state)).toList());
                }
            }
            return out;
        });

        EntityDependencyEdge edge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT_A, SWITCH_ID, ROUTER_ID,
                "DEPENDS_ON", "LLDP", "HIGH", baseTime.minusSeconds(30), 3600, true, 1L, baseTime, baseTime);
        ServiceDefinition coreSvc = new ServiceDefinition(
                SERVICE_ID, TENANT_A, "Core Transport", "CRITICAL", 2, 1L, baseTime, baseTime);
        List<ServiceMember> members = List.of(
                new ServiceMember(SERVICE_ID, TENANT_A, ROUTER_ID, "PRIMARY", 1, baseTime),
                new ServiceMember(SERVICE_ID, TENANT_A, SWITCH_ID, "PRIMARY", 1, baseTime));

        lenient().when(topologyRepo.listActiveEdges(TENANT_A)).thenReturn(List.of(edge));
        lenient().when(topologyRepo.listActiveEdgesForEntities(eq(TENANT_A), any(), anyInt())).thenReturn(List.of(edge));
        lenient().when(topologyRepo.listServicesBounded(eq(TENANT_A), anyInt())).thenAnswer(inv -> {
            int limit = inv.getArgument(1);
            return limit <= 0 ? List.of() : List.of(coreSvc);
        });
        lenient().when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT_A), any(), anyInt())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Collection<UUID> entityIds = inv.getArgument(1);
            int limit = inv.getArgument(2);
            if (limit <= 0 || entityIds == null || (!entityIds.contains(ROUTER_ID) && !entityIds.contains(SWITCH_ID))) {
                return List.of();
            }
            return List.of(coreSvc);
        });
        lenient().when(topologyRepo.listServiceMembersBounded(eq(TENANT_A), eq(SERVICE_ID), anyInt())).thenAnswer(inv -> {
            int limit = inv.getArgument(2);
            return members.size() <= limit ? members : members.subList(0, limit);
        });

        lenient().when(incidentRepo.findOpenByCorrelationKeyForUpdate(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            String key = inv.getArgument(1);
            return incidentsById.values().stream()
                    .filter(i -> tid.equals(i.tenantId()) && key.equals(i.correlationKey())
                            && ("OPEN".equals(i.state()) || "ACKNOWLEDGED".equals(i.state())))
                    .findFirst();
        });
        lenient().when(incidentRepo.insertIfNoOpenConflict(any())).thenAnswer(inv -> {
            Incident i = inv.getArgument(0);
            incidentsById.put(i.incidentId(), i);
            return true;
        });
        lenient().when(incidentRepo.findByTenantAndId(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            Incident i = incidentsById.get(iid);
            return i != null && tid.equals(i.tenantId()) ? Optional.of(i) : Optional.empty();
        });
        lenient().when(incidentRepo.findByTenantAndIdForUpdate(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            Incident i = incidentsById.get(iid);
            return i != null && tid.equals(i.tenantId()) ? Optional.of(i) : Optional.empty();
        });
        lenient().when(incidentRepo.listByTenant(any(), any(), any(), any(), anyInt(), anyLong())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            return incidentsById.values().stream().filter(i -> tid.equals(i.tenantId())).toList();
        });
        lenient().doAnswer(inv -> {
            UUID iid = inv.getArgument(0);
            UUID aid = inv.getArgument(1);
            linkedAlerts.computeIfAbsent(iid, k -> new ArrayList<>()).add(aid);
            return null;
        }).when(incidentRepo).linkAlert(any(), any(), any(), any(), anyString());
        lenient().when(incidentRepo.listLinkedAlertIds(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            Incident inc = incidentsById.get(iid);
            if (inc == null || !tid.equals(inc.tenantId())) {
                return List.of();
            }
            return List.copyOf(linkedAlerts.getOrDefault(iid, List.of()));
        });
        lenient().when(incidentRepo.listLinkedAlertIdsBounded(any(), any(), anyInt())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            int limit = inv.getArgument(2);
            Incident inc = incidentsById.get(iid);
            if (inc == null || !tid.equals(inc.tenantId())) {
                return List.of();
            }
            List<UUID> all = linkedAlerts.getOrDefault(iid, List.of());
            return all.size() <= limit ? List.copyOf(all) : List.copyOf(all.subList(0, limit));
        });
        lenient().when(incidentRepo.nextSeqForIncident(any(), any())).thenAnswer(inv -> {
            UUID iid = inv.getArgument(1);
            return (long) incEvents.getOrDefault(iid, List.of()).size() + 1L;
        });
        lenient().doAnswer(inv -> {
            IncidentEvent ev = inv.getArgument(0);
            incEvents.computeIfAbsent(ev.incidentId(), k -> new ArrayList<>()).add(ev);
            return null;
        }).when(incidentRepo).appendEvent(any());
        lenient().when(incidentRepo.listEvents(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            Incident inc = incidentsById.get(iid);
            if (inc == null || !tid.equals(inc.tenantId())) {
                return List.of();
            }
            return List.copyOf(incEvents.getOrDefault(iid, List.of()));
        });
        lenient().when(incidentRepo.listEventsBounded(any(), any(), anyInt())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            int limit = inv.getArgument(2);
            Incident inc = incidentsById.get(iid);
            if (inc == null || !tid.equals(inc.tenantId())) {
                return List.of();
            }
            List<IncidentEvent> all = incEvents.getOrDefault(iid, List.of());
            return all.size() <= limit ? List.copyOf(all) : List.copyOf(all.subList(0, limit));
        });
        lenient().when(incidentRepo.listPinnedEventsBounded(any(), any(), anyInt())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            int limit = inv.getArgument(2);
            Incident inc = incidentsById.get(iid);
            if (inc == null || !tid.equals(inc.tenantId())) {
                return List.of();
            }
            return incEvents.getOrDefault(iid, List.of()).stream()
                    .filter(ev -> IncidentFlightRecorderService.EVENT_PINNED.equals(ev.type()))
                    .limit(limit)
                    .toList();
        });
        lenient().when(incidentRepo.updateIncidentStateWithVersionCheck(
                any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            Incident cur = incidentsById.get(iid);
            long exp = inv.getArgument(8);
            if (cur == null || !tid.equals(cur.tenantId()) || cur.version() != exp) {
                return 0;
            }
            String st = inv.getArgument(2);
            String prio = inv.getArgument(3);
            String owner = inv.getArgument(4);
            String rca = inv.getArgument(5);
            Instant resolvedAt = inv.getArgument(6);
            Instant closedAt = inv.getArgument(7);
            Instant updatedAt = inv.getArgument(9);
            incidentsById.put(iid, new Incident(
                    cur.incidentId(), cur.tenantId(), cur.correlationKey(), cur.title(),
                    st != null ? st : cur.state(),
                    prio != null ? prio : cur.priority(),
                    owner != null ? owner : cur.ownerRef(),
                    cur.rootScope(),
                    rca != null ? rca : cur.rcaStatus(),
                    cur.itsmSyncState(),
                    cur.openedAt(),
                    resolvedAt != null ? resolvedAt : cur.resolvedAt(),
                    closedAt != null ? closedAt : cur.closedAt(),
                    cur.reopenOf(),
                    cur.version() + 1L,
                    cur.createdAt(),
                    updatedAt));
            return 1;
        });

        lenient().when(rcaRepo.findByTenantAndIncident(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID iid = inv.getArgument(1);
            return rcaInvs.values().stream()
                    .filter(r -> tid.equals(r.tenantId()) && iid.equals(r.incidentId()))
                    .findFirst();
        });
        lenient().when(rcaRepo.listRevisions(any(), any())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID rid = inv.getArgument(1);
            RcaInvestigation rca = rcaInvs.get(rid);
            if (rca == null || !tid.equals(rca.tenantId())) {
                return List.of();
            }
            return rcaRevs.getOrDefault(rid, List.of()).stream()
                    .sorted(Comparator.comparingInt(RcaRevision::revisionNo).reversed())
                    .toList();
        });
        lenient().when(rcaRepo.listRevisionsBounded(any(), any(), anyInt())).thenAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID rid = inv.getArgument(1);
            int limit = inv.getArgument(2);
            RcaInvestigation rca = rcaInvs.get(rid);
            if (rca == null || !tid.equals(rca.tenantId())) {
                return List.of();
            }
            return rcaRevs.getOrDefault(rid, List.of()).stream()
                    .sorted(Comparator.comparingInt(RcaRevision::revisionNo).reversed())
                    .limit(limit)
                    .toList();
        });
        lenient().doAnswer(inv -> {
            RcaInvestigation r = inv.getArgument(0);
            rcaInvs.put(r.rcaId(), r);
            return null;
        }).when(rcaRepo).insertInvestigation(any());
        lenient().doAnswer(inv -> {
            UUID tid = inv.getArgument(0);
            UUID rid = inv.getArgument(1);
            String state = inv.getArgument(2);
            int revNo = inv.getArgument(3);
            Instant ts = inv.getArgument(4);
            RcaInvestigation cur = rcaInvs.get(rid);
            if (cur != null && tid.equals(cur.tenantId())) {
                rcaInvs.put(rid, new RcaInvestigation(
                        cur.rcaId(), cur.tenantId(), cur.incidentId(), state, revNo,
                        cur.version() + 1L, cur.createdAt(), ts));
            }
            return null;
        }).when(rcaRepo).updateInvestigation(any(), any(), anyString(), anyInt(), any());
        lenient().doAnswer(inv -> {
            RcaRevision rev = inv.getArgument(0);
            rcaRevs.computeIfAbsent(rev.rcaId(), k -> new ArrayList<>()).add(rev);
            return null;
        }).when(rcaRepo).insertRevision(any());
        lenient().when(rcaRepo.listFeedback(any(), any())).thenAnswer(inv -> {
            UUID rid = inv.getArgument(1);
            return List.copyOf(rcaFeedbacks.getOrDefault(rid, List.of()));
        });
        lenient().when(rcaRepo.listFeedbackBounded(any(), any(), anyInt())).thenAnswer(inv -> {
            UUID rid = inv.getArgument(1);
            int limit = inv.getArgument(2);
            List<RcaFeedback> all = rcaFeedbacks.getOrDefault(rid, List.of());
            return all.size() <= limit ? List.copyOf(all) : List.copyOf(all.subList(0, limit));
        });

        CollectorHealthPort collectorPort = (tid, eids, asOf) -> {
            Map<UUID, CollectorHealthAssessment> cur = collectors.get();
            Map<UUID, CollectorHealthAssessment> out = new HashMap<>();
            for (UUID eid : eids) {
                if (cur.containsKey(eid)) {
                    out.put(eid, cur.get(eid));
                }
            }
            return out;
        };
        TelemetryHealthEvidencePort telemetryPort = (tid, eids, from, to) -> {
            Map<UUID, EntityTelemetrySnapshot> cur = telemetry.get();
            Map<UUID, EntityTelemetrySnapshot> out = new HashMap<>();
            for (UUID eid : eids) {
                if (cur.containsKey(eid)) {
                    out.put(eid, cur.get(eid));
                }
            }
            return new TelemetryEvidenceBatch(true, out);
        };
        ChangeIntelligencePort changePort = (tid, eids, from, to, limit) ->
                TENANT_A.equals(tid) ? changes.get() : List.of();

        serviceImpactService = new ServiceImpactService(
                topologyRepo, alertRepo, collectorPort, telemetryPort, policyRepo, 300L);
        healthQueryService = new HealthQueryService(
                tenants, entities, alertRepo, telemetryPort, collectorPort, memberships,
                topologyRepo, policyRepo, 300L);
        correlationService = new IncidentCorrelationService(tenants, alertRepo, incidentRepo, topologyRepo);
        rcaEngineService = new RcaEngineService(
                tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort, serviceImpactService, changePort);
        flightRecorderService = new IncidentFlightRecorderService(
                tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, telemetryPort, serviceImpactService, changePort);
        valueAnalytics = new OperationalValueAnalyticsService();
    }

    @Test
    void executesCompleteOperationalIntelligenceLifecycleEndToEnd() {
        // STAGE 0a: Collector HEALTHY alone with NO_DATA must stay NO_DATA (No Data != Device Down, never UP)
        collectors.set(Map.of(
                ROUTER_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", baseTime),
                SWITCH_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", baseTime)));
        telemetry.set(Map.of());
        HealthSummaryDto noData = healthQueryService.summary(TENANT_A, null, null, null, null, null);
        assertEquals("NO_DATA", noData.semanticState());
        assertEquals(Boolean.FALSE, serviceImpactService.assessImpactedServices(
                TENANT_A, Set.of(ROUTER_ID, SWITCH_ID)).get(0).get("restorationVerified"));

        // STAGE 0b: worstQuality == 1 with EMPTY monitored values -> UNKNOWN (Good quality != healthy values)
        telemetry.set(Map.of(
                ROUTER_ID, new EntityTelemetrySnapshot(ROUTER_ID, 1, baseTime.minusSeconds(10), 1, "s1", "snmp", Map.of(), Map.of(), Map.of()),
                SWITCH_ID, new EntityTelemetrySnapshot(SWITCH_ID, 1, baseTime.minusSeconds(10), 1, "s1", "snmp", Map.of(), Map.of(), Map.of())));
        assertEquals("UNKNOWN", healthQueryService.summary(TENANT_A, null, null, null, null, null).semanticState());
        assertEquals(Boolean.FALSE, serviceImpactService.assessImpactedServices(
                TENANT_A, Set.of(ROUTER_ID, SWITCH_ID)).get(0).get("restorationVerified"));

        // STAGE 0c: Verified healthy baseline (monitored CPU present + worstQuality=1 + healthy collector + clear policy eval)
        Instant sampleTs = Instant.now().minusSeconds(10);
        Instant evalTs = sampleTs.plusSeconds(2);
        telemetry.set(Map.of(
                ROUTER_ID, new EntityTelemetrySnapshot(ROUTER_ID, 1, sampleTs, 1, "s1", "snmp",
                        Map.of("cpu.utilization", 18.0), Map.of("cpu.utilization", 1), Map.of()),
                SWITCH_ID, new EntityTelemetrySnapshot(SWITCH_ID, 1, sampleTs, 1, "s1", "snmp",
                        Map.of("cpu.utilization", 20.0), Map.of("cpu.utilization", 1), Map.of())));
        EvalStateSnapshot baselineClear = new EvalStateSnapshot(
                0, 2, null, null, TriState.FALSE, evalTs, null, 18.0, 0, null, false);
        activeEvalStates.put(ROUTER_ID, List.of(baselineClear));
        activeEvalStates.put(SWITCH_ID, List.of(baselineClear));
        assertEquals("UP", healthQueryService.summary(TENANT_A, null, null, null, null, null).semanticState());
        Map<String, Object> baselineSvc = serviceImpactService.assessImpactedServices(
                TENANT_A, Set.of(ROUTER_ID, SWITCH_ID)).get(0);
        assertEquals("HEALTHY", baselineSvc.get("redundancyStatus"));
        assertEquals(Boolean.TRUE, baselineSvc.get("restorationVerified"));

        // STAGE 1: Controlled fault injected on router (CRITICAL) and dependent switch (DEGRADED)
        Instant faultAt = Instant.now().minusSeconds(60);
        UUID aRouterId = UUID.randomUUID();
        UUID aSwitchId = UUID.randomUUID();
        AlertCurrent aRouter = new AlertCurrent(
                aRouterId, TENANT_A, "k:router", ROUTER_ID, POLICY_ID, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKED", "alice", "alice", faultAt.plusSeconds(15),
                List.of(), 3, faultAt, faultAt.plusSeconds(20), "ev:router", null, 1L, faultAt, faultAt);
        AlertCurrent aSwitch = new AlertCurrent(
                aSwitchId, TENANT_A, "k:switch", SWITCH_ID, POLICY_ID, 1,
                "DEGRADED", "MAJOR", "HIGH", "NEW", null, null, null,
                List.of(), 2, faultAt.plusSeconds(5), faultAt.plusSeconds(25), "ev:switch", null, 1L, faultAt.plusSeconds(5), faultAt);
        alertsById.put(aRouterId, aRouter);
        alertsById.put(aSwitchId, aSwitch);
        alertEvents.add(new AlertLifecycleEvent(
                UUID.randomUUID(), TENANT_A, aRouterId, 1L, "NONE", "NEW", "SYSTEM", "eval", "CPU > 90", Map.of(), faultAt));
        activeEvalStates.put(ROUTER_ID, List.of(new EvalStateSnapshot(
                3, 0, faultAt, null, TriState.TRUE, faultAt.plusSeconds(20), null, 96.0, 0, null, false)));

        // TC-0001: Platform_02 §20, Platform_22 §§4, 5, 6.1.1 and POC L4.
        // The fixture has an open historical DOWN and a generic CPU breach, not qualified availability evidence.
        // Preserve the incident/correlation path without asserting current target DOWN.
        HealthSummaryDto faultSummary = healthQueryService.summary(TENANT_A, null, null, null, null, null);
        assertEquals("DEGRADED", faultSummary.semanticState());
        assertEquals(2L, faultSummary.countsByState().get("DEGRADED"));
        assertFalse(faultSummary.countsByState().containsKey("DOWN"));
        var faultGrid = healthQueryService.grid(TENANT_A, null, null, null, null, null, null, 50, null);
        assertEquals(2, faultGrid.items().size());
        var routerGrid = faultGrid.items().stream()
                .filter(item -> ROUTER_ID.toString().equals(item.id())).findFirst().orElseThrow();
        var switchGrid = faultGrid.items().stream()
                .filter(item -> SWITCH_ID.toString().equals(item.id())).findFirst().orElseThrow();
        assertEquals("DEGRADED", routerGrid.semanticState());
        assertEquals(1, routerGrid.openAlerts());
        assertEquals("DEGRADED", switchGrid.semanticState());
        assertEquals(1, switchGrid.openAlerts());
        assertEquals("DOWN", alertsById.get(aRouterId).semanticState());
        assertEquals("ACKED", alertsById.get(aRouterId).lifecycleState());
        Map<String, Object> impactedSvc = serviceImpactService.assessImpactedServices(
                TENANT_A, Set.of(ROUTER_ID, SWITCH_ID)).get(0);
        assertEquals("SERVICE_IMPACT", impactedSvc.get("redundancyStatus"));
        assertEquals(Boolean.FALSE, impactedSvc.get("restorationVerified"));

        // STAGE 2: Dependency correlation -> 1 incident rooted on ROUTER_ID
        List<Incident> correlated = correlationService.correlateOpenAlerts(TENANT_A, "correlator");
        assertEquals(1, correlated.size());
        Incident inc = correlated.get(0);
        assertTrue(inc.correlationKey().contains(ROUTER_ID.toString()));
        assertEquals(2, linkedAlerts.get(inc.incidentId()).size());

        // STAGE 3a: Collector offline on switch during first RCA run -> INCONCLUSIVE (no false causal certainty)
        collectors.set(Map.of(
                ROUTER_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", Instant.now()),
                SWITCH_ID, new CollectorHealthAssessment("OFFLINE", "SENSOR_WATERMARK_STALE", "s1", faultAt)));
        RcaRevision rev1 = rcaEngineService.evaluateIncidentRca(TENANT_A, inc.incidentId(), "rca-engine");
        assertEquals("INCONCLUSIVE", rev1.outcome());

        // STAGE 3b: Collector recovers + nullable ExternalChangeFact (OI7-04) -> CONCLUDED root=ROUTER_ID, causalProof=false
        collectors.set(Map.of(
                ROUTER_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", Instant.now()),
                SWITCH_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", Instant.now())));
        changes.set(List.of(new ExternalChangeFact(
                UUID.randomUUID(), TENANT_A, null, null, faultAt.minusSeconds(30), faultAt.minusSeconds(20),
                null, Set.of(ROUTER_ID), Set.of(), null, null, null, null, null, null, null, null)));
        RcaRevision rev2 = rcaEngineService.evaluateIncidentRca(TENANT_A, inc.incidentId(), "rca-engine");
        assertEquals("CONCLUDED", rev2.outcome());
        assertEquals(ROUTER_ID.toString(), String.valueOf(rev2.likelyCause().get("entityId")));
        // Idempotent repeat evaluation with identical evidence produces no spurious rev 3
        RcaRevision revRepeat = rcaEngineService.evaluateIncidentRca(TENANT_A, inc.incidentId(), "rca-engine");
        assertEquals(2, revRepeat.revisionNo());

        // STAGE 4: Flight Recorder capture & pin uses scoped query (OI7-01) and hashes immutable bundle
        IncidentFlightRecorderBundle.PinnedManifest pinned = flightRecorderService.pinIncidentWindow(
                TENANT_A, inc.incidentId(), "POST_INCIDENT_REVIEW", "alice");
        assertEquals("COMPLETE", pinned.bundle().state());
        assertEquals(64, pinned.manifestHash().length());
        verify(alertEventRepo, never()).listByTenant(any(), anyInt());

        // STAGE 5: Recovery & Verified Restoration + Value Analytics (OI7-03)
        Instant recTs = Instant.now();
        alertsById.put(aRouterId, new AlertCurrent(
                aRouterId, TENANT_A, "k:router", ROUTER_ID, POLICY_ID, 1,
                "UP", "INFO", "HIGH", "RESOLVED", "alice", "alice", faultAt.plusSeconds(15),
                List.of(), 3, faultAt, recTs, "ev:router-rec", inc.incidentId(), 3L, faultAt, recTs));
        alertsById.put(aSwitchId, new AlertCurrent(
                aSwitchId, TENANT_A, "k:switch", SWITCH_ID, POLICY_ID, 1,
                "UP", "INFO", "HIGH", "RESOLVED", null, null, null,
                List.of(), 2, faultAt.plusSeconds(5), recTs, "ev:switch-rec", inc.incidentId(), 3L, faultAt.plusSeconds(5), recTs));
        alertEvents.add(new AlertLifecycleEvent(
                UUID.randomUUID(), TENANT_A, aRouterId, 2L, "ACKED", "RESOLVED", "SYSTEM", "eval", "Recovered", Map.of(), recTs));
        telemetry.set(Map.of(
                ROUTER_ID, new EntityTelemetrySnapshot(ROUTER_ID, 1, recTs.minusSeconds(3), 1, "s1", "snmp",
                        Map.of("cpu.utilization", 24.0), Map.of("cpu.utilization", 1), Map.of()),
                SWITCH_ID, new EntityTelemetrySnapshot(SWITCH_ID, 1, recTs.minusSeconds(3), 1, "s1", "snmp",
                        Map.of("cpu.utilization", 21.0), Map.of("cpu.utilization", 1), Map.of())));
        EvalStateSnapshot recClear = new EvalStateSnapshot(
                0, 2, null, null, TriState.FALSE, recTs, null, 24.0, 0, null, false);
        activeEvalStates.put(ROUTER_ID, List.of(recClear));
        activeEvalStates.put(SWITCH_ID, List.of(recClear));

        Incident latestInc = incidentsById.get(inc.incidentId());
        Incident resolvedInc = correlationService.resolve(
                TENANT_A, latestInc.incidentId(), latestInc.version(), "alice", "Root router stabilized", false, List.of());
        assertEquals("RESOLVED", resolvedInc.state());
        assertEquals("UP", healthQueryService.summary(TENANT_A, null, null, null, null, null).semanticState());
        Map<String, Object> restoredSvc = serviceImpactService.assessImpactedServices(
                TENANT_A, Set.of(ROUTER_ID, SWITCH_ID)).get(0);
        assertEquals("HEALTHY", restoredSvc.get("redundancyStatus"));
        assertEquals(Boolean.TRUE, restoredSvc.get("restorationVerified"));

        OperationalValueAnalyticsService.ValueSnapshot value = valueAnalytics.compute(
                List.copyOf(alertsById.values()), alertEvents, List.of(resolvedInc),
                Map.of(resolvedInc.incidentId(), incEvents.get(resolvedInc.incidentId())),
                List.of(rcaInvs.get(rev2.rcaId())), Map.of(rev2.rcaId(), rcaRevs.get(rev2.rcaId())),
                Map.of(), faultAt.minusSeconds(60), recTs.plusSeconds(60));
        assertEquals(5L, value.rawSignalOccurrences());
        assertEquals(2, value.qualifiedAlertCount());
        assertEquals(1, value.correlatedIncidentCount());
        assertEquals("MEASURED", value.alertMtta().status());
        assertEquals("MEASURED", value.alertMttr().status());
        assertEquals("MEASURED", value.timeToRootCandidate().status());

        // Pin retrieval returns the exact immutable snapshot even after Stage 5 recovery mutated live alerts/telemetry
        IncidentFlightRecorderBundle.PinnedManifest recalled = flightRecorderService.getPinnedWindow(
                TENANT_A, resolvedInc.incidentId(), pinned.evidenceWindowId());
        assertEquals(pinned.manifestHash(), recalled.manifestHash());
        assertEquals("OPEN", recalled.bundle().incident().state());

        // STAGE 6: Cross-tenant isolation enforcement
        DomainException tenantGetEx = assertThrows(DomainException.class,
                () -> correlationService.get(TENANT_B, resolvedInc.incidentId()));
        assertEquals("INCIDENT_NOT_FOUND", tenantGetEx.getCode());
        DomainException tenantFrEx = assertThrows(DomainException.class,
                () -> flightRecorderService.captureIncidentWindow(TENANT_B, resolvedInc.incidentId(), "ON_DEMAND", "mallory"));
        assertEquals("INCIDENT_NOT_FOUND", tenantFrEx.getCode());
        verify(topologyRepo, never()).listServices(any());
        verify(topologyRepo, never()).listServiceMembers(any(), any());
        assertNotNull(resolvedInc.resolvedAt());
    }
}
