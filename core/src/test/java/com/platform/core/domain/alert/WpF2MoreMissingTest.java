package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertMuteRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MaintenanceWindowRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.SuppressionRuleRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WpF2MoreMissingTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Mock private TenantService tenants;
    @Mock private EntityService entities;
    @Mock private AlertPolicyRepository policies;
    @Mock private AlertCurrentRepository alertRepo;
    @Mock private AlertLifecycleEventRepository eventRepo;
    @Mock private EvidenceRefRepository evidenceRepo;
    @Mock private TelemetryHealthEvidencePort telemetryPort;
    @Mock private CollectorHealthPort collectorPort;
    @Mock private MembershipRepository memberships;

    private AlertGenerationService generationService;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        generationService = new AlertGenerationService(tenants, entities, policies, alertRepo, eventRepo,
                evidenceRepo, telemetryPort, collectorPort, memberships, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    // The MISSING deadline intentionally exceeds max staleness: a sample can be within
    // the absence deadline but still be inadmissible recovery evidence.
    private static ThresholdExprV1 missing(int deadline) {
        return ThresholdExprV1.missing("f2-missing", "cpu.utilization", 60, deadline);
    }

    private static ThresholdExprV1 sibling() {
        return ThresholdExprV1.staticExpr("f2-sibling", "other", ComparisonV1.simple("GT", 90.0, "%"),
                ComparisonV1.simple("LE", 75.0, "%"));
    }

    private static ThresholdExprV1 wrapper(String kind, int deadline) {
        var m = missing(deadline);
        return switch (kind) {
            case "AND", "OR" -> ThresholdExprV1.composite("f2-" + kind, kind, List.of(m, sibling()));
            case "NOT" -> ThresholdExprV1.composite("f2-not", "NOT", List.of(m));
            case "DURATION" -> ThresholdExprV1.duration("f2-duration", m, 120, "RESET", 0);
            case "CONSECUTIVE" -> ThresholdExprV1.consecutive("f2-consecutive", m, 3, "RESET");
            default -> throw new IllegalArgumentException(kind);
        };
    }

    @Test void liveStaleMissingPreservesOpen() { exercise(missing(1800), NOW.minusSeconds(900), false, false, 0); }
    @Test void liveFutureMissingPreservesOpen() { exercise(missing(1800), NOW.plusSeconds(60), false, false, 0); }
    @Test void scheduledStaleMissingPreservesOpen() { exercise(missing(1800), NOW.minusSeconds(900), true, false, 0); }
    @Test void scheduledFutureMissingPreservesOpen() { exercise(missing(1800), NOW.plusSeconds(60), true, false, 0); }
    @Test void liveFreshMissingResolvesControl() { exercise(missing(1800), NOW.minusSeconds(10), false, true, 0); }
    @Test void scheduledFreshMissingResolvesControl() { exercise(missing(1800), NOW.minusSeconds(10), true, true, 0); }
    @Test void andStaleMissingPreservesOpen() { exercise(wrapper("AND", 1800), NOW.minusSeconds(900), false, false, 99); }
    @Test void andFutureMissingPreservesOpen() { exercise(wrapper("AND", 1800), NOW.plusSeconds(60), true, false, 99); }
    @Test void orStaleMissingPreservesOpen() { exercise(wrapper("OR", 1800), NOW.minusSeconds(900), false, false, 10); }
    @Test void orFutureMissingPreservesOpen() { exercise(wrapper("OR", 1800), NOW.plusSeconds(60), true, false, 10); }
    @Test void notStaleMissingPreservesOpen() { exercise(wrapper("NOT", 1800), NOW.minusSeconds(900), false, false, 10); }
    @Test void notFutureMissingPreservesOpen() { exercise(wrapper("NOT", 1800), NOW.plusSeconds(60), true, false, 10); }
    @Test void durationStaleMissingPreservesOpen() { exercise(wrapper("DURATION", 1800), NOW.minusSeconds(900), false, false, 10); }
    @Test void durationFutureMissingPreservesOpen() { exercise(wrapper("DURATION", 1800), NOW.plusSeconds(60), true, false, 10); }
    @Test void consecutiveStaleMissingPreservesOpen() { exercise(wrapper("CONSECUTIVE", 1800), NOW.minusSeconds(900), false, false, 10); }
    @Test void consecutiveFutureMissingPreservesOpen() { exercise(wrapper("CONSECUTIVE", 1800), NOW.plusSeconds(60), true, false, 10); }
    // Absence beyond the MISSING deadline is not affirmative evidence of restoration.
    // NOT must not turn the unqualified absence into a qualified operational clear.
    @Test void notExpiredMissingMustNotResolve() { exercise(wrapper("NOT", 600), NOW.minusSeconds(900), false, false, 0); }
    @Test void scheduledNotExpiredMissingMustNotResolve() { exercise(wrapper("NOT", 600), NOW.minusSeconds(900), true, false, 0); }

    private void exercise(ThresholdExprV1 root, Instant observed, boolean scheduled, boolean resolve, double other) {
        var def = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "MISSING", root, null, new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300), "contract-missing-v1", Map.of());
        var policy = new AlertPolicy(POLICY, TENANT, "f2", "MISSING", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "fixture");
        var version = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-missing-v1",
                new byte[]{1,2}, "ACTIVE", "bt-1", "sh-1", NOW, "fixture", NOW);
        var entity = new Entity(ENTITY, TENANT, "server", "f2", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        Instant old = NOW.minusSeconds(1800);
        var open = new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a220"),
                TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "NO_DATA", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null,
                List.of(), 1, old, old, "f2-old-evidence", null, 1L, old, old);
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(policy));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), eq(NOW))).thenReturn(Map.of(ENTITY,
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, open.alertKey())).thenReturn(Optional.of(open));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW))).thenReturn(
                new com.platform.core.domain.health.TelemetryEvidenceBatch(true, Map.of(ENTITY,
                    new com.platform.core.domain.health.EntityTelemetrySnapshot(ENTITY, 2, observed.isAfter(NOW.minusSeconds(10)) ? observed : NOW.minusSeconds(10), 1,
                        "sensor-1", "SNMP", Map.of("cpu.utilization", 1.0, "other", other), Map.of("cpu.utilization", 1, "other", 1), Map.of(),
                        Map.of("cpu.utilization", observed, "other", NOW.minusSeconds(10))))));
        org.mockito.Mockito.lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        org.mockito.Mockito.lenient().when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);
        int resolved;
        if (scheduled) {
            when(policies.listPolicies(TENANT, "ACTIVE", 10, 0)).thenReturn(List.of(policy));
            when(policies.latestEvalUpdatedAtForPolicy(TENANT, POLICY)).thenReturn(Optional.empty());
            var prefetched = generationService.prefetchTenantTelemetry(TENANT, NOW, 10, true);
            var result = generationService.evaluateTenantPoliciesWithPrefetched(TENANT, NOW, "fixture", 10, true, prefetched);
            resolved = result.summary().alertsResolved();
        } else {
            resolved = generationService.evaluatePolicy(TENANT, POLICY, NOW, null, null, null, "fixture").alertsResolved();
        }
        // Fail if a policy was silently skipped or never evaluated.
        verify(policies).saveEvalState(eq(TENANT), eq(POLICY), eq(ENTITY), any(EvalStateSnapshot.class), eq(NOW));
        verify(telemetryPort).readLatestForEntities(eq(TENANT), any(), any(), eq(NOW));
        assertEquals(resolve ? 1 : 0, resolved, "only qualified recovery may resolve the open alert");
        if (!resolve) {
            verify(alertRepo, org.mockito.Mockito.never()).updateAlertWithExpectedVersion(any(), anyLong());
            org.mockito.Mockito.verifyNoInteractions(eventRepo, evidenceRepo);
        } else {
            verify(alertRepo).updateAlertWithExpectedVersion(any(), anyLong());
        }
    }
}
