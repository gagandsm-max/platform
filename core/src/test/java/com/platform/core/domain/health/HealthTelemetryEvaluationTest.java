package com.platform.core.domain.health;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.MembershipRepository;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

/**
 * FAIL-FIRST specification for Slice 1:
 * Real telemetry-based health evaluation, truthful freshness, coverage,
 * collector-health-before-failure semantics, availability, and NO_DATA behavior.
 */
@ExtendWith(MockitoExtension.class)
class HealthTelemetryEvaluationTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY_UP = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID ENTITY_NODATA = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");
    private static final UUID ENTITY_DEGRADED = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e3");
    private static final UUID POLICY_ID = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final UUID INCIDENT_ID = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private EntityService entities;
    @Mock private AlertCurrentRepository alerts;
    @Mock private TelemetryHealthEvidencePort telemetryPort;
    @Mock private CollectorHealthPort collectorHealthPort;
    @Mock private MembershipRepository memberships;

    private HealthQueryService service;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        service = new HealthQueryService(
                tenants,
                entities,
                alerts,
                telemetryPort,
                collectorHealthPort,
                memberships,
                Clock.fixed(NOW, ZoneOffset.UTC),
                300L
        );
    }

    @Test
    void freshGoodTelemetryWithHealthyCollectorProducesUpAndFullCoverage() {
        Entity e1 = entity(ENTITY_UP, "core-router-01", "network_device");
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(e1), 1, 50, 1, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorHealthPort.assessEntities(eq(TENANT), any(), eq(NOW)))
                .thenReturn(Map.of(ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(15))));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 3, NOW.minusSeconds(10), 1, "sensor-1", "SNMP", Map.of("cpu.utilization", 22.5), Map.of("cpu.utilization", 1))
                )));

        HealthSummaryDto summary = service.summary(TENANT, null, null, null, null, null);
        assertEquals("UP", summary.semanticState());
        assertEquals(1L, summary.countsByState().get("UP"));
        assertTrue(summary.topRisks().isEmpty());
        assertEquals("FULL", summary.dataQuality().coverage());
        assertEquals("FRESH", summary.dataQuality().freshness());
        assertEquals("TELEMETRY_EVALUATED", summary.dataQuality().reason());

        HealthGridPage grid = service.grid(TENANT, null, null, null, null, "network", null, 50, null);
        assertEquals(1, grid.items().size());
        assertEquals("UP", grid.items().get(0).semanticState());
        assertEquals(0, grid.items().get(0).openAlerts());
        assertEquals(0, grid.items().get(0).openIncidents());
        assertEquals("HEALTHY", grid.items().get(0).collectorHealth());
        assertEquals("FRESH", grid.items().get(0).freshness());
    }

    @Test
    void partialTelemetryAndOfflineCollectorYieldsPartialCoverageAndMonitoringDegradedNotDown() {
        Entity up = entity(ENTITY_UP, "edge-sw-01", "switch");
        Entity noData = entity(ENTITY_NODATA, "branch-fw-02", "firewall");
        Entity missingWithOfflineSensor = entity(ENTITY_DEGRADED, "branch-sw-03", "switch");

        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(up, noData, missingWithOfflineSensor), 1, 50, 3, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorHealthPort.assessEntities(eq(TENANT), any(), eq(NOW)))
                .thenReturn(Map.of(
                        ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(20)),
                        ENTITY_NODATA, new CollectorHealthAssessment("UNKNOWN", "NO_ASSIGNED_SENSOR", null, null),
                        ENTITY_DEGRADED, new CollectorHealthAssessment("OFFLINE", "SENSOR_WATERMARK_STALE", "sensor-2", NOW.minusSeconds(1200))
                ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 2, NOW.minusSeconds(10), 1, "sensor-1", "SNMP", Map.of("cpu.utilization", 15.0), Map.of("cpu.utilization", 1))
                )));

        HealthSummaryDto summary = service.summary(TENANT, null, null, null, null, null);
        assertEquals("MONITORING_DEGRADED", summary.semanticState());
        assertEquals("PARTIAL", summary.dataQuality().coverage());
        assertEquals("PARTIAL_TELEMETRY_COVERAGE", summary.dataQuality().reason());
        assertEquals(1L, summary.countsByState().get("UP"));
        assertEquals(1L, summary.countsByState().get("NO_DATA"));
        assertEquals(1L, summary.countsByState().get("MONITORING_DEGRADED"));
        assertFalse(summary.countsByState().containsKey("DOWN"));
        assertFalse(summary.topRisks().isEmpty());
        assertEquals(ENTITY_DEGRADED.toString(), summary.topRisks().get(0).get("entityId"));
    }

    @Test
    void openAlertAndIncidentPopulateCountsWhileStaleTelemetryNeverCollapsesToDown() {
        Entity e1 = entity(ENTITY_UP, "db-host-01", "database");
        Entity e2 = entity(ENTITY_DEGRADED, "app-host-02", "server");

        AlertCurrent alert = new AlertCurrent(
                UUID.randomUUID(), TENANT, "cpu.high|" + ENTITY_UP, ENTITY_UP, POLICY_ID, 1,
                "DEGRADED", "MAJOR", "HIGH", "ACKNOWLEDGED", "ops-oncall", "ops-oncall", NOW.minusSeconds(30),
                List.of(), 2, NOW.minusSeconds(180), NOW.minusSeconds(10), "ev-1", INCIDENT_ID, 2L, NOW, NOW
        );

        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(e1, e2), 1, 50, 2, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of(alert));
        when(collectorHealthPort.assessEntities(eq(TENANT), any(), eq(NOW)))
                .thenReturn(Map.of(
                        ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5)),
                        ENTITY_DEGRADED, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5))
                ));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP, new EntityTelemetrySnapshot(ENTITY_UP, 5, NOW.minusSeconds(10), 1, "sensor-1", "AGENT", Map.of("cpu.utilization", 94.0), Map.of("cpu.utilization", 1)),
                        ENTITY_DEGRADED, new EntityTelemetrySnapshot(ENTITY_DEGRADED, 1, NOW.minusSeconds(900), 1, "sensor-1", "AGENT", Map.of("cpu.utilization", 12.0), Map.of("cpu.utilization", 1))
                )));

        HealthGridPage page = service.grid(TENANT, null, null, null, null, "infra", null, 50, null);
        assertEquals(2, page.items().size());
        assertEquals("DEGRADED", page.items().get(0).semanticState());
        assertEquals(1, page.items().get(0).openAlerts());
        assertEquals(1, page.items().get(0).openIncidents());
        assertEquals("STALE", page.items().get(1).semanticState());
        assertEquals("STALE", page.items().get(1).freshness());
    }

    @Test
    void clickHouseUnavailableFailsHonestlyWithoutInventingUp() {
        Entity e1 = entity(ENTITY_UP, "core-sw-01", "switch");
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(e1), 1, 50, 1, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorHealthPort.assessEntities(eq(TENANT), any(), eq(NOW)))
                .thenReturn(Map.of());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(false, Map.of()));

        HealthSummaryDto summary = service.summary(TENANT, null, null, null, null, null);
        assertEquals("NO_DATA", summary.semanticState());
        assertEquals("NONE", summary.dataQuality().coverage());
        assertEquals("TELEMETRY_SOURCE_UNAVAILABLE", summary.dataQuality().reason());
        assertNotNull(summary.dataQuality().evaluatedAt());
    }

    @Test
    void serviceIdFiltersSummaryAndGridWhileRegionIdFailsClosed() {
        TopologyDependencyRepository topologyRepo = org.mockito.Mockito.mock(TopologyDependencyRepository.class);
        HealthQueryService scopedService = new HealthQueryService(
                tenants, entities, alerts, telemetryPort, collectorHealthPort, memberships,
                Clock.fixed(NOW, ZoneOffset.UTC), 300L, topologyRepo);

        UUID serviceId = UUID.fromString("018f0e0a-0000-7000-8000-000000005101");
        Entity member = entity(ENTITY_UP, "svc-router-01", "router");
        Entity unrelated = entity(ENTITY_NODATA, "other-sw-02", "switch");

        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(member, unrelated), 1, 50, 2, false));
        when(topologyRepo.listServiceMembers(TENANT, serviceId))
                .thenReturn(List.of(new ServiceMember(serviceId, TENANT, ENTITY_UP, "PRIMARY", 1, NOW)));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorHealthPort.assessEntities(eq(TENANT), eq(List.of(ENTITY_UP)), eq(NOW)))
                .thenReturn(Map.of(ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5))));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 1, "sensor-1", "SNMP", Map.of("cpu.utilization", 10.0), Map.of("cpu.utilization", 1))
                )));

        HealthSummaryDto summary = scopedService.summary(TENANT, null, null, serviceId.toString(), null, null);
        assertEquals(serviceId.toString(), summary.scopeId());
        assertEquals("UP", summary.semanticState());
        assertEquals(1L, summary.countsByState().get("UP"));

        HealthGridPage grid = scopedService.grid(TENANT, null, null, serviceId.toString(), null, null, null, 50, null);
        assertEquals(1, grid.items().size());
        assertEquals(ENTITY_UP.toString(), grid.items().get(0).id());

        DomainException regionEx = org.junit.jupiter.api.Assertions.assertThrows(
                DomainException.class,
                () -> scopedService.summary(TENANT, null, null, null, "us-east-1", null));
        assertEquals("VALIDATION_FAILED", regionEx.getCode());
    }

    @Test
    void goodTelemetryQualityWithoutMonitoredValuesOrWithUnhealthyPolicyEvalNeverReportsUp() {
        AlertPolicyRepository policyRepo = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        HealthQueryService guardedService = new HealthQueryService(
                tenants, entities, alerts, telemetryPort, collectorHealthPort, memberships,
                Clock.fixed(NOW, ZoneOffset.UTC), 300L, null, policyRepo);
        Entity e = entity(ENTITY_UP, "core-gw-01", "router");
        when(entities.list(eq(TENANT), anyInt(), anyInt()))
                .thenReturn(new PageResult<>(List.of(e), 1, 50, 1L, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(collectorHealthPort.assessEntities(eq(TENANT), eq(List.of(ENTITY_UP)), eq(NOW)))
                .thenReturn(Map.of(ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5))));

        // Case 1: worstQuality == 1 with empty numeric & counter metrics -> UNKNOWN (never UP)
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 1, "sensor-1", "SNMP", Map.of(), Map.of(), Map.of())
                )));
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of());
        HealthGridPage emptySnapGrid = guardedService.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals("UNKNOWN", emptySnapGrid.items().get(0).semanticState());

        // Case 2: monitored value present with worstQuality == 1, but active policy eval is TRUE -> DEGRADED
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 1, "sensor-1", "SNMP",
                                Map.of("cpu.utilization", 97.5), Map.of("cpu.utilization", 1), Map.of())
                )));
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of(ENTITY_UP, List.of(new EvalStateSnapshot(
                        2, 0, NOW.minusSeconds(60), null, TriState.TRUE, NOW.minusSeconds(3), null, 97.5, 0, null, false))));
        HealthGridPage breachedGrid = guardedService.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals("DEGRADED", breachedGrid.items().get(0).semanticState());

        // Case 3: active policy eval UNKNOWN -> UNKNOWN (never UP)
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of(ENTITY_UP, List.of(new EvalStateSnapshot(
                        0, 0, null, NOW.minusSeconds(3), TriState.UNKNOWN, NOW.minusSeconds(3), null, null, 0, null, false))));
        HealthGridPage unknownEvalGrid = guardedService.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals("UNKNOWN", unknownEvalGrid.items().get(0).semanticState());

        // A resolved v1 alert is historical evidence, never a shortcut around UNKNOWN v2 coverage.
        AlertCurrent resolved = new AlertCurrent(UUID.randomUUID(), TENANT, "resolved-v1", ENTITY_UP,
                UUID.randomUUID(), 1, "UP", "CLEAR", "HIGH", "RESOLVED", null, null, null,
                List.of(), 1, NOW.minusSeconds(60), NOW.minusSeconds(10), "v1-clear", null,
                2L, NOW.minusSeconds(60), NOW.minusSeconds(10));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of(resolved));
        assertEquals("UNKNOWN", guardedService.summary(TENANT, null, null, null, null, null).semanticState());
        HealthGridPage resolvedHistoryGrid = guardedService.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals("UNKNOWN", resolvedHistoryGrid.items().get(0).semanticState());
        assertEquals(0, resolvedHistoryGrid.items().get(0).openAlerts());

        // Case 3b (OI-CUM-01): one valid FALSE policy plus missing second active policy (UNKNOWN, null lastObservedAt) -> UNKNOWN (never UP)
        EvalStateSnapshot clearFirst = new EvalStateSnapshot(
                0, 2, null, null, TriState.FALSE, NOW.minusSeconds(2), null, 18.0, 0, null, false);
        EvalStateSnapshot missingSecond = new EvalStateSnapshot(
                0, 0, null, null, TriState.UNKNOWN, null, null, null, 0, null, false);
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of(ENTITY_UP, List.of(clearFirst, missingSecond)));
        HealthGridPage partialCoverageGrid = guardedService.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals("UNKNOWN", partialCoverageGrid.items().get(0).semanticState());

        // Case 4: healthy telemetry + clear FALSE policy eval up-to-date -> UP
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 1, "sensor-1", "SNMP",
                                Map.of("cpu.utilization", 18.0), Map.of("cpu.utilization", 1), Map.of())
                )));
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of(ENTITY_UP, List.of(new EvalStateSnapshot(
                        0, 2, null, null, TriState.FALSE, NOW.minusSeconds(2), null, 18.0, 0, null, false))));
        HealthGridPage upGrid = guardedService.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals("UP", upGrid.items().get(0).semanticState());
    }

    // POC / NOT_CERTIFIED; Platform_02 section 20 and Platform_22 sections 4, 5, 6.1.1.
    @Test
    void AVL_T4_openDownDoesNotOverrideStaleOrUnknownCurrentEvidence() {
        Entity target = entity(ENTITY_UP, "poc-router", "network_device");
        AlertCurrent historicalDown = new AlertCurrent(
                UUID.fromString("018f0e0a-0000-7000-8000-00000000a410"), TENANT,
                "policy:" + POLICY_ID + "|entity:" + ENTITY_UP, ENTITY_UP, POLICY_ID, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null, List.of(), 1,
                NOW.minusSeconds(1200), NOW.minusSeconds(900), "poc-old-evidence", null, 1L,
                NOW.minusSeconds(1200), NOW.minusSeconds(900));
        when(entities.list(eq(TENANT), anyInt(), anyInt()))
                .thenReturn(new PageResult<>(List.of(target), 1, 50, 1L, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of(historicalDown));
        when(collectorHealthPort.assessEntities(eq(TENANT), eq(List.of(ENTITY_UP)), eq(NOW)))
                .thenReturn(Map.of(ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5))));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(900), 1, "sensor-1", "SNMP",
                                Map.of("cpu.utilization", 95.0), Map.of("cpu.utilization", 1)))),
                        new TelemetryEvidenceBatch(true, Map.of(ENTITY_UP,
                                new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 0, "sensor-1", "SNMP",
                                        Map.of(), Map.of(), Map.of()))));
        HealthGridPage stale = service.grid(TENANT, null, null, null, null, null, null, 50, null);
        HealthGridPage unknown = service.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals(1, stale.items().size());
        assertEquals(1, unknown.items().size());
        assertEquals("STALE", stale.items().get(0).freshness(), "positive control for stale observation");
        assertEquals(1, stale.items().get(0).openAlerts(), "historical alert must remain visible");
        assertEquals(1, unknown.items().get(0).openAlerts(), "historical alert must remain visible");
        org.junit.jupiter.api.Assertions.assertAll("AVL-T4 current state is not historical DOWN",
                () -> assertTrue(List.of("UNKNOWN", "STALE", "MONITORING_DEGRADED").contains(stale.items().get(0).semanticState()),
                        "stale current evidence: " + stale.items().get(0).semanticState()),
                () -> assertTrue(List.of("UNKNOWN", "STALE", "MONITORING_DEGRADED").contains(unknown.items().get(0).semanticState()),
                        "unknown current evidence: " + unknown.items().get(0).semanticState()));
    }

    // Platform_02 section 20 and Platform_22 sections 4, 5, 6.1.1: UNKNOWN is not recovery and not current DOWN.
    @Test
    void AVL_T5_unknownEvaluationPreservesOpenIncidentButWithdrawsCurrentDown() {
        Entity target = entity(ENTITY_UP, "poc-router", "network_device");
        var policyRepo = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        var eventRepo = org.mockito.Mockito.mock(com.platform.core.persistence.AlertLifecycleEventRepository.class);
        var evidenceRepo = org.mockito.Mockito.mock(com.platform.core.persistence.EvidenceRefRepository.class);
        var generation = new com.platform.core.domain.alert.AlertGenerationService(
                tenants, entities, policyRepo, alerts, eventRepo, evidenceRepo, telemetryPort,
                collectorHealthPort, memberships, null, null, null, null, null);
        HealthQueryService projection = new HealthQueryService(tenants, entities, alerts, telemetryPort,
                collectorHealthPort, memberships, Clock.fixed(NOW, ZoneOffset.UTC), 300L, null, policyRepo);
        var leaf = com.platform.core.domain.alert.ThresholdExprV1.staticExpr("poc-t5-leaf", "cpu.utilization",
                com.platform.core.domain.alert.ComparisonV1.simple("GT", 80.0, "%"), null);
        var streak = com.platform.core.domain.alert.ThresholdExprV1.consecutive("poc-t5-streak", leaf, 3, "RESET");
        var definition = new com.platform.core.domain.alert.AlertPolicyDefinitionV1(
                "1.0", new com.platform.core.domain.alert.SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "DEVICE_DOWN", streak, null,
                new com.platform.core.domain.alert.SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new com.platform.core.domain.alert.EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "poc-availability-contract", Map.of());
        var policy = new com.platform.core.domain.alert.AlertPolicy(POLICY_ID, TENANT, "poc-availability",
                "DEVICE_DOWN", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "poc-fixture");
        var version = new com.platform.core.domain.alert.AlertPolicyVersion(POLICY_ID, TENANT, 1, definition,
                "poc-availability-contract", new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "poc-fixture", NOW);
        Instant old = NOW.minusSeconds(900);
        AlertCurrent historicalDown = new AlertCurrent(
                UUID.fromString("018f0e0a-0000-7000-8000-00000000a510"), TENANT,
                "policy:" + POLICY_ID + "|entity:" + ENTITY_UP, ENTITY_UP, POLICY_ID, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null, List.of(), 1,
                old.minusSeconds(60), old, "poc-old-evidence", null, 1L, old.minusSeconds(60), old);
        var stored = new java.util.concurrent.atomic.AtomicReference<>(historicalDown);
        var evaluated = new java.util.concurrent.atomic.AtomicReference<EvalStateSnapshot>();
        when(policyRepo.findPolicy(TENANT, POLICY_ID)).thenReturn(java.util.Optional.of(policy));
        when(policyRepo.findVersion(TENANT, POLICY_ID, 1)).thenReturn(java.util.Optional.of(version));
        when(policyRepo.loadEvalState(TENANT, POLICY_ID, ENTITY_UP)).thenReturn(
                new EvalStateSnapshot(3, 0, old.minusSeconds(60), null, TriState.TRUE, old, null, 95.0, 0, null, false));
        org.mockito.Mockito.doAnswer(invocation -> {
            evaluated.set(invocation.getArgument(3));
            return null;
        }).when(policyRepo).saveEvalState(eq(TENANT), eq(POLICY_ID), eq(ENTITY_UP), any(), eq(NOW));
        when(entities.list(eq(TENANT), anyInt(), anyInt()))
                .thenReturn(new PageResult<>(List.of(target), 1, 50, 1L, false));
        when(collectorHealthPort.assessEntities(eq(TENANT), eq(List.of(ENTITY_UP)), eq(NOW)))
                .thenReturn(Map.of(ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5))));
        when(alerts.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY_ID + "|entity:" + ENTITY_UP))
                .thenAnswer(invocation -> java.util.Optional.of(stored.get()));
        // Permit a correct implementation to persist changed semantics while retaining open lifecycle.
        org.mockito.Mockito.lenient().when(alerts.updateAlertWithExpectedVersion(any(), anyLong()))
                .thenAnswer(invocation -> { stored.set(invocation.getArgument(0)); return 1; });
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenAnswer(invocation -> List.of(stored.get()));
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenAnswer(invocation -> Map.of(ENTITY_UP, List.of(evaluated.get())));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 0, "sensor-1", "SNMP",
                                Map.of(), Map.of(), Map.of()))));

        var result = generation.evaluatePolicy(TENANT, POLICY_ID, NOW,
                Map.of(ENTITY_UP, Map.of()), null, null, "poc-fixture");
        assertEquals(0, result.alertsResolved(), "UNKNOWN must not resolve an existing alert");
        assertFalse(List.of("RESOLVED", "CLOSED").contains(stored.get().lifecycleState()));
        assertNotNull(evaluated.get(), "real evaluator must persist a new evaluation");
        assertEquals(TriState.UNKNOWN, evaluated.get().lastEvalResult());
        HealthGridPage grid = projection.grid(TENANT, null, null, null, null, null, null, 50, null);
        assertEquals(1, grid.items().size());
        assertEquals(1, grid.items().get(0).openAlerts());
        assertTrue(List.of("UNKNOWN", "STALE", "MONITORING_DEGRADED").contains(grid.items().get(0).semanticState()),
                "AVL-T5: current evidence invalidates DOWN without resolving history: " + grid.items().get(0).semanticState());
    }

    // POC / NOT_CERTIFIED; Platform_22 sections 4 and 5: generic fresh data is not qualified DOWN or recovery.
    @Test
    void AVL_REVIEW395_freshUnrelatedTelemetryCannotReviveHistoricalDown() {
        Entity target = entity(ENTITY_UP, "poc-router", "network_device");
        AlertPolicyRepository policyRepo = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        HealthQueryService projection = new HealthQueryService(tenants, entities, alerts, telemetryPort,
                collectorHealthPort, memberships, Clock.fixed(NOW, ZoneOffset.UTC), 300L, null, policyRepo);
        Instant old = NOW.minusSeconds(900);
        AlertCurrent history = new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a395"),
                TENANT, "policy:" + POLICY_ID + "|entity:" + ENTITY_UP, ENTITY_UP, POLICY_ID, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null, List.of(), 1,
                old.minusSeconds(60), old, "poc-old-evidence", INCIDENT_ID, 1L, old.minusSeconds(60), old);
        when(entities.list(eq(TENANT), anyInt(), anyInt()))
                .thenReturn(new PageResult<>(List.of(target), 1, 50, 1L, false));
        when(alerts.listFiltered(eq(TENANT), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), anyInt(), anyLong()))
                .thenReturn(List.of(), List.of(history));
        when(collectorHealthPort.assessEntities(eq(TENANT), eq(List.of(ENTITY_UP)), eq(NOW)))
                .thenReturn(Map.of(ENTITY_UP, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW.minusSeconds(5))));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(ENTITY_UP,
                        new EntityTelemetrySnapshot(ENTITY_UP, 1, NOW.minusSeconds(5), 1, "sensor-1", "SNMP",
                                Map.of("cpu.utilization", 15.0), Map.of("cpu.utilization", 1)))));
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of());
        var healthy = projection.grid(TENANT, null, null, null, null, null, null, 50, null).items().get(0);
        assertEquals("UP", healthy.semanticState(), "positive control without historical alert");
        var unresolved = projection.grid(TENANT, null, null, null, null, null, null, 50, null).items().get(0);
        assertEquals("FRESH", unresolved.freshness());
        assertEquals(1, unresolved.openAlerts());
        assertEquals(1, unresolved.openIncidents());
        assertEquals("UNKNOWN", unresolved.semanticState(), "unqualified historical DOWN cannot be current truth");
        when(policyRepo.listActivePolicyEvalStatesByEntity(eq(TENANT), eq(List.of(ENTITY_UP))))
                .thenReturn(Map.of(ENTITY_UP, List.of(new EvalStateSnapshot(
                        1, 0, NOW.minusSeconds(5), null, TriState.TRUE, NOW.minusSeconds(5), null, 95.0, 0, null, false))));
        var breached = projection.grid(TENANT, null, null, null, null, null, null, 50, null).items().get(0);
        assertEquals("DEGRADED", breached.semanticState(), "a generic breach is not qualified device DOWN");
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY_UP)), any(), eq(NOW)))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of()));
        HealthSummaryDto summary = projection.summary(TENANT, null, null, null, null, null);
        assertEquals("NO_DATA", summary.semanticState());
        assertEquals(1L, summary.countsByState().get("NO_DATA"));
        assertEquals(1, summary.topRisks().size(), "unresolved critical incident must remain visible despite missing data");
        assertEquals("NO_DATA", summary.topRisks().get(0).get("semanticState"));
        assertEquals(1, summary.topRisks().get(0).get("openIncidents"));
    }

    private static Entity entity(UUID id, String name, String type) {
        return new Entity(id, TENANT, type, name, null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
    }
}
