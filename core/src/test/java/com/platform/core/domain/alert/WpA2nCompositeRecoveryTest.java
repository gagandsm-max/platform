package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Independent WP-A2N composite regression probes; POC / NOT_CERTIFIED. */
@ExtendWith(MockitoExtension.class)
class WpA2nCompositeRecoveryTest {
    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant NOW = Instant.parse("2026-12-12T08:00:00Z");
    private static final Instant OLD = NOW.minusSeconds(900);
    private static final SeverityMappingV1 SEVERITY = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");
    private static final CollectorHealthAssessment COLLECTOR =
            new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW);
    private static final AlertCurrent OPEN = new AlertCurrent(
            UUID.fromString("018f0e0a-0000-7000-8000-00000000a221"),
            TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
            "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null,
            List.of(), 1, OLD, OLD, "old-evidence", null, 1L, OLD, OLD);
    private static final Map<String, MetricSample> SAMPLES = Map.of(
            "cpu.utilization", new MetricSample("cpu.utilization", 95.0, null, 1, NOW, "%"),
            "memory.utilization", new MetricSample("memory.utilization", 10.0, null, 1, NOW, "%"));

    @Mock private TenantService tenants;
    @Mock private EntityService entities;
    @Mock private AlertPolicyRepository policies;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private AlertLifecycleEventRepository eventRepo;
    @Mock private EvidenceRefRepository evidenceRepo;
    @Mock private TelemetryHealthEvidencePort telemetryPort;
    @Mock private CollectorHealthPort collectorPort;
    @Mock private MembershipRepository memberships;
    private AlertGenerationService service;

    @BeforeEach
    void setUp() {
        service = new AlertGenerationService(tenants, entities, policies, alertRepo,
                eventRepo, evidenceRepo, telemetryPort, collectorPort, memberships,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ThresholdExprV1 cpu(String id) {
        return ThresholdExprV1.staticExpr(id, "cpu.utilization",
                ComparisonV1.simple("GT", 80.0, "%"), ComparisonV1.simple("LE", 80.0, "%"));
    }

    private static ThresholdExprV1 clear(String id) {
        return ThresholdExprV1.staticExpr(id, "memory.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 90.0, "%"));
    }

    private static ThresholdExprV1 unknown() {
        return ThresholdExprV1.staticExpr("absent", "absent.metric",
                ComparisonV1.simple("GT", 80.0, "%"), ComparisonV1.simple("LE", 80.0, "%"));
    }

    private static ThresholdExprV1 streak() {
        return ThresholdExprV1.consecutive("streak", cpu("streak-cpu"), 3, "RESET");
    }

    private static ThresholdExprV1 duration() {
        return ThresholdExprV1.duration("duration", cpu("duration-cpu"), 120, "RESET", 0);
    }

    private static ThresholdExprV1 comp(String id, String op, ThresholdExprV1... children) {
        return ThresholdExprV1.composite(id, op, List.of(children));
    }

    private static EvaluationContext context(boolean active, boolean qualified) {
        return new EvaluationContext(TENANT, ENTITY, NOW, SAMPLES, COLLECTOR, OPEN,
                EvalStateSnapshot.initial(), Map.of(), active, qualified, false, false);
    }

    private void assertRecovery(ThresholdExprV1 root, TriState outcome, boolean resolve) {
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0", new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", root, null, SEVERITY, new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1", Map.of());
        AlertPolicy policy = new AlertPolicy(POLICY, TENANT, "a2n-composite", "CPU", Map.of(),
                "ACTIVE", 1, 3L, NOW, NOW, "fixture");
        AlertPolicyVersion version = new AlertPolicyVersion(POLICY, TENANT, 1, def,
                "contract-cpu-v1", new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "fixture", NOW);
        Entity entity = new Entity(ENTITY, TENANT, "server", "a2n-fixture", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(policy));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), eq(NOW))).thenReturn(Map.of(ENTITY, COLLECTOR));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, OPEN.alertKey())).thenReturn(Optional.of(OPEN));
        // Make the actual erroneous resolution path executable, rather than relying on mock failure.
        lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        lenient().when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        var summary = service.evaluatePolicy(TENANT, POLICY, NOW,
                Map.of(ENTITY, SAMPLES), null, null, "fixture");
        assertEquals(resolve ? 1 : 0, summary.alertsResolved(), "qualified recovery only");
        EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(root, SEVERITY, "CPU", context(false, false));
        assertEquals(outcome, decision.outcome(), "preserve Kleene outcome");
        assertEquals(resolve, decision.recoveryQualified(), "recovery qualification");
        verify(policies).saveEvalState(eq(TENANT), eq(POLICY), eq(ENTITY), any(), eq(NOW));
        if (resolve || outcome == TriState.TRUE) {
            ArgumentCaptor<AlertCurrent> updated = ArgumentCaptor.forClass(AlertCurrent.class);
            verify(alertRepo).updateAlertWithExpectedVersion(updated.capture(), eq(OPEN.version()));
            assertEquals(OPEN.alertId(), updated.getValue().alertId());
            assertEquals(resolve ? "RESOLVED" : "ACKNOWLEDGED", updated.getValue().lifecycleState());
        } else {
            verify(alertRepo, never()).updateAlertWithExpectedVersion(any(), anyLong());
            verify(evidenceRepo, never()).insert(any());
            verifyNoInteractions(eventRepo);
        }
    }

    @Test void duetAndPendingWithTrueMustNotResolve() {
        assertRecovery(comp("root", "AND", streak(), cpu("true")), TriState.FALSE, false);
    }

    @Test void duetOrPendingWithClearMustNotResolve() {
        assertRecovery(comp("root", "OR", streak(), clear("clear")), TriState.FALSE, false);
    }

    @Test void duetNestedOrAndTrueMustNotResolve() {
        assertRecovery(comp("root", "AND", comp("inner", "OR", streak(), clear("clear")),
                cpu("true")), TriState.FALSE, false);
    }

    @Test void firmOuterAndClearResolvesDespitePendingInnerOr() {
        assertRecovery(comp("root", "AND", comp("inner", "OR", streak(), clear("inner-clear")),
                clear("outer-clear")), TriState.FALSE, true);
    }

    @Test void unknownOuterAndSiblingIsNotFirmClear() {
        assertRecovery(comp("root", "AND", comp("inner", "OR", streak(), clear("inner-clear")),
                unknown()), TriState.FALSE, false);
    }

    @Test void notDurationWithUnknownAndSiblingDoesNotResolve() {
        assertRecovery(comp("root", "AND", comp("not", "NOT", duration()), unknown()),
                TriState.UNKNOWN, false);
    }

    @Test void notDurationWithUnknownOrSiblingRetainsPending() {
        ThresholdExprV1 root = comp("root", "OR", comp("not", "NOT", duration()), unknown());
        assertRecovery(root, TriState.TRUE, false);
        assertTrue(ThresholdEvaluator.evaluateNode(root, context(false, false)).pending(),
                "UNKNOWN cannot turn the sole pending TRUE into firm TRUE");
    }

    @Test void dependencyAroundStreakPreservesPending() {
        ThresholdExprV1 root = new ObjectMapper().convertValue(Map.of(
                "expr_id", "dep", "kind", "DEPENDENCY", "child", streak(),
                "dependency_action", "SUPPRESS"), ThresholdExprV1.class);
        assertRecovery(root, TriState.FALSE, false);
        EvaluationDecision qualified = ThresholdEvaluator.evaluateNode(root, context(true, true));
        assertEquals(TriState.FALSE, qualified.outcome());
        assertFalse(qualified.recoveryQualified());
        assertTrue(qualified.pending());
        assertTrue(qualified.overlayFlags().contains("SUPPRESSED_DEPENDENCY"));
    }

    @Test void notOfQualifiedCountOfPendingTrueMustNotResolve() {
        ThresholdExprV1 root = comp("root", "NOT", ThresholdExprV1.consecutive(
                "outer-streak", comp("inner-not", "NOT", duration()), 1, "RESET"));
        assertRecovery(root, TriState.FALSE, false);
    }
}
