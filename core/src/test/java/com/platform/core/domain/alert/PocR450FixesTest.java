package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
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
import org.springframework.jdbc.UncategorizedSQLException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for Codex #450 review findings (R450-01 to R450-04).
 */
class PocR450FixesTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e4");
    private static final Instant T0 = Instant.parse("2026-12-14T09:00:00Z");

    private static CollectorHealthAssessment healthy(Instant ts) {
        return new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net-01", ts);
    }

    @Test
    void r450_01_defaultPolicyStartsAsDraftWithoutLiteralRefsAndPromotesViaGovernedLifecycle() {
        TenantService tenants = mock(TenantService.class);
        AlertPolicyRepository repo = mock(AlertPolicyRepository.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        doNothing().when(tenants).requireExists(TENANT);

        AtomicReference<AlertPolicy> storedPolicy = new AtomicReference<>();
        AtomicReference<AlertPolicyVersion> storedVersion = new AtomicReference<>();
        when(repo.findPolicyByName(eq(TENANT), eq(DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME)))
                .thenAnswer(inv -> Optional.ofNullable(storedPolicy.get()));
        when(repo.listPolicies(eq(TENANT), isNull(), anyInt(), anyLong())).thenAnswer(inv ->
                storedPolicy.get() == null ? List.of() : List.of(storedPolicy.get()));
        when(repo.insertPolicyIfAbsent(any())).thenAnswer(inv -> {
            if (storedPolicy.get() != null) {
                return false;
            }
            storedPolicy.set(inv.getArgument(0));
            return true;
        });
        doAnswer(inv -> {
            storedVersion.set(inv.getArgument(0));
            return null;
        }).when(repo).insertVersion(any());
        when(repo.findPolicy(eq(TENANT), any())).thenAnswer(inv -> {
            AlertPolicy p = storedPolicy.get();
            return p != null && p.policyId().equals(inv.getArgument(1)) ? Optional.of(p) : Optional.empty();
        });
        when(repo.findVersion(eq(TENANT), any(), eq(1))).thenAnswer(inv -> {
            AlertPolicyVersion v = storedVersion.get();
            return v != null && v.policyId().equals(inv.getArgument(1)) ? Optional.of(v) : Optional.empty();
        });
        doAnswer(inv -> {
            AlertPolicyVersion v = storedVersion.get();
            if (v != null) {
                storedVersion.set(new AlertPolicyVersion(
                        v.policyId(), v.tenantId(), v.versionNo(), v.definition(), v.evidenceContractRef(),
                        v.contentHash(), v.stateAtCreation(), inv.getArgument(3), inv.getArgument(4),
                        inv.getArgument(5), inv.getArgument(6), v.createdAt()));
            }
            return 1;
        }).when(repo).updateVersionRefs(eq(TENANT), any(), eq(1), any(), any(), any(), any());
        when(repo.updatePolicyLifecycleWithVersionCheck(eq(TENANT), any(), any(), any(), anyLong(), any()))
                .thenAnswer(inv -> {
                    AlertPolicy p = storedPolicy.get();
                    if (p == null || p.version() != inv.getArgument(4, Long.class)) return 0;
                    storedPolicy.set(new AlertPolicy(
                            p.policyId(), p.tenantId(), p.name(), p.evidenceClass(), p.scope(),
                            inv.getArgument(2), inv.getArgument(3), p.version() + 1, p.createdAt(),
                            inv.getArgument(5), p.createdBy()));
                    return 1;
                });

        DefaultAvailabilityPolicyService bootstrap = new DefaultAvailabilityPolicyService(
                tenants, repo, mapper, Clock.fixed(T0, ZoneOffset.UTC));
        AlertPolicy created = bootstrap.ensureDefaultPolicy(TENANT, "lab-setup");

        assertEquals("DRAFT", created.lifecycleState(),
                "Bootstrap must create DRAFT without bypassing governed BACKTEST/SHADOW/ACTIVE promotion");
        AlertPolicyVersion v1 = storedVersion.get();
        assertNotNull(v1);
        assertNull(v1.backtestRef(), "Literal placeholder backtestRef must not be fabricated");
        assertNull(v1.shadowRef(), "Literal placeholder shadowRef must not be fabricated");
        assertNull(v1.activatedAt());
        assertNull(v1.activatedBy());

        AlertPolicyService lifecycle = new AlertPolicyService(tenants, repo, mapper);
        assertThrows(DomainException.class, () ->
                lifecycle.advanceLifecycle(TENANT, created.policyId(), 1, "ACTIVE", "direct-skip", 1L, "lab-op"),
                "Direct promotion DRAFT -> ACTIVE without BACKTEST/SHADOW must fail");

        AlertPolicy backtested = lifecycle.advanceLifecycle(
                TENANT, created.policyId(), 1, "BACKTEST", "lab-backtest-run-01", 1L, "lab-op");
        AlertPolicy shadowed = lifecycle.advanceLifecycle(
                TENANT, created.policyId(), 1, "SHADOW", "lab-shadow-run-01", backtested.version(), "lab-op");
        AlertPolicy active = lifecycle.advanceLifecycle(
                TENANT, created.policyId(), 1, "ACTIVE", null, shadowed.version(), "lab-op");
        assertEquals("ACTIVE", active.lifecycleState());
        assertEquals("lab-backtest-run-01", storedVersion.get().backtestRef());
        assertEquals("lab-shadow-run-01", storedVersion.get().shadowRef());
    }

    @Test
    void r450_02_defaultPolicyRequiresTwoConsecutiveGoodCyclesToRecoverAndResetsOnInterruption() {
        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        assertNotNull(def.recoveryCondition(), "Default policy definition must declare explicit P-05 recoveryCondition");

        UUID policyId = UUID.randomUUID();
        AlertCurrent openDown = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, "lab-op", T0, List.of(),
                3, T0.minusSeconds(90), T0, "ev:3", null, 1L, T0.minusSeconds(90), T0);
        EvalStateSnapshot stateAfter3Fails = new EvalStateSnapshot(
                3, 0, T0.minusSeconds(60), null, TriState.TRUE, T0, null, 0.0, 1, T0.minusSeconds(60), false);

        Instant t1 = T0.plusSeconds(30);
        EvaluationDecision good1 = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t1, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
                ), healthy(t1), openDown, stateAfter3Fails));
        assertEquals(1, good1.nextState().consecutiveClearCount());
        assertFalse(good1.recoveryQualified(),
                "One healthy cycle must NOT qualify recovery when P-05 recoveryCycles=2");

        Instant t2 = T0.plusSeconds(60);
        EvaluationDecision interrupted = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 2, t2, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t2, "state")
                ), healthy(t2), openDown, good1.nextState()));
        assertEquals(0, interrupted.nextState().consecutiveClearCount(),
                "Degraded/UNKNOWN interruption must reset consecutiveClearCount");
        assertFalse(interrupted.recoveryQualified());

        Instant t3 = T0.plusSeconds(90);
        EvaluationDecision postInterruptGood1 = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t3, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t3, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t3, "state")
                ), healthy(t3), openDown, interrupted.nextState()));
        assertEquals(1, postInterruptGood1.nextState().consecutiveClearCount());
        assertFalse(postInterruptGood1.recoveryQualified());

        Instant t4 = T0.plusSeconds(120);
        EvaluationDecision postInterruptGood2 = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t4, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t4, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t4, "state")
                ), healthy(t4), openDown, postInterruptGood1.nextState()));
        assertEquals(2, postInterruptGood2.nextState().consecutiveClearCount());
        assertTrue(postInterruptGood2.recoveryQualified(),
                "Two consecutive fresh GOOD healthy cycles after interruption must qualify P-05 recovery");
        assertEquals("UP", postInterruptGood2.semanticState());
    }

    @Test
    void r450_02b_alertGenerationKeepsOpenDownUntilTwoConsecutiveGoodCycles() {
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
                Map.of("scopeKind", "TENANT"), "ACTIVE", 1, 4L, T0, T0, "lab-op");
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId, TENANT, 1, def, DefaultAvailabilityPolicyService.EVIDENCE_CONTRACT_REF,
                new byte[]{1, 2, 3}, "DRAFT", "bt-1", "sh-1", T0, "lab-op", T0);
        Entity entity = new Entity(ENTITY, TENANT, "network_device", "branch-sw-02", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, T0, T0, "sys", T0, T0);
        String key = "policy:" + policyId + "|entity:" + ENTITY;
        AtomicReference<AlertCurrent> openRef = new AtomicReference<>(new AlertCurrent(
                UUID.randomUUID(), TENANT, key, ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, "lab-op", T0, List.of(),
                3, T0.minusSeconds(90), T0, "evidence:3", null, 1L, T0.minusSeconds(90), T0));
        AtomicReference<EvalStateSnapshot> stateRef = new AtomicReference<>(new EvalStateSnapshot(
                3, 0, T0.minusSeconds(60), null, TriState.TRUE, T0, null, 0.0, 1, T0.minusSeconds(60), false));

        when(policyRepo.findPolicy(TENANT, policyId)).thenReturn(Optional.of(active));
        when(policyRepo.findVersion(TENANT, policyId, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenAnswer(inv -> Map.of(ENTITY, healthy(inv.getArgument(2))));
        when(policyRepo.loadEvalState(TENANT, policyId, ENTITY)).thenAnswer(inv -> stateRef.get());
        doAnswer(inv -> {
            stateRef.set(inv.getArgument(3));
            return null;
        }).when(policyRepo).saveEvalState(eq(TENANT), eq(policyId), eq(ENTITY), any(), any());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, key))
                .thenAnswer(inv -> Optional.ofNullable(openRef.get())
                        .filter(a -> !"RESOLVED".equals(a.lifecycleState())));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(inv -> {
            AlertCurrent next = inv.getArgument(0);
            openRef.set(next);
            return 1;
        });
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(2L);

        AlertGenerationService gen = new AlertGenerationService(
                tenants, entities, policyRepo, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        // 1st healthy cycle -> still ACKNOWLEDGED (clearCount=1 < 2)
        Instant t1 = T0.plusSeconds(30);
        var cycle1 = gen.evaluatePolicy(TENANT, policyId, t1, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
        )), null, null, "eval");
        assertEquals(0, cycle1.alertsResolved());
        assertEquals("ACKNOWLEDGED", openRef.get().lifecycleState());
        assertEquals(1, stateRef.get().consecutiveClearCount());

        // 2nd healthy cycle -> RESOLVED (clearCount=2 >= 2)
        Instant t2 = T0.plusSeconds(60);
        var cycle2 = gen.evaluatePolicy(TENANT, policyId, t2, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t2, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t2, "state")
        )), null, null, "eval");
        assertEquals(1, cycle2.alertsResolved());
        assertEquals("RESOLVED", openRef.get().lifecycleState());
        assertEquals("UP", openRef.get().semanticState());
        assertEquals(2, stateRef.get().consecutiveClearCount());
    }

    @Test
    void r450_02a_interruptionResetsReplayPreservesAndFreshCyclesCompleteRecovery() {
        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        UUID policyId = UUID.randomUUID();
        AlertCurrent openDown = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, "lab-op", T0, List.of(),
                3, T0.minusSeconds(90), T0, "ev:3", null, 1L, T0.minusSeconds(90), T0);
        EvalStateSnapshot state = new EvalStateSnapshot(
                3, 0, T0.minusSeconds(60), null, TriState.TRUE, T0, null, 0.0, 1, T0.minusSeconds(60), false);

        Instant t1 = T0.plusSeconds(30);
        EvaluationDecision good1 = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t1, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
                ), healthy(t1), openDown, state));
        assertEquals(1, good1.nextState().consecutiveClearCount());
        assertFalse(good1.recoveryQualified());

        // Degraded interruption at T0+60 resets clearCount to 0.
        Instant t2 = T0.plusSeconds(60);
        EvaluationDecision interrupted = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 2, t2, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t2, "state")
                ), healthy(t2), openDown, good1.nextState()));
        assertEquals(0, interrupted.nextState().consecutiveClearCount());
        assertFalse(interrupted.recoveryQualified());

        // Post-interruption good #1 at T0+90 -> 1.
        Instant t3 = T0.plusSeconds(90);
        EvaluationDecision postGood1 = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t3, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t3, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t3, "state")
                ), healthy(t3), openDown, interrupted.nextState()));
        assertEquals(1, postGood1.nextState().consecutiveClearCount());
        assertFalse(postGood1.recoveryQualified());

        // Replay of T0+90 at T0+120 -> stays 1, does not resolve, does not reset.
        Instant t4 = T0.plusSeconds(120);
        EvaluationDecision postReplay = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t4, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t3, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t3, "state")
                ), healthy(t4), openDown, postGood1.nextState()));
        assertEquals(1, postReplay.nextState().consecutiveClearCount());
        assertFalse(postReplay.recoveryQualified());

        // Genuinely newer cycle at T0+150 -> 2, recoveryQualified=true.
        Instant t5 = T0.plusSeconds(150);
        EvaluationDecision postGood2 = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t5, Map.of(
                        "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t5, "state"),
                        "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t5, "state")
                ), healthy(t5), openDown, postReplay.nextState()));
        assertEquals(2, postGood2.nextState().consecutiveClearCount());
        assertTrue(postGood2.recoveryQualified());
        assertEquals("UP", postGood2.semanticState());
    }

    @Test
    void r450_03_contentHashMatchesSerializedDefinitionJson() throws Exception {
        TenantService tenants = mock(TenantService.class);
        AlertPolicyRepository repo = mock(AlertPolicyRepository.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        doNothing().when(tenants).requireExists(TENANT);
        when(repo.findPolicyByName(eq(TENANT), eq(DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME)))
                .thenReturn(Optional.empty());
        when(repo.listPolicies(eq(TENANT), isNull(), anyInt(), anyLong())).thenReturn(List.of());
        when(repo.insertPolicyIfAbsent(any())).thenReturn(true);

        DefaultAvailabilityPolicyService bootstrap = new DefaultAvailabilityPolicyService(
                tenants, repo, mapper, Clock.fixed(T0, ZoneOffset.UTC));
        bootstrap.ensureDefaultPolicy(TENANT, "lab-setup");

        ArgumentCaptor<AlertPolicyVersion> verCaptor = ArgumentCaptor.forClass(AlertPolicyVersion.class);
        verify(repo).insertVersion(verCaptor.capture());
        AlertPolicyVersion captured = verCaptor.getValue();
        byte[] expected = MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsString(captured.definition()).getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(expected, captured.contentHash(),
                "Version contentHash must be SHA-256 of serialized AlertPolicyDefinitionV1 JSON");
        assertArrayEquals(AlertPolicyService.hashDefinition(mapper, captured.definition()), captured.contentHash());
    }

    @Test
    void r450_04_existenceCheckAndDuplicateConflictDoNotMissPageTwoOrAbortPostgresTx() {
        TenantService tenants = mock(TenantService.class);
        AlertPolicyRepository repo = mock(AlertPolicyRepository.class);
        doNothing().when(tenants).requireExists(TENANT);

        // Case A: 200 policies on page 1 (including a RETIRED DEVICE_DOWN that must NOT suppress default)
        // and existing default policy on page 2.
        List<AlertPolicy> page1 = new ArrayList<>();
        page1.add(new AlertPolicy(UUID.randomUUID(), TENANT, "retired-dd", "DEVICE_DOWN",
                Map.of(), "RETIRED", 1, 1L, T0, T0, "user"));
        for (int i = 1; i < PageResult.MAX_LIMIT; i++) {
            page1.add(new AlertPolicy(UUID.randomUUID(), TENANT, "other-" + i, "METRIC_THRESHOLD",
                    Map.of(), "ACTIVE", 1, 1L, T0, T0, "user"));
        }
        AlertPolicy existingPage2 = new AlertPolicy(
                UUID.randomUUID(), TENANT, DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME, "DEVICE_DOWN",
                Map.of(), "DRAFT", 1, 1L, T0, T0, "user");

        when(repo.findPolicyByName(eq(TENANT), eq(DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME)))
                .thenReturn(Optional.empty());
        when(repo.listPolicies(eq(TENANT), isNull(), eq(PageResult.MAX_LIMIT), eq(0L))).thenReturn(page1);
        when(repo.listPolicies(eq(TENANT), isNull(), eq(PageResult.MAX_LIMIT), eq((long) PageResult.MAX_LIMIT)))
                .thenReturn(List.of(existingPage2));

        DefaultAvailabilityPolicyService bootstrap = new DefaultAvailabilityPolicyService(
                tenants, repo, Clock.fixed(T0, ZoneOffset.UTC));
        AlertPolicy foundOnPage2 = bootstrap.ensureDefaultPolicy(TENANT, "lab-setup");
        assertEquals(existingPage2.policyId(), foundOnPage2.policyId());
        verify(repo, never()).insertPolicyIfAbsent(any());

        // Case B: Concurrent insert conflict uses ON CONFLICT DO NOTHING (insertPolicyIfAbsent=false)
        // so PostgreSQL tx never aborts (25P02) and subsequent lookup returns winning policy.
        AlertPolicyRepository raceRepo = mock(AlertPolicyRepository.class);
        AlertPolicy winner = new AlertPolicy(
                UUID.randomUUID(), TENANT, DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME, "DEVICE_DOWN",
                Map.of(), "DRAFT", 1, 1L, T0, T0, "other-worker");
        AtomicBoolean txAborted = new AtomicBoolean(false);
        when(raceRepo.findPolicyByName(eq(TENANT), eq(DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME)))
                .thenReturn(Optional.empty())
                .thenAnswer(inv -> {
                    if (txAborted.get()) {
                        throw new UncategorizedSQLException("pg", "SELECT", new SQLException("current transaction is aborted", "25P02"));
                    }
                    return Optional.of(winner);
                });
        when(raceRepo.listPolicies(eq(TENANT), isNull(), eq(PageResult.MAX_LIMIT), eq(0L))).thenReturn(List.of());
        when(raceRepo.insertPolicyIfAbsent(any())).thenReturn(false);

        DefaultAvailabilityPolicyService raceBootstrap = new DefaultAvailabilityPolicyService(
                tenants, raceRepo, Clock.fixed(T0, ZoneOffset.UTC));
        AlertPolicy resolved = raceBootstrap.ensureDefaultPolicy(TENANT, "lab-setup");
        assertEquals(winner.policyId(), resolved.policyId());
        assertFalse(txAborted.get());
        verify(raceRepo, never()).insertPolicy(any());
        verify(raceRepo, never()).insertVersion(any());
    }

    @Test
    void r450_02a_replayAndStaggeredRecoveryDoNotDoubleCountOrDestroyProgress() {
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
                Map.of("scopeKind", "TENANT"), "ACTIVE", 1, 4L, T0, T0, "lab-op");
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId, TENANT, 1, def, DefaultAvailabilityPolicyService.EVIDENCE_CONTRACT_REF,
                new byte[]{1, 2, 3}, "DRAFT", "bt-1", "sh-1", T0, "lab-op", T0);
        Entity entity = new Entity(ENTITY, TENANT, "network_device", "branch-sw-02", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, T0, T0, "sys", T0, T0);
        String key = "policy:" + policyId + "|entity:" + ENTITY;
        AtomicReference<AlertCurrent> openRef = new AtomicReference<>(new AlertCurrent(
                UUID.randomUUID(), TENANT, key, ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, "lab-op", T0, List.of(),
                3, T0.minusSeconds(90), T0, "evidence:3", null, 1L, T0.minusSeconds(90), T0));
        AtomicReference<EvalStateSnapshot> stateRef = new AtomicReference<>(new EvalStateSnapshot(
                3, 0, T0.minusSeconds(60), null, TriState.TRUE, T0, null, 0.0, 1, T0.minusSeconds(60), false));

        when(policyRepo.findPolicy(TENANT, policyId)).thenReturn(Optional.of(active));
        when(policyRepo.findVersion(TENANT, policyId, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenAnswer(inv -> Map.of(ENTITY, healthy(inv.getArgument(2))));
        when(policyRepo.loadEvalState(TENANT, policyId, ENTITY)).thenAnswer(inv -> stateRef.get());
        doAnswer(inv -> {
            stateRef.set(inv.getArgument(3));
            return null;
        }).when(policyRepo).saveEvalState(eq(TENANT), eq(policyId), eq(ENTITY), any(), any());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, key))
                .thenAnswer(inv -> Optional.ofNullable(openRef.get())
                        .filter(a -> !"RESOLVED".equals(a.lifecycleState())));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(inv -> {
            openRef.set(inv.getArgument(0));
            return 1;
        });
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(2L);

        AlertGenerationService gen = new AlertGenerationService(
                tenants, entities, policyRepo, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        // 1st genuine healthy cycle at T0+30 -> clearCount=1, still ACKNOWLEDGED
        Instant t1 = T0.plusSeconds(30);
        var cycle1 = gen.evaluatePolicy(TENANT, policyId, t1, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
        )), null, null, "eval");
        assertEquals(0, cycle1.alertsResolved());
        assertEquals(1, stateRef.get().consecutiveClearCount());
        assertEquals(t1, stateRef.get().lastObservedAt());

        // Replay at T0+60 carrying the exact same T0+30 observations -> MUST NOT increment or reset clearCount
        Instant t2Replay = T0.plusSeconds(60);
        var replay = gen.evaluatePolicy(TENANT, policyId, t2Replay, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
        )), null, null, "eval");
        assertEquals(0, replay.alertsResolved(), "Replayed T0+30 observations must not resolve alert");
        assertEquals("ACKNOWLEDGED", openRef.get().lifecycleState());
        assertEquals(1, stateRef.get().consecutiveClearCount(),
                "Replay must neither increment clearCount to 2 nor reset genuine progress to 0");
        assertEquals(t1, stateRef.get().lastObservedAt());

        // Staggered partial update: snmp advances to T0+75 while icmp is still stale @ T0+30 -> cannot resolve yet
        Instant t3Snmp = T0.plusSeconds(75);
        var staggered = gen.evaluatePolicy(TENANT, policyId, t3Snmp, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t3Snmp, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
        )), null, null, "eval");
        assertEquals(0, staggered.alertsResolved());
        assertEquals(1, stateRef.get().consecutiveClearCount());
        assertEquals(t1, stateRef.get().recoveryLastObservedAt(),
                "Unconsumed partial cycle must not advance recovery-owned watermark past stale corroborator");
        assertEquals(t3Snmp, stateRef.get().lastObservedAt(),
                "Root firing watermark remains coherent while recovery-owned watermark stays at t1");

        // Completing cycle 2 with fresh icmp @ T0+90 while keeping snmp @ T0+75 -> clears & resolves
        Instant t4Icmp = T0.plusSeconds(90);
        var cycle2 = gen.evaluatePolicy(TENANT, policyId, t4Icmp, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t3Snmp, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t4Icmp, "state")
        )), null, null, "eval");
        assertEquals(1, cycle2.alertsResolved());
        assertEquals("RESOLVED", openRef.get().lifecycleState());
        assertEquals("UP", openRef.get().semanticState());
        assertEquals(2, stateRef.get().consecutiveClearCount());
    }

    @Test
    void r450_02b_unsupportedRecoveryConditionFailsClosedWithoutBorrowingFireClock() {
        ThresholdExprV1 durationFire = ThresholdExprV1.duration(
                "fire-dur",
                ThresholdExprV1.staticExpr("cpu-fire", "cpu.utilization",
                        ComparisonV1.simple("GT", 80.0, "%"), null),
                120, "PAUSE", 60);
        ThresholdExprV1 durationRecovery = ThresholdExprV1.duration(
                "rec-dur",
                ThresholdExprV1.staticExpr("cpu-rec", "cpu.utilization",
                        ComparisonV1.simple("LE", 70.0, "%"), null),
                120, "RESET", 0);

        AlertPolicyDefinitionV1 invalidDef = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU",
                durationFire,
                durationRecovery,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90),
                "contract-cpu-v1",
                Map.of());
        DomainException rejected = assertThrows(DomainException.class,
                () -> AlertPolicyValidator.validateOrThrow(TENANT, invalidDef),
                "DURATION recovery_condition has no independent V1 recovery clock and must fail validation");
        assertEquals("VALIDATION_FAILED", rejected.getCode());

        // Even if ThresholdEvaluator is invoked directly, it must fail closed rather than borrow conditionStartedAt.
        AlertCurrent openAlert = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, UUID.randomUUID(), 1,
                "DEGRADED", "CRITICAL", "HIGH", "OPEN", null, null, null, List.of(),
                1, T0.minusSeconds(300), T0, "ev:1", null, 1L, T0.minusSeconds(300), T0);
        EvalStateSnapshot oldFireState = new EvalStateSnapshot(
                3, 0, T0.minusSeconds(300), null, TriState.TRUE, T0, null, 95.0, 0, null, false);
        Instant t1 = T0.plusSeconds(30);
        EvaluationDecision dec = ThresholdEvaluator.evaluatePolicy(
                durationFire, durationRecovery, invalidDef.severityMapping(), invalidDef.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t1,
                        Map.of("cpu.utilization", new MetricSample("cpu.utilization", 20.0, null, 1, t1, "%")),
                        healthy(t1), openAlert, oldFireState));
        assertFalse(dec.recoveryQualified(),
                "Unsupported DURATION recovery must never borrow fire conditionStartedAt to immediately qualify recovery");
        assertEquals(0, dec.nextState().consecutiveClearCount());
    }

    @Test
    void r450_02aR3_separateFireAndRecoveryClocksDoNotDoubleCountOnReplay() throws Exception {
        ThresholdExprV1 rootSnmp = ThresholdExprV1.staticExpr(
                "snmp-down", "snmp.reachability",
                ComparisonV1.simple("EQ", 0.0, "state"),
                ComparisonV1.simple("EQ", 1.0, "state"));
        ThresholdExprV1 recIcmp = ThresholdExprV1.consecutive(
                "icmp-clear-2",
                ThresholdExprV1.staticExpr("icmp-up", "icmp.reachability",
                        ComparisonV1.simple("EQ", 1.0, "state"), null),
                2, "SKIP");
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN",
                rootSnmp,
                recIcmp,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90),
                "contract-v1",
                Map.of());
        AlertPolicyValidator.validateOrThrow(TENANT, def);

        UUID policyId = UUID.randomUUID();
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

        AlertPolicy active = new AlertPolicy(
                policyId, TENANT, "snmp-fire-icmp-rec", "DEVICE_DOWN",
                Map.of("scopeKind", "TENANT"), "ACTIVE", 1, 1L, T0, T0, "lab-op");
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId, TENANT, 1, def, "contract-v1",
                new byte[]{1, 2, 3}, "ACTIVE", "bt-1", "sh-1", T0, "lab-op", T0);
        Entity entity = new Entity(ENTITY, TENANT, "network_device", "sw-sep-clock", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, T0, T0, "sys", T0, T0);
        String key = "policy:" + policyId + "|entity:" + ENTITY;
        AtomicReference<AlertCurrent> openRef = new AtomicReference<>(new AlertCurrent(
                UUID.randomUUID(), TENANT, key, ENTITY, policyId, 1,
                "DEGRADED", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, "lab-op", T0, List.of(),
                2, T0.minusSeconds(60), T0, "evidence:2", null, 1L, T0.minusSeconds(60), T0));
        AtomicReference<EvalStateSnapshot> stateRef = new AtomicReference<>(new EvalStateSnapshot(
                2, 0, T0.minusSeconds(30), null, TriState.TRUE, T0, null, 0.0, 1, T0.minusSeconds(30), false));

        when(policyRepo.findPolicy(TENANT, policyId)).thenReturn(Optional.of(active));
        when(policyRepo.findVersion(TENANT, policyId, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenAnswer(inv -> Map.of(ENTITY, healthy(inv.getArgument(2))));
        when(policyRepo.loadEvalState(TENANT, policyId, ENTITY)).thenAnswer(inv -> stateRef.get());
        doAnswer(inv -> {
            stateRef.set(inv.getArgument(3));
            return null;
        }).when(policyRepo).saveEvalState(eq(TENANT), eq(policyId), eq(ENTITY), any(), any());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, key))
                .thenAnswer(inv -> Optional.ofNullable(openRef.get())
                        .filter(a -> !"RESOLVED".equals(a.lifecycleState())));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(inv -> {
            openRef.set(inv.getArgument(0));
            return 1;
        });
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(2L);

        AlertGenerationService gen = new AlertGenerationService(
                tenants, entities, policyRepo, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        // Cycle 1: snmp @ T0+30, icmp @ T0+31 (normal 1s skew across independent inputs), evaluated at T0+31
        Instant snmpT1 = T0.plusSeconds(30);
        Instant icmpT1 = T0.plusSeconds(31);
        var cycle1 = gen.evaluatePolicy(TENANT, policyId, icmpT1, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, snmpT1, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, icmpT1, "state")
        )), null, null, "eval");
        assertEquals(0, cycle1.alertsResolved());
        assertEquals(1, stateRef.get().consecutiveClearCount());

        // Cycle 2 at T0+61 replays identical snmp @ T0+30 and icmp @ T0+31 -> MUST NOT count a second time!
        Instant evalT2 = T0.plusSeconds(61);
        var replay = gen.evaluatePolicy(TENANT, policyId, evalT2, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, snmpT1, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, icmpT1, "state")
        )), null, null, "eval");
        assertEquals(0, replay.alertsResolved(),
                "Replayed ICMP@T0+31 must not count twice even when fire input is SNMP@T0+30");
        assertEquals("ACKNOWLEDGED", openRef.get().lifecycleState());
        assertEquals(1, stateRef.get().consecutiveClearCount());

        // Cycle 3 at T0+91 with genuine fresh icmp @ T0+91 -> clears & resolves
        Instant snmpT3 = T0.plusSeconds(90);
        Instant icmpT3 = T0.plusSeconds(91);
        var cycle2 = gen.evaluatePolicy(TENANT, policyId, icmpT3, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, snmpT3, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, icmpT3, "state")
        )), null, null, "eval");
        assertEquals(1, cycle2.alertsResolved());
        assertEquals("RESOLVED", openRef.get().lifecycleState());
    }

    @Test
    void r450_02bR3_validatorAndRuntimeShareExactSupportedRecoveryPredicate() {
        ThresholdExprV1 root = ThresholdExprV1.staticExpr(
                "snmp-down", "snmp.reachability",
                ComparisonV1.simple("EQ", 0.0, "state"),
                ComparisonV1.simple("EQ", 1.0, "state"));
        ThresholdExprV1 nestedConsecutiveInComposite = ThresholdExprV1.composite(
                "rec-nested-and",
                "AND",
                List.of(
                        ThresholdExprV1.consecutive(
                                "rec-inner-consec",
                                ThresholdExprV1.staticExpr("a", "snmp.reachability",
                                        ComparisonV1.simple("EQ", 1.0, "state"), null),
                                2, "SKIP"),
                        ThresholdExprV1.staticExpr("b", "icmp.reachability",
                                ComparisonV1.simple("EQ", 1.0, "state"), null)));
        assertFalse(ThresholdEvaluator.isSupportedRecoveryCondition(nestedConsecutiveInComposite),
                "Runtime predicate rejects CONSECUTIVE nested inside COMPOSITE");

        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "snmp.reachability", null, false),
                "DEVICE_DOWN",
                root,
                nestedConsecutiveInComposite,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90),
                "contract-v1",
                Map.of());
        DomainException rejected = assertThrows(DomainException.class,
                () -> AlertPolicyValidator.validateOrThrow(TENANT, def),
                "Validator must reject AND(CONSECUTIVE(...), ...) identically to ThresholdEvaluator");
        assertEquals("VALIDATION_FAILED", rejected.getCode());
    }

    @Test
    void r450_02cR3_withheldRecoveryPreservesRateCounterValueAndObservedTimestamp() {
        ThresholdExprV1 rateRoot = ThresholdExprV1.rate(
                "octets-rate", "ifInOctets",
                ComparisonV1.simple("GT", 100.0, "B/s"), 10);
        ThresholdExprV1 icmpRec = ThresholdExprV1.consecutive(
                "icmp-clear-2",
                ThresholdExprV1.staticExpr("icmp-up", "icmp.reachability",
                        ComparisonV1.simple("EQ", 1.0, "state"), null),
                2, "SKIP");
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "ifInOctets", null, false),
                "INTERFACE_SATURATION",
                rateRoot,
                icmpRec,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90),
                "contract-v1",
                Map.of());
        AlertPolicyValidator.validateOrThrow(TENANT, def);

        // Baseline T0-60 -> spike T0-30 (open DOWN) -> calm T0 + first fresh icmp@T0 (clearCount=1)
        Instant tMinus60 = T0.minusSeconds(60);
        Instant tMinus30 = T0.minusSeconds(30);
        EvalStateSnapshot s0 = EvalStateSnapshot.initial();
        s0 = ThresholdEvaluator.evaluatePolicy(rateRoot, icmpRec, def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, tMinus60,
                        Map.of("ifInOctets", new MetricSample("ifInOctets", null, "0", 1, tMinus60, "B")),
                        healthy(tMinus60), null, s0)).nextState();
        EvaluationDecision spike = ThresholdEvaluator.evaluatePolicy(rateRoot, icmpRec, def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, tMinus30,
                        Map.of("ifInOctets", new MetricSample("ifInOctets", null, "10000", 1, tMinus30, "B")),
                        healthy(tMinus30), null, s0));
        assertEquals(TriState.TRUE, spike.outcome());
        AlertCurrent openAlert = new AlertCurrent(
                UUID.randomUUID(), TENANT, "k", ENTITY, UUID.randomUUID(), 1,
                "DEGRADED", "CRITICAL", "HIGH", "OPEN", null, null, null, List.of(),
                1, tMinus30, tMinus30, "ev:1", null, 1L, tMinus30, tMinus30);

        EvaluationDecision good1 = ThresholdEvaluator.evaluatePolicy(rateRoot, icmpRec, def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, T0,
                        Map.of(
                                "ifInOctets", new MetricSample("ifInOctets", null, "10000", 1, T0, "B"),
                                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, T0, "state")),
                        healthy(T0), openAlert, spike.nextState()));
        assertFalse(good1.recoveryQualified());
        assertEquals(1, good1.nextState().consecutiveClearCount());
        assertEquals("10000", good1.nextState().lastCounterValue());
        assertEquals(T0, good1.nextState().lastObservedAt());

        // Replay stale icmp@T0 alongside NEW ifInOctets=10030 @ T0+30 (1 B/s <= 100)
        Instant t1 = T0.plusSeconds(30);
        EvaluationDecision withheld = ThresholdEvaluator.evaluatePolicy(rateRoot, icmpRec, def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t1,
                        Map.of(
                                "ifInOctets", new MetricSample("ifInOctets", null, "10030", 1, t1, "B"),
                                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, T0, "state")),
                        healthy(t1), openAlert, good1.nextState()));
        assertFalse(withheld.recoveryQualified(), "Replayed ICMP@T0 must not advance recovery");
        assertEquals(1, withheld.nextState().consecutiveClearCount());
        assertEquals("10030", withheld.nextState().lastCounterValue(),
                "New counter sample must be retained coherently");
        assertEquals(t1, withheld.nextState().lastObservedAt(),
                "Withheld recovery must NOT overwrite RATE lastObservedAt=T0+30 with T0");

        // Subsequent RATE cycle @ T0+60 with +3000B must compute 3000/30s = 100.0 B/s (not 3000/60s = 50.0)
        Instant t2 = T0.plusSeconds(60);
        EvaluationDecision nextRate = ThresholdEvaluator.evaluatePolicy(rateRoot, icmpRec, def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2,
                        Map.of(
                                "ifInOctets", new MetricSample("ifInOctets", null, "13030", 1, t2, "B"),
                                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t2, "state")),
                        healthy(t2), openAlert, withheld.nextState()));
        assertEquals(100.0, nextRate.measuredValue(), 1e-6);
        assertTrue(nextRate.recoveryQualified());
    }

    @Test
    void r450_upgrade01_nullRecoveryWatermarkWithLegacyClearCountFailsClosedAsZero() {
        AlertPolicyDefinitionV1 def = DefaultAvailabilityPolicyService.defaultDefinition();
        UUID policyId = UUID.randomUUID();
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

        AlertPolicy active = new AlertPolicy(
                policyId, TENANT, DefaultAvailabilityPolicyService.DEFAULT_POLICY_NAME, "DEVICE_DOWN",
                Map.of("scopeKind", "TENANT"), "ACTIVE", 1, 1L, T0, T0, "sys");
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId, TENANT, 1, def, DefaultAvailabilityPolicyService.EVIDENCE_CONTRACT_REF,
                new byte[]{1, 2, 3}, "ACTIVE", "bt-1", "sh-1", T0, "sys", T0);
        Entity entity = new Entity(ENTITY, TENANT, "network_device", "sw-upgrade", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, T0, T0, "sys", T0, T0);
        String key = "policy:" + policyId + "|entity:" + ENTITY;
        Instant t1 = T0.plusSeconds(30);
        AtomicReference<AlertCurrent> openRef = new AtomicReference<>(new AlertCurrent(
                UUID.randomUUID(), TENANT, key, ENTITY, policyId, 1,
                "DOWN", "CRITICAL", "HIGH", "ACKNOWLEDGED", null, "lab-op", T0, List.of(),
                3, T0.minusSeconds(60), T0, "evidence:3", null, 1L, T0.minusSeconds(60), T0));
        // Upgraded pre-V040 row: legacy consecutiveClearCount=1 alongside recoveryLastObservedAt=null.
        AtomicReference<EvalStateSnapshot> stateRef = new AtomicReference<>(new EvalStateSnapshot(
                0, 1, null, null, TriState.FALSE, t1, null, 1.0, 1, T0.minusSeconds(60), false, null));

        when(policyRepo.findPolicy(TENANT, policyId)).thenReturn(Optional.of(active));
        when(policyRepo.findVersion(TENANT, policyId, 1)).thenReturn(Optional.of(version));
        when(entities.list(eq(TENANT), eq(1), anyInt())).thenReturn(new PageResult<>(List.of(entity), 1, 500, 1, false));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenAnswer(inv -> Map.of(ENTITY, healthy(inv.getArgument(2))));
        when(policyRepo.loadEvalState(TENANT, policyId, ENTITY)).thenAnswer(inv -> stateRef.get());
        doAnswer(inv -> {
            stateRef.set(inv.getArgument(3));
            return null;
        }).when(policyRepo).saveEvalState(eq(TENANT), eq(policyId), eq(ENTITY), any(), any());
        when(alertRepo.findOpenByTenantAndKeyForUpdate(TENANT, key))
                .thenAnswer(inv -> Optional.ofNullable(openRef.get())
                        .filter(a -> !"RESOLVED".equals(a.lifecycleState())));
        when(alertRepo.updateAlertWithExpectedVersion(any(), anyLong())).thenAnswer(inv -> {
            openRef.set(inv.getArgument(0));
            return 1;
        });
        when(eventRepo.nextSeqForAlert(eq(TENANT), any())).thenReturn(2L);

        AlertGenerationService gen = new AlertGenerationService(
                tenants, entities, policyRepo, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, Clock.fixed(T0, ZoneOffset.UTC));

        // 1) Replay proof at t1 (T0+30) on legacy count=1 + NULL recovery_last_observed_at MUST treat count as 0 (becomes 1, not 2, no early resolve)
        Instant t2 = T0.plusSeconds(60);
        var replayAfterNull = gen.evaluatePolicy(TENANT, policyId, t2, Map.of(ENTITY, Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", 1.0, null, 1, t1, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", 1.0, null, 1, t1, "state")
        )), null, null, "eval");
        assertEquals(0, replayAfterNull.alertsResolved(),
                "Legacy clearCount=1 alongside NULL recovery_last_observed_at must be treated as 0 (count becomes 1, not 2)");
        assertEquals(1, stateRef.get().consecutiveClearCount());
        assertEquals(t1, stateRef.get().recoveryLastObservedAt());

        // 2) Direct ThresholdEvaluator check: replay/stale or UNKNOWN/collector on count=1+null resets to 0
        EvalStateSnapshot staleReplayState = new EvalStateSnapshot(
                0, 1, null, null, TriState.FALSE, t1, null, 1.0, 1, T0.minusSeconds(60), false, null);
        EvaluationDecision collectorBlocked = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2, Map.of(),
                        new CollectorHealthAssessment(CollectorHealthAssessment.OFFLINE, "s1", "offline", t2),
                        openRef.get(), staleReplayState));
        assertEquals(0, collectorBlocked.nextState().consecutiveClearCount());
        assertFalse(collectorBlocked.recoveryQualified());

        EvaluationDecision unknownSkipped = ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(),
                new EvaluationContext(TENANT, ENTITY, t2, Map.of(), healthy(t2), openRef.get(), staleReplayState));
        assertEquals(0, unknownSkipped.nextState().consecutiveClearCount());
        assertFalse(unknownSkipped.recoveryQualified());
    }
}
