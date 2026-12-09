package com.platform.core.domain.incident;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IncidentFlightRecorderServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID INC_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
    private static final UUID ENTITY_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID DST_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
    private static final UUID ALERT_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000a001");
    private static final UUID RCA_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000c001");
    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private IncidentRepository incidentRepo;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private AlertLifecycleEventRepository alertEventRepo;
    @Mock private TopologyDependencyRepository topologyRepo;
    @Mock private RcaRepository rcaRepo;
    @Mock private CollectorHealthPort collectorPort;
    @Mock private TelemetryHealthEvidencePort telemetryPort;
    @Mock private ChangeIntelligencePort changePort;

    private ServiceImpactService serviceImpact;
    private IncidentFlightRecorderService completeService;
    private IncidentFlightRecorderService partialNoChangePortService;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        serviceImpact = new ServiceImpactService(topologyRepo, alertRepo, collectorPort, telemetryPort,
                300L, Clock.fixed(NOW, ZoneOffset.UTC));
        completeService = new IncidentFlightRecorderService(
                tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, telemetryPort, serviceImpact, changePort, Clock.fixed(NOW, ZoneOffset.UTC));
        partialNoChangePortService = new IncidentFlightRecorderService(
                tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, null, serviceImpact, null, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void capturesCompleteBoundedTimelineWhenAllSourcesHealthy() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Core outage",
                "RESOLVED", "P1", "alice", Map.of(), "CONCLUDED", "NONE",
                NOW.minusSeconds(600), NOW.minusSeconds(120), null, null, 2L,
                NOW.minusSeconds(600), NOW.minusSeconds(120));
        AlertCurrent alert = new AlertCurrent(
                ALERT_ID, TENANT, "k", ENTITY_ID, UUID.randomUUID(), 1,
                "DOWN", "CRITICAL", "HIGH", "RESOLVED", "alice", "alice", NOW.minusSeconds(400),
                List.of(), 1, NOW.minusSeconds(600), NOW.minusSeconds(120), "ev:1", INC_ID, 2L,
                NOW.minusSeconds(600), NOW.minusSeconds(120));
        IncidentEvent incEv = new IncidentEvent(
                UUID.randomUUID(), TENANT, INC_ID, 1L, "CREATED", "correlator", "Opened",
                Map.of(), NOW.minusSeconds(600));
        AlertLifecycleEvent alertEv = new AlertLifecycleEvent(
                UUID.randomUUID(), TENANT, ALERT_ID, 1L, "NEW", "RESOLVED", "SYSTEM", "eval",
                "Recovered", Map.of(), NOW.minusSeconds(120));
        EntityDependencyEdge freshEdge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DST_ID, ENTITY_ID, "DEPENDS_ON", "LLDP", "HIGH",
                NOW.minusSeconds(300), 3600, true, 1L, NOW.minusSeconds(300), NOW.minusSeconds(300));
        RcaInvestigation inv = new RcaInvestigation(RCA_ID, TENANT, INC_ID, "CONCLUDED", 1, 1L, NOW, NOW);
        RcaRevision rev = new RcaRevision(
                RCA_ID, TENANT, 1, "CONCLUDED", Map.of("entityId", ENTITY_ID.toString()), "HIGH",
                List.of(), List.of("ev:1"), List.of(), List.of(), List.of(),
                "ag-deterministic-rca-1.0", "rules-p22-v1", new byte[]{1}, NOW.minusSeconds(300));
        ExternalChangeFact change = new ExternalChangeFact(
                UUID.randomUUID(), TENANT, "NCM_CONFIG", "ncm-01",
                NOW.minusSeconds(900), NOW.minusSeconds(890), "netops",
                Set.of(ENTITY_ID), Set.of(), "CONFIG_PUSH", "v42", "SUCCEEDED",
                "CHG-1001", "NCM_AUDIT", "GOOD", null, "corr-1");

        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEvents(TENANT, INC_ID)).thenReturn(List.of(incEv));
        when(incidentRepo.listLinkedAlertIds(TENANT, INC_ID)).thenReturn(List.of(ALERT_ID));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_ID)).thenReturn(Optional.of(alert));
        when(alertEventRepo.listByTenant(eq(TENANT), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS)))
                .thenReturn(List.of(alertEv));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of(freshEdge));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 2, NOW.minusSeconds(30), 1, "s1", "snmp",
                                Map.of("cpu", 92.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.of(inv));
        when(rcaRepo.listRevisions(TENANT, RCA_ID)).thenReturn(List.of(rev));
        when(rcaRepo.listFeedback(TENANT, RCA_ID)).thenReturn(List.of());
        when(changePort.findRelevantChanges(eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS)))
                .thenReturn(List.of(change));
        when(incidentRepo.nextSeqForIncident(TENANT, INC_ID)).thenReturn(2L);

        IncidentFlightRecorderBundle.PinnedManifest pinned = completeService.pinIncidentWindow(
                TENANT, INC_ID, "INVESTIGATION", "alice");
        IncidentFlightRecorderBundle bundle = pinned.bundle();

        assertEquals("COMPLETE", bundle.state());
        assertEquals(100, bundle.completenessScore());
        assertTrue(bundle.missingSources().isEmpty());
        assertEquals(4, bundle.timeline().size());
        assertEquals(1, bundle.telemetrySnapshotsByEntity().size());
        assertEquals("EXTERNAL_CHANGE", bundle.timeline().get(0).stream());
        assertEquals(1, bundle.changeFacts().size());
        assertEquals(1, bundle.freshTopologyEdges().size());
        org.mockito.Mockito.verify(incidentRepo).appendEvent(any());
        assertEquals(64, pinned.manifestHash().length());
    }

    @Test
    void marksPartialWhenChangePortMissingOrTopologyStaleAndEnforcesNotFound() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Unwired case",
                "OPEN", "P2", null, Map.of("rootEntityId", ENTITY_ID.toString()), "PENDING", "NONE",
                NOW.minusSeconds(300), null, null, null, 1L, NOW.minusSeconds(300), NOW);
        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEvents(TENANT, INC_ID)).thenReturn(List.of());
        when(incidentRepo.listLinkedAlertIds(TENANT, INC_ID)).thenReturn(List.of());
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("OFFLINE", "WATERMARK_STALE", "s1", NOW.minusSeconds(600))
        ));
        when(topologyRepo.listServices(TENANT)).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.empty());

        IncidentFlightRecorderBundle partial = partialNoChangePortService.captureIncidentWindow(
                TENANT, INC_ID, "ON_DEMAND", "alice");
        assertEquals("PARTIAL", partial.state());
        assertTrue(partial.completenessScore() < 100);
        assertTrue(partial.missingSources().contains("external_change_intelligence:PORT_UNATTACHED"));
        assertTrue(partial.missingSources().contains("collector_health:DEGRADED_OR_OFFLINE_ENTITIES"));
        assertTrue(partial.missingSources().contains("rca:NO_REVISION_EVALUATED"));

        UUID missingInc = UUID.randomUUID();
        when(incidentRepo.findByTenantAndId(TENANT, missingInc)).thenReturn(Optional.empty());
        DomainException notFound = assertThrows(DomainException.class,
                () -> partialNoChangePortService.captureIncidentWindow(TENANT, missingInc, "ON_DEMAND", "alice"));
        assertEquals("INCIDENT_NOT_FOUND", notFound.getCode());
    }
}
