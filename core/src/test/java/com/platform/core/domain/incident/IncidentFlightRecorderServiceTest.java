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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(List.of(incEv));
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(List.of(ALERT_ID));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_ID)).thenReturn(Optional.of(alert));
        when(alertEventRepo.listForAlertsInWindow(
                eq(TENANT), eq(List.of(ALERT_ID)), any(), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of(alertEv));
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of(freshEdge));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 2, NOW.minusSeconds(30), 1, "s1", "snmp",
                                Map.of("cpu", 92.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.of(inv));
        when(rcaRepo.listRevisionsBounded(TENANT, RCA_ID, IncidentFlightRecorderService.MAX_RCA_REVISIONS + 1))
                .thenReturn(List.of(rev));
        when(rcaRepo.listFeedbackBounded(TENANT, RCA_ID, IncidentFlightRecorderService.MAX_FEEDBACK_ITEMS + 1))
                .thenReturn(List.of());
        when(changePort.findRelevantChanges(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS + 1)))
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
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(List.of());
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(List.of());
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("OFFLINE", "WATERMARK_STALE", "s1", NOW.minusSeconds(600))
        ));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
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

    @Test
    void oi701_usesScopedAlertEventAndTopologyQueriesIgnoringUnrelatedTenantNoise() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Scoped test",
                "OPEN", "P1", null, Map.of("rootEntityId", ENTITY_ID.toString()), "CONCLUDED", "NONE",
                NOW.minusSeconds(300), null, null, null, 1L, NOW.minusSeconds(300), NOW);
        AlertCurrent alert = new AlertCurrent(
                ALERT_ID, TENANT, "k", ENTITY_ID, UUID.randomUUID(), 1,
                "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null,
                List.of(), 1, NOW.minusSeconds(250), NOW, "ev:1", INC_ID, 1L, NOW.minusSeconds(250), NOW);
        AlertLifecycleEvent scopedEvent = new AlertLifecycleEvent(
                UUID.randomUUID(), TENANT, ALERT_ID, 1L, "NONE", "NEW", "SYSTEM", "eval",
                "Opened", Map.of(), NOW.minusSeconds(240));
        EntityDependencyEdge scopedEdge = new EntityDependencyEdge(
                UUID.randomUUID(), TENANT, DST_ID, ENTITY_ID, "DEPENDS_ON", "LLDP", "HIGH",
                NOW.minusSeconds(60), 3600, true, 1L, NOW.minusSeconds(60), NOW.minusSeconds(60));

        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(List.of());
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(List.of(ALERT_ID));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_ID)).thenReturn(Optional.of(alert));
        when(alertEventRepo.listForAlertsInWindow(
                eq(TENANT), eq(List.of(ALERT_ID)), any(), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of(scopedEvent));
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of(scopedEdge));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 1, NOW.minusSeconds(15), 1, "s1", "snmp",
                                Map.of("cpu", 91.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.empty());
        when(changePort.findRelevantChanges(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS + 1)))
                .thenReturn(List.of());

        IncidentFlightRecorderBundle bundle = completeService.captureIncidentWindow(
                TENANT, INC_ID, "ON_DEMAND", "alice");

        verify(alertEventRepo, never()).listByTenant(any(), anyInt());
        verify(topologyRepo, never()).listActiveEdges(any());
        verify(alertEventRepo).listForAlertsInWindow(
                eq(TENANT), eq(List.of(ALERT_ID)), any(), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1));
        assertTrue(bundle.timeline().stream().anyMatch(ev -> "ALERT_LIFECYCLE".equals(ev.stream())));
        assertEquals(1, bundle.freshTopologyEdges().size());
    }

    @Test
    void oi702_truncationBeyondCapsMarksPartialAndAppendsTruncationMarkers() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Large blast radius",
                "OPEN", "P1", null, Map.of("rootEntityId", ENTITY_ID.toString()), "CONCLUDED", "NONE",
                NOW.minusSeconds(300), null, null, null, 1L, NOW.minusSeconds(300), NOW);
        List<UUID> overAlerts = new ArrayList<>();
        for (int i = 0; i < IncidentFlightRecorderService.MAX_LINKED_ALERTS + 5; i++) {
            UUID aid = UUID.randomUUID();
            overAlerts.add(aid);
            if (i < IncidentFlightRecorderService.MAX_LINKED_ALERTS) {
                when(alertRepo.findByTenantAndId(TENANT, aid)).thenReturn(Optional.of(new AlertCurrent(
                        aid, TENANT, "k-" + i, ENTITY_ID, UUID.randomUUID(), 1,
                        "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null,
                        List.of(), 1, NOW.minusSeconds(200), NOW, "ev:" + i, INC_ID, 1L, NOW.minusSeconds(200), NOW)));
            }
        }
        List<EntityDependencyEdge> overEdges = new ArrayList<>();
        for (int i = 0; i < IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1; i++) {
            overEdges.add(new EntityDependencyEdge(
                    UUID.randomUUID(), TENANT, DST_ID, ENTITY_ID, "DEPENDS_ON", "LLDP", "HIGH",
                    NOW.minusSeconds(30), 3600, true, 1L, NOW.minusSeconds(30), NOW.minusSeconds(30)));
        }

        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(List.of());
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(overAlerts);
        when(alertEventRepo.listForAlertsInWindow(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of(new AlertLifecycleEvent(
                        UUID.randomUUID(), TENANT, overAlerts.get(0), 1L, "NONE", "NEW", "SYSTEM", "eval",
                        "Opened", Map.of(), NOW.minusSeconds(200))));
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(overEdges);
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 1, NOW.minusSeconds(15), 1, "s1", "snmp",
                                Map.of("cpu", 95.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.of(
                new RcaInvestigation(RCA_ID, TENANT, INC_ID, "CONCLUDED", 1, 1L, NOW, NOW)));
        when(rcaRepo.listRevisionsBounded(TENANT, RCA_ID, IncidentFlightRecorderService.MAX_RCA_REVISIONS + 1))
                .thenReturn(List.of(
                new RcaRevision(RCA_ID, TENANT, 1, "CONCLUDED", Map.of("entityId", ENTITY_ID.toString()), "HIGH",
                        List.of(), List.of("ev:1"), List.of(), List.of(), List.of(),
                        "ag-deterministic-rca-1.0", "rules-p22-v1", new byte[]{1}, NOW.minusSeconds(100))));
        when(rcaRepo.listFeedbackBounded(TENANT, RCA_ID, IncidentFlightRecorderService.MAX_FEEDBACK_ITEMS + 1))
                .thenReturn(List.of());
        when(changePort.findRelevantChanges(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS + 1)))
                .thenReturn(List.of());

        IncidentFlightRecorderBundle bundle = completeService.captureIncidentWindow(
                TENANT, INC_ID, "ON_DEMAND", "alice");

        assertEquals("PARTIAL", bundle.state());
        assertFalse(bundle.completenessScore() == 100);
        assertTrue(bundle.missingSources().contains("evidence_truncated:linked_alerts"));
        assertTrue(bundle.missingSources().contains("evidence_truncated:topology_edges"));
        assertEquals(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS, bundle.freshTopologyEdges().size());
    }

    @Test
    void oi903_pinStoresImmutableSnapshotHashesContentAndFailsClosedOnTamper() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Pin content check",
                "OPEN", "P1", null, Map.of("rootEntityId", ENTITY_ID.toString()), "PENDING", "NONE",
                NOW.minusSeconds(300), null, null, null, 1L, NOW.minusSeconds(300), NOW);
        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(List.of());
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(List.of());
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.empty());
        ExternalChangeFact retainedChange = new ExternalChangeFact(
                UUID.randomUUID(), TENANT, "DEPLOYMENT", "cd-1", NOW.minusSeconds(90), NOW.minusSeconds(80),
                "ci-bot", Set.of(ENTITY_ID), Set.of(), "ROLLOUT", "v2", "ROLLED_BACK", "REL-2",
                "CD_WEBHOOK", "GOOD", null, "pin-change");
        when(changePort.findRelevantChanges(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS + 1)))
                .thenReturn(List.of(retainedChange));
        when(incidentRepo.nextSeqForIncident(TENANT, INC_ID)).thenReturn(1L, 2L);

        List<IncidentEvent> storedPins = new ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            storedPins.add(inv.getArgument(0));
            return null;
        }).when(incidentRepo).appendEvent(any());
        when(incidentRepo.listPinnedEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_PINNED_WINDOWS))
                .thenAnswer(inv -> List.copyOf(storedPins));

        // Pin #1 with cpu=92.0
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 2, NOW.minusSeconds(30), 1, "s1", "snmp",
                                Map.of("cpu", 92.0), Map.of("cpu", 1)))));
        IncidentFlightRecorderBundle.PinnedManifest p1 = completeService.pinIncidentWindow(
                TENANT, INC_ID, "PINNED", "alice");

        // Underlying telemetry mutates to cpu=15.0 -> Pin #2 gets a DIFFERENT content hash
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 3, NOW.minusSeconds(5), 1, "s1", "snmp",
                                Map.of("cpu", 15.0), Map.of("cpu", 1)))));
        IncidentFlightRecorderBundle.PinnedManifest p2 = completeService.pinIncidentWindow(
                TENANT, INC_ID, "PINNED", "alice");
        assertFalse(p1.manifestHash().equals(p2.manifestHash()));

        // Recalling Pin #1 STILL restores cpu=92.0 despite live telemetry mutation
        IncidentFlightRecorderBundle.PinnedManifest recalled = completeService.getPinnedWindow(
                TENANT, INC_ID, p1.evidenceWindowId());
        assertEquals(92.0, recalled.bundle().telemetrySnapshotsByEntity().get(ENTITY_ID).numericMetrics().get("cpu"));
        assertEquals(List.of(retainedChange), recalled.bundle().changeFacts());
        assertTrue(recalled.bundle().changeFacts().get(0).isFailedOrRolledBack());
        assertEquals(p1.manifestHash(), recalled.manifestHash());
        @SuppressWarnings("unchecked")
        Map<String, Object> storedSnapshot = (Map<String, Object>) storedPins.get(0).detail().get("snapshot");
        // Check wire JSON rather than the untyped container class selected by registered modules.
        com.fasterxml.jackson.databind.JsonNode storedJson = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules().valueToTree(storedSnapshot);
        var retainedHelper = storedJson.path("changeFacts").path(0).path("failedOrRolledBack");
        // Keep the existing stored JSON field and canonical digest representation compatible.
        assertTrue(retainedHelper.isBoolean());
        assertTrue(retainedHelper.booleanValue());

        // Tampering stored snapshot fails closed with DATA_INTEGRITY_ERROR
        IncidentEvent ev = storedPins.get(0);
        Map<String, Object> tamperedDetail = new java.util.LinkedHashMap<>(ev.detail());
        tamperedDetail.put("manifestHash", "0".repeat(64));
        storedPins.set(0, new IncidentEvent(
                ev.eventId(), ev.tenantId(), ev.incidentId(), ev.seq(),
                ev.type(), ev.actor(), ev.reason(), tamperedDetail, ev.occurredAt()));
        DomainException tamperEx = assertThrows(DomainException.class,
                () -> completeService.getPinnedWindow(TENANT, INC_ID, p1.evidenceWindowId()));
        assertEquals("DATA_INTEGRITY_ERROR", tamperEx.getCode());
    }

    @Test
    void oi905_boundedIncidentHistoryAndRcaQueriesNeverCallUnboundedMethods() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Large event history",
                "OPEN", "P1", null, Map.of("rootEntityId", ENTITY_ID.toString()), "CONCLUDED", "NONE",
                NOW.minusSeconds(300), null, null, null, 1L, NOW.minusSeconds(300), NOW);
        List<IncidentEvent> overEvents = new ArrayList<>();
        for (int i = 0; i <= IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS; i++) {
            overEvents.add(new IncidentEvent(
                    UUID.randomUUID(), TENANT, INC_ID, i + 1L, "NOTE", "alice", "n" + i, Map.of(), NOW.minusSeconds(i)));
        }
        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(overEvents);
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(List.of());
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 1, NOW.minusSeconds(10), 1, "s1", "snmp",
                                Map.of("cpu", 90.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.empty());
        when(changePort.findRelevantChanges(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS + 1)))
                .thenReturn(List.of());

        IncidentFlightRecorderBundle bundle = completeService.captureIncidentWindow(TENANT, INC_ID, "ON_DEMAND", "alice");

        verify(incidentRepo, never()).listEvents(any(), any());
        verify(incidentRepo, never()).listLinkedAlertIds(any(), any());
        verify(rcaRepo, never()).listRevisions(any(), any());
        verify(rcaRepo, never()).listFeedback(any(), any());
        assertEquals("PARTIAL", bundle.state());
        assertTrue(bundle.missingSources().contains("evidence_truncated:incident_events"));
    }

    @Test
    void oiR2R3_stripsPriorPinSnapshotsFromSubsequentBundlesAndResolvesOlderThan50ViaDirectLookup() {
        Incident inc = new Incident(INC_ID, TENANT, "root:" + ENTITY_ID, "Recursive pin test",
                "OPEN", "P1", null, Map.of("rootEntityId", ENTITY_ID.toString()), "CONCLUDED", "NONE",
                NOW.minusSeconds(300), null, null, null, 1L, NOW.minusSeconds(300), NOW);
        UUID oldWindowId = UUID.randomUUID();
        IncidentEvent priorPinWithSnapshot = new IncidentEvent(
                UUID.randomUUID(), TENANT, INC_ID, 1L, IncidentFlightRecorderService.EVENT_PINNED,
                "alice", "Pinned earlier",
                Map.of(
                        "evidenceWindowId", oldWindowId.toString(),
                        "manifestHash", "abc",
                        "snapshot", Map.of("latestRcaRevision", Map.of("outcome", "CONCLUDED"))
                ),
                NOW.minusSeconds(120));
        when(incidentRepo.findByTenantAndId(TENANT, INC_ID)).thenReturn(Optional.of(inc));
        when(incidentRepo.listEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1))
                .thenReturn(List.of(priorPinWithSnapshot));
        when(incidentRepo.listLinkedAlertIdsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_LINKED_ALERTS + 1))
                .thenReturn(List.of());
        when(topologyRepo.listActiveEdgesForEntities(
                eq(TENANT), any(), eq(IncidentFlightRecorderService.MAX_EVIDENCE_ITEMS + 1)))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY_ID, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_ID, new EntityTelemetrySnapshot(
                                ENTITY_ID, 1, NOW.minusSeconds(10), 1, "s1", "snmp",
                                Map.of("cpu", 90.0), Map.of("cpu", 1)))));
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT, INC_ID)).thenReturn(Optional.empty());
        when(changePort.findRelevantChanges(
                eq(TENANT), any(), any(), any(), eq(IncidentFlightRecorderService.MAX_CHANGE_FACTS + 1)))
                .thenReturn(List.of());

        IncidentFlightRecorderBundle bundle = completeService.captureIncidentWindow(TENANT, INC_ID, "ON_DEMAND", "alice");
        assertEquals(1, bundle.incidentEvents().size());
        assertFalse(bundle.incidentEvents().get(0).detail().containsKey("snapshot"));
        assertEquals(oldWindowId.toString(), bundle.incidentEvents().get(0).detail().get("evidenceWindowId"));

        // Direct lookup finds an older pinned snapshot even when listPinnedEventsBounded omits it (e.g. >50 pins later)
        when(incidentRepo.nextSeqForIncident(TENANT, INC_ID)).thenReturn(2L);
        List<IncidentEvent> pinnedLog = new ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            pinnedLog.add(inv.getArgument(0));
            return null;
        }).when(incidentRepo).appendEvent(any());
        IncidentFlightRecorderBundle.PinnedManifest pOld = completeService.pinIncidentWindow(TENANT, INC_ID, "PINNED", "alice");
        when(incidentRepo.findPinnedEventByWindowId(TENANT, INC_ID, pOld.evidenceWindowId()))
                .thenReturn(Optional.of(pinnedLog.get(0)));
        IncidentFlightRecorderBundle.PinnedManifest directRecalled = completeService.getPinnedWindow(
                TENANT, INC_ID, pOld.evidenceWindowId());
        assertEquals(pOld.manifestHash(), directRecalled.manifestHash());
        verify(incidentRepo, never()).listPinnedEventsBounded(TENANT, INC_ID, IncidentFlightRecorderService.MAX_PINNED_WINDOWS);
    }
}
