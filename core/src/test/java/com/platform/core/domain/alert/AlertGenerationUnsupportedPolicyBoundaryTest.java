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
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertGenerationUnsupportedPolicyBoundaryTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
    private static final UUID BAD = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f2");
    private static final UUID GOOD = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f3");
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");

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
        lenient().doNothing().when(tenants).requireExists(TENANT);
        service = new AlertGenerationService(tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ThresholdExprV1 cpu(String id) {
        return ThresholdExprV1.staticExpr(id, "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
    }

    private static AlertPolicyDefinitionV1 def(ThresholdExprV1 root) {
        return new AlertPolicyDefinitionV1("1.0", new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", root, null, new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300), "contract-cpu-v1", Map.of());
    }

    /** AND(CONSECUTIVE, STATIC): temporal child not last: unsupported (WP-A2S limitation). */
    private static AlertPolicyDefinitionV1 unsupportedDef() {
        return def(ThresholdExprV1.composite("root", "AND", List.of(
                ThresholdExprV1.consecutive("streak", cpu("leaf-a"), 3, "RESET"), cpu("leaf-b"))));
    }

    private void register(UUID id, AlertPolicyDefinitionV1 d) {
        AlertPolicy p = new AlertPolicy(id, TENANT, "p-" + id, "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "fixture");
        AlertPolicyVersion v = new AlertPolicyVersion(id, TENANT, 1, d, "contract-cpu-v1", new byte[]{1, 2},
                "ACTIVE", "bt-1", "sh-1", NOW, "fixture", NOW);
        lenient().when(policies.findPolicy(TENANT, id)).thenReturn(Optional.of(p));
        lenient().when(policies.findVersion(TENANT, id, 1)).thenReturn(Optional.of(v));
    }

    private AlertPolicy active(UUID id) {
        return new AlertPolicy(id, TENANT, "p-" + id, "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "fixture");
    }

    private Entity entity() {
        return new Entity(ENTITY, TENANT, "server", "fx", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
    }

    @Test
    void liveEvaluationOfUnsupportedPersistedPolicyIsRejectedWithoutWrites() {
        register(BAD, unsupportedDef());
        DomainException ex = assertThrows(DomainException.class,
                () -> service.evaluatePolicy(TENANT, BAD, NOW, null, null, null, "fixture"));
        assertEquals("POLICY_UNSUPPORTED_TEMPORAL_NESTING", ex.getCode());
        verifyNoInteractions(alertRepo, eventRepo, evidenceRepo, telemetryPort);
        verify(policies, never()).saveEvalState(any(), any(), any(), any(), any());
    }

    @Test
    void scheduledCycleSkipsUnsupportedPolicyWithoutPrefetchWritesOrEvaluatedCount() {
        register(BAD, unsupportedDef());
        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(active(BAD)));

        var prefetched = service.prefetchTenantTelemetry(TENANT, NOW, 50, false);
        verifyNoInteractions(telemetryPort); // F25A-02: no telemetry acquisition for an unsupported policy
        var result = service.evaluateTenantPoliciesWithPrefetched(TENANT, NOW, "scheduler", 50, false, prefetched);

        assertEquals(0, result.summary().policiesEvaluated()); // F25A-01: not counted as evaluated
        assertEquals(List.of(BAD), result.unsupportedPolicyIds());
        assertEquals(List.of(), result.deferredPolicyIds()); // permanent: never retried as deferred
        verifyNoInteractions(alertRepo, eventRepo, evidenceRepo, telemetryPort);
        verify(policies, never()).saveEvalState(any(), any(), any(), any(), any());
    }

    @Test
    void validSiblingPolicyStillEvaluatesWhenAnUnsupportedPolicyIsSkipped() {
        register(BAD, unsupportedDef());
        register(GOOD, def(cpu("cpu-static")));
        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong()))
                .thenReturn(List.of(active(BAD), active(GOOD)));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity()), 1, 500, 1, false));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW)))
                .thenReturn(new com.platform.core.domain.health.TelemetryEvidenceBatch(true,
                        Map.of(ENTITY, new com.platform.core.domain.health.EntityTelemetrySnapshot(
                                ENTITY, 1, NOW, 1, "agent-1", "AGENT",
                                Map.of("cpu.utilization", 95.0), Map.of("cpu.utilization", 1), Map.of()))));
        when(collectorPort.assessEntities(eq(TENANT), eq(List.of(ENTITY)), eq(NOW)))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(TENANT, GOOD, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        var prefetched = service.prefetchTenantTelemetry(TENANT, NOW, 50, false);
        var result = service.evaluateTenantPoliciesWithPrefetched(TENANT, NOW, "scheduler", 50, false, prefetched);

        assertEquals(1, result.summary().policiesEvaluated());
        assertEquals(1, result.summary().alertsCreated());
        assertEquals(List.of(BAD), result.unsupportedPolicyIds());
        verify(telemetryPort, times(1)).readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW));
    }
}
