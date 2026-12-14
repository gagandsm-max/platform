package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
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
 * Failing-first regression tests for Codex PR #447 independent review findings (356170c4):
 * 1) Untyped metric names without positive source provenance cannot corroborate DOWN.
 * 2) Newer failed sibling cannot count a replayed healthy sibling as second P-05 recovery cycle.
 * 3) Unqualified (UNKNOWN) collector cycles cannot accumulate the DEVICE_DOWN failure streak.
 * 4) AlertGenerationService must not invent referenceConfidence=HIGH when no reference peer proves it.
 */
class PocAvl13AdversarialReviewFixesTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant T0 = Instant.parse("2026-12-14T08:00:00Z");
    private static final SeverityMappingV1 CRITICAL_CLEAR =
            new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");

    private static CollectorHealthAssessment healthy(Instant ts) {
        return new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net-01", ts);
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

        // t30: SNMP=1 (healthy, new at t30) + ICMP=0 (failed at t30) -> clearCount=1
        Instant t30 = T0.plusSeconds(30);
        EvaluationDecision rec1 = ThresholdEvaluator.evaluatePolicy(and, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t30, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t30, "state", "sensor-1", "sensor-1", "d1", TENANT, ENTITY, "ACTIVE"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, t30, "state", "sensor-2", "sensor-2", "d2", TENANT, ENTITY, "ACTIVE")
                ), healthy(t30), priorDown, state));
        assertFalse(rec1.recoveryQualified(), "1 good cycle must not qualify recovery (P-05=2)");

        // t60: identical SNMP=1 at t30 is REPLAYED while ICMP=0 fails at t60 -> NOT a second good cycle!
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

        // Cycle 3 has HEALTHY collector for only 1 cycle -> streak must NOT jump to 3 from prior UNKNOWN cycles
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
    void productionPathDoesNotInventHighReferenceConfidenceWithoutPeerEvidence() {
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

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(ENTITY, healthy(T0)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);

        svc.evaluatePolicy(TENANT, POLICY, T0, Map.of(
                ENTITY, Map.of("snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, T0, "state"))),
                null, null, "tester");

        ArgumentCaptor<EvidenceRefRecord> refCap = ArgumentCaptor.forClass(EvidenceRefRecord.class);
        verify(evidenceRepo).insert(refCap.capture());
        assertNotEquals("HIGH", refCap.getValue().summary().get("referenceConfidence"),
                "Production path without peer reference evidence must not invent HIGH referenceConfidence");
    }
}
