package com.platform.core.domain.incident;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * FAIL-FIRST specification for Slice 4:
 * Deterministic alert correlation/grouping, incident lifecycle (including recovery-qualified resolve,
 * merge/split, reopen window), evidence-backed revisioned RCA (with contradictions & INCONCLUSIVE),
 * and redundancy-aware service impact.
 */
@ExtendWith(MockitoExtension.class)
class IncidentCorrelationAndRcaServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID UPSTREAM_ROUTER = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID DOWNSTREAM_SW = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
    private static final UUID STANDBY_ROUTER = UUID.fromString("018f0e0a-0000-7000-8000-000000000e03");
    private static final UUID SERVICE_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000005001");
    private static final UUID POLICY_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000f001");
    private static final UUID ALERT_UP = UUID.fromString("018f0e0a-0000-7000-8000-00000000a001");
    private static final UUID ALERT_DOWN = UUID.fromString("018f0e0a-0000-7000-8000-00000000a002");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private IncidentRepository incidentRepo;
    @Mock private RcaRepository rcaRepo;
    @Mock private TopologyDependencyRepository topologyRepo;
    @Mock private CollectorHealthPort collectorPort;

    private IncidentCorrelationService incidentService;
    private RcaEngineService rcaService;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        ServiceImpactService impactService = new ServiceImpactService(topologyRepo, alertRepo);
        incidentService = new IncidentCorrelationService(
                tenants, alertRepo, incidentRepo, topologyRepo, Clock.fixed(NOW, ZoneOffset.UTC));
        rcaService = new RcaEngineService(
                tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort,
                impactService, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void correlatesUpstreamRootAndDownstreamSymptomIntoOneDeduplicatedIncident() {
        AlertCurrent rootAlert = alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", null);
        AlertCurrent childAlert = alert(ALERT_DOWN, DOWNSTREAM_SW, "DEGRADED", "MAJOR", "HIGH", "NEW", null);

        EntityDependencyEdge edge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DOWNSTREAM_SW, UPSTREAM_ROUTER,
                "DEPENDS_ON", "LLDP", "HIGH", NOW.minusSeconds(60), 3600, true, 1L, NOW, NOW);

        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), eq(0L)))
                .thenReturn(List.of(rootAlert, childAlert));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of(edge));
        when(incidentRepo.findOpenByCorrelationKeyForUpdate(TENANT, "root:" + UPSTREAM_ROUTER))
                .thenReturn(Optional.empty());
        when(incidentRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(alertRepo.findByTenantAndIdForUpdate(eq(TENANT), any())).thenAnswer(inv -> {
            UUID id = inv.getArgument(1);
            return Optional.of(id.equals(ALERT_UP) ? rootAlert : childAlert);
        });
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        when(incidentRepo.nextSeqForIncident(eq(TENANT), any())).thenReturn(1L);

        List<Incident> created = incidentService.correlateOpenAlerts(TENANT, "correlator");
        assertEquals(1, created.size());
        assertEquals("root:" + UPSTREAM_ROUTER, created.get(0).correlationKey());
        assertEquals("P1", created.get(0).priority());
        verify(incidentRepo, org.mockito.Mockito.times(2)).linkAlert(any(), any(), eq(TENANT), any(), eq("correlator"));
    }

    @Test
    void resolveRequiresRecoveryQualificationAndReopenEnforcesWindow() {
        UUID incId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
        Incident open = new Incident(incId, TENANT, "root:1", "Core router issue", "INVESTIGATING", "P1",
                "alice", Map.of(), "PENDING", "NONE", NOW.minusSeconds(600), null, null, null, 2L, NOW, NOW);
        AlertCurrent stillFiring = alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", incId);

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, incId)).thenReturn(Optional.of(open));
        when(incidentRepo.listLinkedAlertIds(TENANT, incId)).thenReturn(List.of(ALERT_UP));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(stillFiring));

        DomainException notQualified = assertThrows(DomainException.class,
                () -> incidentService.resolve(TENANT, incId, 2L, "alice", "fixed", false, List.of()));
        assertEquals("RECOVERY_NOT_QUALIFIED", notQualified.getCode());

        // Expired close window (>7d ago) rejects reopen
        Incident oldClosed = new Incident(incId, TENANT, "root:1", "Old", "CLOSED", "P2",
                "alice", Map.of(), "CONCLUDED", "NONE", NOW.minusSeconds(900_000),
                NOW.minusSeconds(800_000), NOW.minusSeconds(800_000), null, 4L, NOW, NOW);
        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, incId)).thenReturn(Optional.of(oldClosed));
        DomainException expired = assertThrows(DomainException.class,
                () -> incidentService.reopen(TENANT, incId, 4L, "alice", "recurred"));
        assertEquals("REOPEN_WINDOW_EXPIRED", expired.getCode());
    }

    @Test
    void rcaIdentifiesUpstreamPrimaryCauseAndRedundantServiceImpact() {
        UUID incId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d002");
        Incident inc = new Incident(incId, TENANT, "root:" + UPSTREAM_ROUTER, "WAN Edge Outage",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW, null, null, null, 1L, NOW, NOW);
        AlertCurrent rootAlert = alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", incId);
        AlertCurrent childAlert = alert(ALERT_DOWN, DOWNSTREAM_SW, "DEGRADED", "MAJOR", "HIGH", "NEW", incId);
        EntityDependencyEdge edge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DOWNSTREAM_SW, UPSTREAM_ROUTER,
                "DEPENDS_ON", "ROUTING", "HIGH", NOW.minusSeconds(30), 3600, true, 1L, NOW, NOW);
        ServiceDefinition svc = new ServiceDefinition(SERVICE_ID, TENANT, "Payments WAN", "CRITICAL", 1, 1L, NOW, NOW);
        List<ServiceMember> members = List.of(
                new ServiceMember(SERVICE_ID, TENANT, UPSTREAM_ROUTER, "PRIMARY", 1, NOW),
                new ServiceMember(SERVICE_ID, TENANT, STANDBY_ROUTER, "REDUNDANT", 1, NOW)
        );

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, incId)).thenReturn(Optional.of(inc));
        when(incidentRepo.listLinkedAlertIds(TENANT, incId)).thenReturn(List.of(ALERT_UP, ALERT_DOWN));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(rootAlert));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_DOWN)).thenReturn(Optional.of(childAlert));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of(edge));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                DOWNSTREAM_SW, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembers(TENANT, SERVICE_ID)).thenReturn(members);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(UPSTREAM_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(rootAlert));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(STANDBY_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, incId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(eq(TENANT), eq(incId), any(), any(), any(), any(), any(), any(), eq(1L), any()))
                .thenReturn(1);

        RcaRevision rev = rcaService.evaluateIncidentRca(TENANT, incId, "rca-engine");
        assertEquals("CONCLUDED", rev.outcome());
        assertEquals("HIGH", rev.confidence());
        assertEquals(UPSTREAM_ROUTER.toString(), rev.likelyCause().get("entityId"));
        assertFalse(rev.hypotheses().isEmpty());
        assertEquals("PRIMARY_CAUSE", rev.hypotheses().get(0).get("causalRole"));
        assertEquals(1, rev.impactedServiceRefs().size());
        assertEquals("COMPONENT_FAILURE_REDUNDANCY_HEALTHY", rev.impactedServiceRefs().get(0).get("redundancyStatus"));
    }

    @Test
    void rcaProducesInconclusiveWhenCollectorDegradedOrEvidenceContradictory() {
        UUID incId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d003");
        Incident inc = new Incident(incId, TENANT, "entity:" + UPSTREAM_ROUTER, "Ambiguous Failure",
                "OPEN", "P2", null, Map.of(), "PENDING", "NONE", NOW, null, null, null, 1L, NOW, NOW);
        AlertCurrent degradedMon = alert(ALERT_UP, UPSTREAM_ROUTER, "MONITORING_DEGRADED", "CRITICAL", "LOW", "NEW", incId);

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, incId)).thenReturn(Optional.of(inc));
        when(incidentRepo.listLinkedAlertIds(TENANT, incId)).thenReturn(List.of(ALERT_UP));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(degradedMon));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("OFFLINE", "SENSOR_WATERMARK_STALE", "s1", NOW.minusSeconds(900))
        ));
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, incId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(eq(TENANT), eq(incId), any(), any(), any(), any(), any(), any(), eq(1L), any()))
                .thenReturn(1);

        RcaRevision rev = rcaService.evaluateIncidentRca(TENANT, incId, "rca-engine");
        assertEquals("INCONCLUSIVE", rev.outcome());
        assertTrue(rev.missingRefs().size() >= 1);
        assertEquals("MONITORING_FAILURE", rev.hypotheses().get(0).get("causalRole"));
        assertNotNull(rev.evidenceSetHash());

        // Rerunning RCA by rcaId with identical evidence returns existing revision idempotently (no dedupe collision)
        RcaInvestigation invRecord = new RcaInvestigation(rev.rcaId(), TENANT, incId, "INCONCLUSIVE", 1, 1L, NOW, NOW);
        when(rcaRepo.findByTenantAndId(TENANT, rev.rcaId())).thenReturn(Optional.of(invRecord));
        when(rcaRepo.findByTenantAndIncident(TENANT, incId)).thenReturn(Optional.of(invRecord));
        when(rcaRepo.listRevisions(TENANT, rev.rcaId())).thenReturn(List.of(rev));

        RcaRevision rerun = rcaService.rerunByRcaId(TENANT, rev.rcaId(), "alice");
        assertEquals(rev.revisionNo(), rerun.revisionNo());
        assertEquals(rev.rcaId(), rerun.rcaId());
    }

    @Test
    void rcaForcesInconclusiveWhenCollectorMissingEvenForOperationalAlerts() {
        UUID incId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d004");
        Incident inc = new Incident(incId, TENANT, "entity:" + UPSTREAM_ROUTER, "Partial collector outage",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW, null, null, null, 1L, NOW, NOW);
        AlertCurrent opAlert = alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", incId);

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, incId)).thenReturn(Optional.of(inc));
        when(incidentRepo.listLinkedAlertIds(TENANT, incId)).thenReturn(List.of(ALERT_UP));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(opAlert));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("DEGRADED", "WATERMARK_LAGGING", "s1", NOW.minusSeconds(120))
        ));
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, incId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(eq(TENANT), eq(incId), any(), any(), any(), any(), any(), any(), eq(1L), any()))
                .thenReturn(1);

        RcaRevision rev = rcaService.evaluateIncidentRca(TENANT, incId, "rca-engine");
        assertEquals("INCONCLUSIVE", rev.outcome());
        assertFalse(rev.missingRefs().isEmpty());
    }

    @Test
    void staleTopologyAndBidirectionalEdgesForceInconclusiveAndSimilarMemoryRemainsAdvisory() {
        UUID incId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d005");
        UUID histId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d099");
        Incident inc = new Incident(incId, TENANT, "root:" + UPSTREAM_ROUTER, "Current ambiguity",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW, null, null, null, 1L, NOW, NOW);
        Incident hist = new Incident(histId, TENANT, "root:" + UPSTREAM_ROUTER, "Historical match",
                "RESOLVED", "P1", "alice", Map.of(), "CONCLUDED", "NONE", NOW.minusSeconds(7200),
                NOW.minusSeconds(3600), null, null, 2L, NOW.minusSeconds(7200), NOW.minusSeconds(3600));
        AlertCurrent opAlert = alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", incId);
        EntityDependencyEdge staleEdge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DOWNSTREAM_SW, UPSTREAM_ROUTER,
                "DEPENDS_ON", "LLDP", "LOW", NOW.minusSeconds(7200), 60, true, 1L, NOW, NOW);

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, incId)).thenReturn(Optional.of(inc));
        when(incidentRepo.listLinkedAlertIds(TENANT, incId)).thenReturn(List.of(ALERT_UP));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(opAlert));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of(staleEdge));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT), eq(null), eq(null), eq(null), eq(50), eq(0L)))
                .thenReturn(List.of(inc, hist));
        when(incidentRepo.listLinkedAlertIds(TENANT, histId)).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, incId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(eq(TENANT), eq(incId), any(), any(), any(), any(), any(), any(), eq(1L), any()))
                .thenReturn(1);

        RcaRevision rev = rcaService.evaluateIncidentRca(TENANT, incId, "rca-engine");
        assertEquals("INCONCLUSIVE", rev.outcome());
        assertTrue(rev.missingRefs().stream().anyMatch(r -> r.startsWith("topology:stale_or_low_confidence:")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> similar = (List<Map<String, Object>>) rev.likelyCause().get("advisorySimilarIncidents");
        assertNotNull(similar);
        assertEquals(1, similar.size());
        assertEquals(Boolean.TRUE, similar.get(0).get("advisoryOnly"));
        assertEquals(Boolean.FALSE, similar.get(0).get("causalAuthority"));

        // ServiceImpactService separates MONITORING_DEGRADED member from HEALTHY and marks restorationVerified=false
        ServiceDefinition svc = new ServiceDefinition(SERVICE_ID, TENANT, "Payments WAN", "CRITICAL", 2, 1L, NOW, NOW);
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembers(TENANT, SERVICE_ID)).thenReturn(List.of(
                new ServiceMember(SERVICE_ID, TENANT, UPSTREAM_ROUTER, "PRIMARY", 1, NOW),
                new ServiceMember(SERVICE_ID, TENANT, STANDBY_ROUTER, "REDUNDANT", 1, NOW)
        ));
        AlertCurrent monDegraded = alert(ALERT_DOWN, STANDBY_ROUTER, "MONITORING_DEGRADED", "WARNING", "LOW", "NEW", incId);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(UPSTREAM_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(STANDBY_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(monDegraded));

        List<Map<String, Object>> impact = serviceImpact.assessImpactedServices(TENANT, java.util.Set.of(UPSTREAM_ROUTER));
        assertEquals(1, impact.size());
        assertEquals("MONITORING_DEGRADED", impact.get(0).get("redundancyStatus"));
        assertEquals("MONITORING_DEGRADED", impact.get(0).get("semanticState"));
        assertEquals(1, impact.get(0).get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, impact.get(0).get("restorationVerified"));
    }

    private static AlertCurrent alert(
            UUID id, UUID entityId, String semantic, String severity, String confidence, String lifecycle, UUID incId
    ) {
        return new AlertCurrent(
                id, TENANT, "policy:" + POLICY_ID + "|entity:" + entityId, entityId, POLICY_ID, 1,
                semantic, severity, confidence, lifecycle, null, null, null, List.of(),
                1, NOW.minusSeconds(120), NOW, "evidence:1", incId, 1L, NOW, NOW
        );
    }
}
