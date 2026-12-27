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
import com.platform.core.ingestion.icmp.IcmpObservationDecoder;
import com.platform.core.ingestion.icmp.IcmpObservationV1;
import com.platform.core.ingestion.icmp.IcmpQuality;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.telemetry.read.ClickHouseTelemetryHealthReader;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
 * Composition rehearsal controls (#452 + #454 + #453 + #450 R4 + C1-ORACLE-01 fixture fix).
 * Verifies:
 * 1) Decoder-validated typed ICMP envelope preserves projected value 1 / quality 1 and per-metric timestamp/Sensor;
 * 2) Paired stale (age 60s > max 30s) vs fresh (age 0s) evaluation across BOTH qualifyDeviceDown paths
 *    with fresh SNMP failure and newer CPU sample via actual AlertGenerationService.toSamplesMap;
 * 3) qualifyDeviceDown explicit recoveryCondition path (including R450-UPGRADE-01 fail-closed NULL watermark);
 * 4) qualifyDeviceDown null recoveryCondition path through hasFreshHealthyRecoveryLeaf.
 */
class Candidate1CompositionRehearsalTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-000000000009");
    private static final Instant T0 = Instant.parse("2026-12-14T10:00:00Z");
    private static final DateTimeFormatter CH_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneOffset.UTC);

    private static CollectorHealthAssessment healthy(Instant at) {
        return new CollectorHealthAssessment(CollectorHealthAssessment.HEALTHY, "sensor-net-01", "Sensor healthy", at);
    }

    private static AlertCurrent openDownAlert(UUID policyId, Instant at) {
        return new AlertCurrent(
                UUID.randomUUID(), TENANT, "policy:" + policyId + "|entity:" + ENTITY, ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "OPEN", null, null, null, List.of(),
                3, at.minusSeconds(60), at, "ev:3", null, 1L, at, at);
    }

    private static String validGoodIcmpEnvelope(Instant collectedAt) {
        Instant startedAt = collectedAt.minusMillis(100);
        return """
                {
                  "schemaVersion":1,
                  "batchId":"icmp-c1-oracle-01-batch",
                  "recordType":"icmp_observation_v1",
                  "collectedAt":"%s",
                  "sensorId":"sensor-net-01",
                  "tenantId":"%s",
                  "entityId":"%s",
                  "job":{"jobId":"icmp-job-1","assignmentKey":"icmp-assign-1","assignmentVersion":1,"attempt":1},
                  "protocol":"ICMP",
                  "protocolVersion":"4",
                  "operation":"ECHO",
                  "status":"COLLECTED",
                  "quality":"GOOD",
                  "protocolSchemaVersion":1,
                  "protocolPayload":{
                    "schemaVersion":1,
                    "target":"192.0.2.9",
                    "ipVersion":4,
                    "source":"SENSOR_PING_SOCKET",
                    "startedAt":"%s",
                    "completedAt":"%s",
                    "requestedSamples":2,
                    "received":2,
                    "packetLossPct":0.0,
                    "minRttMicros":1200,
                    "avgRttMicros":1500,
                    "maxRttMicros":1800,
                    "samples":[
                      {"sequence":1,"success":true,"rttMicros":1200},
                      {"sequence":2,"success":true,"rttMicros":1800}
                    ]
                  }
                }
                """.formatted(collectedAt, TENANT, ENTITY, startedAt, collectedAt);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MetricSample> actualToSamplesMap(
            EntityTelemetrySnapshot snapshot
    ) throws Exception {
        Method m = AlertGenerationService.class.getDeclaredMethod("toSamplesMap", UUID.class, Map.class);
        m.setAccessible(true);
        Map<UUID, Map<String, MetricSample>> mapped = (Map<UUID, Map<String, MetricSample>>) m.invoke(
                null, TENANT, Map.of(ENTITY, snapshot));
        return mapped.get(ENTITY);
    }

    @Test
    void oldHealthyIcmpPlusNewerUnrelatedTelemetryRetainsStaleIcmpTimestampAndDoesNotRecover() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        IcmpObservationDecoder decoder = new IcmpObservationDecoder(mapper);
        ClickHouseTelemetryHealthReader reader = new ClickHouseTelemetryHealthReader(
                "clickhouse", 8123, "platform_app", "unused", mapper);

        Instant oldIcmpTs = T0.minusSeconds(600);
        String icmpPayload = validGoodIcmpEnvelope(oldIcmpTs);
        IcmpObservationV1 decoded = decoder.decode(icmpPayload);
        assertEquals("COLLECTED", decoded.status());
        assertEquals(IcmpQuality.GOOD, decoded.quality());
        assertEquals(2, decoded.evidence().received());

        String chJsonLines = String.join("\n",
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "icmp.observation@sensor-net-01",
                        "latest_ts", CH_TS.format(oldIcmpTs), // T0 - 600s (old healthy ICMP)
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
                        "latest_ts", CH_TS.format(T0), // T0 (newer unrelated telemetry)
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
        assertEquals(1.0, snap.numericMetrics().get("icmp.reachability"));
        assertEquals(1.0, snap.numericMetrics().get("icmp.reachability@sensor-net-01"));
        assertEquals(1, snap.metricQualities().get("icmp.reachability"));
        assertEquals(1, snap.metricQualities().get("icmp.reachability@sensor-net-01"));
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
    void c1Oracle01ValidIcmpPairedStaleVsFreshRecoveryAcrossBothPaths() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        IcmpObservationDecoder decoder = new IcmpObservationDecoder(mapper);
        ClickHouseTelemetryHealthReader reader = new ClickHouseTelemetryHealthReader(
                "clickhouse", 8123, "platform_app", "unused", mapper);

        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        ThresholdExprV1 icmpGood = ThresholdExprV1.staticExpr(
                "icmp-reachability-good", "icmp.reachability",
                ComparisonV1.simple("EQ", 1.0, "state"), null);
        ThresholdExprV1 explicitIcmpRecovery = ThresholdExprV1.consecutive(
                "icmp-p05-recovery", icmpGood, 2, "RESET");
        UUID policyId = UUID.randomUUID();
        AlertCurrent open = openDownAlert(policyId, T0.minusSeconds(120));
        EvalStateSnapshot oneClear = new EvalStateSnapshot(
                0, 1, null, null, TriState.FALSE, T0.minusSeconds(90), null, 1.0, 1,
                T0.minusSeconds(90), false, T0.minusSeconds(90));
        long maxEvidenceAgeSeconds = 30L;

        // Case A: Stale ICMP (age 60s > maxEvidenceAgeSeconds 30s), fresh SNMP failure @T0, newer CPU @T0
        Instant staleTs = T0.minusSeconds(60);
        String staleEnvelope = validGoodIcmpEnvelope(staleTs);
        assertEquals(IcmpQuality.GOOD, decoder.decode(staleEnvelope).quality());
        String staleLines = String.join("\n",
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "icmp.observation@sensor-net-01",
                        "latest_ts", CH_TS.format(staleTs),
                        "latest_value", 1.0,
                        "latest_counter_value", staleEnvelope,
                        "latest_quality", 1,
                        "latest_sensor_id", "sensor-net-01",
                        "latest_protocol", "ICMP",
                        "sample_count", 1
                )),
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "snmp.reachability",
                        "latest_ts", CH_TS.format(T0),
                        "latest_value", 0.0,
                        "latest_counter_value", "",
                        "latest_quality", 1,
                        "latest_sensor_id", "sensor-net-01",
                        "latest_protocol", "SNMP",
                        "sample_count", 1
                )),
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "cpu.utilization",
                        "latest_ts", CH_TS.format(T0),
                        "latest_value", 35.0,
                        "latest_counter_value", "",
                        "latest_quality", 1,
                        "latest_sensor_id", "agent-01",
                        "latest_protocol", "AGENT",
                        "sample_count", 1
                ))
        );
        EntityTelemetrySnapshot staleSnap = reader.parseSnapshots(staleLines).get(ENTITY);
        assertEquals(1.0, staleSnap.numericMetrics().get("icmp.reachability"));
        assertEquals(1, staleSnap.metricQualities().get("icmp.reachability"));
        assertEquals(staleTs, staleSnap.metricTimestamps().get("icmp.reachability"));
        assertEquals("sensor-net-01", staleSnap.metricSensors().get("icmp.reachability"));
        Map<String, MetricSample> staleSamples = actualToSamplesMap(staleSnap);
        EvaluationContext staleCtx = new EvaluationContext(
                TENANT, ENTITY, T0, staleSamples, healthy(T0), open, oneClear,
                Map.of(), false, false, false, false, maxEvidenceAgeSeconds, true, "HIGH", false);

        EvaluationDecision staleExplicit = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), explicitIcmpRecovery, def.severityMapping(), def.evidenceClass(), staleCtx);
        assertFalse(staleExplicit.recoveryQualified(), "Stale ICMP (60s > max 30s) must NOT qualify explicit recovery");
        assertNotEquals("UP", staleExplicit.semanticState());
        assertNotEquals(2, staleExplicit.nextState().consecutiveClearCount());

        EvaluationDecision staleNull = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), null, def.severityMapping(), def.evidenceClass(), staleCtx);
        assertFalse(staleNull.recoveryQualified(), "Stale ICMP (60s > max 30s) must NOT qualify null-recovery path");
        assertNotEquals("UP", staleNull.semanticState());
        assertNotEquals(2, staleNull.nextState().consecutiveClearCount());

        // Case B: Fresh ICMP (age 0s <= maxEvidenceAgeSeconds 30s), same fresh SNMP failure @T0 and CPU @T0
        String freshEnvelope = validGoodIcmpEnvelope(T0);
        assertEquals(IcmpQuality.GOOD, decoder.decode(freshEnvelope).quality());
        String freshLines = String.join("\n",
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "icmp.observation@sensor-net-01",
                        "latest_ts", CH_TS.format(T0),
                        "latest_value", 1.0,
                        "latest_counter_value", freshEnvelope,
                        "latest_quality", 1,
                        "latest_sensor_id", "sensor-net-01",
                        "latest_protocol", "ICMP",
                        "sample_count", 1
                )),
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "snmp.reachability",
                        "latest_ts", CH_TS.format(T0),
                        "latest_value", 0.0,
                        "latest_counter_value", "",
                        "latest_quality", 1,
                        "latest_sensor_id", "sensor-net-01",
                        "latest_protocol", "SNMP",
                        "sample_count", 1
                )),
                mapper.writeValueAsString(Map.of(
                        "entity_id", ENTITY.toString(),
                        "metric_id", "cpu.utilization",
                        "latest_ts", CH_TS.format(T0),
                        "latest_value", 35.0,
                        "latest_counter_value", "",
                        "latest_quality", 1,
                        "latest_sensor_id", "agent-01",
                        "latest_protocol", "AGENT",
                        "sample_count", 1
                ))
        );
        EntityTelemetrySnapshot freshSnap = reader.parseSnapshots(freshLines).get(ENTITY);
        assertEquals(1.0, freshSnap.numericMetrics().get("icmp.reachability"));
        assertEquals(1, freshSnap.metricQualities().get("icmp.reachability"));
        assertEquals(T0, freshSnap.metricTimestamps().get("icmp.reachability"));
        assertEquals("sensor-net-01", freshSnap.metricSensors().get("icmp.reachability"));
        Map<String, MetricSample> freshSamples = actualToSamplesMap(freshSnap);
        EvaluationContext freshCtx = new EvaluationContext(
                TENANT, ENTITY, T0, freshSamples, healthy(T0), open, oneClear,
                Map.of(), false, false, false, false, maxEvidenceAgeSeconds, true, "HIGH", false);

        EvaluationDecision freshExplicit = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), explicitIcmpRecovery, def.severityMapping(), def.evidenceClass(), freshCtx);
        assertTrue(freshExplicit.recoveryQualified(), "Fresh GOOD ICMP (0s <= max 30s) must qualify explicit recovery");
        assertEquals("UP", freshExplicit.semanticState());
        assertEquals(2, freshExplicit.nextState().consecutiveClearCount());

        EvaluationDecision freshNull = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), null, def.severityMapping(), def.evidenceClass(), freshCtx);
        assertTrue(freshNull.recoveryQualified(), "Fresh GOOD ICMP (0s <= max 30s) must qualify null-recovery path");
        assertEquals("UP", freshNull.semanticState());
        assertEquals(2, freshNull.nextState().consecutiveClearCount());
    }

    @Test
    void qualifyDeviceDownExplicitRecoveryConditionPathEnforcesFreshWatermarkAndNullWatermarkFailClosed() {
        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        UUID policyId = UUID.randomUUID();
        AlertCurrent open = openDownAlert(policyId, T0);
        Instant t1 = T0.plusSeconds(30);
        Instant t2 = T0.plusSeconds(60);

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

        EvaluationDecision sameProofReplay = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2.plusSeconds(15), Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
                ), healthy(t2.plusSeconds(15)), open, legacyReplay.nextState()));
        assertFalse(sameProofReplay.recoveryQualified());
        assertEquals("DOWN", sameProofReplay.semanticState());
        assertEquals(1, sameProofReplay.nextState().consecutiveClearCount());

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
