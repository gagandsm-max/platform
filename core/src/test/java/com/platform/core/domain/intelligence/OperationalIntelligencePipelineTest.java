package com.platform.core.domain.intelligence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthDataQuality;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertGenerationService;
import com.platform.core.domain.alert.AlertGenerationService.PolicyEvaluationSummary;
import com.platform.core.domain.alert.AlertGenerationService.TenantEvaluationSummary;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentCorrelationService;
import com.platform.core.domain.incident.RcaEngineService;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.intelligence.OperationalIntelligencePipelineService.PipelineCycleResult;
import com.platform.core.domain.reporting.ReportObligation;
import com.platform.core.domain.reporting.ReportRun;
import com.platform.core.domain.reporting.ReportingService;
import com.platform.core.domain.reporting.ReportingService.ReportRunExecution;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.ingestion.ClickHouseClient;
import com.platform.core.ingestion.ClickHouseTelemetryConsumer;
import com.platform.core.ingestion.IngestionMetrics;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.OperationalIntelligencePipelineRepository;
import com.platform.core.persistence.ReportRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.support.Acknowledgment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OperationalIntelligencePipelineTest {

    private static final UUID TENANT_A = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ENTITY_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000e01");
    private static final UUID POLICY_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f001");
    private static final UUID ALERT_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000a001");
    private static final UUID INC_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000d001");
    private static final UUID DEF_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f101");
    private static final UUID OB_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f201");
    private static final Instant NOW = Instant.parse("2026-12-07T14:00:00Z");

    @Mock private TenantService tenants;
    @Mock private OperationalIntelligencePipelineRepository pipelineRepo;
    @Mock private AlertGenerationService alertGeneration;
    @Mock private IncidentCorrelationService incidentCorrelation;
    @Mock private IncidentRepository incidentRepo;
    @Mock private RcaEngineService rcaEngine;
    @Mock private HealthQueryService healthQueries;
    @Mock private ReportRepository reportRepo;
    @Mock private ReportingService reportingService;

    private OperationalIntelligencePipelineService pipeline;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(pipelineRepo.executeFencedCycle(any(), any(), any()))
                .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(2)).get());
        pipeline = new OperationalIntelligencePipelineService(
                tenants, pipelineRepo, alertGeneration, incidentCorrelation, incidentRepo,
                rcaEngine, healthQueries, reportRepo, reportingService,
                "core-node-01", 20, 50, 25, Duration.ofSeconds(90), Duration.ofSeconds(10),
                Clock.fixed(NOW, ZoneOffset.UTC),
                new DirectExecutorService()
        );
    }

    @Test void catchupFailurePreservesRetryAndDoesNotBlockPendingTelemetry() {
        when(pipelineRepo.listActiveTenantsAfter(org.mockito.ArgumentMatchers.nullable(UUID.class),anyInt())).thenThrow(new IllegalStateException("transient database outage"));
        pipeline.onTelemetryPersisted(TENANT_A,NOW);
        verify(pipelineRepo).recordTelemetryArrival(TENANT_A,NOW,NOW);
        // Failed scan is not acknowledged; a later tick attempts the same bounded catch-up.
        pipeline.drainTelemetryTriggers();
        verify(pipelineRepo,org.mockito.Mockito.atLeast(2)).listActiveTenantsAfter(org.mockito.ArgumentMatchers.nullable(UUID.class),anyInt());
        assertEquals(2L, pipeline.getSelfObservabilitySnapshot().get("catchupDeferredCount"));
    }

    @Test
    void telemetryArrivalDrivesEndToEndEvaluationCorrelationRcaAndScheduledReporting() throws Exception {
        doNothing().when(tenants).requireExists(TENANT_A);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any())).thenReturn(true);
        when(pipelineRepo.completeCycle(
                eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"),
                eq(NOW), eq("SUCCEEDED"), eq(null), eq(1), eq(1), eq(1), eq(1), eq(1))).thenReturn(1);

        AlertCurrent alert = new AlertCurrent(
                ALERT_1, TENANT_A, "policy:" + POLICY_1 + "|entity:" + ENTITY_1, ENTITY_1, POLICY_1, 1,
                "DEGRADED", "CRITICAL", "HIGH", "NEW", null, null, null, List.of(),
                1, NOW, NOW, "evidence:1", null, 1L, NOW, NOW);
        when(alertGeneration.evaluateTenantPolicies(TENANT_A, NOW, "op-intel-scheduler", 50, false))
                .thenReturn(new TenantEvaluationSummary(
                        TENANT_A, 1, 1, 0, 0,
                        List.of(new PolicyEvaluationSummary(POLICY_1, 1, 1, 1, 0, 0, List.of(alert)))));

        Incident inc = new Incident(
                INC_1, TENANT_A, "root:" + ENTITY_1, "Correlated incident", "OPEN", "P1",
                null, Map.of(), "PENDING", "NONE", NOW, null, null, null, 1L, NOW, NOW);
        when(incidentCorrelation.correlateOpenAlerts(TENANT_A, "op-intel-scheduler")).thenReturn(List.of(inc));
        when(incidentRepo.listByTenant(eq(TENANT_A), any(), any(), any(), eq(25), eq(0L))).thenReturn(List.of(inc));
        when(rcaEngine.evaluateIncidentRca(TENANT_A, INC_1, "op-intel-scheduler")).thenReturn(new RcaRevision(
                UUID.randomUUID(), TENANT_A, 1, "CONCLUDED", Map.of("entityId", ENTITY_1.toString()), "HIGH",
                List.of(), List.of("evidence:1"), List.of(), List.of(), List.of(),
                "ag-deterministic-rca-1.0", "rules-p22-v1", new byte[]{1}, NOW));
        when(healthQueries.summary(TENANT_A, null, null, null, null, null))
                .thenReturn(new HealthSummaryDto(
                        TENANT_A.toString(), "DEGRADED", Map.of("DEGRADED", 1L), List.of(),
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));

        ReportObligation ob = new ReportObligation(
                OB_1, TENANT_A, DEF_1, "FREQ=DAILY", "UTC", List.of(), "ARTIFACT_ONLY",
                "ACTIVE", "alice", 1L, NOW, NOW);
        when(reportRepo.listObligations(TENANT_A, PageResult.MAX_LIMIT, 0L)).thenReturn(List.of(ob));
        Instant dayBucket = Instant.parse("2026-12-07T00:00:00Z");
        when(reportRepo.findRunByObligationAndPlannedAt(TENANT_A, OB_1, dayBucket)).thenReturn(Optional.empty());
        when(reportingService.executeScheduledOccurrence(TENANT_A, ob, dayBucket, "op-intel-scheduler"))
                .thenReturn(Optional.of(new ReportRunExecution(
                        new ReportRun(UUID.randomUUID(), TENANT_A, DEF_1, 1, OB_1, dayBucket,
                                "op-intel-scheduler", "SUCCEEDED", Map.of(), null, null, 1L, NOW, NOW),
                        null)));

        // Trigger via real ClickHouseTelemetryConsumer ingestion arrival path
        ClickHouseClient chClient = mock(ClickHouseClient.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        ClickHouseTelemetryConsumer consumer = new ClickHouseTelemetryConsumer(
                chClient, mapper, new IngestionMetrics(), 3, 10, pipeline);
        String payload = mapper.writeValueAsString(new CanonicalObservation(
                TENANT_A.toString(), ENTITY_1.toString(), "cpu.utilization", "sensor-1",
                NOW, 96.4, 1, 0, "1", "snmp"));
        Acknowledgment ack = mock(Acknowledgment.class);

        consumer.consume(new ConsumerRecord<>("telemetry.numeric.v1", 0, 10L, "k", payload), ack);

        verify(ack).acknowledge();
        verify(pipelineRepo).recordTelemetryArrival(TENANT_A, NOW, NOW);
        verify(alertGeneration).evaluateTenantPolicies(TENANT_A, NOW, "op-intel-scheduler", 50, false);
        verify(incidentCorrelation).correlateOpenAlerts(TENANT_A, "op-intel-scheduler");
        verify(rcaEngine).evaluateIncidentRca(TENANT_A, INC_1, "op-intel-scheduler");
        verify(reportingService).executeScheduledOccurrence(TENANT_A, ob, dayBucket, "op-intel-scheduler");
        verify(pipelineRepo).completeCycle(
                eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), eq("SUCCEEDED"), eq(null), eq(1), eq(1), eq(1), eq(1), eq(1));
        // Tenant B was never touched
        verify(alertGeneration, never()).evaluateTenantPolicies(eq(TENANT_B), any(), any(), anyInt(), anyBoolean());
    }

    @Test
    void heldLeaseSkipsOverlappingCycleAndFailingListenerNeverBlocksKafkaAck() throws Exception {
        doNothing().when(tenants).requireExists(TENANT_A);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any())).thenReturn(false);

        PipelineCycleResult skipped = pipeline.runTenantCycle(TENANT_A, true);
        assertNull(skipped);
        verify(alertGeneration, never()).evaluateTenantPolicies(any(), any(), any(), anyInt(), anyBoolean());

        // Even if listener throws, ClickHouseTelemetryConsumer still succeeds and acks Kafka
        ClickHouseClient chClient = mock(ClickHouseClient.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        com.platform.core.domain.health.TelemetryArrivalListener throwingListener = (t, ts) -> {
            throw new IllegalStateException("downstream busy");
        };
        ClickHouseTelemetryConsumer consumer = new ClickHouseTelemetryConsumer(
                chClient, mapper, new IngestionMetrics(), 3, 10, throwingListener);
        String payload = mapper.writeValueAsString(new CanonicalObservation(
                TENANT_A.toString(), ENTITY_1.toString(), "cpu.utilization", "sensor-1",
                NOW, 55.0, 1, 0, "2", "snmp"));
        Acknowledgment ack = mock(Acknowledgment.class);
        consumer.consume(new ConsumerRecord<>("telemetry.numeric.v1", 0, 11L, "k2", payload), ack);
        verify(ack).acknowledge();
    }

    @Test
    void failedCycleStillReleasesLeaseWithFailureCode() {
        doNothing().when(tenants).requireExists(TENANT_A);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any())).thenReturn(true);
        doThrow(new DomainException("ALERT_STORE_UNAVAILABLE", "ClickHouse down"))
                .when(alertGeneration).evaluateTenantPolicies(TENANT_A, NOW, "op-intel-scheduler", 50, true);

        DomainException ex = assertThrows(DomainException.class, () -> pipeline.runTenantCycle(TENANT_A, false));
        assertEquals("ALERT_STORE_UNAVAILABLE", ex.getCode());
        verify(pipelineRepo).completeCycle(
                eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"),
                eq(NOW), eq("FAILED"), eq("ALERT_STORE_UNAVAILABLE"),
                eq(0), eq(0), eq(0), eq(0), eq(0));
        assertNotNull(OperationalIntelligencePipelineService.computeCurrentPlannedBucket(
                new ReportObligation(OB_1, TENANT_A, DEF_1, "FREQ=HOURLY", "UTC", List.of(), "ARTIFACT_ONLY",
                        "ACTIVE", "alice", 1L, NOW, NOW), NOW));
    }

    @Test
    void lostLeaseBeforeCorrelationFailsClosedWithoutExecutingRcaOrReporting() {
        doNothing().when(tenants).requireExists(TENANT_A);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any())).thenReturn(true);
        org.mockito.Mockito.doThrow(new DomainException("STALE_LEASE_LOST", "expired"))
                .when(pipelineRepo).executeFencedCycle(any(), any(), any());

        DomainException ex = assertThrows(DomainException.class, () -> pipeline.runTenantCycle(TENANT_A, true));
        assertEquals("STALE_LEASE_LOST", ex.getCode());
        verify(incidentCorrelation, never()).correlateOpenAlerts(any(), any());
        verify(rcaEngine, never()).evaluateIncidentRca(any(), any(), any());
        verify(reportingService, never()).executeScheduledOccurrence(any(), any(), any(), any());
    }

    @Test
    void boundedOverflowTelemetryBufferCoalescesAndNeverQueuesUnboundedTasks() {
        List<Runnable> submitted = new java.util.ArrayList<>();
        ExecutorService recording = new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { submitted.add(command); }
        };
        OperationalIntelligencePipelineService bounded = new OperationalIntelligencePipelineService(
                tenants, pipelineRepo, alertGeneration, incidentCorrelation, incidentRepo,
                rcaEngine, healthQueries, reportRepo, reportingService,
                "core-node-01", 20, 50, 25, Duration.ofSeconds(90), Duration.ofSeconds(10),
                Clock.fixed(NOW, ZoneOffset.UTC), recording);
        for (int i = 0; i < 1500; i++) {
            bounded.onTelemetryPersisted(UUID.randomUUID(), NOW);
        }
        assertEquals(1, submitted.size());
        assertEquals(220L, bounded.getDroppedOverflowEvents());
    }

    @Test
    void failedDurableMarkIsRetriedWithoutAnotherTelemetryArrival() {
        // No executor: drain is driven explicitly, not by a second arrival.
        OperationalIntelligencePipelineService delayed = new OperationalIntelligencePipelineService(
                tenants, pipelineRepo, alertGeneration, incidentCorrelation, incidentRepo,
                rcaEngine, healthQueries, reportRepo, reportingService,
                "core-node-01", 20, 50, 25, Duration.ofSeconds(90), Duration.ZERO,
                Clock.fixed(NOW, ZoneOffset.UTC), null);
        org.mockito.Mockito.doThrow(new IllegalStateException("database unavailable"))
                .doNothing().when(pipelineRepo).recordTelemetryArrival(TENANT_A, NOW, NOW);
        delayed.onTelemetryPersisted(TENANT_A, NOW);
        delayed.drainTelemetryTriggers();
        assertEquals(1, delayed.pendingTelemetryTenantCount());
        delayed.drainTelemetryTriggers();
        assertEquals(0, delayed.pendingTelemetryTenantCount());
        verify(pipelineRepo, org.mockito.Mockito.times(2)).recordTelemetryArrival(TENANT_A, NOW, NOW);
    }

    @Test
    void failedOverflowMarkIsRetainedUntilPersistenceRecovers() {
        OperationalIntelligencePipelineService delayed = new OperationalIntelligencePipelineService(
                tenants, pipelineRepo, alertGeneration, incidentCorrelation, incidentRepo,
                rcaEngine, healthQueries, reportRepo, reportingService,
                "core-node-01", 20, 50, 25, Duration.ofSeconds(90), Duration.ZERO,
                Clock.fixed(NOW, ZoneOffset.UTC), null);
        for (int i = 0; i < 1024; i++) delayed.onTelemetryPersisted(UUID.randomUUID(), NOW);
        delayed.onTelemetryPersisted(TENANT_A, NOW);
        org.mockito.Mockito.doThrow(new IllegalStateException("database unavailable"))
                .doNothing().when(pipelineRepo).recordTelemetryArrival(TENANT_A, NOW, NOW);
        delayed.drainTelemetryTriggers();
        delayed.drainTelemetryTriggers();
        verify(pipelineRepo, org.mockito.Mockito.times(2)).recordTelemetryArrival(TENANT_A, NOW, NOW);
    }

    @Test
    void startupCatchupScanResumesFailedPageBeforeAdvancing() {
        when(pipelineRepo.listActiveTenantsAfter(null, 20)).thenReturn(List.of(TENANT_A, TENANT_B));
        org.mockito.Mockito.doThrow(new IllegalStateException("database unavailable"))
                .doNothing().when(pipelineRepo).recordTelemetryArrival(TENANT_A, NOW, NOW);
        assertDoesNotThrow(() -> pipeline.drainTelemetryTriggers());
        verify(pipelineRepo, org.mockito.Mockito.never()).recordTelemetryArrival(TENANT_B, NOW, NOW);
        pipeline.drainTelemetryTriggers();
        verify(pipelineRepo, org.mockito.Mockito.times(2)).recordTelemetryArrival(TENANT_A, NOW, NOW);
        verify(pipelineRepo).recordTelemetryArrival(TENANT_B, NOW, NOW);
        verify(pipelineRepo, org.mockito.Mockito.times(2)).listActiveTenantsAfter(null, 20);
    }

    @Test
    void oi603_tenantSelfObservabilityIsolatesTenantAFromTenantBCyclesAndTriggers() {
        doNothing().when(tenants).requireExists(TENANT_B);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_B), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any()))
                .thenReturn(true);
        // Telemetry drain bypasses cadence; the explicit manual cycle below respects it.
        doThrow(new DomainException("ALERT_STORE_UNAVAILABLE", "ClickHouse unavailable"))
                .when(alertGeneration).evaluateTenantPolicies(TENANT_B, NOW, "op-intel-scheduler", 50, false);
        doThrow(new DomainException("ALERT_STORE_UNAVAILABLE", "ClickHouse unavailable"))
                .when(alertGeneration).evaluateTenantPolicies(TENANT_B, NOW, "op-intel-scheduler", 50, true);

        pipeline.onTelemetryPersisted(TENANT_B, NOW);
        assertEquals(false, pipeline.isTenantTelemetryTriggerPending(TENANT_A));
        // DirectExecutorService already executed the telemetry-triggered cycle synchronously.
        assertEquals(1L, pipeline.getTenantSelfObservabilitySnapshot(TENANT_B).get("cyclesStarted"));
        assertEquals(1L, pipeline.getTenantSelfObservabilitySnapshot(TENANT_B).get("cyclesFailed"));
        assertThrows(DomainException.class, () -> pipeline.runTenantCycle(TENANT_B, false));

        Map<String, Long> tenantACounters = pipeline.getTenantSelfObservabilitySnapshot(TENANT_A);
        assertEquals(0L, tenantACounters.get("cyclesStarted"));
        assertEquals(0L, tenantACounters.get("cyclesFailed"));
        assertEquals(0L, tenantACounters.get("prefetchDriftRetries"));
        assertEquals(0L, tenantACounters.get("lastCycleDurationMs"));

        Map<String, Long> tenantBCounters = pipeline.getTenantSelfObservabilitySnapshot(TENANT_B);
        // The explicit retry is a second real cycle; tenant A still has none.
        assertEquals(2L, tenantBCounters.get("cyclesStarted"));
        assertEquals(2L, tenantBCounters.get("cyclesFailed"));
        verify(alertGeneration).evaluateTenantPolicies(TENANT_B, NOW, "op-intel-scheduler", 50, false);
        verify(alertGeneration).evaluateTenantPolicies(TENANT_B, NOW, "op-intel-scheduler", 50, true);
        verify(pipelineRepo, org.mockito.Mockito.times(2)).completeCycle(
                eq(TENANT_B), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW),
                eq("FAILED"), eq("ALERT_STORE_UNAVAILABLE"), eq(0), eq(0), eq(0), eq(0), eq(0));
    }

    @Test
    void oi604_repeatedMembershipDriftWithFullHealthCoverageReportsPartialAndRetainsRetryEligibility() {
        doNothing().when(tenants).requireExists(TENANT_A);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any()))
                .thenReturn(true);
        AlertGenerationService.PrefetchedTenantTelemetry prefetched =
                new AlertGenerationService.PrefetchedTenantTelemetry(Map.of());
        when(alertGeneration.prefetchTenantTelemetry(TENANT_A, NOW, 50, false)).thenReturn(prefetched);
        when(alertGeneration.evaluateTenantPoliciesWithPrefetched(
                TENANT_A, NOW, "op-intel-scheduler", 50, false, prefetched))
                .thenReturn(new AlertGenerationService.PrefetchedEvaluationResult(
                        new TenantEvaluationSummary(TENANT_A, 0, 0, 0, 0, List.of()),
                        List.of(POLICY_1)));
        when(alertGeneration.evaluateTenantPoliciesWithPrefetched(
                eq(TENANT_A), eq(NOW), eq("op-intel-scheduler"), eq(50), eq(false),
                eq(prefetched), eq(java.util.Set.of(POLICY_1))))
                .thenReturn(new AlertGenerationService.PrefetchedEvaluationResult(
                        new TenantEvaluationSummary(TENANT_A, 0, 0, 0, 0, List.of()),
                        List.of(POLICY_1)));
        when(incidentCorrelation.correlateOpenAlerts(TENANT_A, "op-intel-scheduler")).thenReturn(List.of());
        when(incidentRepo.listByTenant(eq(TENANT_A), any(), any(), any(), eq(25), eq(0L))).thenReturn(List.of());
        when(healthQueries.summary(TENANT_A, null, null, null, null, null))
                .thenReturn(new HealthSummaryDto(
                        TENANT_A.toString(), "UP", Map.of("UP", 1L), List.of(),
                        new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(reportRepo.listObligations(TENANT_A, PageResult.MAX_LIMIT, 0L)).thenReturn(List.of());
        when(pipelineRepo.completeCycle(
                eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"),
                eq(NOW), eq("PARTIAL"), eq("PREFETCH_DEFERRED_POLICIES"),
                eq(0), eq(0), eq(0), eq(0), eq(0), eq(false)))
                .thenReturn(1);

        PipelineCycleResult result = pipeline.runTenantCycle(TENANT_A, true);
        assertNotNull(result);
        assertEquals("PARTIAL", result.status());
        verify(pipelineRepo).completeCycle(
                eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"),
                eq(NOW), eq("PARTIAL"), eq("PREFETCH_DEFERRED_POLICIES"),
                eq(0), eq(0), eq(0), eq(0), eq(0), eq(false));
        assertEquals(1L, pipeline.getTenantSelfObservabilitySnapshot(TENANT_A).get("cyclesPartial"));
        assertEquals(0L, pipeline.getTenantSelfObservabilitySnapshot(TENANT_A).get("cyclesSucceeded"));
    }

    @Test
    void oi904_fencedTransactionNeverInvokesServiceImpactTelemetryReadInsideLock() {
        var telemetryPort = mock(com.platform.core.domain.health.TelemetryHealthEvidencePort.class);
        var collectorPort = mock(com.platform.core.domain.health.CollectorHealthPort.class);
        var topologyRepo = mock(com.platform.core.persistence.TopologyDependencyRepository.class);
        var alertRepo = mock(com.platform.core.persistence.AlertCurrentRepository.class);
        var rcaRepo = mock(com.platform.core.persistence.RcaRepository.class);
        var svcId = UUID.randomUUID();

        var serviceImpact = new com.platform.core.domain.incident.ServiceImpactService(
                topologyRepo, alertRepo, collectorPort, telemetryPort, null, 300L);
        var realRca = new RcaEngineService(
                tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort, serviceImpact);
        var fencedPipeline = new OperationalIntelligencePipelineService(
                tenants, pipelineRepo, alertGeneration, incidentCorrelation, incidentRepo,
                realRca, healthQueries, reportRepo, reportingService,
                "core-node-01", 20, 50, 25, Duration.ofSeconds(90), Duration.ofSeconds(10),
                Clock.fixed(NOW, ZoneOffset.UTC),
                new DirectExecutorService());

        java.util.concurrent.atomic.AtomicBoolean insideFence = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(pipelineRepo.tryClaimTenantLease(eq(TENANT_A), org.mockito.ArgumentMatchers.startsWith("core-node-01:"), eq(NOW), any()))
                .thenReturn(true);
        org.mockito.Mockito.doAnswer(inv -> {
            insideFence.set(true);
            try {
                return ((java.util.function.Supplier<?>) inv.getArgument(2)).get();
            } finally {
                insideFence.set(false);
            }
        }).when(pipelineRepo).executeFencedCycle(eq(TENANT_A), any(), any());
        when(telemetryPort.readLatestForEntities(eq(TENANT_A), any(), any(), any())).thenAnswer(inv -> {
            if (insideFence.get()) {
                throw new AssertionError("ClickHouse telemetry HTTP read executed inside PostgreSQL fence!");
            }
            return new com.platform.core.domain.health.TelemetryEvidenceBatch(true, Map.of(
                    ENTITY_1, new com.platform.core.domain.health.EntityTelemetrySnapshot(
                            ENTITY_1, 1, NOW.minusSeconds(5), 1, "s1", "snmp",
                            Map.of("cpu", 95.0), Map.of("cpu", 1), Map.of())));
        });
        var svcDef = new com.platform.core.domain.incident.ServiceDefinition(
                svcId, TENANT_A, "Edge", "CRITICAL", 1, 1L, NOW, NOW);
        var svcMembers = List.of(
                new com.platform.core.domain.incident.ServiceMember(svcId, TENANT_A, ENTITY_1, "PRIMARY", 1, NOW));
        when(topologyRepo.listServicesBounded(
                TENANT_A, com.platform.core.domain.incident.ServiceImpactService.MAX_IMPACTED_SERVICES + 1))
                .thenReturn(List.of(svcDef));
        when(topologyRepo.listServicesForEntitiesBounded(
                eq(TENANT_A), any(), eq(com.platform.core.domain.incident.ServiceImpactService.MAX_IMPACTED_SERVICES + 1)))
                .thenReturn(List.of(svcDef));
        when(topologyRepo.listServiceMembersBounded(
                TENANT_A, svcId, com.platform.core.domain.incident.ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(svcMembers);
        when(collectorPort.assessEntities(eq(TENANT_A), any(), any())).thenReturn(Map.of(
                ENTITY_1, new com.platform.core.domain.health.CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)));
        when(alertGeneration.prefetchTenantTelemetry(TENANT_A, NOW, 50, false))
                .thenReturn(new AlertGenerationService.PrefetchedTenantTelemetry(Map.of()));
        when(alertGeneration.evaluateTenantPoliciesWithPrefetched(eq(TENANT_A), eq(NOW), eq("op-intel-scheduler"), eq(50), eq(false), any()))
                .thenReturn(new AlertGenerationService.PrefetchedEvaluationResult(
                        new TenantEvaluationSummary(TENANT_A, 0, 0, 0, 0, List.of()), List.of()));
        Incident openInc = new Incident(INC_1, TENANT_A, "root:" + ENTITY_1, "Outage",
                "OPEN", "P1", null, Map.of(), "PENDING", "NONE", NOW.minusSeconds(60), null, null, null, 1L, NOW, NOW);
        when(incidentCorrelation.correlateOpenAlerts(TENANT_A, "op-intel-scheduler")).thenReturn(List.of(openInc));
        when(incidentRepo.listByTenant(eq(TENANT_A), any(), any(), any(), eq(25), eq(0L))).thenReturn(List.of(openInc));
        when(incidentRepo.findByTenantAndIdForUpdate(TENANT_A, INC_1)).thenReturn(Optional.of(openInc));
        when(incidentRepo.listLinkedAlertIds(TENANT_A, INC_1)).thenReturn(List.of(ALERT_1));
        when(alertRepo.findByTenantAndId(TENANT_A, ALERT_1)).thenReturn(Optional.of(new AlertCurrent(
                ALERT_1, TENANT_A, "k", ENTITY_1, POLICY_1, 1, "DOWN", "CRITICAL", "HIGH", "NEW",
                null, null, null, List.of(), 1, NOW.minusSeconds(60), NOW, "ev:1", INC_1, 1L, NOW, NOW)));
        when(alertRepo.listFiltered(eq(TENANT_A), any(), any(), any(), eq(ENTITY_1), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of());
        when(topologyRepo.listActiveEdges(TENANT_A)).thenReturn(List.of());
        when(rcaRepo.findByTenantAndIncident(TENANT_A, INC_1)).thenReturn(Optional.empty());
        when(incidentRepo.updateIncidentStateWithVersionCheck(
                eq(TENANT_A), eq(INC_1), any(), any(), any(), any(), any(), any(), eq(1L), any())).thenReturn(1);
        when(healthQueries.summary(TENANT_A, null, null, null, null, null)).thenReturn(new HealthSummaryDto(
                TENANT_A.toString(), "DOWN", Map.of("DOWN", 1L), List.of(),
                new HealthDataQuality("FULL", "TELEMETRY_EVALUATED", NOW.toString(), null, "FRESH")));
        when(reportRepo.listObligations(TENANT_A, PageResult.MAX_LIMIT, 0L)).thenReturn(List.of());
        when(pipelineRepo.completeCycle(any(), any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(1);

        PipelineCycleResult res = fencedPipeline.runTenantCycle(TENANT_A, true);
        assertEquals(1, res.rcaEvaluated());
        assertEquals("SUCCEEDED", res.status());
        verify(pipelineRepo).completeCycle(eq(TENANT_A), any(), eq(NOW), eq("SUCCEEDED"),
                org.mockito.ArgumentMatchers.isNull(), eq(0), eq(0), eq(1), eq(1), eq(0));
        verify(telemetryPort).readLatestForEntities(eq(TENANT_A), any(), any(), any());
        verify(topologyRepo, never()).listServices(any());
        verify(topologyRepo, never()).listServiceMembers(any(), any());
    }

    private static final class DirectExecutorService extends AbstractExecutorService {
        private boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }
}
