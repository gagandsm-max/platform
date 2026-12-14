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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WpF2MissingPriorObservationTest {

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

    @Test
    void liveAbsentMetricWithStalePriorMustNotResolve() {
        exercise(false);
    }

    @Test
    void scheduledAbsentMetricWithStalePriorMustNotResolve() {
        exercise(true);
    }

    private void exercise(boolean scheduled) {
        // The policy requires a current temperature observation for recovery. Its last authentic
        // observation is 301s old: outside max staleness (300s), inside the MISSING deadline (600s).
        // A fresh unrelated value does not provide current temperature evidence.
        Instant prior = NOW.minusSeconds(301);
        var root = ThresholdExprV1.missing("f2-missing-prior", "temperature", 60, 600);
        var def = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("TENANT", null, "temperature", null, false),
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
        when(policies.loadEvalState(TENANT, POLICY, ENTITY)).thenReturn(EvalStateSnapshot.initial().withLastObserved(prior));
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, open.alertKey())).thenReturn(Optional.of(open));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), eq(NOW))).thenReturn(
                new com.platform.core.domain.health.TelemetryEvidenceBatch(true, Map.of(ENTITY,
                    new com.platform.core.domain.health.EntityTelemetrySnapshot(
                        ENTITY, 1, NOW.minusSeconds(10), 1, "sensor-1", "SNMP",
                        Map.of("other", 10.0), Map.of("other", 1), Map.of(),
                        Map.of("other", NOW.minusSeconds(10))))));
        org.mockito.Mockito.lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        org.mockito.Mockito.lenient().when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);
        int resolved;
        if (scheduled) {
            when(policies.listPolicies(TENANT, "ACTIVE", 10, 0)).thenReturn(List.of(policy));
            when(policies.latestEvalUpdatedAtForPolicy(TENANT, POLICY)).thenReturn(Optional.of(prior));
            var prefetched = generationService.prefetchTenantTelemetry(TENANT, NOW, 10, true);
            var result = generationService.evaluateTenantPoliciesWithPrefetched(TENANT, NOW, "fixture", 10, true, prefetched);
            resolved = result.summary().alertsResolved();
        } else {
            resolved = generationService.evaluatePolicy(TENANT, POLICY, NOW, null, null, null, "fixture").alertsResolved();
        }
        // Fail if a policy was silently skipped or never evaluated.
        verify(policies).saveEvalState(eq(TENANT), eq(POLICY), eq(ENTITY), any(EvalStateSnapshot.class), eq(NOW));
        verify(telemetryPort).readLatestForEntities(eq(TENANT), any(), any(), eq(NOW));
        assertEquals(0, resolved, "an absent metric cannot qualify recovery using only a stale saved timestamp");
        verify(alertRepo, org.mockito.Mockito.never()).updateAlertWithExpectedVersion(any(), anyLong());
        org.mockito.Mockito.verifyNoInteractions(eventRepo, evidenceRepo);
    }
}
