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
import org.mockito.Mockito;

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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

/**
 * Failing-first POC regression tests for AVL-13A..13G against POC-01 section 4.
 * Expected values come strictly from POC-01 §4 and the POC v2.2 workbook.
 */
class PocAvl13DownQualificationRegressionTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant T0 = Instant.parse("2026-12-14T08:00:00Z");
    private static final SeverityMappingV1 CRITICAL_CLEAR =
            new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");

    private static CollectorHealthAssessment healthy(Instant ts) {
        return new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net-01", ts);
    }

    private static MetricSample sample(String metricId, double value, int quality, Instant observedAt) {
        return new MetricSample(metricId, value, null, quality, observedAt, "state");
    }

    @Test
    void avl13a_labelTextNeverCreatesCorroboration() {
        ThresholdExprV1 singleStatic = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 consecutive3 = ThresholdExprV1.consecutive("consec-3", singleStatic, 3, "RESET");

        EvalStateSnapshot state = EvalStateSnapshot.initial();
        for (int cycle = 1; cycle <= 6; cycle++) {
            Instant ts = T0.plusSeconds(30L * cycle);
            EvaluationContext ctx = new EvaluationContext(
                    TENANT, ENTITY, ts,
                    Map.of("snmp.reachability", sample("snmp.reachability", 0.0, 1, ts)),
                    healthy(ts), null, state);
            EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(
                    consecutive3, CRITICAL_CLEAR, "CORROBORATED_DEVICE_DOWN", ctx);
            state = decision.nextState();
            assertNotEquals("DOWN", decision.semanticState(),
                    "Label CORROBORATED must never assert DOWN on cycle " + cycle);
            if (cycle >= 3) {
                assertTrue(List.of("DEGRADED", "UNKNOWN", "MONITORING_DEGRADED").contains(decision.semanticState()),
                        "Unexpected semantic state: " + decision.semanticState());
                assertFalse(decision.reason() != null && decision.reason().toUpperCase().contains("CORROBORATED"),
                        "Reason must not claim corroboration for single source");
            }
        }

        // Control: healthy samples -> UP
        Instant okTs = T0.plusSeconds(210);
        EvaluationDecision ok = ThresholdEvaluator.evaluatePolicy(
                singleStatic, CRITICAL_CLEAR, "CORROBORATED_DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, okTs,
                        Map.of("snmp.reachability", sample("snmp.reachability", 1.0, 1, okTs)),
                        healthy(okTs), null, EvalStateSnapshot.initial()));
        assertEquals("UP", ok.semanticState());
    }

    @Test
    void avl13b_expressionStructureNeverCreatesCorroboration() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);

        // Root COMPOSITE OR directly (and wrapped in CONSECUTIVE)
        ThresholdExprV1 orComposite = ThresholdExprV1.composite("or-comp", "OR", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consecOr = ThresholdExprV1.consecutive("consec-or", orComposite, 3, "RESET");

        for (ThresholdExprV1 root : List.of(orComposite, consecOr)) {
            // Variant 1: SNMP fails, ICMP succeeds (FALSE) -> never DOWN over 6 cycles
            EvalStateSnapshot s1 = EvalStateSnapshot.initial();
            for (int cycle = 1; cycle <= 6; cycle++) {
                Instant ts = T0.plusSeconds(30L * cycle);
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        root, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, ts,
                                Map.of(
                                        "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts),
                                        "icmp.reachability", sample("icmp.reachability", 1.0, 1, ts)),
                                healthy(ts), null, s1));
                s1 = d.nextState();
                assertNotEquals("DOWN", d.semanticState(),
                        "COMPOSITE OR with one FALSE child must never assert DOWN (cycle " + cycle + ")");
            }

            // Variant 2: SNMP fails, ICMP missing (UNKNOWN) -> never DOWN over 6 cycles
            EvalStateSnapshot s2 = EvalStateSnapshot.initial();
            for (int cycle = 1; cycle <= 6; cycle++) {
                Instant ts = T0.plusSeconds(30L * cycle);
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        root, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, ts,
                                Map.of("snmp.reachability", sample("snmp.reachability", 0.0, 1, ts)),
                                healthy(ts), null, s2));
                s2 = d.nextState();
                assertNotEquals("DOWN", d.semanticState(),
                        "COMPOSITE OR with one UNKNOWN child must never assert DOWN (cycle " + cycle + ")");
            }
        }

        // Variant 3: GROUP wrapping a COMPOSITE of one child
        ThresholdExprV1 singleChildComposite = ThresholdExprV1.composite("single-and", "AND", List.of(snmpFail));
        ThresholdExprV1 groupWrapped = ThresholdExprV1.group(
                "grp-1",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                singleChildComposite, "ALL", 1, 1, null, 60, 10);
        EvaluationDecision d3 = ThresholdEvaluator.evaluatePolicy(
                groupWrapped, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, T0,
                        Map.of("snmp.reachability", sample("snmp.reachability", 0.0, 1, T0)),
                        healthy(T0), null, EvalStateSnapshot.initial()));
        assertNotEquals("DOWN", d3.semanticState(),
                "GROUP wrapping single-child COMPOSITE must never assert DOWN");
    }

    @Test
    void avl13c_duplicateEvidenceIsNotCorroboration() {
        ThresholdExprV1 checkA = ThresholdExprV1.staticExpr(
                "icmp-a", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 checkB = ThresholdExprV1.staticExpr(
                "icmp-b", "icmp.reachability", ComparisonV1.simple("LT", 1.0, "state"), null);
        ThresholdExprV1 dupAnd = ThresholdExprV1.composite("dup-and", "AND", List.of(checkA, checkB));
        ThresholdExprV1 consecDup = ThresholdExprV1.consecutive("consec-dup", dupAnd, 3, "RESET");

        for (ThresholdExprV1 root : List.of(dupAnd, consecDup)) {
            EvalStateSnapshot state = EvalStateSnapshot.initial();
            for (int cycle = 1; cycle <= 6; cycle++) {
                Instant ts = T0.plusSeconds(30L * cycle);
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        root, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, ts,
                                Map.of("icmp.reachability", sample("icmp.reachability", 0.0, 1, ts)),
                                healthy(ts), null, state));
                state = d.nextState();
                assertNotEquals("DOWN", d.semanticState(),
                        "Same source counted twice in COMPOSITE AND must never assert DOWN (cycle " + cycle + ")");
            }
        }
    }

    @Test
    void avl13d_contradictoryEvidenceWithholdsDownAndInvalidEvidenceLeavesDown() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 bothFail = ThresholdExprV1.composite("both-fail", "AND", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", bothFail, 3, "RESET");

        // Contradictor present on root COMPOSITE AND as well as CONSECUTIVE(COMPOSITE AND)
        for (ThresholdExprV1 root : List.of(bothFail, consec3)) {
            EvalStateSnapshot state = EvalStateSnapshot.initial();
            for (int cycle = 1; cycle <= 2; cycle++) {
                Instant ts = T0.plusSeconds(30L * cycle);
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        root, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, ts,
                                Map.of(
                                        "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts),
                                        "icmp.reachability", sample("icmp.reachability", 0.0, 1, ts)),
                                healthy(ts), null, state));
                state = d.nextState();
            }
            Instant ts3 = T0.plusSeconds(90);
            EvaluationDecision contradicted = ThresholdEvaluator.evaluatePolicy(
                    root, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts3,
                            Map.of(
                                    "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts3),
                                    "icmp.reachability", sample("icmp.reachability", 0.0, 1, ts3),
                                    "tcp.mgmt.reachability", sample("tcp.mgmt.reachability", 1.0, 1, ts3)),
                            healthy(ts3), null, state));
            assertNotEquals("DOWN", contradicted.semanticState(),
                    "Fresh GOOD-quality positive reachability must withhold DOWN");
        }

        // AlertGenerationService: if an entity IS in open DOWN and evidence becomes UNKNOWN/missing/stale,
        // the open alert must NOT remain indefinitely in authoritative DOWN.
        TenantService tenants = Mockito.mock(TenantService.class);
        EntityService entities = Mockito.mock(EntityService.class);
        AlertPolicyRepository policies = Mockito.mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = Mockito.mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = Mockito.mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = Mockito.mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = Mockito.mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = Mockito.mock(CollectorHealthPort.class);
        MembershipRepository memberships = Mockito.mock(MembershipRepository.class);
        doNothing().when(tenants).requireExists(TENANT);

        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN", consec3, null, CRITICAL_CLEAR,
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90), "contract-avail-v1", Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "avail", "DEVICE_DOWN", Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion ver = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                new byte[]{1}, "ACTIVE", "bt", "sh", T0, "sys", T0);
        Entity e1 = new Entity(ENTITY, TENANT, "switch", "branch-sw-02", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        AlertCurrent openDown = new AlertCurrent(
                UUID.randomUUID(), TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, T0, T0, "evidence:1", null, 1L, T0, T0);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(ver));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(ENTITY, healthy(T0.plusSeconds(120))));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.of(openDown));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(2L);

        var summary = svc.evaluatePolicy(TENANT, POLICY, T0.plusSeconds(120), Map.of(ENTITY, Map.of()), null, null, "sys");
        assertEquals(1, summary.alerts().size(), "Open DOWN alert must transition when evidence becomes invalid/missing");
        assertNotEquals("DOWN", summary.alerts().get(0).semanticState(),
                "Open DOWN alert must leave authoritative DOWN when evidence becomes invalid/missing");
    }

    @Test
    void avl13e_staleOrLowQualityOrOutOfOrderEvidenceCannotCorroborate() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 bothFail = ThresholdExprV1.composite("both-fail", "AND", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", bothFail, 3, "RESET");

        for (ThresholdExprV1 root : List.of(bothFail, consec3)) {
            // (a) Stale ICMP sample (older than freshness deadline relative to evaluatedAt)
            EvalStateSnapshot sStale = EvalStateSnapshot.initial();
            for (int cycle = 1; cycle <= 4; cycle++) {
                Instant evalAt = T0.plusSeconds(30L * cycle);
                Instant freshSnmpTs = evalAt;
                Instant staleIcmpTs = evalAt.minusSeconds(600);
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        root, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, evalAt,
                                Map.of(
                                        "snmp.reachability", sample("snmp.reachability", 0.0, 1, freshSnmpTs),
                                        "icmp.reachability", sample("icmp.reachability", 0.0, 1, staleIcmpTs)),
                                healthy(evalAt), null, sStale));
                sStale = d.nextState();
                assertNotEquals("DOWN", d.semanticState(),
                        "Stale source must never corroborate DOWN (cycle " + cycle + ")");
            }

            // (b) UNKNOWN quality (0) and (c) DEGRADED/PARTIAL quality (2)
            for (int badQuality : new int[]{0, 2}) {
                EvalStateSnapshot sq = EvalStateSnapshot.initial();
                for (int cycle = 1; cycle <= 4; cycle++) {
                    Instant ts = T0.plusSeconds(30L * cycle);
                    EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                            root, CRITICAL_CLEAR, "DEVICE_DOWN",
                            new EvaluationContext(TENANT, ENTITY, ts,
                                    Map.of(
                                            "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts),
                                            "icmp.reachability", sample("icmp.reachability", 0.0, badQuality, ts)),
                                    healthy(ts), null, sq));
                    sq = d.nextState();
                    assertNotEquals("DOWN", d.semanticState(),
                            "Non-GOOD quality (" + badQuality + ") must never corroborate DOWN");
                }
            }
        }
    }

    @Test
    void avl13f_distinctWindowsAndHealthyCollectorRequiredForDownOnce() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 bothFail = ThresholdExprV1.composite("both-fail", "AND", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", bothFail, 3, "RESET");

        // 1. Re-evaluating ONE old failed observation 3 times counts as ONCE (never DOWN)
        EvalStateSnapshot repeatState = EvalStateSnapshot.initial();
        Instant singleObsTs = T0;
        for (int eval = 1; eval <= 3; eval++) {
            Instant evalAt = T0.plusSeconds(5L * eval);
            EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                    consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, evalAt,
                            Map.of(
                                    "snmp.reachability", sample("snmp.reachability", 0.0, 1, singleObsTs),
                                    "icmp.reachability", sample("icmp.reachability", 0.0, 1, singleObsTs)),
                            healthy(evalAt), null, repeatState));
            repeatState = d.nextState();
            assertNotEquals("DOWN", d.semanticState(),
                    "Re-evaluating one observation window 3 times must not reach DOWN (eval " + eval + ")");
        }

        // 2. Collector UNKNOWN is not positively healthy and must withhold DOWN
        for (ThresholdExprV1 root : List.of(bothFail, consec3)) {
            EvalStateSnapshot unknownCollectorState = EvalStateSnapshot.initial();
            for (int cycle = 1; cycle <= 4; cycle++) {
                Instant ts = T0.plusSeconds(30L * cycle);
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        root, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, ts,
                                Map.of(
                                        "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts),
                                        "icmp.reachability", sample("icmp.reachability", 0.0, 1, ts)),
                                CollectorHealthAssessment.unknown("NO_COLLECTOR_HEARTBEAT"),
                                null, unknownCollectorState));
                unknownCollectorState = d.nextState();
                assertNotEquals("DOWN", d.semanticState(),
                        "UNKNOWN collector health must withhold DOWN (cycle " + cycle + ")");
            }
        }

        // 3. Genuinely qualified independent sources over 2 cycles -> NOT DOWN; 3rd distinct cycle -> DOWN!
        EvalStateSnapshot validState = EvalStateSnapshot.initial();
        for (int cycle = 1; cycle <= 2; cycle++) {
            Instant ts = T0.plusSeconds(30L * cycle);
            EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                    consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts,
                            Map.of(
                                    "snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, ts, "state", "SNMP@sensor-net-01", "sensor-net-01", "domain-v1", TENANT, ENTITY, "ACTIVE"),
                                    "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, ts, "state", "ICMP@sensor-net-02", "sensor-net-02", "domain-v2", TENANT, ENTITY, "ACTIVE")),
                            healthy(ts), null, validState));
            validState = d.nextState();
            assertNotEquals("DOWN", d.semanticState(), "2 cycles must not yet reach DOWN");
        }
        Instant ts3 = T0.plusSeconds(90);
        EvaluationDecision d3 = ThresholdEvaluator.evaluatePolicy(
                consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, ts3,
                        Map.of(
                                "snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, ts3, "state", "SNMP@sensor-net-01", "sensor-net-01", "domain-v1", TENANT, ENTITY, "ACTIVE"),
                                "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, ts3, "state", "ICMP@sensor-net-02", "sensor-net-02", "domain-v2", TENANT, ENTITY, "ACTIVE")),
                        healthy(ts3), null, validState));
        assertEquals("DOWN", d3.semanticState(),
                "3 distinct qualified independent cycles with healthy collector must reach DOWN");
    }

    @Test
    void avl13g_noOtherPathToDown() {
        ThresholdExprV1 healthyLeaf = ThresholdExprV1.staticExpr(
                "snmp-ok", "snmp.reachability", ComparisonV1.simple("EQ", 1.0, "state"), null);

        // NOT composite with one child
        ThresholdExprV1 notComposite = ThresholdExprV1.composite("not-1", "NOT", List.of(healthyLeaf));
        EvaluationDecision dNot = ThresholdEvaluator.evaluatePolicy(
                notComposite, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, T0,
                        Map.of("snmp.reachability", sample("snmp.reachability", 0.0, 1, T0)),
                        healthy(T0), null, EvalStateSnapshot.initial()));
        assertNotEquals("DOWN", dNot.semanticState(), "NOT composite must never assert DOWN");

        // Single-child nested AND
        ThresholdExprV1 innerAnd = ThresholdExprV1.composite("inner-and", "AND", List.of(healthyLeaf));
        ThresholdExprV1 outerAnd = ThresholdExprV1.composite("outer-and", "AND", List.of(innerAnd));
        EvaluationDecision dNested = ThresholdEvaluator.evaluatePolicy(
                outerAnd, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, T0,
                        Map.of("snmp.reachability", sample("snmp.reachability", 1.0, 1, T0)),
                        healthy(T0), null, EvalStateSnapshot.initial()));
        assertNotEquals("DOWN", dNested.semanticState(), "Single-child nested AND must never assert DOWN");

        // Non-CRITICAL DEVICE_DOWN never yields DOWN
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 both = ThresholdExprV1.composite("both", "AND", List.of(snmpFail, icmpFail));
        EvaluationDecision dMajor = ThresholdEvaluator.evaluatePolicy(
                both, new SeverityMappingV1("MAJOR", "CLEAR", "PRESERVE_ACTIVE"), "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, T0,
                        Map.of(
                                "snmp.reachability", sample("snmp.reachability", 0.0, 1, T0),
                                "icmp.reachability", sample("icmp.reachability", 0.0, 1, T0)),
                        healthy(T0), null, EvalStateSnapshot.initial()));
        assertNotEquals("DOWN", dMajor.semanticState(), "Non-CRITICAL DEVICE_DOWN must never assert DOWN");

        // Collector UNKNOWN withholds DOWN
        EvaluationDecision dUnknownCollector = ThresholdEvaluator.evaluatePolicy(
                both, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, T0,
                        Map.of(
                                "snmp.reachability", sample("snmp.reachability", 0.0, 1, T0),
                                "icmp.reachability", sample("icmp.reachability", 0.0, 1, T0)),
                        CollectorHealthAssessment.unknown("STALE_OR_MISSING"),
                        null, EvalStateSnapshot.initial()));
        assertNotEquals("DOWN", dUnknownCollector.semanticState(), "Collector UNKNOWN must withhold DOWN");

        // Run through AlertGenerationService as well (control in AVL-13G)
        TenantService tenants = Mockito.mock(TenantService.class);
        EntityService entities = Mockito.mock(EntityService.class);
        AlertPolicyRepository policies = Mockito.mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = Mockito.mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = Mockito.mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = Mockito.mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = Mockito.mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = Mockito.mock(CollectorHealthPort.class);
        MembershipRepository memberships = Mockito.mock(MembershipRepository.class);
        doNothing().when(tenants).requireExists(TENANT);
        AlertGenerationService svc = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));
        Entity e1 = new Entity(ENTITY, TENANT, "switch", "branch-sw-02", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, T0, T0, "sys", T0, T0);
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        ThresholdExprV1 missingRoot = ThresholdExprV1.missing("miss-1", "snmp.reachability", 30, 90);
        for (ThresholdExprV1 expr : List.of(notComposite, outerAnd, missingRoot)) {
            AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                    "1.0", new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                    "DEVICE_DOWN", expr, null, CRITICAL_CLEAR,
                    new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90), "contract-avail-v1", Map.of());
            AlertPolicy active = new AlertPolicy(POLICY, TENANT, "g-" + expr.exprId(), "DEVICE_DOWN",
                    Map.of(), "ACTIVE", 1, 1L, T0, T0, "sys");
            AlertPolicyVersion ver = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-avail-v1",
                    new byte[]{1}, "ACTIVE", "bt", "sh", T0, "sys", T0);
            when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
            when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(ver));
            when(collectorPort.assessEntities(eq(TENANT), any(), any())).thenReturn(Map.of(ENTITY, healthy(T0)));
            var res = svc.evaluatePolicy(TENANT, POLICY, T0,
                    Map.of(ENTITY, Map.of("snmp.reachability", sample("snmp.reachability", 0.0, 1, T0))),
                    null, null, "sys");
            for (AlertCurrent a : res.alerts()) {
                assertNotEquals("DOWN", a.semanticState(), "AlertGenerationService must never create DOWN for " + expr.kind());
            }
        }
    }

    @Test
    void avl13e_crossScopeRevokedAssignmentPartialQualityAndOutOfOrderRejected() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 bothFail = ThresholdExprV1.composite("both-fail", "AND", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", bothFail, 3, "RESET");

        UUID otherTenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b2");
        UUID otherEntity = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2");

        List<MetricSample> badCorroborators = List.of(
                sample("icmp.reachability", 0.0, 3, T0.plusSeconds(30)),
                new MetricSample("icmp.reachability", 0.0, null, 1, T0.plusSeconds(30), "state",
                        "ICMP", "sensor-net-01", "sensor:sensor-net-01", otherTenant, ENTITY, "ACTIVE"),
                new MetricSample("icmp.reachability", 0.0, null, 1, T0.plusSeconds(30), "state",
                        "ICMP", "sensor-net-01", "sensor:sensor-net-01", TENANT, otherEntity, "ACTIVE"),
                new MetricSample("icmp.reachability", 0.0, null, 1, T0.plusSeconds(30), "state",
                        "ICMP", "sensor-net-01", "sensor:sensor-net-01", TENANT, ENTITY, "REVOKED"),
                sample("icmp.reachability", 0.0, 1, T0.minusSeconds(120))
        );

        for (MetricSample badIcmp : badCorroborators) {
            EvalStateSnapshot state = EvalStateSnapshot.initial().withLastObserved(T0);
            for (int cycle = 1; cycle <= 4; cycle++) {
                Instant ts = T0.plusSeconds(30L * cycle);
                MetricSample alignedIcmp = badIcmp.observedAt().isBefore(T0)
                        ? badIcmp
                        : new MetricSample("icmp.reachability", 0.0, null, badIcmp.quality(), ts, "state",
                        badIcmp.sourceId(), badIcmp.vantageId(), badIcmp.failureDomain(),
                        badIcmp.tenantId(), badIcmp.entityId(), badIcmp.assignmentState());
                EvaluationDecision d = ThresholdEvaluator.evaluatePolicy(
                        consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                        new EvaluationContext(TENANT, ENTITY, ts,
                                Map.of(
                                        "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts),
                                        "icmp.reachability", alignedIcmp),
                                healthy(ts), null, state));
                state = d.nextState();
                assertNotEquals("DOWN", d.semanticState(),
                        "Invalid scope/quality/revoked/out-of-order corroborator must never yield DOWN");
            }
        }
    }

    @Test
    void avl13f_and_13h_downRaisedOnceQualifiedRecoveryAndFailureDomainWithholding() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-fail", "snmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-fail", "icmp.reachability", ComparisonV1.simple("EQ", 0.0, "state"), null);
        ThresholdExprV1 bothFail = ThresholdExprV1.composite("both-fail", "AND", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consec3 = ThresholdExprV1.consecutive("consec-3", bothFail, 3, "RESET");

        // P-04 (3 distinct cycles) -> DOWN once, with failure domains + referenceConfidence recorded
        EvalStateSnapshot state = EvalStateSnapshot.initial();
        EvaluationDecision d3 = null;
        for (int cycle = 1; cycle <= 3; cycle++) {
            Instant ts = T0.plusSeconds(30L * cycle);
            d3 = ThresholdEvaluator.evaluatePolicy(
                    consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts,
                            Map.of(
                                    "snmp.reachability", new MetricSample("snmp.reachability", 0.0, null, 1, ts, "state", "SNMP@sensor-net-01", "sensor-net-01", "domain-v1", TENANT, ENTITY, "ACTIVE"),
                                    "icmp.reachability", new MetricSample("icmp.reachability", 0.0, null, 1, ts, "state", "ICMP@sensor-net-02", "sensor-net-02", "domain-v2", TENANT, ENTITY, "ACTIVE")),
                            healthy(ts), null, state));
            state = d3.nextState();
        }
        assertEquals("DOWN", d3.semanticState());
        assertEquals(2, d3.qualificationDetail().get("distinctQualifiedSourceCount"));
        assertEquals("HIGH", d3.qualificationDetail().get("referenceConfidence"));
        assertFalse(((List<?>) d3.qualificationDetail().get("failureDomains")).isEmpty());

        // P-05 recovery: 1st good cycle keeps DOWN (recoveryQualified=false); re-eval same ts keeps DOWN; 2nd good cycle recovers to UP
        AlertCurrent openDown = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, POLICY, 1,
                "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, T0.plusSeconds(90), T0.plusSeconds(90), "ev:1", null, 1L, T0, T0);
        Instant g1 = T0.plusSeconds(120);
        EvaluationDecision rec1 = ThresholdEvaluator.evaluatePolicy(
                consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, g1,
                        Map.of(
                                "snmp.reachability", sample("snmp.reachability", 1.0, 1, g1),
                                "icmp.reachability", sample("icmp.reachability", 1.0, 1, g1)),
                        healthy(g1), openDown, state));
        assertFalse(rec1.recoveryQualified(), "1 good cycle must not recover from DOWN (P-05 = 2)");
        assertEquals("DOWN", rec1.semanticState());

        EvaluationDecision recRepeat = ThresholdEvaluator.evaluatePolicy(
                consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, g1.plusSeconds(10),
                        Map.of(
                                "snmp.reachability", sample("snmp.reachability", 1.0, 1, g1),
                                "icmp.reachability", sample("icmp.reachability", 1.0, 1, g1)),
                        healthy(g1.plusSeconds(10)), openDown, rec1.nextState()));
        assertFalse(recRepeat.recoveryQualified(), "Re-evaluating same good window must not recover from DOWN");

        Instant g2 = T0.plusSeconds(150);
        EvaluationDecision rec2 = ThresholdEvaluator.evaluatePolicy(
                consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, g2,
                        Map.of(
                                "snmp.reachability", sample("snmp.reachability", 1.0, 1, g2),
                                "icmp.reachability", sample("icmp.reachability", 1.0, 1, g2)),
                        healthy(g2), openDown, recRepeat.nextState()));
        assertTrue(rec2.recoveryQualified(), "2 distinct fresh good cycles must qualify recovery");
        assertEquals("UP", rec2.semanticState());

        // AVL-13H: shared failure domain suspect / reference target unstable withholds DOWN
        EvalStateSnapshot suspectState = EvalStateSnapshot.initial();
        EvaluationDecision suspectDecision = null;
        for (int cycle = 1; cycle <= 3; cycle++) {
            Instant ts = T0.plusSeconds(30L * cycle);
            suspectDecision = ThresholdEvaluator.evaluatePolicy(
                    consec3, CRITICAL_CLEAR, "DEVICE_DOWN",
                    new EvaluationContext(TENANT, ENTITY, ts,
                            Map.of(
                                    "snmp.reachability", sample("snmp.reachability", 0.0, 1, ts),
                                    "icmp.reachability", sample("icmp.reachability", 0.0, 1, ts)),
                            healthy(ts), null, suspectState,
                            Map.of(), false, false, false, false,
                            90L, false, "LOW", true));
            suspectState = suspectDecision.nextState();
        }
        assertNotEquals("DOWN", suspectDecision.semanticState(),
                "Shared failure domain / unstable reference must withhold DOWN");
        assertEquals("LOW", suspectDecision.qualificationDetail().get("referenceConfidence"));
        assertTrue(suspectDecision.overlayFlags().contains("SHARED_FAILURE_DOMAIN_UNCERTAIN"));
    }
}
