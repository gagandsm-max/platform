package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.platform.core.telemetry.read.ClickHouseTelemetryHealthReader;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Composition rehearsal controls (#452 + #454 + #453 + #450 R4).
 * Verifies:
 * 1) ClickHouseTelemetryHealthReader per-metric timestamps on typed ICMP projections;
 * 2) qualifyDeviceDown explicit recoveryCondition path (including R450-UPGRADE-01 fail-closed NULL watermark);
 * 3) qualifyDeviceDown null recoveryCondition path through hasFreshHealthyRecoveryLeaf.
 */
class Candidate1CompositionRehearsalTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-000000000009");
    private static final Instant T0 = Instant.parse("2026-12-14T10:00:00Z");

    private static CollectorHealthAssessment healthy(Instant at) {
        return new CollectorHealthAssessment(CollectorHealthAssessment.HEALTHY, "sensor-net-01", "Sensor healthy", at);
    }

    private static AlertCurrent openDownAlert(UUID policyId, Instant at) {
        return new AlertCurrent(
                UUID.randomUUID(), TENANT, "policy:" + policyId + "|entity:" + ENTITY, ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "OPEN", null, null, null, List.of(),
                3, at.minusSeconds(60), at, "ev:3", null, 1L, at, at);
    }

    @Test
    void oldHealthyIcmpPlusNewerUnrelatedTelemetryRetainsStaleIcmpTimestampAndDoesNotRecover() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ClickHouseTelemetryHealthReader reader = new ClickHouseTelemetryHealthReader(
                "clickhouse", 8123, "platform_app", "unused", mapper);

        String icmpPayload = mapper.writeValueAsString(Map.of(
                "schemaVersion", 1,
                "status", "COLLECTED",
                "evidence", Map.of(
                        "sent", 3,
                        "received", 3,
                        "packetLossPct", 0.0,
                        "avgRttMicros", 1200
                )
        ));
        String chJsonLines = String.join("\n",
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "icmp.observation@sensor-net-01",
                        "latest_ts", "2026-12-14 09:50:00.000", // T0 - 600s (old healthy ICMP)
                        "latest_value", 1.0,
                        "latest_counter_value", icmpPayload,
                        "latest_quality", 1,
                        "latest_sensor_id", "sensor-net-01",
                        "latest_protocol", "ICMP",
                        "sample_count", 1
                )),
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "cpu.utilization",
                        "latest_ts", "2026-12-14 10:00:00.000", // T0 (newer unrelated telemetry)
                        "latest_value", 22.5,
                        "latest_counter_value", "",
                        "latest_quality", 1,
                        "latest_sensor_id", "agent-01",
                        "latest_protocol", "AGENT",
                        "sample_count", 1
                ))
        );

        Map<UUID, EntityTelemetrySnapshot> parsed = reader.parseSnapshots(chJsonLines);
        EntityTelemetrySnapshot snap = parsed.get(ENTITY);
        Instant oldIcmpTs = T0.minusSeconds(600);
        assertEquals(T0, snap.latestTimestamp());
        assertEquals(oldIcmpTs, snap.metricTimestamps().get("icmp.reachability"),
                "Old healthy ICMP must retain T0-600s per-metric timestamp instead of inheriting cpu.utilization@T0");
        assertEquals(oldIcmpTs, snap.metricTimestamps().get("icmp.reachability@sensor-net-01"));
        assertEquals("sensor-net-01", snap.metricSensors().get("icmp.reachability"));
        assertEquals(T0, snap.metricTimestamps().get("cpu.utilization"));

        TenantService tenants = mock(TenantService.class);
        EntityService entities = mock(EntityService.class);
        AlertPolicyRepository policyRepo = mock(AlertPolicyRepository.class);
        AlertCurrentRepository alertRepo = mock(AlertCurrentRepository.class);
        AlertLifecycleEventRepository eventRepo = mock(AlertLifecycleEventRepository.class);
        EvidenceRefRepository evidenceRepo = mock(EvidenceRefRepository.class);
        TelemetryHealthEvidencePort telemetryPort = mock(TelemetryHealthEvidencePort.class);
        CollectorHealthPort collectorPort = mock(CollectorHealthPort.class);
        MembershipRepository memberships = mock(MembershipRepository.class);
        doNothing().when(tenants).requireExists(TENANT);

        UUID policyId = UUID.randomUUID();
        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        AlertPolicy active = new AlertPolicy(
                policyId, TENANT, DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME, "DEVICE_DOWN",
                Map.of("scopeKind", "TENANT"), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId, TENANT, 1, def, DefaultAvailabilityPolicyService.EVIDENCE_CONTRACT_REF,
                new byte[]{1, 2, 3}, "ACTIVE", "bt-1", "sh-1", T0, "sys", T0);
        Entity entity = new Entity(ENTITY, TENANT, "network_device", "sw-rehearsal", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, T0, T0, "sys", T0, T0);
        String key = "policy:" + policyId + "|entity:" + ENTITY;
        Instant failureAt = T0.minusSeconds(60);
        AtomicReference<AlertCurrent> openRef = new AtomicReference<>(openDownAlert(policyId, failureAt));
        AtomicReference<EvalStateSnapshot> stateRef = new AtomicReference<>(new EvalStateSnapshot(
                3, 0, failureAt.minusSeconds(60), null, TriState.TRUE, failureAt,
                null, 0.0, 1, failureAt.minusSeconds(60), false, failureAt));

        when(policyRepo.findPolicy(TENANT, policyId)).thenReturn(Optional.of(active));
        when(policyRepo.findVersion(TENANT, policyId, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, parsed));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenReturn(Map.of(ENTITY, healthy(T0)));
        when(policyRepo.loadEvalState(TENANT, policyId, ENTITY)).thenAnswer(inv -> stateRef.get());
        doAnswer(inv -> {
            stateRef.set(inv.getArgument(3));
            return null;
        }).when(policyRepo).saveEvalState(eq(TENANT), eq(policyId), eq(ENTITY), any(), any());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, key)).thenAnswer(inv -> Optional.ofNullable(openRef.get()));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(inv -> {
            openRef.set(inv.getArgument(0));
            return 1;
        });

        AlertGenerationService gen = new AlertGenerationService(
                tenants, entities, policyRepo, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        var result = gen.evaluatePolicy(TENANT, policyId, T0, null, null, null, "eval");
        assertEquals(0, result.alertsResolved(),
                "Old healthy ICMP@T0-600s paired with newer cpu.utilization@T0 must NEVER resolve open DOWN");
        assertEquals(0, stateRef.get().consecutiveClearCount());
        assertEquals("OPEN", openRef.get().lifecycleState());
    }

    @Test
    void qualifyDeviceDownExplicitRecoveryConditionPathEnforcesFreshWatermarkAndNullWatermarkFailClosed() {
        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        UUID policyId = UUID.randomUUID();
        AlertCurrent open = openDownAlert(policyId, T0);
        Instant t1 = T0.plusSeconds(30);
        Instant t2 = T0.plusSeconds(60);

        // 1) Legacy/upgraded row with consecutiveClearCount=1 and NULL recoveryLastObservedAt must fail closed as 0 -> becomes 1 (not 2)
        EvalStateSnapshot legacyNullState = new EvalStateSnapshot(
                0, 1, null, null, TriState.FALSE, t1, null, 1.0, 1, T0.minusSeconds(60), false, null);
        EvaluationDecision legacyReplay = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
                ), healthy(t2), open, legacyNullState));
        assertFalse(legacyReplay.recoveryQualified(), "Explicit recoveryCondition must not resolve early on legacy count=1 + NULL watermark");
        assertEquals("DOWN", legacyReplay.semanticState());
        assertEquals(1, legacyReplay.nextState().consecutiveClearCount());
        assertEquals(t1, legacyReplay.nextState().recoveryLastObservedAt());

        // 2) Replaying identical t1 again does not increment (remains 1, still held at DOWN)
        EvaluationDecision sameProofReplay = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2.plusSeconds(15), Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
                ), healthy(t2.plusSeconds(15)), open, legacyReplay.nextState()));
        assertFalse(sameProofReplay.recoveryQualified());
        assertEquals("DOWN", sameProofReplay.semanticState());
        assertEquals(1, sameProofReplay.nextState().consecutiveClearCount());

        // 3) Second fresh healthy observation at t2 > t1 qualifies recovery -> UP
        EvaluationDecision secondFresh = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2.plusSeconds(30), Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t2, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t2, "state")
                ), healthy(t2.plusSeconds(30)), open, sameProofReplay.nextState()));
        assertTrue(secondFresh.recoveryQualified());
        assertEquals("UP", secondFresh.semanticState());
        assertEquals(2, secondFresh.nextState().consecutiveClearCount());
        assertEquals(t2, secondFresh.nextState().recoveryLastObservedAt());
    }

    @Test
    void qualifyDeviceDownNullRecoveryConditionPathEnforcesHasFreshHealthyRecoveryLeaf() {
        ThresholdExprV1 root = DefaultAvailabilityPolicyService.defaultDefinition().rootCondition();
        SeverityMappingV1 sev = DefaultAvailabilityPolicyService.defaultDefinition().severityMapping();
        UUID policyId = UUID.randomUUID();
        AlertCurrent open = openDownAlert(policyId, T0);
        Instant t1 = T0.plusSeconds(30);
        Instant t2 = T0.plusSeconds(60);

        // Prior clear cycle=1 observed at t1; replaying t1 (not strictly after prevObs=t1) fails hasFreshHealthyRecoveryLeaf
        EvalStateSnapshot clearOneAtT1 = new EvalStateSnapshot(
                0, 1, null, null, TriState.FALSE, t1, null, 1.0, 0, t1, false, null);
        EvaluationDecision staleLeafDecision = ThresholdEvaluator.evaluatePolicy(
                root, null, sev, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t2, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
                ), healthy(t2), open, clearOneAtT1));
        assertFalse(staleLeafDecision.recoveryQualified(),
                "Null recoveryCondition must reject stale healthy leaf via hasFreshHealthyRecoveryLeaf");
        assertEquals("DOWN", staleLeafDecision.semanticState());
        assertEquals(1, staleLeafDecision.nextState().consecutiveClearCount());

        // Fresh healthy observations at t2 > t1 satisfy hasFreshHealthyRecoveryLeaf and reach MIN_DOWN_RECOVERY_CYCLES=2
        EvaluationDecision freshLeafDecision = ThresholdEvaluator.evaluatePolicy(
                root, null, sev, "DEVICE_DOWN",
                new EvaluationContext(TENANT, ENTITY, t2.plusSeconds(10), Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t2, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t2, "state")
                ), healthy(t2.plusSeconds(10)), open, staleLeafDecision.nextState()));
        assertTrue(freshLeafDecision.recoveryQualified());
        assertEquals("UP", freshLeafDecision.semanticState());
        assertEquals(2, freshLeafDecision.nextState().consecutiveClearCount());
    }
}
