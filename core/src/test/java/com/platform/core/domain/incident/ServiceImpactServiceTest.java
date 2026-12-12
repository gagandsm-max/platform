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
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Exhaustive specification tests for OI6-01 (no false healthy/restoration from empty or closed
 * alerts alone) and OI6-02 (distinguishing proven vs possible service insufficiency while preserving
 * proven component faults).
 */
@ExtendWith(MockitoExtension.class)
class ServiceImpactServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID SVC_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000005001");
    private static final UUID M1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID M2 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
    private static final UUID M3 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e03");
    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");

    @Mock private TopologyDependencyRepository topologyRepo;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private CollectorHealthPort collectorPort;
    @Mock private TelemetryHealthEvidencePort telemetryPort;

    private ServiceImpactService service;

    @BeforeEach
    void setUp() {
        service = new ServiceImpactService(
                topologyRepo, alertRepo, collectorPort, telemetryPort, 300L, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void oi601_neverMonitoredMissingStaleClosedOnlyAndCollectorOnlyKeepRestorationUnverified() {
        ServiceDefinition svc = new ServiceDefinition(SVC_ID, TENANT, "Core Auth", "CRITICAL", 2, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(
                TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(
                        new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW),
                        new ServiceMember(SVC_ID, TENANT, M2, "REDUNDANT", 1, NOW)
                ));

        // Case A: never-monitored (no alerts, no collector record, no telemetry snapshots)
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of()));
        Map<String, Object> neverMonitored = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, neverMonitored.get("healthyMembers"));
        assertEquals(2, neverMonitored.get("unevaluatedMembers"));
        assertEquals("MONITORING_DEGRADED", neverMonitored.get("semanticState"));
        assertEquals(Boolean.FALSE, neverMonitored.get("restorationVerified"));

        // Case B: available collector HEALTHY alone, missing telemetry
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                M1, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                M2, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        Map<String, Object> collectorAlone = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, collectorAlone.get("healthyMembers"));
        assertEquals(Boolean.FALSE, collectorAlone.get("restorationVerified"));

        // Case C: stale telemetry on M1, telemetry store unavailable on another check
        EntityTelemetrySnapshot staleSnap = new EntityTelemetrySnapshot(
                M1, 2, NOW.minusSeconds(900), 1, "s1", "snmp", Map.of("cpu", 10.0), Map.of("cpu", 1));
        EntityTelemetrySnapshot goodFreshSnap = new EntityTelemetrySnapshot(
                M2, 2, NOW.minusSeconds(30), 1, "s1", "snmp", Map.of("cpu", 10.0), Map.of("cpu", 1));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, staleSnap, M2, goodFreshSnap)));
        Map<String, Object> oneStale = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(1, oneStale.get("healthyMembers"));
        assertEquals(1, oneStale.get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, oneStale.get("restorationVerified"));

        // Case D: closed-alert-only on M1 with telemetry store unavailable -> still unverified
        AlertCurrent closedAlert = alert(M1, "DOWN", "CLOSED");
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(closedAlert));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(false, Map.of()));
        Map<String, Object> closedOnlyStoreDown = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, closedOnlyStoreDown.get("healthyMembers"));
        assertEquals(Boolean.FALSE, closedOnlyStoreDown.get("restorationVerified"));

        // Case E: collector OFFLINE despite fresh telemetry snapshot -> unverified
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                M1, new CollectorHealthAssessment("OFFLINE", "WATERMARK_STALE", "s1", NOW.minusSeconds(600)),
                M2, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        EntityTelemetrySnapshot freshM1 = new EntityTelemetrySnapshot(
                M1, 2, NOW.minusSeconds(20), 1, "s1", "snmp", Map.of("cpu", 10.0), Map.of("cpu", 1));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, freshM1, M2, goodFreshSnap)));
        Map<String, Object> offlineCollector = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(1, offlineCollector.get("healthyMembers"));
        assertEquals(1, offlineCollector.get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, offlineCollector.get("restorationVerified"));

        // Case F: verified recovery -> resolved alert + HEALTHY collectors + fresh GOOD telemetry on both members
        AlertCurrent resolvedAlert = alert(M1, "UP", "RESOLVED");
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(resolvedAlert));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                M1, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                M2, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        Map<String, Object> verified = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals("HEALTHY", verified.get("redundancyStatus"));
        assertEquals("UP", verified.get("semanticState"));
        assertEquals(2, verified.get("healthyMembers"));
        assertEquals(0, verified.get("unevaluatedMembers"));
        assertEquals(Boolean.TRUE, verified.get("restorationVerified"));
    }

    @Test
    void oi602_distinguishesPossibleFromProvenInsufficiencyWithMixedFaultAndUnknownMembers() {
        var policyEvidence = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        service = new ServiceImpactService(topologyRepo, alertRepo, collectorPort, telemetryPort,
                policyEvidence, 300L, Clock.fixed(NOW, ZoneOffset.UTC));
        var breach = new EvalStateSnapshot(
                2, 0, NOW.minusSeconds(60), null, TriState.TRUE, NOW.minusSeconds(15), null, 99.0, 0, null, false);
        var currentFault = new ActivePolicyEvalEvidence(GOVERNING, 1, breach);
        when(policyEvidence.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M2, List.of(currentFault)),
                        Map.of(M1, List.of(currentFault), M2, List.of(currentFault)),
                        Map.of(M3, List.of(currentFault)));
        ServiceDefinition quorumTwo = new ServiceDefinition(SVC_ID, TENANT, "Edge Pool", "HIGH", 2, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(quorumTwo));
        when(topologyRepo.listServiceMembersBounded(
                TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(
                        new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW),
                        new ServiceMember(SVC_ID, TENANT, M2, "PRIMARY", 1, NOW),
                        new ServiceMember(SVC_ID, TENANT, M3, "REDUNDANT", 1, NOW)
                ));

        // Scenario 1: [M1=VERIFIED_HEALTHY, M2=DOWN, M3=UNKNOWN] with minHealthy=2
        // healthy=1, unevaluated=1 -> maxPossibleHealthy=2 >= 2 (unknown M3 may satisfy quorum!)
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M2), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(alert(M2, "DOWN", "NEW")));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M3), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(alert(M3, "UNKNOWN", "NEW")));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                M1, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                M2, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                M3, new CollectorHealthAssessment("UNKNOWN", "NO_RECORD", "s1", NOW)
        ));
        EntityTelemetrySnapshot freshM1 = new EntityTelemetrySnapshot(
                M1, 1, NOW.minusSeconds(15), 1, "s1", "snmp", Map.of("cpu", 20.0), Map.of("cpu", 1));
        // Lead-authorised fixture exception (F3): a proven fault needs current qualified evidence,
        // so the faulted members M2/M3 carry fresh GOOD telemetry. Assertions are unchanged.
        EntityTelemetrySnapshot freshM2Fault = new EntityTelemetrySnapshot(
                M2, 1, NOW.minusSeconds(15), 1, "s1", "snmp", Map.of("cpu", 99.0), Map.of("cpu", 1));
        EntityTelemetrySnapshot freshM3Fault = new EntityTelemetrySnapshot(
                M3, 1, NOW.minusSeconds(15), 1, "s1", "snmp", Map.of("cpu", 99.0), Map.of("cpu", 1));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, freshM1, M2, freshM2Fault)));

        Map<String, Object> mixedPossible = service.assessImpactedServices(TENANT, Set.of(M2)).get(0);
        assertEquals("COMPONENT_FAILURE_SERVICE_IMPACT_UNVERIFIED", mixedPossible.get("redundancyStatus"));
        assertEquals("MONITORING_DEGRADED", mixedPossible.get("semanticState"));
        assertEquals(Boolean.TRUE, mixedPossible.get("componentFaultsPresent"));
        assertEquals(Boolean.FALSE, mixedPossible.get("serviceInsufficiencyProven"));
        assertEquals(Boolean.TRUE, mixedPossible.get("serviceInsufficiencyPossible"));
        assertEquals(List.of(M2.toString()), mixedPossible.get("impactedEntityIds"));
        assertEquals(Boolean.FALSE, mixedPossible.get("restorationVerified"));

        // Scenario 2: [M1=DOWN, M2=DOWN, M3=UNKNOWN] with minHealthy=2 -> maxPossibleHealthy=1 < 2 -> PROVEN insufficiency
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(alert(M1, "DOWN", "NEW")));
        Map<String, Object> provenOutage = service.assessImpactedServices(TENANT, Set.of(M1, M2)).get(0);
        assertEquals("SERVICE_IMPACT", provenOutage.get("redundancyStatus"));
        assertEquals("SLA_DEGRADED", provenOutage.get("semanticState"));
        assertEquals(Boolean.TRUE, provenOutage.get("serviceInsufficiencyProven"));
        assertEquals(Boolean.FALSE, provenOutage.get("serviceInsufficiencyPossible"));

        // Scenario 3: [M1=VERIFIED_HEALTHY, M2=VERIFIED_HEALTHY, M3=DOWN (redundant)] with minHealthy=2 -> quorum met, fault preserved
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M2), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M3), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(alert(M3, "DOWN", "NEW")));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                M1, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                M2, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW),
                M3, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)
        ));
        EntityTelemetrySnapshot freshM2 = new EntityTelemetrySnapshot(
                M2, 1, NOW.minusSeconds(15), 1, "s1", "snmp", Map.of("cpu", 25.0), Map.of("cpu", 1));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, freshM1, M2, freshM2, M3, freshM3Fault)));

        Map<String, Object> quorumMetRedundancyDegraded = service.assessImpactedServices(TENANT, Set.of(M3)).get(0);
        assertEquals("COMPONENT_FAILURE_REDUNDANCY_DEGRADED", quorumMetRedundancyDegraded.get("redundancyStatus"));
        assertEquals("REDUNDANCY_LOST", quorumMetRedundancyDegraded.get("semanticState"));
        assertEquals(Boolean.FALSE, quorumMetRedundancyDegraded.get("serviceInsufficiencyProven"));
        assertEquals(Boolean.FALSE, quorumMetRedundancyDegraded.get("restorationVerified"));
    }

    /** 32A: an open DOWN alert contradicted by a fresh qualified CLEAR evaluation is not a proven current fault. */
    @Test
    void openDownAlertContradictedByFreshClearEvaluationIsNotCurrentFault() {
        assertGuardedMember(List.of(alert(M1, "DOWN", "NEW")), TriState.FALSE, NOW.minusSeconds(5), 10.0, 0, 1);
    }

    /** 32A: a persisted TRUE evaluation older than the freshness window is not current fault evidence. */
    @Test
    void staleTrueEvaluationWithoutAlertIsNotCurrentFault() {
        assertGuardedMember(List.of(), TriState.TRUE, NOW.minusSeconds(900), 98.0, 0, 1);
    }

    @Test
    void futureTrueOrFalseDoesNotVerifyRestorationWithoutOpenAlerts() {
        assertGuardedMember(List.of(), TriState.TRUE, NOW.plusSeconds(1), 98.0, 0, 1);
        assertGuardedMember(List.of(), TriState.FALSE, NOW.plusSeconds(1), 10.0, 0, 1);
    }

    /** Positive control: open DOWN alert, fresh TRUE evaluation, healthy collector, fresh GOOD telemetry. */
    @Test
    void openDownAlertWithFreshTrueEvaluationIsCurrentFault() {
        assertGuardedMember(List.of(alert(M1, "DOWN", "NEW")), TriState.TRUE, NOW.minusSeconds(5), 98.0, 1, 0);
    }

    private static final UUID GOVERNING = UUID.fromString("018f0e0a-0000-7000-8000-00000000f501");
    private static final UUID OTHER = UUID.fromString("018f0e0a-0000-7000-8000-00000000f502");

    private record PolicyFixture(UUID policyId, int activeVersion, EvalStateSnapshot state) {}

    @Test
    void unrelatedFreshClearDoesNotSuppressCurrentGoverningBreach() {
        assertPolicyBoundFault(List.of(policyRow(GOVERNING, 1, TriState.TRUE),
                policyRow(OTHER, 1, TriState.FALSE)), 1, 0);
    }

    @Test
    void unrelatedFreshBreachDoesNotProveHistoricalAlert() {
        assertPolicyBoundFault(List.of(policyRow(OTHER, 1, TriState.TRUE)), 0, 1);
    }

    @Test
    void currentBreachOfDifferentPolicyVersionDoesNotProveHistoricalAlert() {
        assertPolicyBoundFault(List.of(policyRow(GOVERNING, 2, TriState.TRUE)), 0, 1);
    }

    private static PolicyFixture policyRow(UUID policyId, int version, TriState outcome) {
        return new PolicyFixture(policyId, version, new EvalStateSnapshot(
                outcome == TriState.TRUE ? 2 : 0, outcome == TriState.FALSE ? 1 : 0, null, null,
                outcome, NOW.minusSeconds(30), null, 98.0, 0, null, false));
    }

    private void assertPolicyBoundFault(List<PolicyFixture> rows, int impacted, int unevaluated) {
        var policyEvidence = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        var guarded = new ServiceImpactService(topologyRepo, alertRepo, collectorPort, telemetryPort,
                policyEvidence, 300L, Clock.fixed(NOW, ZoneOffset.UTC));
        var svc = new ServiceDefinition(SVC_ID, TENANT, "Policy evidence", "CRITICAL", 1, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(),
                eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW)));
        Instant old = NOW.minusSeconds(900);
        var historical = new AlertCurrent(UUID.randomUUID(), TENANT, "policy:" + GOVERNING + "|entity:" + M1,
                M1, GOVERNING, 1, "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null,
                List.of(), 1, old, old, "ev:historical", null, 1L, old, old);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(),
                any(Integer.class), anyLong())).thenReturn(List.of(historical));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(M1,
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(
                new TelemetryEvidenceBatch(true, Map.of(M1, new EntityTelemetrySnapshot(
                        M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp", Map.of("cpu", 10.0), Map.of("cpu", 1)))));
        when(policyEvidence.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, rows.stream().map(row ->
                        new ActivePolicyEvalEvidence(row.policyId(), row.activeVersion(), row.state())).toList()));
        var result = guarded.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(impacted, result.get("impactedMembers"), "only the governing policy and version prove this fault");
        assertEquals(unevaluated, result.get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, result.get("restorationVerified"));
        assertEquals("ACKNOWLEDGED", historical.lifecycleState());
    }

    private void assertGuardedMember(List<AlertCurrent> alerts, TriState evalResult, Instant evalObservedAt,
                                     double cpu, int expectedImpacted, int expectedUnevaluated) {
        AlertPolicyRepository policyRepo = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        ServiceImpactService guarded = new ServiceImpactService(
                topologyRepo, alertRepo, collectorPort, telemetryPort, policyRepo,
                300L, Clock.fixed(NOW, ZoneOffset.UTC));
        ServiceDefinition svc = new ServiceDefinition(SVC_ID, TENANT, "F3 guarded", "CRITICAL", 1, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(),
                eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(TENANT, SVC_ID,
                ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW)));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(),
                any(Integer.class), anyLong())).thenReturn(alerts);
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(M1,
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1,
                        new EntityTelemetrySnapshot(M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp",
                                Map.of("cpu", cpu), Map.of("cpu", 1), Map.of()))));
        EvalStateSnapshot eval = new EvalStateSnapshot(
                2, 0, NOW.minusSeconds(60), null, evalResult, evalObservedAt, null, cpu, 0, null, false);
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, List.of(new ActivePolicyEvalEvidence(GOVERNING, 1, eval))));
        Map<String, Object> row = guarded.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(expectedImpacted, row.get("impactedMembers"));
        assertEquals(expectedUnevaluated, row.get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, row.get("restorationVerified"));
    }

    @Test
    void requiresMonitoredValuesAndClearActivePolicyEvalBeforeVerifiedHealthyOrRestored() {
        AlertPolicyRepository policyRepo = org.mockito.Mockito.mock(AlertPolicyRepository.class);
        ServiceImpactService guardedService = new ServiceImpactService(
                topologyRepo, alertRepo, collectorPort, telemetryPort, policyRepo,
                300L, Clock.fixed(NOW, ZoneOffset.UTC));
        ServiceDefinition svc = new ServiceDefinition(SVC_ID, TENANT, "Edge Core", "CRITICAL", 1, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(
                TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(
                        new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW)));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                M1, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)));

        // Case 1: worstQuality=1 with empty numeric/counter maps -> NOT verified healthy
        EntityTelemetrySnapshot emptyMetricsSnap = new EntityTelemetrySnapshot(
                M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp", Map.of(), Map.of(), Map.of());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, emptyMetricsSnap)));
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any())).thenReturn(Map.of());
        Map<String, Object> emptyRes = guardedService.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, emptyRes.get("healthyMembers"));
        assertEquals(1, emptyRes.get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, emptyRes.get("restorationVerified"));

        // Case 2: worstQuality=1 and monitored value present (cpu=98), but active policy eval is TRUE -> impacted, NOT healthy
        EntityTelemetrySnapshot highCpuSnap = new EntityTelemetrySnapshot(
                M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp", Map.of("cpu", 98.0), Map.of("cpu", 1), Map.of());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, highCpuSnap)));
        EvalStateSnapshot breached = new EvalStateSnapshot(
                2, 0, NOW.minusSeconds(60), null, TriState.TRUE, NOW.minusSeconds(5), null, 98.0, 0, null, false);
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, List.of(new ActivePolicyEvalEvidence(GOVERNING, 1, breached))));
        Map<String, Object> breachedRes = guardedService.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, breachedRes.get("healthyMembers"));
        assertEquals(1, breachedRes.get("impactedMembers"));
        assertEquals(Boolean.FALSE, breachedRes.get("restorationVerified"));

        // Case 3: active policy eval UNKNOWN or stale behind telemetry -> NOT verified healthy
        EvalStateSnapshot unknownEval = new EvalStateSnapshot(
                0, 0, null, NOW.minusSeconds(5), TriState.UNKNOWN, NOW.minusSeconds(30), null, null, 0, null, false);
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, List.of(new ActivePolicyEvalEvidence(GOVERNING, 1, unknownEval))));
        Map<String, Object> unknownRes = guardedService.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, unknownRes.get("healthyMembers"));
        assertEquals(1, unknownRes.get("unevaluatedMembers"));
        assertEquals(Boolean.FALSE, unknownRes.get("restorationVerified"));

        // Case 3b (OI-CUM-01): one valid FALSE policy PLUS a second active policy missing eval row (UNKNOWN, null obs) -> NOT UP / restorationVerified=false
        EvalStateSnapshot validClear = new EvalStateSnapshot(
                0, 2, null, null, TriState.FALSE, NOW.minusSeconds(5), null, 18.0, 0, null, false);
        EvalStateSnapshot missingSecondPolicy = new EvalStateSnapshot(
                0, 0, null, null, TriState.UNKNOWN, null, null, null, 0, null, false);
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, List.of(
                        new ActivePolicyEvalEvidence(GOVERNING, 1, validClear),
                        new ActivePolicyEvalEvidence(OTHER, 1, missingSecondPolicy))));
        Map<String, Object> partialCoverageRes = guardedService.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, partialCoverageRes.get("healthyMembers"));
        assertEquals(1, partialCoverageRes.get("unevaluatedMembers"));
        assertEquals("MONITORING_DEGRADED", partialCoverageRes.get("semanticState"));
        assertEquals(Boolean.FALSE, partialCoverageRes.get("restorationVerified"));

        // Case 4: healthy collector + fresh good cpu=18 + up-to-date clear FALSE eval -> restorationVerified=true
        EvalStateSnapshot clearEval = new EvalStateSnapshot(
                0, 2, null, null, TriState.FALSE, NOW.minusSeconds(5), null, 18.0, 0, null, false);
        EntityTelemetrySnapshot healthyCpuSnap = new EntityTelemetrySnapshot(
                M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp", Map.of("cpu", 18.0), Map.of("cpu", 1), Map.of());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1, healthyCpuSnap)));
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, List.of(new ActivePolicyEvalEvidence(GOVERNING, 1, clearEval))));
        Map<String, Object> verifiedRes = guardedService.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(1, verifiedRes.get("healthyMembers"));
        assertEquals("HEALTHY", verifiedRes.get("redundancyStatus"));
        assertEquals(Boolean.TRUE, verifiedRes.get("restorationVerified"));
    }

    @Test
    void r4_truncatedMembersPreventFalseProvenInsufficiencyAndUseBoundedDbQueries() {
        ServiceDefinition largeSvc = new ServiceDefinition(SVC_ID, TENANT, "Zeta Core", "CRITICAL", 2, 1L, NOW, NOW);
        List<ServiceMember> overMembers = new ArrayList<>();
        overMembers.add(new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW));
        for (int i = 1; i <= ServiceImpactService.MAX_MEMBERS_PER_SERVICE; i++) {
            overMembers.add(new ServiceMember(SVC_ID, TENANT, UUID.randomUUID(), "PRIMARY", 1, NOW));
        }
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT), any(), eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(largeSvc));
        when(topologyRepo.listServiceMembersBounded(
                TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(overMembers);
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of());
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), any(Integer.class), anyLong()))
                .thenReturn(List.of(alert(M1, "DOWN", "NEW")));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of()));

        ServiceImpactService.ServiceImpactAssessmentResult bounded =
                service.assessImpactedServicesBounded(TENANT, Set.of(M1), null);
        verify(topologyRepo, never()).listServices(any());
        verify(topologyRepo, never()).listServiceMembers(any(), any());
        assertTrue(bounded.membersTruncated());
        Map<String, Object> row = bounded.impactedServices().get(0);
        // Even if evaluated subset alone were faulted/unevaluated, excluded >200 members forbid proven insufficiency
        assertEquals(Boolean.TRUE, row.get("membersTruncated"));
        assertEquals(Boolean.FALSE, row.get("serviceInsufficiencyProven"));
        assertEquals(Boolean.FALSE, row.get("restorationVerified"));
        assertEquals("MONITORING_DEGRADED", row.get("semanticState"));
    }


    @Test
    void historicalDownWithStaleEvidenceIsNotCurrentImpairment() {
        assertHistoricalFaultUnqualified("DOWN", "HEALTHY", NOW.minusSeconds(900));
    }

    @Test
    void historicalDegradedWithUnknownCollectorIsNotCurrentImpairment() {
        assertHistoricalFaultUnqualified("DEGRADED", "UNKNOWN", NOW.minusSeconds(10));
    }

    @Test
    void historicalDownWithFutureEvidenceIsNotCurrentImpairment() {
        assertHistoricalFaultUnqualified("DOWN", "HEALTHY", NOW.plusSeconds(60));
    }

    private void assertHistoricalFaultUnqualified(String semantic, String collector, Instant observed) {
        ServiceDefinition svc = new ServiceDefinition(SVC_ID, TENANT, "F3 fixture", "CRITICAL", 1, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(),
                eq(ServiceImpactService.MAX_IMPACTED_SERVICES + 1))).thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(TENANT, SVC_ID,
                ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW)));
        AlertCurrent historical = alert(M1, semantic, "ACKNOWLEDGED");
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(),
                any(Integer.class), anyLong())).thenReturn(List.of(historical));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(M1,
                new CollectorHealthAssessment(collector, "FIXTURE", "s1", NOW)));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(M1,
                        new EntityTelemetrySnapshot(M1, 1, observed, 1, "s1", "snmp",
                                Map.of("cpu", 10.0), Map.of("cpu", 1)))));
        Map<String, Object> row = service.assessImpactedServices(TENANT, Set.of(M1)).get(0);
        assertEquals(0, row.get("impactedMembers"), "historical alert alone is not current fault evidence");
        assertEquals(1, row.get("unevaluatedMembers"));
        assertEquals(0, row.get("healthyMembers"));
        assertEquals(Boolean.FALSE, row.get("serviceInsufficiencyProven"));
        assertEquals(Boolean.FALSE, row.get("restorationVerified"));
        assertEquals("ACKNOWLEDGED", historical.lifecycleState());
    }

    private static AlertCurrent alert(UUID entityId, String semantic, String lifecycle) {
        return new AlertCurrent(
                UUID.randomUUID(), TENANT, "policy|entity:" + entityId, entityId, GOVERNING, 1,
                semantic, "CRITICAL", "HIGH", lifecycle, null, null, null, List.of(),
                1, NOW.minusSeconds(60), NOW, "ev:1", null, 1L, NOW.minusSeconds(60), NOW);
    }
}
