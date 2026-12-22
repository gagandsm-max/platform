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
class WpF2FreshnessTest {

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

    @Test void staleClearMustNotResolve() { exercise(NOW.minusSeconds(900), 45.0, false, false); }
    @Test void futureClearMustNotResolve() { exercise(NOW.plusSeconds(60), 45.0, false, false); }
    @Test void missingTimestampMustNotResolve() { exercise(null, 45.0, false, false); }
    @Test void exactFreshnessBoundaryCanResolve() { exercise(NOW.minusSeconds(300), 45.0, true, false); }
    @Test void staleBreachMustNotUpdateOpenAlert() { exercise(NOW.minusSeconds(301), 95.0, false, false); }
    @Test void freshBreachUpdatesOpenAlert() { exercise(NOW.minusSeconds(1), 95.0, false, true); }

    private void exercise(Instant observed, double value, boolean resolve, boolean update) {
        var root = ThresholdExprV1.staticExpr("f2-cpu", "cpu.utilization",
                ComparisonV1.simple("GT", 90.0, "%"), ComparisonV1.simple("LE", 75.0, "%"));
        var def = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", root, null, new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300), "contract-cpu-v1", Map.of());
        var policy = new AlertPolicy(POLICY, TENANT, "f2", "CPU", Map.of(), "ACTIVE", 1, 3L, NOW, NOW, "fixture");
        var version = new AlertPolicyVersion(POLICY, TENANT, 1, def, "contract-cpu-v1",
                new byte[]{1,2}, "ACTIVE", "bt-1", "sh-1", NOW, "fixture", NOW);
        var entity = new Entity(ENTITY, TENANT, "server", "f2", null, null, LifecycleState.ACTIVE,
                null, null, null, null, null, NOW, NOW, "system", NOW, NOW);
        Instant old = NOW.minusSeconds(1800);
        var open = new AlertCurrent(UUID.fromString("018f0e0a-0000-7000-8000-00000000a220"),
                TENANT, "policy:" + POLICY + "|entity:" + ENTITY, ENTITY, POLICY, 1,
                "DEGRADED", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, null, null,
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
                    new com.platform.core.domain.health.EntityTelemetrySnapshot(ENTITY, 1, observed, 1,
                        "sensor-1", "SNMP", Map.of("cpu.utilization", value), Map.of("cpu.utilization", 1), Map.of()))));
        org.mockito.Mockito.lenient().when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenReturn(1);
        org.mockito.Mockito.lenient().when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(1L);
        var result = generationService.evaluatePolicy(TENANT, POLICY, NOW, null, null, null, "fixture");
        assertEquals(resolve ? 1 : 0, result.alertsResolved(), "only fresh clear can resolve");
        if (!resolve && !update) {
            verify(alertRepo, org.mockito.Mockito.never()).updateAlertWithExpectedVersion(any(), anyLong());
            org.mockito.Mockito.verifyNoInteractions(eventRepo, evidenceRepo);
        }
        if (update) assertEquals(1, result.alertsUpdated());
    }
}
