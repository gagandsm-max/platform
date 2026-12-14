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
class AlertGenerationServiceTest {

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

    private AlertPolicyService policyService;
    private AlertGenerationService generationService;

    @BeforeEach
    void setUp() {
        doNothing().when(tenants).requireExists(TENANT);
        policyService = new AlertPolicyService(tenants, policies, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
        generationService = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(NOW, ZoneOffset.UTC)
        );
    }

    @Test
    void policyPromotionRejectsDraftDirectlyToActiveWithoutBacktestAndShadow() {
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy draft = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "DRAFT", 1, 1L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "DRAFT", null, null, null, null, NOW);
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(draft));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));

        DomainException ex = assertThrows(DomainException.class,
                () -> policyService.advanceLifecycle(TENANT, POLICY, 1, "ACTIVE", null, 1L, "alice"));
        assertEquals("EVIDENCE_REQUIRED", ex.getCode());
    }

    @Test
    void activePolicyEvaluationFiresAlertThenDeduplicatesAndResolvesOnClear() {
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        // 1. First breach -> NEW alert created
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        var createRes = generationService.evaluatePolicy(
                TENANT, POLICY, NOW,
                Map.of(ENTITY, Map.of("cpu.utilization", new MetricSample("cpu.utilization", 95.0, null, 1, NOW, "%"))),
                null, null, "system"
        );
        assertEquals(1, createRes.alertsCreated());
        AlertCurrent created = createRes.alerts().get(0);
        assertEquals("NEW", created.lifecycleState());
        assertEquals("DEGRADED", created.semanticState());
        assertEquals("CRITICAL", created.severity());
        assertEquals("HIGH", created.confidence());
        verify(alertRepo).insertIfNoOpenConflict(any());
        verify(evidenceRepo).insert(any());

        // 2. Repeated breach with unchanged state/severity/confidence -> occurrenceCount increments to 2 without redundant evidence_ref insert
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.of(created));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        var dupRes = generationService.evaluatePolicy(
                TENANT, POLICY, NOW.plusSeconds(60),
                Map.of(ENTITY, Map.of("cpu.utilization", new MetricSample("cpu.utilization", 96.0, null, 1, NOW.plusSeconds(60), "%"))),
                null, null, "system"
        );
        assertEquals(1, dupRes.alertsUpdated());
        assertEquals(2, dupRes.alerts().get(0).occurrenceCount());
        assertEquals(created.evidenceRef(), dupRes.alerts().get(0).evidenceRef());
        verify(evidenceRepo, org.mockito.Mockito.times(1)).insert(any());

        // 3. Recovery below clear threshold (<= 75) -> RESOLVED
        AlertCurrent twice = dupRes.alerts().get(0);
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.of(twice));
        var resRes = generationService.evaluatePolicy(
                TENANT, POLICY, NOW.plusSeconds(120),
                Map.of(ENTITY, Map.of("cpu.utilization", new MetricSample("cpu.utilization", 45.0, null, 1, NOW.plusSeconds(120), "%"))),
                null, null, "system"
        );
        assertEquals(1, resRes.alertsResolved());
        ArgumentCaptor<AlertCurrent> cap = ArgumentCaptor.forClass(AlertCurrent.class);
        verify(alertRepo, org.mockito.Mockito.times(2)).updateAlertWithExpectedVersion(cap.capture(), anyLong());
        assertEquals("RESOLVED", cap.getValue().lifecycleState());
        assertEquals("UP", cap.getValue().semanticState());
    }

    @Test
    void activeMaintenanceWindowAndMuteAutomaticallyResolveDuringPolicyEvaluation() {
        MaintenanceWindowRepository maintenanceRepo = org.mockito.Mockito.mock(MaintenanceWindowRepository.class);
        AlertMuteRepository muteRepo = org.mockito.Mockito.mock(AlertMuteRepository.class);
        SuppressionRuleRepository suppressionRepo = org.mockito.Mockito.mock(SuppressionRuleRepository.class);
        TopologyDependencyRepository topologyRepo = org.mockito.Mockito.mock(TopologyDependencyRepository.class);

        AlertGenerationService wired = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships,
                maintenanceRepo, muteRepo, suppressionRepo, topologyRepo, Clock.fixed(NOW, ZoneOffset.UTC));

        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);

        AlertCurrent openAlert = new AlertCurrent(
                UUID.randomUUID(), TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, NOW.minusSeconds(120), NOW.minusSeconds(60), "evidence:0", null, 1L, NOW, NOW);

        MaintenanceWindow window = new MaintenanceWindow(
                UUID.randomUUID(), TENANT, Map.of("scopeKind", "ENTITY", "scopeId", ENTITY.toString()),
                "UTC", null, NOW.minusSeconds(60), NOW.plusSeconds(3600),
                "EXPECTED_STATE", "ACTIVE", "Patching", null, null, 1L, NOW, NOW, "alice");

        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(active));
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new com.platform.core.domain.health.TelemetryEvidenceBatch(
                        true,
                        Map.of(ENTITY, new com.platform.core.domain.health.EntityTelemetrySnapshot(
                                ENTITY, 1, NOW, 1, "agent-1", "AGENT",
                                Map.of("cpu.utilization", 97.0), Map.of("cpu.utilization", 1), Map.of()))));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.of(openAlert));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        when(maintenanceRepo.listByTenant(TENANT, null)).thenReturn(List.of(window));
        when(muteRepo.listActive(TENANT, NOW)).thenReturn(List.of(
                new AlertMute(UUID.randomUUID(), TENANT, "alice", null, "ENTITY", ENTITY.toString(),
                        NOW.plusSeconds(600), "Muted during patch", true, 1L, NOW, NOW)));
        when(suppressionRepo.listByTenant(TENANT)).thenReturn(List.of());
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(2L);

        var summary = wired.evaluateTenantPolicies(TENANT, NOW, "scheduler");
        assertEquals(1, summary.policiesEvaluated());
        AlertCurrent updated = summary.policySummaries().get(0).alerts().get(0);
        assertEquals("EXPECTED_STATE", updated.semanticState());
        org.junit.jupiter.api.Assertions.assertTrue(updated.overlayFlags().contains("MAINTENANCE_EXPECTED_STATE"));
        org.junit.jupiter.api.Assertions.assertTrue(updated.overlayFlags().contains("MUTED"));
    }

    @Test
    void concurrentInsertDuplicateKeyDeduplicatesAgainstWinnerAndCadenceSkipsRecentPolicy() {
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);

        String key = "policy:" + POLICY + "|entity:" + ENTITY;
        AlertCurrent winner = new AlertCurrent(
                UUID.randomUUID(), TENANT, key, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, NOW.minusSeconds(10), NOW.minusSeconds(10), "evidence:0", null, 1L, NOW.minusSeconds(10), NOW.minusSeconds(10));

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, key))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(false);
        when(alertRepo.updateAlertWithExpectedVersion(any(), eq(1L))).thenReturn(1);

        var res = generationService.evaluatePolicy(
                TENANT, POLICY, NOW,
                Map.of(ENTITY, Map.of("cpu.utilization", new MetricSample("cpu.utilization", 95.0, null, 1, NOW, "%"))),
                null, null, "system"
        );
        assertEquals(1, res.alerts().size());
        assertEquals(winner.alertId(), res.alerts().get(0).alertId());
        assertEquals(2, res.alerts().get(0).occurrenceCount());

        // Cadence check skips policy evaluated 10s ago when interval_seconds is 60
        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(active));
        when(policies.latestEvalUpdatedAtForPolicy(TENANT, POLICY)).thenReturn(Optional.of(NOW.minusSeconds(10)));
        var skipped = generationService.evaluateTenantPolicies(TENANT, NOW, "op-intel-scheduler", 50, true);
        assertEquals(0, skipped.policiesEvaluated());
    }

    @Test
    void newVersionOnActivePolicyRemainsDraftWithoutAdvancingActivePointerAndMuteExpiryClearsOverlay() {
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.listVersions(TENANT, POLICY)).thenReturn(List.of(v1));
        when(policies.updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 1, 3L, NOW)).thenReturn(1);

        AlertPolicyVersion v2 = policyService.createVersion(TENANT, POLICY, 3L, def);
        assertEquals(2, v2.versionNo());
        assertEquals("DRAFT", v2.stateAtCreation());
        verify(policies).updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 1, 3L, NOW);

        // Expired mute -> recomputeOverlays removes stale MUTED flag on subsequent tick
        AlertCurrent previouslyMuted = new AlertCurrent(
                UUID.randomUUID(), TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "NEW", null, null, null, List.of("MUTED"),
                1, NOW.minusSeconds(60), NOW.minusSeconds(30), "evidence:0", null, 1L, NOW, NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        MaintenanceWindowRepository maintenanceRepo = org.mockito.Mockito.mock(MaintenanceWindowRepository.class);
        AlertMuteRepository muteRepo = org.mockito.Mockito.mock(AlertMuteRepository.class);
        SuppressionRuleRepository suppressionRepo = org.mockito.Mockito.mock(SuppressionRuleRepository.class);
        TopologyDependencyRepository topologyRepo = org.mockito.Mockito.mock(TopologyDependencyRepository.class);
        AlertGenerationService wired = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships,
                maintenanceRepo, muteRepo, suppressionRepo, topologyRepo, Clock.fixed(NOW, ZoneOffset.UTC));

        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.of(previouslyMuted));
        when(maintenanceRepo.listByTenant(TENANT, null)).thenReturn(List.of());
        when(muteRepo.listActive(TENANT, NOW)).thenReturn(List.of());
        when(suppressionRepo.listByTenant(TENANT)).thenReturn(List.of());
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);

        var res = wired.evaluatePolicy(
                TENANT, POLICY, NOW,
                Map.of(ENTITY, Map.of("cpu.utilization", new MetricSample("cpu.utilization", 95.0, null, 1, NOW, "%"))),
                null, null, "system");
        assertEquals(0, res.alerts().get(0).overlayFlags().size());
    }

    @Test
    void prefetchAndEvaluateWithPrefetchedSkipsClickHouseInsideTransaction() {
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);

        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(active));
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW)))
                .thenReturn(new com.platform.core.domain.health.TelemetryEvidenceBatch(
                        true,
                        Map.of(ENTITY, new com.platform.core.domain.health.EntityTelemetrySnapshot(
                                ENTITY, 1, NOW, 1, "agent-1", "AGENT",
                                Map.of("cpu.utilization", 94.0), Map.of("cpu.utilization", 1), Map.of()))));
        when(collectorPort.assessEntities(eq(TENANT), eq(List.of(ENTITY)), eq(NOW)))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        var prefetched = generationService.prefetchTenantTelemetry(TENANT, NOW, 50, false);
        var evalResult = generationService.evaluateTenantPoliciesWithPrefetched(TENANT, NOW, "scheduler", 50, false, prefetched);
        assertEquals(1, evalResult.summary().alertsCreated());
        assertEquals(List.of(), evalResult.deferredPolicyIds());
        verify(telemetryPort, org.mockito.Mockito.times(1)).readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW));
    }

    @Test
    void multiPolicyTenantEvaluationPrefetchesAllTelemetryBeforeAnyPolicyLock() {
        UUID policyB = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f2");
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy activeA = new AlertPolicy(POLICY, TENANT, "cpu-a", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicy activeB = new AlertPolicy(policyB, TENANT, "cpu-b", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion vA = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        AlertPolicyVersion vB = new AlertPolicyVersion(policyB, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        var batch = new com.platform.core.domain.health.TelemetryEvidenceBatch(
                true,
                Map.of(ENTITY, new com.platform.core.domain.health.EntityTelemetrySnapshot(
                        ENTITY, 1, NOW, 1, "agent-1", "AGENT",
                        Map.of("cpu.utilization", 94.0), Map.of("cpu.utilization", 1), Map.of())));

        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(activeA, activeB));
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(activeA));
        when(policies.findPolicy(TENANT, policyB)).thenReturn(Optional.of(activeB));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(vA));
        when(policies.findVersion(TENANT, policyB, 1)).thenReturn(Optional.of(vB));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW))).thenReturn(batch);
        when(collectorPort.assessEntities(eq(TENANT), eq(List.of(ENTITY)), eq(NOW)))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(eq(TENANT), any(), eq(ENTITY))).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);
        doNothing().when(policies).lockPolicy(eq(TENANT), any());

        var summary = generationService.evaluateTenantPolicies(TENANT, NOW, "scheduler", 50, false);
        assertEquals(2, summary.policiesEvaluated());
        verify(telemetryPort, org.mockito.Mockito.times(2)).readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW));
        var order = org.mockito.Mockito.inOrder(telemetryPort, policies);
        order.verify(telemetryPort).readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW));
        order.verify(telemetryPort).readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW));
        order.verify(policies).lockPolicy(TENANT, POLICY);
        order.verify(policies).lockPolicy(TENANT, policyB);
    }

    @Test
    void tenantEvaluationUsesExplicitTransactionTemplateAroundPrefetchedLocks() {
        UUID policyB = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f2");
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy activeA = new AlertPolicy(POLICY, TENANT, "cpu-a", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicy activeB = new AlertPolicy(policyB, TENANT, "cpu-b", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion vA = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        AlertPolicyVersion vB = new AlertPolicyVersion(policyB, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        var batch = new com.platform.core.domain.health.TelemetryEvidenceBatch(
                true,
                Map.of(ENTITY, new com.platform.core.domain.health.EntityTelemetrySnapshot(
                        ENTITY, 1, NOW, 1, "agent-1", "AGENT",
                        Map.of("cpu.utilization", 94.0), Map.of("cpu.utilization", 1), Map.of())));
        org.springframework.transaction.PlatformTransactionManager tm =
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.transaction.TransactionStatus status =
                org.mockito.Mockito.mock(org.springframework.transaction.TransactionStatus.class);
        when(tm.getTransaction(any())).thenReturn(status);
        AlertGenerationService withTx = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, null, null, null, null,
                Clock.fixed(NOW, ZoneOffset.UTC), tm);

        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(activeA, activeB));
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(activeA));
        when(policies.findPolicy(TENANT, policyB)).thenReturn(Optional.of(activeB));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(vA));
        when(policies.findVersion(TENANT, policyB, 1)).thenReturn(Optional.of(vB));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1), 1, 500, 1, false));
        when(telemetryPort.readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW))).thenReturn(batch);
        when(collectorPort.assessEntities(eq(TENANT), eq(List.of(ENTITY)), eq(NOW)))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(eq(TENANT), any(), eq(ENTITY))).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(eq(TENANT), any())).thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);
        doNothing().when(policies).lockPolicy(eq(TENANT), any());

        var summary = withTx.evaluateTenantPolicies(TENANT, NOW, "scheduler", 50, false);
        assertEquals(2, summary.policiesEvaluated());
        var order = org.mockito.Mockito.inOrder(telemetryPort, tm, policies);
        order.verify(telemetryPort, org.mockito.Mockito.times(2))
                .readLatestForEntities(eq(TENANT), eq(List.of(ENTITY)), any(), eq(NOW));
        order.verify(tm).getTransaction(any());
        order.verify(policies).lockPolicy(TENANT, POLICY);
        verify(tm).commit(status);
    }

    @Test
    void prefetchMissAndTargetDriftDeferWithoutCallingClickHouseInsideFence() {
        AlertPolicyDefinitionV1 def = cpuPolicyDef();
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity e1 = new Entity(ENTITY, TENANT, "server", "app-01", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        Entity e2 = new Entity(UUID.fromString("018f0e0a-0000-7000-8000-000000000e02"), TENANT, "server", "app-02",
                null, null, LifecycleState.ACTIVE, null, null, null, null, null, NOW, NOW, "system", NOW, NOW);

        when(policies.listPolicies(eq(TENANT), eq("ACTIVE"), anyInt(), anyLong())).thenReturn(List.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(e1, e2), 1, 500, 2, false));

        // S1: Prefetch miss (policy absent from snapshot) -> deferred, zero ClickHouse calls inside fence
        var missResult = generationService.evaluateTenantPoliciesWithPrefetched(
                TENANT, NOW, "scheduler", 50, false, new AlertGenerationService.PrefetchedTenantTelemetry(Map.of()));
        assertEquals(0, missResult.summary().policiesEvaluated());
        assertEquals(List.of(POLICY), missResult.deferredPolicyIds());

        // S2: Target-set expansion (prefetched only ENTITY, now e1+e2 exist) -> deferred, zero ClickHouse calls
        var staleSnapshot = new AlertGenerationService.PrefetchedTenantTelemetry(Map.of(
                POLICY, new AlertGenerationService.PrefetchedPolicySnapshot(NOW, java.util.Set.of(ENTITY), Map.of())));
        var driftResult = generationService.evaluateTenantPoliciesWithPrefetched(
                TENANT, NOW, "scheduler", 50, false, staleSnapshot);
        assertEquals(0, driftResult.summary().policiesEvaluated());
        assertEquals(List.of(POLICY), driftResult.deferredPolicyIds());
        verify(telemetryPort, org.mockito.Mockito.never()).readLatestForEntities(any(), any(), any(), any());
    }

    @Test
    void serviceScopedPolicyFiltersToServiceMembersAndFailsClosedWithoutTopology() {
        UUID serviceId = UUID.fromString("018f0e0a-0000-7000-8000-000000005101");
        UUID otherEntity = UUID.fromString("018f0e0a-0000-7000-8000-000000000e02");
        AlertPolicyDefinitionV1 serviceDef = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("SERVICE", serviceId, "cpu.utilization", null, false),
                "CPU",
                ThresholdExprV1.staticExpr("cpu-static", "cpu.utilization",
                        ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")),
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1",
                Map.of());
        AlertPolicy active = new AlertPolicy(POLICY, TENANT, "svc-cpu", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "alice");
        AlertPolicyVersion v1 = new AlertPolicyVersion(POLICY, TENANT, 1, serviceDef, "contract-cpu-v1",
                new byte[]{1, 2}, "ACTIVE", "bt-1", "sh-1", NOW, "alice", NOW);
        Entity member = new Entity(ENTITY, TENANT, "server", "svc-node-1", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        Entity nonMember = new Entity(otherEntity, TENANT, "server", "other-node-2", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(active));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(v1));
        when(entities.list(eq(TENANT), eq(1), anyInt()))
                .thenReturn(new PageResult<>(List.of(member, nonMember), 1, 500, 2, false));

        // S3: Without TopologyDependencyRepository -> fails closed with VALIDATION_FAILED
        DomainException noTopoEx = assertThrows(DomainException.class, () -> generationService.evaluatePolicy(
                TENANT, POLICY, NOW, Map.of(), null, null, "system"));
        assertEquals("VALIDATION_FAILED", noTopoEx.getCode());

        // With TopologyDependencyRepository -> evaluates only service member ENTITY, ignoring otherEntity
        TopologyDependencyRepository topologyRepo = org.mockito.Mockito.mock(TopologyDependencyRepository.class);
        AlertGenerationService wired = new AlertGenerationService(
                tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, null, null, null, topologyRepo, Clock.fixed(NOW, ZoneOffset.UTC));
        when(topologyRepo.listServiceMembers(TENANT, serviceId))
                .thenReturn(List.of(new ServiceMember(serviceId, TENANT, ENTITY, "PRIMARY", 1, NOW)));
        when(collectorPort.assessEntities(eq(TENANT), eq(List.of(ENTITY)), eq(NOW)))
                .thenReturn(Map.of(ENTITY, new CollectorHealthAssessment("HEALTHY", "AGENT_ACTIVE", "agent-1", NOW)));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, "policy:" + POLICY + "|entity:" + ENTITY))
                .thenReturn(Optional.empty());
        when(alertRepo.insertIfNoOpenConflict(any())).thenReturn(true);
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        var res = wired.evaluatePolicy(
                TENANT, POLICY, NOW,
                Map.of(ENTITY, Map.of("cpu.utilization", new MetricSample("cpu.utilization", 95.0, null, 1, NOW, "%"))),
                null, null, "system");
        assertEquals(1, res.evaluatedEntities());
        assertEquals(1, res.alertsCreated());

        // REGION scope fails closed instead of expanding to all tenant entities (H9)
        UUID regionPolicyId = UUID.randomUUID();
        AlertPolicy regionPolicy = new AlertPolicy(
                regionPolicyId, TENANT, "region-bad", "CPU", Map.of(), "ACTIVE", 1, 1L, NOW, NOW, "alice");
        AlertPolicyDefinitionV1 regionDef = new AlertPolicyDefinitionV1(
                "1.0", new SubjectSelectorV1("REGION", UUID.randomUUID(), "cpu.utilization", null, false),
                "CPU", cpuPolicyDef().rootCondition(), null,
                cpuPolicyDef().severityMapping(), cpuPolicyDef().evaluationCadence(), "contract", null);
        when(policies.findPolicy(TENANT, regionPolicyId)).thenReturn(Optional.of(regionPolicy));
        when(policies.findVersion(TENANT, regionPolicyId, 1)).thenReturn(Optional.of(new AlertPolicyVersion(
                regionPolicyId, TENANT, 1, regionDef, "c", new byte[]{1}, "ACTIVE", null, null, NOW, "alice", NOW)));
        DomainException regionErr = assertThrows(DomainException.class,
                () -> wired.evaluatePolicy(TENANT, regionPolicyId, NOW, null, null, null, "system"));
        assertEquals("VALIDATION_FAILED", regionErr.getCode());
    }

    @Test
    void stagedVersionOnActivePolicyAdvancesBacktestShadowActiveWithoutPausingCurrentVersion() {
        AlertPolicyDefinitionV1 defV2 = cpuPolicyDef();
        AlertPolicy activeV1 = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 4L, NOW, NOW, "alice");
        AlertPolicyVersion v2Draft = new AlertPolicyVersion(POLICY, TENANT, 2, defV2, "contract-cpu-v1",
                new byte[]{3, 4}, "DRAFT", null, null, null, null, NOW);
        AlertPolicyVersion v2Backtested = new AlertPolicyVersion(POLICY, TENANT, 2, defV2, "contract-cpu-v1",
                new byte[]{3, 4}, "DRAFT", "bt-v2", null, null, null, NOW);
        AlertPolicyVersion v2Shadowed = new AlertPolicyVersion(POLICY, TENANT, 2, defV2, "contract-cpu-v1",
                new byte[]{3, 4}, "DRAFT", "bt-v2", "sh-v2", null, null, NOW);

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(activeV1));
        when(policies.findVersion(TENANT, POLICY, 2)).thenReturn(Optional.of(v2Draft));
        when(policies.updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 1, 4L, NOW)).thenReturn(1);
        policyService.advanceLifecycle(TENANT, POLICY, 2, "BACKTEST", "bt-v2", 4L, "alice");
        verify(policies).updateVersionRefs(TENANT, POLICY, 2, "bt-v2", null, null, null);
        verify(policies).updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 1, 4L, NOW);

        AlertPolicy activeV1Bump = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 5L, NOW, NOW, "alice");
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(activeV1Bump));
        when(policies.findVersion(TENANT, POLICY, 2)).thenReturn(Optional.of(v2Backtested));
        assertThrows(DomainException.class,
                () -> policyService.advanceLifecycle(TENANT, POLICY, 2, "ACTIVE", null, 5L, "alice"));
        when(policies.updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 1, 5L, NOW)).thenReturn(1);
        policyService.advanceLifecycle(TENANT, POLICY, 2, "SHADOW", "sh-v2", 5L, "alice");
        verify(policies).updateVersionRefs(TENANT, POLICY, 2, "bt-v2", "sh-v2", null, null);
        verify(policies).updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 1, 5L, NOW);

        AlertPolicy activeV1Bump2 = new AlertPolicy(POLICY, TENANT, "cpu-high", "CPU", Map.of(), "ACTIVE", 1, 6L, NOW, NOW, "alice");
        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(activeV1Bump2));
        when(policies.findVersion(TENANT, POLICY, 2)).thenReturn(Optional.of(v2Shadowed));
        when(policies.updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 2, 6L, NOW)).thenReturn(1);
        policyService.advanceLifecycle(TENANT, POLICY, 2, "ACTIVE", null, 6L, "alice");
        verify(policies).updateVersionRefs(TENANT, POLICY, 2, "bt-v2", "sh-v2", NOW, "alice");
        verify(policies).updatePolicyLifecycleWithVersionCheck(TENANT, POLICY, "ACTIVE", 2, 6L, NOW);
    }

    // POC WP-A2R / NOT_CERTIFIED: Platform_22 §6.1.1, §6.1.3–4; a pending breach is not recovery.
    @Test
    void WP_A2R_consecutiveAccumulatingMustNotResolveOpenAlert() {
        assertTemporalRecovery("CONSECUTIVE", 95.0, false);
    }

    @Test
    void WP_A2R_durationAccumulatingMustNotResolveOpenAlert() {
        assertTemporalRecovery("DURATION", 95.0, false);
    }

    @Test
    void WP_A2R_consecutiveGenuinelyClearResolvesOpenAlert() {
        assertTemporalRecovery("CONSECUTIVE", 45.0, true);
    }

    @Test
    void WP_A2R_durationGenuinelyClearResolvesOpenAlert() {
        assertTemporalRecovery("DURATION", 45.0, true);
    }

    private void assertTemporalRecovery(String kind, double value, boolean shouldResolve) {
        ThresholdExprV1 leaf = ThresholdExprV1.staticExpr("a2r-cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
        ThresholdExprV1 root = "CONSECUTIVE".equals(kind)
                ? ThresholdExprV1.consecutive("a2r-streak", leaf, 3, "RESET")
                : ThresholdExprV1.duration("a2r-duration", leaf, 120, "RESET", 0);
        SeverityMappingV1 severity = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");
        AlertPolicyDefinitionV1 definition = new AlertPolicyDefinitionV1(
                "1.0", new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", root, null, severity, new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1", Map.of());
        AlertPolicy policy = new AlertPolicy(POLICY, TENANT, "a2r-cpu", "CPU", Map.of(),
                "ACTIVE", 1, 3L, NOW, NOW, "fixture");
        AlertPolicyVersion version = new AlertPolicyVersion(POLICY, TENANT, 1, definition,
                "contract-cpu-v1", new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "fixture", NOW);
        Entity entity = new Entity(ENTITY, TENANT, "server", "a2r-fixture", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        Instant old = NOW.minusSeconds(900);
        AlertCurrent open = new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a220"),
                TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null,
                List.of(), 1, old, old, "a2r-old-evidence", null, 1L, old, old);
        // A restored or reset evaluator may have zero progress while an earlier alert is still open.
        EvalStateSnapshot initial = EvalStateSnapshot.initial();
        CollectorHealthAssessment collector = new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW);
        Map<String, MetricSample> samples = Map.of("cpu.utilization",
                new MetricSample("cpu.utilization", value, null, 1, NOW, "%"));
        EvaluationContext context = new EvaluationContext(TENANT, ENTITY, NOW, samples, collector, open, initial);
        EvaluationDecision raw = ThresholdEvaluator.evaluateNode(root, context);
        assertEquals(TriState.FALSE, raw.outcome(), "positive fixture control: root returns FALSE");
        assertEquals(shouldResolve, raw.recoveryQualified(), "positive fixture control: raw clear eligibility");
        if (!shouldResolve) {
            assertEquals(1, raw.nextState().consecutiveTrueCount(), "one accumulating breach");
        }

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(policy));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), eq(NOW))).thenReturn(Map.of(ENTITY, collector));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(initial);
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, open.alertKey())).thenReturn(Optional.of(open));
        // The broken path really can persist a resolution; do not make a mock failure hide it.
        org.mockito.Mockito.lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        org.mockito.Mockito.lenient().when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        var summary = generationService.evaluatePolicy(TENANT, POLICY, NOW,
                Map.of(ENTITY, samples), null, null, "fixture");
        assertEquals(shouldResolve ? 1 : 0, summary.alertsResolved(),
                "WP-A2R " + kind + (shouldResolve ? " qualified clear must resolve open alert" : " accumulating breach must not resolve open alert"));
        EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(root, severity, "CPU", context);
        assertEquals(TriState.FALSE, decision.outcome(), "preserve threshold outcome");
        assertEquals(shouldResolve, decision.recoveryQualified(), "WP-A2R " + kind + " recovery qualification");
        if (shouldResolve) {
            ArgumentCaptor<AlertCurrent> captured = ArgumentCaptor.forClass(AlertCurrent.class);
            verify(alertRepo).updateAlertWithExpectedVersion(captured.capture(), eq(open.version()));
            assertEquals(open.alertId(), captured.getValue().alertId());
            assertEquals("RESOLVED", captured.getValue().lifecycleState());
            assertEquals("UP", captured.getValue().semanticState());
        } else {
            verify(alertRepo, org.mockito.Mockito.never()).updateAlertWithExpectedVersion(any(), anyLong());
            verify(evidenceRepo, org.mockito.Mockito.never()).insert(any());
            org.mockito.Mockito.verifyNoInteractions(eventRepo);
        }
    }


    // POC WP-A2N / NOT_CERTIFIED: preserve the distinction between an accumulating
    // temporal breach and qualified recovery through composition (REQ-ALT-010).
    @Test
    void WP_A2N_andConsecutiveAccumulatingMustNotResolve() {
        assertNestedRecovery("AND", "CONSECUTIVE", 95.0, false);
    }

    @Test
    void WP_A2N_orDurationAccumulatingMustNotResolve() {
        assertNestedRecovery("OR", "DURATION", 95.0, false);
    }

    @Test
    void WP_A2N_notConsecutiveAccumulatingMustNotResolve() {
        assertNestedRecovery("NOT", "CONSECUTIVE", 95.0, false);
    }

    @Test
    void WP_A2N_doubleNotConsecutiveAccumulatingMustNotResolve() {
        assertNestedRecovery("DOUBLE_NOT", "CONSECUTIVE", 95.0, false);
    }

    @Test
    void WP_A2N_durationAroundConsecutiveAccumulatingMustNotResolve() {
        assertNestedRecovery("DURATION", "CONSECUTIVE", 95.0, false);
    }

    @Test
    void WP_A2N_consecutiveAroundDurationAccumulatingMustNotResolve() {
        assertNestedRecovery("CONSECUTIVE", "DURATION", 95.0, false);
    }

    @Test
    void WP_A2N_andConsecutiveQualifiedClearResolves() {
        assertNestedRecovery("AND", "CONSECUTIVE", 45.0, true);
    }

    @Test
    void WP_A2N_orDurationQualifiedClearResolves() {
        assertNestedRecovery("OR", "DURATION", 45.0, true);
    }

    @Test
    void WP_A2N_notQualifiedTemporalTrueResolves() {
        assertNestedRecovery("NOT", "QUALIFIED_CONSECUTIVE", 95.0, true);
    }

    private void assertNestedRecovery(String wrapper, String kind, double value, boolean shouldResolve) {
        ThresholdExprV1 leaf = ThresholdExprV1.staticExpr("a2n-cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
        ThresholdExprV1 temporal = switch (kind) {
            case "CONSECUTIVE" -> ThresholdExprV1.consecutive("a2n-streak", leaf, 3, "RESET");
            case "QUALIFIED_CONSECUTIVE" -> ThresholdExprV1.consecutive("a2n-streak", leaf, 1, "RESET");
            case "DURATION" -> ThresholdExprV1.duration("a2n-duration", leaf, 120, "RESET", 0);
            default -> throw new IllegalArgumentException(kind);
        };
        // AND's sibling is TRUE for the accumulating fixture; OR's sibling is
        // qualified FALSE. Thus the pending temporal child is decisive.
        ThresholdExprV1 sibling = ThresholdExprV1.staticExpr("a2n-sibling", "cpu.utilization",
                ComparisonV1.simple("GT", "OR".equals(wrapper) ? 100.0 : 90.0, "%"),
                ComparisonV1.simple("LE", "OR".equals(wrapper) ? 100.0 : 75.0, "%"));
        ThresholdExprV1 root = switch (wrapper) {
            case "AND", "OR" -> ThresholdExprV1.composite("a2n-root", wrapper, List.of(temporal, sibling));
            case "NOT" -> ThresholdExprV1.composite("a2n-root", "NOT", List.of(temporal));
            case "DOUBLE_NOT" -> ThresholdExprV1.composite("a2n-root", "NOT",
                    List.of(ThresholdExprV1.composite("a2n-inner-not", "NOT", List.of(temporal))));
            case "DURATION" -> ThresholdExprV1.duration("a2n-root", temporal, 120, "RESET", 0);
            case "CONSECUTIVE" -> ThresholdExprV1.consecutive("a2n-root", temporal, 3, "RESET");
            default -> throw new IllegalArgumentException(wrapper);
        };
        SeverityMappingV1 severity = new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE");
        AlertPolicyDefinitionV1 definition = new AlertPolicyDefinitionV1(
                "1.0", new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", root, null, severity, new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1", Map.of());
        AlertPolicy policy = new AlertPolicy(POLICY, TENANT, "a2n-cpu", "CPU", Map.of(),
                "ACTIVE", 1, 3L, NOW, NOW, "fixture");
        AlertPolicyVersion version = new AlertPolicyVersion(POLICY, TENANT, 1, definition,
                "contract-cpu-v1", new byte[]{1, 2}, "DRAFT", "bt-1", "sh-1", NOW, "fixture", NOW);
        Entity entity = new Entity(ENTITY, TENANT, "server", "a2n-fixture", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        Instant old = NOW.minusSeconds(900);
        AlertCurrent open = new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a220"),
                TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null,
                List.of(), 1, old, old, "a2n-old-evidence", null, 1L, old, old);
        // A restored or reset evaluator may have zero progress while an earlier alert is still open.
        EvalStateSnapshot initial = EvalStateSnapshot.initial();
        CollectorHealthAssessment collector = new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-1", NOW);
        Map<String, MetricSample> samples = Map.of("cpu.utilization",
                new MetricSample("cpu.utilization", value, null, 1, NOW, "%"));
        EvaluationContext context = new EvaluationContext(TENANT, ENTITY, NOW, samples, collector, open, initial);
        EvaluationDecision child = ThresholdEvaluator.evaluateNode(temporal, context);
        boolean qualifiedTrue = "QUALIFIED_CONSECUTIVE".equals(kind);
        assertEquals(qualifiedTrue ? TriState.TRUE : TriState.FALSE, child.outcome(),
                "fixture: temporal child outcome");
        assertEquals(shouldResolve && !qualifiedTrue, child.recoveryQualified(),
                "fixture: temporal child clear qualification");
        if (!shouldResolve) {
            assertEquals(1, child.nextState().consecutiveTrueCount(), "fixture: one accumulating breach");
        }

        when(policies.findPolicy(TENANT, POLICY)).thenReturn(Optional.of(policy));
        when(policies.findVersion(TENANT, POLICY, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), eq(NOW))).thenReturn(Map.of(ENTITY, collector));
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(initial);
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, open.alertKey())).thenReturn(Optional.of(open));
        // The broken path really can persist a resolution; do not make a mock failure hide it.
        org.mockito.Mockito.lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        org.mockito.Mockito.lenient().when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);

        var summary = generationService.evaluatePolicy(TENANT, POLICY, NOW,
                Map.of(ENTITY, samples), null, null, "fixture");
        assertEquals(shouldResolve ? 1 : 0, summary.alertsResolved(),
                "WP-A2N " + wrapper + "/" + kind + ": only a qualified clear may resolve");
        EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(root, severity, "CPU", context);
        assertEquals("NOT".equals(wrapper) && !qualifiedTrue ? TriState.TRUE : TriState.FALSE,
                decision.outcome(), "preserve normative tri-state outcome");
        assertEquals(shouldResolve, decision.recoveryQualified(), "WP-A2N recovery qualification");
        if (shouldResolve || "NOT".equals(wrapper)) {
            ArgumentCaptor<AlertCurrent> captured = ArgumentCaptor.forClass(AlertCurrent.class);
            verify(alertRepo).updateAlertWithExpectedVersion(captured.capture(), eq(open.version()));
            assertEquals(open.alertId(), captured.getValue().alertId());
            assertEquals(shouldResolve ? "RESOLVED" : "ACKNOWLEDGED", captured.getValue().lifecycleState());
        } else {
            verify(alertRepo, org.mockito.Mockito.never()).updateAlertWithExpectedVersion(any(), anyLong());
            verify(evidenceRepo, org.mockito.Mockito.never()).insert(any());
            org.mockito.Mockito.verifyNoInteractions(eventRepo);
        }
    }

    private static AlertPolicyDefinitionV1 cpuPolicyDef() {
        return new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU",
                ThresholdExprV1.staticExpr(
                        "cpu-static",
                        "cpu.utilization",
                        ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")
                ),
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1",
                Map.of()
        );
    }
}
