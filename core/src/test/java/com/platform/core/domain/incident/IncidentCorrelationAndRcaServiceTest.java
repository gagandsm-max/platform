package com.platform.core.domain.incident;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository.ActivePolicyEvalEvidence;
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
import java.util.Set;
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
import static org.mockito.Mockito.never;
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
    @Mock private TelemetryHealthEvidencePort telemetryPort;
    @Mock private ChangeIntelligencePort changePort;

    private IncidentCorrelationService incidentService;
    private ServiceImpactService serviceImpact;
    private RcaEngineService rcaService;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        serviceImpact = new ServiceImpactService(topologyRepo, alertRepo, collectorPort, telemetryPort,
                300L, Clock.fixed(NOW, ZoneOffset.UTC));
        incidentService = new IncidentCorrelationService(
                tenants, alertRepo, incidentRepo, topologyRepo, Clock.fixed(NOW, ZoneOffset.UTC));
        rcaService = new RcaEngineService(
                tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort,
                serviceImpact, changePort, Clock.fixed(NOW, ZoneOffset.UTC));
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
                DOWNSTREAM_SW, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                STANDBY_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        // Lead-authorised fixture exception (F3): the proven-fault member needs current
                        // qualified evidence (fresh GOOD telemetry); assertions are unchanged.
                        UPSTREAM_ROUTER, new EntityTelemetrySnapshot(
                                UPSTREAM_ROUTER, 2, NOW.minusSeconds(15), 1, "s1", "snmp",
                                Map.of("cpu", 99.0), Map.of("cpu", 1)),
                        STANDBY_ROUTER, new EntityTelemetrySnapshot(
                                STANDBY_ROUTER, 2, NOW.minusSeconds(15), 1, "s1", "snmp",
                                Map.of("cpu", 12.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(
                TENANT, SERVICE_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(members);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(UPSTREAM_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(rootAlert));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(STANDBY_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, incId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(eq(TENANT), eq(incId), any(), any(), any(), any(), any(), any(), eq(1L), any()))
                .thenReturn(1);

        var policyEvidence = org.mockito.Mockito.mock(com.platform.core.persistence.AlertPolicyRepository.class);
        var upstreamBreach = new com.platform.core.domain.alert.EvalStateSnapshot(
                2, 0, NOW.minusSeconds(60), null, com.platform.core.domain.alert.TriState.TRUE,
                NOW.minusSeconds(20), null, 99.0, 0, null, false);
        when(policyEvidence.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(UPSTREAM_ROUTER, List.of(new ActivePolicyEvalEvidence(POLICY_ID, 1, upstreamBreach))));
        serviceImpact = new ServiceImpactService(topologyRepo, alertRepo, collectorPort, telemetryPort,
                policyEvidence, 300L, Clock.fixed(NOW, ZoneOffset.UTC));
        rcaService = new RcaEngineService(tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo,
                collectorPort, serviceImpact, changePort, Clock.fixed(NOW, ZoneOffset.UTC));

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
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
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
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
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
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT), eq(null), eq(null), eq(null), eq(50), eq(0L)))
                .thenReturn(List.of(inc, hist));
        when(incidentRepo.listLinkedAlertIds(TENANT, histId)).thenReturn(List.of());
        org.mockito.Mockito.doReturn(Optional.empty()).when(rcaRepo).findByTenantAndIncident(TENANT, histId);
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

        // The healthy primary needs actual GOOD values and a current FALSE policy evaluation,
        // not merely a HEALTHY collector or an absent alert. The standby remains unverified.
        var policyEvidence = org.mockito.Mockito.mock(com.platform.core.persistence.AlertPolicyRepository.class);
        var primaryClear = new com.platform.core.domain.alert.EvalStateSnapshot(
                0, 1, null, null, com.platform.core.domain.alert.TriState.FALSE,
                NOW.minusSeconds(15), null, 12.0, 0, null, false);
        when(policyEvidence.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(UPSTREAM_ROUTER, List.of(new ActivePolicyEvalEvidence(POLICY_ID, 1, primaryClear))));
        serviceImpact = new ServiceImpactService(topologyRepo, alertRepo, collectorPort, telemetryPort,
                policyEvidence, 300L, Clock.fixed(NOW, ZoneOffset.UTC));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        UPSTREAM_ROUTER, new EntityTelemetrySnapshot(
                                UPSTREAM_ROUTER, 1, NOW.minusSeconds(15), 1, "s1", "snmp",
                                Map.of("cpu", 12.0), Map.of("cpu", 1)))));

        // ServiceImpactService separates MONITORING_DEGRADED member from HEALTHY and marks restorationVerified=false
        ServiceDefinition svc = new ServiceDefinition(SERVICE_ID, TENANT, "Payments WAN", "CRITICAL", 2, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(
                TENANT, SERVICE_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(
                        new ServiceMember(SERVICE_ID, TENANT, UPSTREAM_ROUTER, "PRIMARY", 1, NOW),
                        new ServiceMember(SERVICE_ID, TENANT, STANDBY_ROUTER, "REDUNDANT", 1, NOW)
                ));
        AlertCurrent monDegraded = alert(ALERT_DOWN, STANDBY_ROUTER, "MONITORING_DEGRADED", "WARNING", "LOW", "NEW", incId);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(UPSTREAM_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(STANDBY_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(monDegraded));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                STANDBY_ROUTER, new CollectorHealthAssessment("OFFLINE", "WATERMARK_STALE", "s1", NOW)
        ));

        List<Map<String, Object>> impact = serviceImpact.assessImpactedServices(TENANT, java.util.Set.of(UPSTREAM_ROUTER));
        assertEquals(1, impact.size());
        assertEquals("MONITORING_DEGRADED", impact.get(0).get("redundancyStatus"));
        assertEquals("MONITORING_DEGRADED", impact.get(0).get("semanticState"));
        assertEquals(1, impact.get(0).get("healthyMembers"));
        assertEquals(1, impact.get(0).get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, impact.get(0).get("restorationVerified"));

        // Silent service member with OFFLINE collector is never counted healthy or verified-restored
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(STANDBY_ROUTER), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        List<Map<String, Object>> silentOfflineImpact = serviceImpact.assessImpactedServices(
                TENANT, java.util.Set.of(UPSTREAM_ROUTER));
        assertEquals(1, silentOfflineImpact.get(0).get("healthyMembers"));
        assertEquals(1, silentOfflineImpact.get(0).get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, silentOfflineImpact.get(0).get("restorationVerified"));
    }

    @Test
    void separatesMonitoringClustersUpgradesMergedPriorityDetectsTemporalInversionAndIncludesAdvisoryChanges() {
        // 1. Pure MONITORING_DEGRADED alert keys under monitoring:<entity>, while critical fault merges & upgrades P3->P1
        AlertCurrent monAlert = alert(ALERT_DOWN, DOWNSTREAM_SW, "MONITORING_DEGRADED", "WARNING", "LOW", "NEW", null);
        AlertCurrent opCrit = alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", null);
        UUID existingOpenId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d010");
        Incident existingLow = new Incident(
                existingOpenId, TENANT, "root:" + UPSTREAM_ROUTER, "Existing", "OPEN", "P3",
                null, Map.of(), "CONCLUDED", "NONE", NOW.minusSeconds(300), null, null, null, 1L, NOW, NOW);

        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), eq(0L)))
                .thenReturn(List.of(monAlert, opCrit));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of());
        when(incidentRepo.findOpenByCorrelationKeyForUpdate(TENANT, "root:" + UPSTREAM_ROUTER))
                .thenReturn(Optional.of(existingLow));
        when(incidentRepo.findOpenByCorrelationKeyForUpdate(TENANT, "monitoring:" + DOWNSTREAM_SW))
                .thenReturn(Optional.empty());
        when(incidentRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, opCrit.alertId())).thenReturn(Optional.of(opCrit));
        when(alertRepo.findByTenantAndIdForUpdate(TENANT, monAlert.alertId())).thenReturn(Optional.of(monAlert));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        when(incidentRepo.findByTenantAndId(TENANT, existingOpenId)).thenReturn(Optional.of(
                new Incident(existingOpenId, TENANT, "root:" + UPSTREAM_ROUTER, "Existing", "OPEN", "P1",
                        null, Map.of(), "PENDING", "NONE", NOW.minusSeconds(300), null, null, null, 2L, NOW, NOW)));

        List<Incident> correlated = incidentService.correlateOpenAlerts(TENANT, "correlator");
        assertEquals(2, correlated.size());
        verify(incidentRepo).updateIncidentStateWithVersionCheck(
                eq(TENANT), eq(existingOpenId), eq(null), eq("P1"), eq(null), eq("PENDING"),
                eq(null), eq(null), eq(1L), any());

        // 2. Temporal causal inversion (downstream fired 5m BEFORE upstream) + ChangeIntelligencePort (non-causal)
        UUID invIncId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d011");
        Incident invInc = new Incident(invIncId, TENANT, "root:" + UPSTREAM_ROUTER, "Inverted time",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW.minusSeconds(400), null, null, null, 1L, NOW, NOW);
        AlertCurrent lateUpstream = new AlertCurrent(
                ALERT_UP, TENANT, "k-up", UPSTREAM_ROUTER, POLICY_ID, 1, "DOWN", "CRITICAL", "HIGH",
                "NEW", null, null, null, List.of(), 1, NOW.minusSeconds(60), NOW, "ev:up", invIncId, 1L, NOW, NOW);
        AlertCurrent earlyDownstream = new AlertCurrent(
                ALERT_DOWN, TENANT, "k-down", DOWNSTREAM_SW, POLICY_ID, 1, "DEGRADED", "MAJOR", "HIGH",
                "NEW", null, null, null, List.of(), 1, NOW.minusSeconds(360), NOW, "ev:down", invIncId, 1L, NOW, NOW);
        EntityDependencyEdge edge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DOWNSTREAM_SW, UPSTREAM_ROUTER,
                "DEPENDS_ON", "LLDP", "HIGH", NOW.minusSeconds(120), 3600, true, 1L, NOW, NOW);
        ExternalChangeFact ch = new ExternalChangeFact(
                UUID.randomUUID(), TENANT, "DEPLOYMENT", "cd-1", NOW.minusSeconds(420), NOW.minusSeconds(410),
                "ci-bot", java.util.Set.of(UPSTREAM_ROUTER), java.util.Set.of(), "ROLLOUT", "v9",
                "SUCCEEDED", "REL-9", "CD_WEBHOOK", "GOOD", null, "c-9");

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, invIncId)).thenReturn(Optional.of(invInc));
        when(incidentRepo.listLinkedAlertIds(TENANT, invIncId)).thenReturn(List.of(ALERT_UP, ALERT_DOWN));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(lateUpstream));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_DOWN)).thenReturn(Optional.of(earlyDownstream));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of(edge));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                DOWNSTREAM_SW, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                STANDBY_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(changePort.findRelevantChanges(eq(TENANT), any(), any(), any(), eq(25))).thenReturn(List.of(ch));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT), eq(null), eq(null), eq(null), eq(50), eq(0L)))
                .thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, invIncId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(
                eq(TENANT), eq(invIncId), eq(null), eq(null), eq(null), any(), eq(null), eq(null), eq(1L), any()))
                .thenReturn(1);

        RcaRevision rev = rcaService.evaluateIncidentRca(TENANT, invIncId, "rca-engine");
        assertEquals("INCONCLUSIVE", rev.outcome());
        assertTrue(rev.contradictingRefs().stream().anyMatch(r -> r.startsWith("temporal:upstream_fired_after_downstream:")));
        assertTrue(rev.supportingRefs().contains("change:DEPLOYMENT:" + ch.changeId()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> changeFacts = (List<Map<String, Object>>) rev.likelyCause().get("supportingChangeFacts");
        assertNotNull(changeFacts);
        assertEquals(Boolean.FALSE, changeFacts.get(0).get("causalProof"));

        // 3. Fresh HIGH-confidence bidirectional dependency edges -> topology:bidirectional_dependency:* & INCONCLUSIVE
        UUID biIncId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d012");
        Incident biInc = new Incident(biIncId, TENANT, "root:" + UPSTREAM_ROUTER, "Cycle ambiguity",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW.minusSeconds(200), null, null, null, 1L, NOW, NOW);
        EntityDependencyEdge forwardFresh = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DOWNSTREAM_SW, UPSTREAM_ROUTER,
                "DEPENDS_ON", "LLDP", "HIGH", NOW.minusSeconds(30), 3600, true, 1L, NOW, NOW);
        EntityDependencyEdge reverseFresh = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, UPSTREAM_ROUTER, DOWNSTREAM_SW,
                "DEPENDS_ON", "LLDP", "HIGH", NOW.minusSeconds(30), 3600, true, 1L, NOW, NOW);
        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, biIncId)).thenReturn(Optional.of(biInc));
        when(incidentRepo.listLinkedAlertIds(TENANT, biIncId)).thenReturn(List.of(ALERT_UP, ALERT_DOWN));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", biIncId)));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_DOWN)).thenReturn(Optional.of(alert(ALERT_DOWN, DOWNSTREAM_SW, "DEGRADED", "MAJOR", "HIGH", "NEW", biIncId)));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of(forwardFresh, reverseFresh));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                DOWNSTREAM_SW, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(changePort.findRelevantChanges(eq(TENANT), any(), any(), any(), eq(25))).thenReturn(List.of());
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT), eq(null), eq(null), eq(null), eq(50), eq(0L)))
                .thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, biIncId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(
                eq(TENANT), eq(biIncId), eq(null), eq(null), eq(null), any(), eq(null), eq(null), eq(1L), any()))
                .thenReturn(1);

        RcaRevision biRev = rcaService.evaluateIncidentRca(TENANT, biIncId, "rca-engine");
        assertEquals("INCONCLUSIVE", biRev.outcome());
        assertTrue(biRev.contradictingRefs().stream().anyMatch(r -> r.startsWith("topology:bidirectional_dependency:")));
        // No service membership in this scenario means no irrelevant telemetry prefetch.
        verify(telemetryPort, never()).readLatestForEntities(any(), any(), any(), any());
    }

    @Test
    void oi704_toleratesNullableMetadataInExternalChangeFactsWithoutNpe() {
        UUID nullChIncId = UUID.fromString("018f0e0a-0000-7000-8000-00000000d013");
        Incident inc = new Incident(nullChIncId, TENANT, "root:" + UPSTREAM_ROUTER, "Nullable change fact",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW.minusSeconds(200), null, null, null, 1L, NOW, NOW);
        ExternalChangeFact sparseChange = new ExternalChangeFact(
                UUID.randomUUID(), TENANT, null, null, null, null,
                null, Set.of(UPSTREAM_ROUTER), Set.of(), null, null,
                null, null, null, null, null, null);

        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, nullChIncId)).thenReturn(Optional.of(inc));
        when(incidentRepo.listLinkedAlertIds(TENANT, nullChIncId)).thenReturn(List.of(ALERT_UP));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_UP)).thenReturn(Optional.of(
                alert(ALERT_UP, UPSTREAM_ROUTER, "DOWN", "CRITICAL", "HIGH", "NEW", nullChIncId)));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                UPSTREAM_ROUTER, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(changePort.findRelevantChanges(eq(TENANT), any(), any(), any(), eq(25))).thenReturn(List.of(sparseChange));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT), eq(null), eq(null), eq(null), eq(50), eq(0L)))
                .thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, nullChIncId)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(
                eq(TENANT), eq(nullChIncId), eq(null), eq(null), eq(null), any(), eq(null), eq(null), eq(1L), any()))
                .thenReturn(1);

        RcaRevision rev = rcaService.evaluateIncidentRca(TENANT, nullChIncId, "rca-engine");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> changeFacts = (List<Map<String, Object>>) rev.likelyCause().get("supportingChangeFacts");
        assertNotNull(changeFacts);
        assertEquals(1, changeFacts.size());
        assertEquals("UNKNOWN", changeFacts.get(0).get("sourceType"));
        assertEquals("UNKNOWN", changeFacts.get(0).get("changeType"));
        assertEquals("UNKNOWN", changeFacts.get(0).get("result"));
        assertEquals(Boolean.FALSE, changeFacts.get(0).get("causalProof"));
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
