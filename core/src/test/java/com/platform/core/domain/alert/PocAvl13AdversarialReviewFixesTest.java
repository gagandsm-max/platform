package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MembershipRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Failing-first regression tests for Codex PR #447 (356170c4) and PR #453 (8170df16) review findings.
 */
class PocAvl13AdversarialReviewFixesTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID PEER_STALE = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");
    private static final UUID PEER_FAIL = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e3");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant T0 = Instant.parse("2026-12-14T08:00:00Z");
    private static final SeverityMappingV1 CRITICAL_CLEAR =
            new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");

    private static CollectorHealthAssessment healthy(Instant ts) {
        return new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net-01", ts);
    }

    private static CollectorHealthAssessment offline(Instant ts) {
        return new CollectorHealthAssessment("OFFLINE", "SENSOR_DOWN", "sensor-net-01", ts);
    }

    private static CollectorHealthAssessment unknownCollector(Instant ts) {
        return new CollectorHealthAssessment("UNKNOWN", "NO_RECENT_HEARTBEAT", "sensor-net-01", ts);
    }

    @Test
    void metricNamesCannotTurnOneUnknownSourceIntoTwoQualifiedSources() {
        ThresholdExprV1 cpu = ThresholdExprV1.staticExpr("cpu", "cpu.utilization", ComparisonV1.simple("EQ", 0.0, "%"), null);
        ThresholdExprV1 mem = ThresholdExprV1.staticExpr("mem", "memory.utilization", ComparisonV1.simple("EQ", 0.0, "%"), null);
        ThresholdExprV1 and = ThresholdExprV1.composite("and", "AND", List.of(cpu, mem));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", and, 3, "RESET");

        EvalStateSnapshot state = EvalStateSnapshot.initial();
        EvaluationDecision d = null;
        for (int c = 1; c <= 3; c++) {
            Instant ts = T0.plusSeconds(30L * c);
            d = ThresholdEvaluator.evaluatePolicy(consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts, Map.of(
                            "cpu.utilization", new MetricSample("cpu.utilization", 0.0, null, 1, ts, "%"),
                            "memory.utilization", new MetricSample("memory.utilization", 0.0, null, 1, ts, "%")
                    ), healthy(ts), null, state));
            state = d.nextState();
        }
        assertNotNull(d);
        assertNotEquals("DOWN", d.semanticState(),
                "Arbitrary metric names without source provenance must not declare DOWN");
    }

    @Test
    void newerFailedSiblingCannotCountReplayedHealthyObservationAsSecondRecovery() {
        ThresholdExprV1 snmp = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmp = ThresholdExprV1.staticExpr("icmp", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 and = ThresholdExprV1.composite("and", "AND", List.of(snmp, icmp));

        AlertCurrent priorDown = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, POLICY, 1,
                "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, T0, T0, "ev:1", null, 1L, T0, T0);
        EvalStateSnapshot state = new EvalStateSnapshot(
                3, 0, T0.minusSeconds(60), null, TriState.TRUE, T0, null, null, 0, null, false);

        Instant t30 = T0.plusSeconds(30);
        EvaluationDecision rec1 = ThresholdEvaluator.evaluatePolicy(and, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t30, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t30, "state", "sensor-1", "sensor-1", "d1", TENANT, ENTITY, "ACTIVE"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, t30, "state", "sensor-2", "sensor-2", "d2", TENANT, ENTITY, "ACTIVE")
                ), healthy(t30), priorDown, state));
        assertFalse(rec1.recoveryQualified(), "1 good cycle must not qualify recovery (P-05=2)");

        Instant t60 = T0.plusSeconds(60);
        EvaluationDecision rec2 = ThresholdEvaluator.evaluatePolicy(and, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t60, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t30, "state", "sensor-1", "sensor-1", "d1", TENANT, ENTITY, "ACTIVE"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, t60, "state", "sensor-2", "sensor-2", "d2", TENANT, ENTITY, "ACTIVE")
                ), healthy(t60), priorDown, rec1.nextState()));
        assertFalse(rec2.recoveryQualified(),
                "Replayed healthy sibling paired with newer failed sibling must not qualify P-05 recovery");
        assertNotEquals("UP", rec2.semanticState());
    }

    @Test
    void unknownCollectorCyclesCannotAccumulateQualifiedFailureStreak() {
        ThresholdExprV1 snmp = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmp = ThresholdExprV1.staticExpr("icmp", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 and = ThresholdExprV1.composite("and", "AND", List.of(snmp, icmp));

        EvalStateSnapshot state = EvalStateSnapshot.initial();
        for (int c = 1; c <= 2; c++) {
            Instant ts = T0.plusSeconds(30L * c);
            EvaluationDecision unk = ThresholdEvaluator.evaluatePolicy(and, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts, Map.of(
                            "snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, ts, "state", "sensor-1", "sensor-1", "d1", TENANT, ENTITY, "ACTIVE"),
                            "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, ts, "state", "sensor-2", "sensor-2", "d2", TENANT, ENTITY, "ACTIVE")
                    ), unknownCollector(ts), null, state));
            assertNotEquals("DOWN", unk.semanticState());
            state = unk.nextState();
        }

        Instant t90 = T0.plusSeconds(90);
        EvaluationDecision c3 = ThresholdEvaluator.evaluatePolicy(and, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t90, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, t90, "state", "sensor-1", "sensor-1", "d1", TENANT, ENTITY, "ACTIVE"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, t90, "state", "sensor-2", "sensor-2", "d2", TENANT, ENTITY, "ACTIVE")
                ), healthy(t90), null, state));
        assertNotEquals("DOWN", c3.semanticState(),
                "One healthy-collector cycle after two UNKNOWN cycles must not declare DOWN");
    }

    @Test
    void r453_01_sharedVantageAndFailureDomainAreNotIndependentCorroboration() {
        ThresholdExprV1 snmp = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmp = ThresholdExprV1.staticExpr("icmp", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 and = ThresholdExprV1.composite("and", "AND", List.of(snmp, icmp));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", and, 3, "RESET");

        EvalStateSnapshot state = EvalStateSnapshot.initial();
        EvaluationDecision d = null;
        for (int c = 1; c <= 3; c++) {
            Instant ts = T0.plusSeconds(30L * c);
            d = ThresholdEvaluator.evaluatePolicy(consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts, Map.of(
                            "snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, ts, "state", "SNMP@sensor-net-01", "sensor-net-01", "same-path", TENANT, ENTITY, "ACTIVE"),
                            "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, ts, "state", "ICMP@sensor-net-01", "sensor-net-01", "same-path", TENANT, ENTITY, "ACTIVE")
                    ), healthy(ts), null, state));
            state = d.nextState();
        }
        assertNotNull(d);
        assertNotEquals("DOWN", d.semanticState(),
                "Two protocols sharing same Sensor vantage/failureDomain must not declare DOWN");
    }

    @Test
    void r453_02_interruptedGoodCyclesDoNotQualifyP05Recovery() {
        ThresholdExprV1 snmp = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        AlertCurrent priorDown = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, POLICY, 1,
                "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, T0, T0, "ev:1", null, 1L, T0, T0);
        EvalStateSnapshot baseState = new EvalStateSnapshot(
                3, 0, T0.minusSeconds(60), null, TriState.TRUE, T0, null, null, 0, null, false);

        // Variant A: good / collector OFFLINE / good
        Instant t30 = T0.plusSeconds(30);
        EvaluationDecision g1 = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t30, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t30, "state", "s1", "s1", "d1", TENANT, ENTITY, "ACTIVE")
                ), healthy(t30), priorDown, baseState));
        assertFalse(g1.recoveryQualified());

        Instant t60 = T0.plusSeconds(60);
        EvaluationDecision midOffline = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t60, Map.of(), offline(t60), priorDown, g1.nextState()));
        assertFalse(midOffline.recoveryQualified());

        Instant t90 = T0.plusSeconds(90);
        EvaluationDecision g2AfterOffline = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t90, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t90, "state", "s1", "s1", "d1", TENANT, ENTITY, "ACTIVE")
                ), healthy(t90), priorDown, midOffline.nextState()));
        assertFalse(g2AfterOffline.recoveryQualified(), "good / collector OFFLINE / good must NOT qualify P-05 recovery");

        // Variant B: good / quality-2 UNKNOWN / good
        Instant u60 = T0.plusSeconds(60);
        EvaluationDecision midQ2 = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, u60, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 2, u60, "state", "s1", "s1", "d1", TENANT, ENTITY, "ACTIVE")
                ), healthy(u60), priorDown, g1.nextState()));
        assertFalse(midQ2.recoveryQualified());

        EvaluationDecision g2AfterQ2 = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t90, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t90, "state", "s1", "s1", "d1", TENANT, ENTITY, "ACTIVE")
                ), healthy(t90), priorDown, midQ2.nextState()));
        assertFalse(g2AfterQ2.recoveryQualified(), "good / quality-2 UNKNOWN / good must NOT qualify P-05 recovery");
    }

    @Test
    void r453_03_reclassifiedOpenAlertStillNeedsTwoGoodCycles() {
        ThresholdExprV1 snmp = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        // Same open alert whose semanticState was reclassified from DOWN to MONITORING_DEGRADED
        AlertCurrent reclassifiedOpen = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, POLICY, 1,
                "MONITORING_DEGRADED", "CRITICAL", "LOW", "NEW", null, null, null, List.of(),
                4, T0, T0.plusSeconds(30), "ev:1", null, 1L, T0, T0.plusSeconds(30));
        EvalStateSnapshot state = new EvalStateSnapshot(
                0, 0, null, T0.plusSeconds(30), TriState.UNKNOWN, T0.plusSeconds(30), null, null, 0, null, false);

        Instant g1 = T0.plusSeconds(60);
        EvaluationDecision rec1 = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, g1, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, g1, "state", "s1", "s1", "d1", TENANT, ENTITY, "ACTIVE")
                ), healthy(g1), reclassifiedOpen, state));
        assertFalse(rec1.recoveryQualified(),
                "1st good cycle after open alert reclassification to MONITORING_DEGRADED must NOT resolve immediately");

        Instant g2 = T0.plusSeconds(90);
        EvaluationDecision rec2 = ThresholdEvaluator.evaluatePolicy(snmp, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, g2, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, g2, "state", "s1", "s1", "d1", TENANT, ENTITY, "ACTIVE")
                ), healthy(g2), reclassifiedOpen, rec1.nextState()));
        assertEquals("UP", rec2.semanticState());
        assertEquals(true, rec2.recoveryQualified());
    }

    @Test
    void r453_04_stalePeerCannotBecomeHighConfidenceAndAbsentRefIsNotHealthy() {
        TenantService tenants = mock(TenantService.class);
        EntityService entities = mock(EntityService.class);
        AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = mock(CollectorHealthPort.class);
        MembershipRepository memberships = mock(MembershipRepository.class);

        doNothing().when(tenants).requireExists(TENANT);
        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN", expr, null, CRITICAL_CLEAR,
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 120),
                "contract-avail-v1", Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "avail", "desc", Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                new byte[]{1, 2}, "ACTIVE", null, null, T0, "sys", T0);
        Entity e1 = new Entity(ENTITY, TENANT, "network_device", "d04", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        Entity eStale = new Entity(PEER_STALE, TENANT, "network_device", "d01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        Entity eFail = new Entity(PEER_FAIL, TENANT, "network_device", "d02", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<UUID> ids = inv.getArgument(1, List.class);
            Map<UUID, CollectorHealthAssessment> out = new java.util.HashMap<>();
            for (UUID id : ids) out.put(id, healthy(T0));
            return out;
        });
        when(policies.loadEvalState(eq(TENANT), eq(POLICY), any())).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);

        // Case A: 30-min stale GOOD peer + fresh failed peer -> must NOT produce HIGH referenceConfidence
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1, eStale, eFail), 1, 500, 3, false));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                ENTITY, new EntityTelemetrySnapshot(ENTITY, 1, T0, 1, "sensor-net-01", "SNMP", Map.of("snmp.reachability", 0.0), Map.of("snmp.reachability", 1), Map.of()),
                PEER_STALE, new EntityTelemetrySnapshot(PEER_STALE, 1, T0.minusSeconds(1800), 1, "sensor-net-01", "SNMP", Map.of("snmp.reachability", 1.0), Map.of("snmp.reachability", 1), Map.of()),
                PEER_FAIL, new EntityTelemetrySnapshot(PEER_FAIL, 1, T0, 1, "sensor-net-01", "SNMP", Map.of("snmp.reachability", 0.0), Map.of("snmp.reachability", 1), Map.of())
        )));

        svc.evaluatePolicy(TENANT, POLICY, T0, null, null, null, "tester");
        ArgumentCaptor<EvidenceRefRecord> refCap = ArgumentCaptor.forClass(EvidenceRefRecord.class);
        verify(evidenceRepo, org.mockito.Mockito.atLeastOnce()).insert(refCap.capture());
        EvidenceRefRecord targetRef = refCap.getAllValues().stream()
                .filter(r -> ENTITY.equals(r.entityId())).findFirst().orElseThrow();
        assertNotEquals("HIGH", targetRef.summary().get("referenceConfidence"),
                "30-min stale peer success must NOT establish HIGH referenceConfidence");
    }

    @Test
    void r453_04b_crossSensorPeerPositiveCannotQualifySameSensorReferencePath() {
        TenantService tenants = mock(TenantService.class);
        EntityService entities = mock(EntityService.class);
        AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = mock(CollectorHealthPort.class);
        MembershipRepository memberships = mock(MembershipRepository.class);

        doNothing().when(tenants).requireExists(TENANT);
        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN", expr, null, CRITICAL_CLEAR,
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 120),
                "contract-avail-v1", Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "avail", "desc", Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                new byte[]{1, 2}, "ACTIVE", null, null, T0, "sys", T0);
        Entity e1 = new Entity(ENTITY, TENANT, "network_device", "d04", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        Entity ePeer = new Entity(PEER_FAIL, TENANT, "network_device", "d01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY, healthy(T0),
                PEER_FAIL, healthy(T0)));
        when(policies.loadEvalState(eq(TENANT), eq(POLICY), any())).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1, ePeer), 1, 500, 2, false));

        // Target uses sensor-net-01. Peer has fresh GOOD snmp=0 from sensor-net-01 AND fresh GOOD icmp=1 from sensor-net-02.
        // Another Sensor's positive must NOT establish healthy reference for sensor-net-01.
        Map<UUID, Map<String, MetricSample>> crossSensorSupplied = Map.of(
                ENTITY, Map.of("snmp.reachability",
                        new MetricSample("snmp.reachability", 0.0, null, 1, T0, "state", "SNMP@sensor-net-01", "sensor-net-01", "d1", TENANT, ENTITY, "ACTIVE")),
                PEER_FAIL, Map.of(
                        "snmp.reachability",
                        new MetricSample("snmp.reachability", 0.0, null, 1, T0, "state", "SNMP@sensor-net-01", "sensor-net-01", "d1", TENANT, PEER_FAIL, "ACTIVE"),
                        "icmp.reachability",
                        new MetricSample("icmp.reachability", 1.0, null, 1, T0, "state", "ICMP@sensor-net-02", "sensor-net-02", "d2", TENANT, PEER_FAIL, "ACTIVE"))
        );

        svc.evaluatePolicy(TENANT, POLICY, T0, crossSensorSupplied, null, null, "tester");
        ArgumentCaptor<EvidenceRefRecord> refCap = ArgumentCaptor.forClass(EvidenceRefRecord.class);
        verify(evidenceRepo, org.mockito.Mockito.atLeastOnce()).insert(refCap.capture());
        EvidenceRefRecord targetRef = refCap.getAllValues().stream()
                .filter(r -> ENTITY.equals(r.entityId())).findFirst().orElseThrow();
        assertNotEquals("HIGH", targetRef.summary().get("referenceConfidence"),
                "Cross-Sensor peer positive (sensor-net-02) must NOT establish HIGH referenceConfidence for sensor-net-01");
        assertEquals("LOW", targetRef.summary().get("referenceConfidence"),
                "Same-Sensor peer failed and other Sensor's positive must not establish healthy reference");
        assertEquals("MONITORING_DEGRADED", targetRef.summary().get("semanticState"));
    }

    @Test
    void r453_04b_sameSensorPeerPositiveQualifiesHighReferencePath() {
        TenantService tenants = mock(TenantService.class);
        EntityService entities = mock(EntityService.class);
        AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = mock(CollectorHealthPort.class);
        MembershipRepository memberships = mock(MembershipRepository.class);

        doNothing().when(tenants).requireExists(TENANT);
        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN", expr, null, CRITICAL_CLEAR,
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 120),
                "contract-avail-v1", Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "avail", "desc", Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                new byte[]{1, 2}, "ACTIVE", null, null, T0, "sys", T0);
        Entity e1 = new Entity(ENTITY, TENANT, "network_device", "d04", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        Entity ePeer = new Entity(PEER_FAIL, TENANT, "network_device", "d01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY, healthy(T0),
                PEER_FAIL, healthy(T0)));
        when(policies.loadEvalState(eq(TENANT), eq(POLICY), any())).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1, ePeer), 1, 500, 2, false));

        Map<UUID, Map<String, MetricSample>> sameSensorSupplied = Map.of(
                ENTITY, Map.of("snmp.reachability",
                        new MetricSample("snmp.reachability", 0.0, null, 1, T0, "state", "SNMP@sensor-net-01", "sensor-net-01", "d1", TENANT, ENTITY, "ACTIVE")),
                PEER_FAIL, Map.of(
                        "snmp.reachability",
                        new MetricSample("snmp.reachability", 0.0, null, 1, T0, "state", "SNMP@sensor-net-01", "sensor-net-01", "d1", TENANT, PEER_FAIL, "ACTIVE"),
                        "icmp.reachability",
                        new MetricSample("icmp.reachability", 1.0, null, 1, T0, "state", "ICMP@sensor-net-01", "sensor-net-01", "d1", TENANT, PEER_FAIL, "ACTIVE"))
        );

        svc.evaluatePolicy(TENANT, POLICY, T0, sameSensorSupplied, null, null, "tester");
        ArgumentCaptor<EvidenceRefRecord> refCap = ArgumentCaptor.forClass(EvidenceRefRecord.class);
        verify(evidenceRepo, org.mockito.Mockito.atLeastOnce()).insert(refCap.capture());
        EvidenceRefRecord targetRef = refCap.getAllValues().stream()
                .filter(r -> ENTITY.equals(r.entityId())).findFirst().orElseThrow();
        assertEquals("HIGH", targetRef.summary().get("referenceConfidence"));
    }

    @Test
    void r453_04c_aggregateSnapshotWithoutPerMetricProvenanceMustFailClosedAcrossMixedMetrics() {
        TenantService tenants = mock(TenantService.class);
        EntityService entities = mock(EntityService.class);
        AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = mock(CollectorHealthPort.class);
        MembershipRepository memberships = mock(MembershipRepository.class);

        doNothing().when(tenants).requireExists(TENANT);
        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN", expr, null, CRITICAL_CLEAR,
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 120),
                "contract-avail-v1", Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "avail", "desc", Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                new byte[]{1, 2}, "ACTIVE", null, null, T0, "sys", T0);
        Entity e1 = new Entity(ENTITY, TENANT, "network_device", "d04", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        Entity eMixed = new Entity(PEER_STALE, TENANT, "network_device", "d01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY, healthy(T0),
                PEER_STALE, healthy(T0)));
        when(policies.loadEvalState(eq(TENANT), eq(POLICY), any())).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1, eMixed), 1, 500, 2, false));

        // Legacy multi-metric aggregate snapshot without per-metric timestamp/sensor provenance:
        // fresh cpu.utilization could otherwise mask an older/cross-sensor reachability metric.
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                ENTITY, new EntityTelemetrySnapshot(ENTITY, 1, T0, 1, "sensor-net-01", "SNMP", Map.of("snmp.reachability", 0.0), Map.of("snmp.reachability", 1), Map.of()),
                PEER_STALE, new EntityTelemetrySnapshot(PEER_STALE, 2, T0, 1, "sensor-net-01", "SNMP",
                        Map.of("cpu.utilization", 12.0, "snmp.reachability", 1.0),
                        Map.of("cpu.utilization", 1, "snmp.reachability", 1),
                        Map.of())
        )));

        svc.evaluatePolicy(TENANT, POLICY, T0, null, null, null, "tester");
        ArgumentCaptor<EvidenceRefRecord> refCap = ArgumentCaptor.forClass(EvidenceRefRecord.class);
        verify(evidenceRepo, org.mockito.Mockito.atLeastOnce()).insert(refCap.capture());
        EvidenceRefRecord targetRef = refCap.getAllValues().stream()
                .filter(r -> ENTITY.equals(r.entityId())).findFirst().orElseThrow();
        assertNotEquals("HIGH", targetRef.summary().get("referenceConfidence"),
                "Aggregate multi-metric snapshot without per-metric timestamp/sensor provenance must fail closed");
    }

    @Test
    void r453_04c_perMetricSnapshotProvenancePreventsFreshUnrelatedMetricMaskingStaleOrCrossSensorReachability() {
        TenantService tenants = mock(TenantService.class);
        EntityService entities = mock(EntityService.class);
        AlertPolicyRepository policies = mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = mock(CollectorHealthPort.class);
        MembershipRepository memberships = mock(MembershipRepository.class);

        doNothing().when(tenants).requireExists(TENANT);
        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        ThresholdExprV1 expr = ThresholdExprV1.staticExpr("snmp", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN", expr, null, CRITICAL_CLEAR,
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 120),
                "contract-avail-v1", Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "avail", "desc", Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                new byte[]{1, 2}, "ACTIVE", null, null, T0, "sys", T0);
        Entity e1 = new Entity(ENTITY, TENANT, "network_device", "d04", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        Entity eMixed = new Entity(PEER_STALE, TENANT, "network_device", "d01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(
                ENTITY, healthy(T0),
                PEER_STALE, healthy(T0)));
        when(policies.loadEvalState(eq(TENANT), eq(POLICY), any())).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1, eMixed), 1, 500, 2, false));

        // Peer snapshot has fresh cpu.utilization on sensor-net-01 (aggregate latestTimestamp=T0),
        // stale snmp.reachability=1.0 on sensor-net-01 (T0-30m), and fresh icmp.reachability=1.0 on sensor-net-02.
        // Neither may qualify HIGH referenceConfidence for sensor-net-01.
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                ENTITY, new EntityTelemetrySnapshot(ENTITY, 1, T0, 1, "sensor-net-01", "SNMP",
                        Map.of("snmp.reachability", 0.0), Map.of("snmp.reachability", 1), Map.of(),
                        Map.of("snmp.reachability", T0), Map.of("snmp.reachability", "sensor-net-01")),
                PEER_STALE, new EntityTelemetrySnapshot(PEER_STALE, 3, T0, 1, "sensor-net-01", "SNMP",
                        Map.of("cpu.utilization", 15.0, "snmp.reachability", 1.0, "icmp.reachability", 1.0),
                        Map.of("cpu.utilization", 1, "snmp.reachability", 1, "icmp.reachability", 1),
                        Map.of(),
                        Map.of("cpu.utilization", T0, "snmp.reachability", T0.minusSeconds(1800), "icmp.reachability", T0),
                        Map.of("cpu.utilization", "sensor-net-01", "snmp.reachability", "sensor-net-01", "icmp.reachability", "sensor-net-02"))
        )));

        svc.evaluatePolicy(TENANT, POLICY, T0, null, null, null, "tester");
        ArgumentCaptor<EvidenceRefRecord> refCap = ArgumentCaptor.forClass(EvidenceRefRecord.class);
        verify(evidenceRepo, org.mockito.Mockito.atLeastOnce()).insert(refCap.capture());
        EvidenceRefRecord targetRef = refCap.getAllValues().stream()
                .filter(r -> ENTITY.equals(r.entityId())).findFirst().orElseThrow();
        assertNotEquals("HIGH", targetRef.summary().get("referenceConfidence"),
                "Per-metric snapshot timestamps and sensors must prevent fresh CPU/other-Sensor metrics from qualifying HIGH reference");
    }
}
