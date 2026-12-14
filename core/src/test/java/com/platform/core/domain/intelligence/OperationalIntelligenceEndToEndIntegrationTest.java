package com.platform.core.domain.intelligence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertGenerationService;
import com.platform.core.domain.alert.AlertLifecycleService;
import com.platform.core.domain.alert.AlertPolicy;
import com.platform.core.domain.alert.AlertPolicyDefinitionV1;
import com.platform.core.domain.alert.AlertPolicyService;
import com.platform.core.domain.alert.AlertPolicyService.PolicyCreateResult;
import com.platform.core.domain.alert.AlertPolicyVersion;
import com.platform.core.domain.alert.ComparisonV1;
import com.platform.core.domain.alert.EvaluationCadenceV1;
import com.platform.core.domain.alert.SeverityMappingV1;
import com.platform.core.domain.alert.SubjectSelectorV1;
import com.platform.core.domain.alert.ThresholdExprV1;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.incident.EntityDependencyEdge;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentCorrelationService;
import com.platform.core.domain.incident.IncidentFlightRecorderBundle;
import com.platform.core.domain.incident.IncidentFlightRecorderService;
import com.platform.core.domain.incident.RcaEngineService;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.incident.ServiceDefinition;
import com.platform.core.domain.incident.ServiceImpactService;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityGroupService;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.domain.inventory.Site;
import com.platform.core.domain.inventory.SiteService;
import com.platform.core.domain.inventory.TagService;
import com.platform.core.domain.reporting.ReportArtifact;
import com.platform.core.domain.reporting.ReportDefinition;
import com.platform.core.domain.reporting.ReportObligation;
import com.platform.core.domain.reporting.ReportingService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertMuteRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityGroupRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.MaintenanceWindowRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.OperationalIntelligencePipelineRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.ReportRepository;
import com.platform.core.persistence.SiteRepository;
import com.platform.core.persistence.SuppressionRuleRepository;
import com.platform.core.persistence.TagRepository;
import com.platform.core.persistence.TenantRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL end-to-end qualification of Operational Intelligence Increment 3:
 * <ul>
 *   <li>Concurrent duplicate alert prevention under real {@code uq_alert_current_open_key} + transaction integrity</li>
 *   <li>Scheduler per-claim lease fencing (same-node & cross-node), expired lease takeover, and restart recovery</li>
 *   <li>Dirty-tenant queue overflow (>1024) durable catch-up without tenant starvation</li>
 *   <li>Automatic alert recovery, incident correlation, reopen timestamp reset, version bumps, and RCA reevaluation</li>
 *   <li>Concurrent scheduled reporting idempotency & artifact revocation</li>
 *   <li>Cross-tenant isolation across PostgreSQL repositories</li>
 * </ul>
 */
@Tag("postgres")
class OperationalIntelligenceEndToEndIntegrationTest {

    private static PostgresTestSupport pg;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate reqNewTx;

    private static TenantService tenants;
    private static EntityService entities;
    private static SiteService sites;
    private static AlertPolicyRepository policyRepo;
    private static AlertCurrentRepository alertRepo;
    private static AlertLifecycleEventRepository alertEventRepo;
    private static EvidenceRefRepository evidenceRepo;
    private static MaintenanceWindowRepository maintenanceRepo;
    private static AlertMuteRepository muteRepo;
    private static SuppressionRuleRepository suppressionRepo;
    private static IncidentRepository incidentRepo;
    private static TopologyDependencyRepository topologyRepo;
    private static RcaRepository rcaRepo;
    private static ReportRepository reportRepo;
    private static OperationalIntelligencePipelineRepository pipelineRepo;

    private static AlertPolicyService policyService;
    private static AlertLifecycleService lifecycleService;
    private static IncidentCorrelationService incidentService;
    private static ServiceImpactService serviceImpactService;
    private static IncidentFlightRecorderService flightRecorder;
    private static ReportingService reportingService;

    private record SimulatedTelemetry(Map<UUID, Double> values, Instant observedAt) {}

    private static final AtomicReference<SimulatedTelemetry> SIMULATED_TELEMETRY =
            new AtomicReference<>(new SimulatedTelemetry(Map.of(), Instant.EPOCH));

    /** A read observes the retained sample; only publishing new fixture values advances its time. */
    private static void observeCpu(Map<UUID, Double> values) {
        SIMULATED_TELEMETRY.set(new SimulatedTelemetry(Map.copyOf(values),
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
    }
    private static final AtomicReference<Map<UUID, String>> SIMULATED_COLLECTOR = new AtomicReference<>(Map.of());

    private static AlertGenerationService alertGeneration;
    private static RcaEngineService rcaEngine;
    private static HealthQueryService healthQueries;
    private static OperationalIntelligencePipelineService pipeline;

    @BeforeAll
    static void startPostgresAndWireServices() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        jdbc = pg.jdbc();
        NamedParameterJdbcTemplate namedJdbc = pg.namedJdbc();
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(pg.dataSource());
        reqNewTx = new TransactionTemplate(txManager);
        reqNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

        TenantRepository tenantRepo = new TenantRepository(namedJdbc);
        tenants = new TenantService(tenantRepo);
        SiteRepository siteRepo = new SiteRepository(namedJdbc);
        sites = new SiteService(siteRepo, tenants);
        EntityRepository entityRepo = new EntityRepository(namedJdbc);
        EntityIdentifierRepository idRepo = new EntityIdentifierRepository(namedJdbc);
        EntityAttributeRepository attrRepo = new EntityAttributeRepository(namedJdbc);
        MembershipRepository membershipRepo = new MembershipRepository(namedJdbc);
        EntityGroupService groupService = new EntityGroupService(new EntityGroupRepository(namedJdbc), tenants);
        TagService tagService = new TagService(new TagRepository(namedJdbc), tenants);
        entities = new EntityService(entityRepo, idRepo, attrRepo, membershipRepo, siteRepo, groupService, tagService, tenants);

        policyRepo = new AlertPolicyRepository(namedJdbc, mapper);
        alertRepo = new AlertCurrentRepository(namedJdbc);
        alertEventRepo = new AlertLifecycleEventRepository(namedJdbc, mapper);
        evidenceRepo = new EvidenceRefRepository(namedJdbc, mapper);
        maintenanceRepo = new MaintenanceWindowRepository(namedJdbc, mapper);
        muteRepo = new AlertMuteRepository(namedJdbc);
        suppressionRepo = new SuppressionRuleRepository(namedJdbc, mapper);
        incidentRepo = new IncidentRepository(namedJdbc, mapper);
        topologyRepo = new TopologyDependencyRepository(namedJdbc);
        rcaRepo = new RcaRepository(namedJdbc, mapper);
        reportRepo = new ReportRepository(namedJdbc, mapper);
        pipelineRepo = new OperationalIntelligencePipelineRepository(namedJdbc, new TransactionTemplate(txManager));

        TelemetryHealthEvidencePort telemetryPort = (tenantId, entityIds, windowStart, windowEnd) -> {
            SimulatedTelemetry observation = SIMULATED_TELEMETRY.get();
            Instant now = observation.observedAt();
            Map<UUID, Double> values = observation.values();
            Map<UUID, EntityTelemetrySnapshot> snaps = new java.util.HashMap<>();
            for (UUID eid : entityIds) {
                Double val = values.get(eid);
                if (val != null) {
                    snaps.put(eid, new EntityTelemetrySnapshot(
                            eid, 1, now, 1, "sensor-pg", "SNMP",
                            Map.of("cpu.utilization", val), Map.of("cpu.utilization", 1), Map.of()));
                }
            }
            return new TelemetryEvidenceBatch(true, snaps);
        };

        CollectorHealthPort collectorPort = (tenantId, entityIds, asOf) -> {
            Instant now = Instant.now();
            Map<UUID, String> statuses = SIMULATED_COLLECTOR.get();
            Map<UUID, CollectorHealthAssessment> map = new java.util.HashMap<>();
            for (UUID eid : entityIds) {
                String st = statuses.getOrDefault(eid, CollectorHealthAssessment.HEALTHY);
                String reason = CollectorHealthAssessment.HEALTHY.equals(st)
                        ? "SENSOR_ACTIVE" : "SENSOR_WATERMARK_STALE";
                map.put(eid, new CollectorHealthAssessment(st, reason, "sensor-pg", now));
            }
            return map;
        };

        policyService = new AlertPolicyService(tenants, policyRepo, mapper);
        alertGeneration = new AlertGenerationService(
                tenants, entities, policyRepo, alertRepo, alertEventRepo, evidenceRepo,
                telemetryPort, collectorPort, membershipRepo,
                maintenanceRepo, muteRepo, suppressionRepo, topologyRepo,
                txManager);
        lifecycleService = new AlertLifecycleService(
                tenants, alertRepo, alertEventRepo, muteRepo, maintenanceRepo, txManager);
        incidentService = new IncidentCorrelationService(tenants, alertRepo, incidentRepo, topologyRepo);
        serviceImpactService = new ServiceImpactService(
                topologyRepo, alertRepo, collectorPort, telemetryPort, policyRepo, 300L);
        rcaEngine = new RcaEngineService(
                tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo, collectorPort, serviceImpactService);
        flightRecorder = new IncidentFlightRecorderService(
                tenants, incidentRepo, alertRepo, alertEventRepo, topologyRepo, rcaRepo,
                collectorPort, telemetryPort, serviceImpactService, (t, ids, from, to, lim) -> List.of());
        healthQueries = new HealthQueryService(
                tenants, entities, alertRepo, telemetryPort, collectorPort, membershipRepo,
                topologyRepo, policyRepo, 300L);
        reportingService = new ReportingService(
                tenants, reportRepo, healthQueries, alertRepo, alertEventRepo, policyRepo, incidentRepo, rcaRepo,
                new OperationalValueAnalyticsService(), flightRecorder);
        pipeline = new OperationalIntelligencePipelineService(
                tenants, pipelineRepo, alertGeneration, incidentService, incidentRepo,
                rcaEngine, healthQueries, reportRepo, reportingService,
                "core-node-01", 20, 50, 25, Duration.ofSeconds(90), Duration.ofSeconds(0),
                Clock.systemUTC(), new java.util.concurrent.AbstractExecutorService() {
                    @Override public void shutdown() {}
                    @Override public List<Runnable> shutdownNow() { return List.of(); }
                    @Override public boolean isShutdown() { return false; }
                    @Override public boolean isTerminated() { return false; }
                    @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
                    @Override public void execute(Runnable command) { command.run(); }
                });
    }

    @AfterAll
    static void stopPostgres() {
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void realPostgresEndToEndConcurrencyFencingRecoveryRcaReevalAndIsolation() throws Exception {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        pg.tx().executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                    VALUES (?, 'pg-oi-a', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW()),
                           (?, 'pg-oi-b', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                    """, tenantA, tenantB);
        });

        Site siteA = reqNewTx.execute(s -> sites.create(tenantA, null, "dc-east", null, "UTC"));
        Site siteOther = reqNewTx.execute(s -> sites.create(tenantA, null, "dc-west", null, "UTC"));
        Entity router = reqNewTx.execute(s -> entities.create(tenantA, "router", "edge-rtr-01", null, null,
                LifecycleState.ACTIVE, siteA.siteId(), null, null, null, null, "pg-test", List.of()));
        Entity sw = reqNewTx.execute(s -> entities.create(tenantA, "switch", "access-sw-02", null, null,
                LifecycleState.ACTIVE, siteA.siteId(), null, null, null, null, "pg-test", List.of()));
        Entity entityOtherSite = reqNewTx.execute(s -> entities.create(tenantA, "server", "west-app-01", null, null,
                LifecycleState.ACTIVE, siteOther.siteId(), null, null, null, null, "pg-test", List.of()));

        // Topology edge: sw DEPENDS_ON router + ServiceDefinition over [router, sw]
        UUID edgeId = UUID.randomUUID();
        topologyRepo.upsertEdge(new EntityDependencyEdge(
                edgeId, tenantA, sw.entityId(), router.entityId(),
                "DEPENDS_ON", "LLDP", "HIGH", Instant.now(), 3600, true, 1L, Instant.now(), Instant.now()));
        UUID coreSvcId = UUID.randomUUID();
        topologyRepo.insertService(new ServiceDefinition(
                coreSvcId, tenantA, "Core Switching", "CRITICAL", 1, 1L, Instant.now(), Instant.now()));
        topologyRepo.addServiceMember(new ServiceMember(coreSvcId, tenantA, router.entityId(), "PRIMARY", 1, Instant.now()));
        topologyRepo.addServiceMember(new ServiceMember(coreSvcId, tenantA, sw.entityId(), "REDUNDANT", 1, Instant.now()));

        // Create & promote CPU alert policy to ACTIVE (DRAFT -> BACKTEST -> SHADOW -> ACTIVE)
        AlertPolicyDefinitionV1 def = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("SITE", siteA.siteId(), "cpu.utilization", null, false),
                "CPU",
                ThresholdExprV1.staticExpr("cpu-hi", "cpu.utilization",
                        ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")),
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1",
                Map.of());
        PolicyCreateResult created = reqNewTx.execute(s -> policyService.create(tenantA, "cpu-high", "CPU", Map.of(), def, "alice"));
        AlertPolicy policy = created.policy();
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantA, policy.policyId(), 1, "BACKTEST", "bt-pg-1", 1L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantA, policy.policyId(), 1, "SHADOW", "sh-pg-1", 2L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantA, policy.policyId(), 1, "ACTIVE", null, 3L, "alice"));

        // Verify identical definition rejects cleanly with RESOURCE_CONFLICT and distinct v2 stays DRAFT without advancing active pointer
        DomainException dupDefEx = assertThrows(DomainException.class,
                () -> reqNewTx.execute(s -> policyService.createVersion(tenantA, policy.policyId(), 4L, def)));
        assertEquals("RESOURCE_CONFLICT", dupDefEx.getCode());

        AlertPolicyDefinitionV1 defV2 = new AlertPolicyDefinitionV1(
                "1.0", def.subjectSelector(), def.evidenceClass(),
                ThresholdExprV1.staticExpr("cpu-hi-v2", "cpu.utilization",
                        ComparisonV1.simple("GT", 95.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")),
                null, def.severityMapping(), def.evaluationCadence(), def.evidenceContractRef(), Map.of());
        AlertPolicyVersion v2 = reqNewTx.execute(s -> policyService.createVersion(tenantA, policy.policyId(), 4L, defV2));
        assertEquals("DRAFT", v2.stateAtCreation());
        assertEquals(1, policyRepo.findPolicy(tenantA, policy.policyId()).orElseThrow().currentVersionNo());

        // 0. Verified healthy baseline (never UP while NO_DATA or while active policy lacks eval_state row; UP + restorationVerified once all applicable active policies evaluated clear)
        assertFalse("UP".equals(healthQueries.summary(tenantA, null, null, null, null, null).semanticState()));
        observeCpu(Map.of(router.entityId(), 22.0, sw.entityId(), 20.0));
        SIMULATED_COLLECTOR.set(Map.of(
                router.entityId(), CollectorHealthAssessment.HEALTHY,
                sw.entityId(), CollectorHealthAssessment.HEALTHY));
        // OI-CUM-01: Active SITE policy exists with healthy collector + GOOD CPU metric, but NO eval_state row yet -> UNKNOWN / MONITORING_DEGRADED
        assertEquals("UNKNOWN", healthQueries.summary(tenantA, siteA.siteId().toString(), null, null, null, null).semanticState());
        Map<String, Object> unevalSvc = serviceImpactService.assessImpactedServices(
                tenantA, java.util.Set.of(router.entityId(), sw.entityId())).get(0);
        assertEquals("MONITORING_DEGRADED", unevalSvc.get("semanticState"));
        assertEquals(Boolean.FALSE, unevalSvc.get("restorationVerified"));

        reqNewTx.execute(s -> alertGeneration.evaluatePolicy(
                tenantA, policy.policyId(), Instant.now(), null, null, null, "baseline-eval"));
        assertEquals("UP", healthQueries.summary(tenantA, siteA.siteId().toString(), null, null, null, null).semanticState());
        assertEquals("UP", healthQueries.summary(tenantA, null, null, coreSvcId.toString(), null, null).semanticState());
        Map<String, Object> baselineSvc = serviceImpactService.assessImpactedServices(
                tenantA, java.util.Set.of(router.entityId(), sw.entityId())).get(0);
        assertEquals("HEALTHY", baselineSvc.get("redundancyStatus"));
        assertEquals(Boolean.TRUE, baselineSvc.get("restorationVerified"));

        // 1. Concurrent alert generation under real PostgreSQL uq_alert_current_open_key & transaction lock
        observeCpu(Map.of(router.entityId(), 96.0, sw.entityId(), 94.0, entityOtherSite.entityId(), 99.0));
        // Both fixture entities use collector s1; its outage applies to both.
        SIMULATED_COLLECTOR.set(Map.of(
                router.entityId(), CollectorHealthAssessment.OFFLINE,
                sw.entityId(), CollectorHealthAssessment.OFFLINE));

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            CountDownLatch ready = new CountDownLatch(3);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < 3; t++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(go.await(10, TimeUnit.SECONDS));
                    return reqNewTx.execute(s -> alertGeneration.evaluatePolicy(
                            tenantA, policy.policyId(), Instant.now(), null, null, null, "conc-eval").evaluatedEntities());
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Integer> f : futures) {
                assertEquals(2, f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        // Exactly 2 open alerts in tenantA (router & sw; entityOtherSite excluded by SITE scope), each occurrence_count == 3
        List<AlertCurrent> openAlerts = alertRepo.listFiltered(tenantA, null, null, null, null, null, null, null, 50, 0L);
        assertEquals(2, openAlerts.size());
        for (AlertCurrent a : openAlerts) {
            assertEquals(3, a.occurrenceCount());
            assertEquals("MONITORING_DEGRADED", a.semanticState());
        }
        // TenantB sees 0 alerts (cross-tenant DB isolation)
        assertTrue(alertRepo.listFiltered(tenantB, null, null, null, null, null, null, null, 50, 0L).isEmpty());
        assertThrows(DomainException.class, () -> lifecycleService.acknowledge(tenantB, openAlerts.get(0).alertId(), 1L, "b-user", "try"));

        // 2. Lease fencing verification against real PostgreSQL op_intel_schedule_state
        Instant tNow = Instant.now();
        assertTrue(pipelineRepo.tryClaimTenantLease(tenantA, "core-node-01:claimA", tNow, tNow.plusSeconds(60)));
        // Concurrent second claim on SAME node must fail while unexpired
        assertFalse(pipelineRepo.tryClaimTenantLease(tenantA, "core-node-01:claimB", tNow.plusSeconds(5), tNow.plusSeconds(65)));
        // Caller clock cannot expire database authority, even far in the future.
        assertFalse(pipelineRepo.tryClaimTenantLease(tenantA, "future-clock", tNow.plusSeconds(3600), tNow.plusSeconds(3660)));
        jdbc.update("UPDATE platform.op_intel_schedule_state SET lease_expires_at=clock_timestamp()-interval '1 millisecond' WHERE tenant_id=?",tenantA);
        // After actual database lease expiry, another node claims; stale completeCycle from claimA must NOT clobber claimC!
        assertTrue(pipelineRepo.tryClaimTenantLease(tenantA, "core-node-02:claimC", tNow.plusSeconds(61), tNow.plusSeconds(121)));
        pipelineRepo.completeCycle(tenantA, "core-node-01:claimA", tNow.plusSeconds(62), "FAILED", "STALE", 0, 0, 0, 0, 0);
        assertEquals("core-node-02:claimC", pipelineRepo.findByTenant(tenantA).orElseThrow().leaseOwner());
        pipelineRepo.completeCycle(tenantA, "core-node-02:claimC", tNow.plusSeconds(63), "SUCCEEDED", null, 0, 0, 0, 0, 0);
        assertNull(pipelineRepo.findByTenant(tenantA).orElseThrow().leaseOwner());

        // 3. Scheduled cycle: correlate alerts + run RCA (collector OFFLINE -> INCONCLUSIVE rev 1) + concurrent report idempotency
        ReportDefinition reportDef = reportingService.createDefinition(
                tenantA, "Site A Exec", "OPERATIONAL_EXECUTIVE",
                Map.of("siteId", siteA.siteId().toString()), Map.of(), "PDF", null);
        ReportObligation ob = reportingService.createObligation(
                tenantA, reportDef.reportDefId(), "FREQ=DAILY", "UTC", List.of(), "ARTIFACT_ONLY", "alice");

        OperationalIntelligencePipelineService.PipelineCycleResult cycle1 = reqNewTx.execute(
                s -> pipeline.runTenantCycle(tenantA, true));
        assertNotNull(cycle1);
        assertEquals(1, cycle1.incidentsTouched());
        assertTrue(cycle1.rcaEvaluated() >= 1);
        assertEquals(1, cycle1.reportsExecuted());

        Incident correlatedInc = incidentRepo.listByTenant(tenantA, null, null, null, 20, 0L).get(0);
        assertEquals("INCONCLUSIVE", correlatedInc.rcaStatus());
        List<RcaRevision> revs1 = rcaRepo.listRevisions(tenantA, rcaRepo.findByTenantAndIncident(tenantA, correlatedInc.incidentId()).orElseThrow().rcaId());
        assertEquals(1, revs1.size());
        assertEquals("INCONCLUSIVE", revs1.get(0).outcome());

        // 4. Collector recovers HEALTHY + router fault persists -> automatic RCA reevaluation promotes INCONCLUSIVE -> CONCLUDED rev 2
        SIMULATED_COLLECTOR.set(Map.of(
                router.entityId(), CollectorHealthAssessment.HEALTHY,
                sw.entityId(), CollectorHealthAssessment.HEALTHY));
        OperationalIntelligencePipelineService.PipelineCycleResult cycle2 = reqNewTx.execute(
                s -> pipeline.runTenantCycle(tenantA, true));
        assertNotNull(cycle2);
        // Same day bucket -> obligation NOT re-executed
        assertEquals(0, cycle2.reportsExecuted());
        Incident incAfterRecovery = incidentRepo.findByTenantAndId(tenantA, correlatedInc.incidentId()).orElseThrow();
        assertEquals("CONCLUDED", incAfterRecovery.rcaStatus());
        List<RcaRevision> revs2 = rcaRepo.listRevisions(tenantA, rcaRepo.findByTenantAndIncident(tenantA, incAfterRecovery.incidentId()).orElseThrow().rcaId());
        assertEquals(2, revs2.size());
        assertEquals("CONCLUDED", revs2.get(0).outcome());

        // Re-running with unchanged evidence produces NO duplicate rev 3
        reqNewTx.execute(s -> pipeline.runTenantCycle(tenantA, true));
        assertEquals(2, rcaRepo.listRevisions(tenantA, revs2.get(0).rcaId()).size());

        // 5. Concurrent scheduled report obligation execution -> PostgreSQL unique index guarantees 1 run & 1 artifact
        Instant hourlyBucket = Instant.parse("2026-12-08T10:00:00Z");
        ExecutorService rptPool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch rReady = new CountDownLatch(2);
            CountDownLatch rGo = new CountDownLatch(1);
            List<Future<UUID>> rFutures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                rFutures.add(rptPool.submit(() -> {
                    rReady.countDown();
                    assertTrue(rGo.await(10, TimeUnit.SECONDS));
                    return reqNewTx.execute(s -> reportingService.executeScheduledOccurrence(
                            tenantA, ob, hourlyBucket, "pg-conc-sched").orElseThrow().run().runId());
                }));
            }
            assertTrue(rReady.await(10, TimeUnit.SECONDS));
            rGo.countDown();
            assertEquals(rFutures.get(0).get(30, TimeUnit.SECONDS), rFutures.get(1).get(30, TimeUnit.SECONDS));
        } finally {
            rptPool.shutdownNow();
        }
        ReportArtifact art = reportingService.downloadArtifact(tenantA, reportRepo.findRunByObligationAndPlannedAt(tenantA, ob.obligationId(), hourlyBucket).orElseThrow().runId());
        assertTrue(new String(art.payloadBytes(), StandardCharsets.US_ASCII).contains("AmrudAi | Operational Intelligence Report"));
        reportingService.revokeArtifact(tenantA, art.runId());
        DomainException revokedEx = assertThrows(DomainException.class, () -> reportingService.downloadArtifact(tenantA, art.runId()));
        assertEquals("ARTIFACT_EXPIRED", revokedEx.getCode());

        // 6. Automatic alert recovery (CPU drops below clear threshold <= 75) -> alert RESOLVED + verified restoration + pin Flight Recorder
        observeCpu(Map.of(router.entityId(), 35.0, sw.entityId(), 30.0));
        reqNewTx.execute(s -> pipeline.runTenantCycle(tenantA, true));
        for (AlertCurrent a : alertRepo.listFiltered(tenantA, null, null, null, null, null, null, null, 50, 0L)) {
            assertEquals("RESOLVED", a.lifecycleState());
            assertEquals("UP", a.semanticState());
        }
        assertEquals("UP", healthQueries.summary(tenantA, siteA.siteId().toString(), null, null, null, null).semanticState());
        Map<String, Object> restoredSvc = serviceImpactService.assessImpactedServices(
                tenantA, java.util.Set.of(router.entityId(), sw.entityId())).get(0);
        assertEquals("HEALTHY", restoredSvc.get("redundancyStatus"));
        assertEquals(Boolean.TRUE, restoredSvc.get("restorationVerified"));
        Incident beforeResolve = incidentRepo.findByTenantAndId(tenantA, incAfterRecovery.incidentId()).orElseThrow();
        Incident resolvedInc = reqNewTx.execute(s -> incidentService.resolve(
                tenantA, beforeResolve.incidentId(), beforeResolve.version(), "alice", "recovered", false, List.of()));
        assertNotNull(resolvedInc.resolvedAt());
        IncidentFlightRecorderBundle.PinnedManifest pinned = flightRecorder.pinIncidentWindow(
                tenantA, resolvedInc.incidentId(), "POST_INCIDENT_REVIEW", "alice");
        assertEquals(64, pinned.manifestHash().length());
        IncidentFlightRecorderBundle.PinnedManifest reloadedPinned = flightRecorder.getPinnedWindow(
                tenantA, resolvedInc.incidentId(), pinned.evidenceWindowId());
        assertEquals(pinned.manifestHash(), reloadedPinned.manifestHash());
        assertEquals(pinned.bundle().evidenceWindowId(), reloadedPinned.bundle().evidenceWindowId());

        // 6b. Activating v2 invalidates stale pre-activation v1 FALSE eval states until re-evaluated under v2
        Thread.sleep(5);
        long v2ExpectedVer = policyRepo.findPolicy(tenantA, policy.policyId()).orElseThrow().version();
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(
                tenantA, policy.policyId(), 2, "BACKTEST", "bt-pg-2", v2ExpectedVer, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(
                tenantA, policy.policyId(), 2, "SHADOW", "sh-pg-2", v2ExpectedVer + 1, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(
                tenantA, policy.policyId(), 2, "ACTIVE", null, v2ExpectedVer + 2, "alice"));
        assertEquals(2, policyRepo.findPolicy(tenantA, policy.policyId()).orElseThrow().currentVersionNo());
        assertFalse("UP".equals(healthQueries.summary(tenantA, siteA.siteId().toString(), null, null, null, null).semanticState()));
        Map<String, Object> staleSvc = serviceImpactService.assessImpactedServices(
                tenantA, java.util.Set.of(router.entityId(), sw.entityId())).get(0);
        assertEquals(Boolean.FALSE, staleSvc.get("restorationVerified"));

        observeCpu(Map.of(router.entityId(), 22.0, sw.entityId(), 20.0));
        Thread.sleep(5);
        reqNewTx.execute(s -> alertGeneration.evaluatePolicy(
                tenantA, policy.policyId(), Instant.now(), null, null, null, "v2-reverify"));
        assertEquals("UP", healthQueries.summary(tenantA, siteA.siteId().toString(), null, null, null, null).semanticState());
        Map<String, Object> reverifiedSvc = serviceImpactService.assessImpactedServices(
                tenantA, java.util.Set.of(router.entityId(), sw.entityId())).get(0);
        assertEquals(Boolean.TRUE, reverifiedSvc.get("restorationVerified"));

        assertEquals(1, topologyRepo.deactivateEdgeWithVersionCheck(tenantA, edgeId, 1L, Instant.now()));
        Incident reopenedInc = reqNewTx.execute(s -> incidentService.reopen(
                tenantA, resolvedInc.incidentId(), resolvedInc.version(), "alice", "verification reopen"));
        assertNull(reopenedInc.resolvedAt());
        assertNull(reopenedInc.closedAt());

        // 7. Dirty-tenant queue overflow (> 1024 entries) + durable catch-up ranking
        for (int i = 0; i < 1030; i++) {
            pipeline.onTelemetryPersisted(UUID.randomUUID(), Instant.now());
        }
        assertTrue(pipeline.pendingTelemetryTenantCount() <= 1024);
        pipelineRepo.recordTelemetryArrival(tenantB, Instant.now().plusSeconds(120), Instant.now());
        List<UUID> prioritized = pipelineRepo.listCandidateTenants(20);
        assertTrue(prioritized.contains(tenantB));
    }
    @Test
    void expiredCycleRollsBackMutationsBeforeReplacementClaimCanCommit() throws Exception {
        UUID tenant = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'lease-before', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenant);
        Instant now = Instant.now();
        assertTrue(pipelineRepo.tryClaimTenantLease(tenant, "claim-a", now, now.plusSeconds(10)));
        jdbc.update("UPDATE platform.op_intel_schedule_state SET lease_expires_at = clock_timestamp() + interval '1 second' WHERE tenant_id = ?", tenant);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var original = workers.submit(() -> pipelineRepo.executeFencedCycle(tenant, "claim-a", () -> {
                jdbc.update("UPDATE platform.tenant SET name = 'stale-write' WHERE tenant_id = ?", tenant);
                entered.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                // Even a prepared SUCCEEDED disposition must roll back on expiry.
                assertEquals(1, pipelineRepo.completeCycle(tenant, "claim-a", Instant.now(),
                        "SUCCEEDED", null, 0, 0, 0, 0, 0));
                return true;
            }));
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            // Wall-clock expiry while the old transaction owns the row lock.
            jdbc.execute("SELECT pg_sleep(1.1)");
            var replacement = workers.submit(() -> pipelineRepo.tryClaimTenantLease(
                    tenant, "claim-b", Instant.now(), Instant.now().plusSeconds(30)));
            assertFalse(replacement.isDone());
            release.countDown();
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> original.get(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("STALE_LEASE_LOST", ((DomainException) failure.getCause()).getCode());
            assertTrue(replacement.get(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("lease-before", jdbc.queryForObject(
                    "SELECT name FROM platform.tenant WHERE tenant_id = ?", String.class, tenant));
            assertEquals("claim-b", pipelineRepo.findByTenant(tenant).orElseThrow().leaseOwner());
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void unexpiredExactClaimCommitsAndStaleClaimCannotMutate() {
        UUID tenant = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'normal-before', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenant);
        Instant now = Instant.now();
        assertTrue(pipelineRepo.tryClaimTenantLease(tenant, "normal-claim", now, now.plusSeconds(30)));
        DomainException stale = assertThrows(DomainException.class,
                () -> pipelineRepo.executeFencedCycle(tenant, "different-claim", () -> {
                    jdbc.update("UPDATE platform.tenant SET name = 'forbidden' WHERE tenant_id = ?", tenant);
                    return true;
                }));
        assertEquals("STALE_LEASE_LOST", stale.getCode());
        assertTrue(pipelineRepo.executeFencedCycle(tenant, "normal-claim", () -> {
            jdbc.update("UPDATE platform.tenant SET name = 'normal-after' WHERE tenant_id = ?", tenant);
            return pipelineRepo.completeCycle(tenant, "normal-claim", Instant.now(),
                    "SUCCEEDED", null, 0, 0, 0, 0, 0) == 1;
        }));
        assertEquals("normal-after", jdbc.queryForObject(
                "SELECT name FROM platform.tenant WHERE tenant_id = ?", String.class, tenant));
        assertNull(pipelineRepo.findByTenant(tenant).orElseThrow().leaseOwner());
    }

    @Test
    void oiCum01MissingApplicablePolicyEvaluationsBlockUpAndRestorationAcrossRealPostgresSelectors() {
        UUID tenantCum = UUID.randomUUID();
        pg.tx().executeWithoutResult(tx -> jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'pg-oi-cum01', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenantCum));

        Site siteMain = reqNewTx.execute(s -> sites.create(tenantCum, null, "cum-dc", null, "UTC"));
        Entity member = reqNewTx.execute(s -> entities.create(tenantCum, "router", "cum-rtr-01", null, null,
                LifecycleState.ACTIVE, siteMain.siteId(), null, null, null, null, "pg-test", List.of()));
        Entity bystander = reqNewTx.execute(s -> entities.create(tenantCum, "server", "cum-other-01", null, null,
                LifecycleState.ACTIVE, siteMain.siteId(), null, null, null, null, "pg-test", List.of()));

        UUID svcId = UUID.randomUUID();
        topologyRepo.insertService(new ServiceDefinition(
                svcId, tenantCum, "Cum01 Service", "CRITICAL", 1, 1L, Instant.now(), Instant.now()));
        topologyRepo.addServiceMember(new ServiceMember(svcId, tenantCum, member.entityId(), "PRIMARY", 1, Instant.now()));

        observeCpu(Map.of(member.entityId(), 19.0, bystander.entityId(), 21.0));
        SIMULATED_COLLECTOR.set(Map.of(
                member.entityId(), CollectorHealthAssessment.HEALTHY,
                bystander.entityId(), CollectorHealthAssessment.HEALTHY));

        AlertPolicyDefinitionV1 siteDef = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("SITE", siteMain.siteId(), "cpu.utilization", null, false),
                "CPU",
                ThresholdExprV1.staticExpr("cum-site", "cpu.utilization",
                        ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")),
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300),
                "contract-cpu-v1",
                Map.of());
        UUID sitePolicyId = reqNewTx.execute(s -> policyService.create(tenantCum, "cum-site", "CPU", Map.of(), siteDef, "alice"))
                .policy().policyId();
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, sitePolicyId, 1, "BACKTEST", "bt-1", 1L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, sitePolicyId, 1, "SHADOW", "sh-1", 2L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, sitePolicyId, 1, "ACTIVE", null, 3L, "alice"));

        // 1. Active SITE policy with NO eval row -> UNKNOWN / MONITORING_DEGRADED / restorationVerified=false
        assertEquals("UNKNOWN", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());
        Map<String, Object> step1Svc = serviceImpactService.assessImpactedServices(tenantCum, java.util.Set.of(member.entityId())).get(0);
        assertEquals("MONITORING_DEGRADED", step1Svc.get("semanticState"));
        assertEquals(Boolean.FALSE, step1Svc.get("restorationVerified"));

        // 2. Evaluate SITE policy (FALSE), then activate second SERVICE policy without eval row -> still UNKNOWN / MONITORING_DEGRADED
        reqNewTx.execute(s -> alertGeneration.evaluatePolicy(tenantCum, sitePolicyId, Instant.now(), null, null, null, "eval-1"));
        AlertPolicyDefinitionV1 svcDef = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("SERVICE", svcId, "cpu.utilization", null, false),
                "CPU",
                ThresholdExprV1.staticExpr("cum-svc", "cpu.utilization",
                        ComparisonV1.simple("GT", 88.0, "%"),
                        ComparisonV1.simple("LE", 70.0, "%")),
                null,
                siteDef.severityMapping(), siteDef.evaluationCadence(), siteDef.evidenceContractRef(), Map.of());
        UUID svcPolicyId = reqNewTx.execute(s -> policyService.create(tenantCum, "cum-svc", "CPU", Map.of(), svcDef, "alice"))
                .policy().policyId();
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, svcPolicyId, 1, "BACKTEST", "bt-2", 1L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, svcPolicyId, 1, "SHADOW", "sh-2", 2L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, svcPolicyId, 1, "ACTIVE", null, 3L, "alice"));

        assertEquals("UNKNOWN", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());
        Map<String, Object> step2Svc = serviceImpactService.assessImpactedServices(tenantCum, java.util.Set.of(member.entityId())).get(0);
        assertEquals("MONITORING_DEGRADED", step2Svc.get("semanticState"));
        assertEquals(Boolean.FALSE, step2Svc.get("restorationVerified"));

        // 3. Evaluate second policy AND leave an unrelated ENTITY policy on bystander unevaluated -> member/service is UP & HEALTHY
        reqNewTx.execute(s -> alertGeneration.evaluatePolicy(tenantCum, svcPolicyId, Instant.now(), null, null, null, "eval-2"));
        AlertPolicyDefinitionV1 unrelatedDef = new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("ENTITY", bystander.entityId(), "cpu.utilization", null, false),
                "CPU",
                siteDef.rootCondition(), null,
                siteDef.severityMapping(), siteDef.evaluationCadence(), siteDef.evidenceContractRef(), Map.of());
        UUID unrelatedPolicyId = reqNewTx.execute(s -> policyService.create(tenantCum, "cum-bystander", "CPU", Map.of(), unrelatedDef, "alice"))
                .policy().policyId();
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, unrelatedPolicyId, 1, "BACKTEST", "bt-3", 1L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, unrelatedPolicyId, 1, "SHADOW", "sh-3", 2L, "alice"));
        reqNewTx.executeWithoutResult(s -> policyService.advanceLifecycle(tenantCum, unrelatedPolicyId, 1, "ACTIVE", null, 3L, "alice"));

        assertEquals("UP", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());
        Map<String, Object> step3Svc = serviceImpactService.assessImpactedServices(tenantCum, java.util.Set.of(member.entityId())).get(0);
        assertEquals("HEALTHY", step3Svc.get("redundancyStatus"));
        assertEquals(Boolean.TRUE, step3Svc.get("restorationVerified"));

        // Re-reading one persisted observation cannot fabricate a newer, unevaluated sample.
        Instant evaluatedObservation = SIMULATED_TELEMETRY.get().observedAt();
        assertEquals(evaluatedObservation,
                policyRepo.loadEvalState(tenantCum, sitePolicyId, member.entityId()).lastObservedAt());
        assertEquals(evaluatedObservation,
                policyRepo.loadEvalState(tenantCum, svcPolicyId, member.entityId()).lastObservedAt());
        assertEquals("UP", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());

        // A genuinely new clear sample is UNKNOWN until every applicable policy evaluates it.
        observeCpu(Map.of(member.entityId(), 19.0, bystander.entityId(), 21.0));
        assertTrue(SIMULATED_TELEMETRY.get().observedAt().isAfter(evaluatedObservation));
        assertEquals("UNKNOWN", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());
        assertEquals(Boolean.FALSE, serviceImpactService.assessImpactedServices(
                tenantCum, java.util.Set.of(member.entityId())).get(0).get("restorationVerified"));
        reqNewTx.execute(s -> alertGeneration.evaluatePolicy(tenantCum, sitePolicyId, Instant.now(), null, null, null, "new-sample-site"));
        assertEquals("UNKNOWN", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());
        reqNewTx.execute(s -> alertGeneration.evaluatePolicy(tenantCum, svcPolicyId, Instant.now(), null, null, null, "new-sample-service"));
        assertEquals("UP", healthQueries.summary(tenantCum, null, null, svcId.toString(), null, null).semanticState());
        assertEquals(Boolean.TRUE, serviceImpactService.assessImpactedServices(
                tenantCum, java.util.Set.of(member.entityId())).get(0).get("restorationVerified"));
    }

    @Test
    void flightRecorderJsonbRoundTripStrictHistoricalCompatibilityAndTamperRejection() throws Exception {
        UUID tenant = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'ifr-strict-jsonb', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenant);
        UUID incidentId = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        incidentRepo.insert(new Incident(incidentId, tenant, "ifr-strict-" + incidentId, "Strict IFR",
                "OPEN", "P1", null, Map.of("counter", new java.math.BigInteger("18446744073709551615")),
                "PENDING", "NONE", now, null, null, null, 1L, now, now));
        var pinned = reqNewTx.execute(tx -> flightRecorder.pinIncidentWindow(tenant, incidentId, "MANUAL", "alice"));
        var loaded = flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId());
        assertEquals(pinned.manifestHash(), loaded.manifestHash());
        assertEquals(new java.math.BigInteger("18446744073709551615"), loaded.bundle().incident().rootScope().get("counter"));
        assertEquals(pinned.bundle().windowStart(), loaded.bundle().windowStart());
        assertEquals(pinned.bundle().windowEnd(), loaded.bundle().windowEnd());

        // Independent Java-only JSON parser: production repository still uses application module discovery.
        ObjectMapper json = new ObjectMapper()
                .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        String originalDetail = jdbc.queryForObject("SELECT detail::text FROM platform.incident_event WHERE event_id = ?",
                String.class, pinned.eventId());
        com.fasterxml.jackson.databind.node.ObjectNode original = (com.fasterxml.jackson.databind.node.ObjectNode)
                json.readTree(originalDetail).get("snapshot");
        assertEquals(pinned.manifestHash(), snapshotDigest(json, original));

        // Exact original 23-component snapshot shape; only telemetry was added later.
        var historical = original.deepCopy();
        historical.remove("telemetrySnapshotsByEntity");
        writePinnedSnapshot(json, pinned.eventId(), historical);
        String historicalDigest = snapshotDigest(json, historical);
        var old = flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId());
        assertTrue(old.bundle().telemetrySnapshotsByEntity().isEmpty());
        assertEquals(historicalDigest, old.manifestHash());
        assertEquals(historical.toString(), json.readTree(jdbc.queryForObject(
                "SELECT detail::text FROM platform.incident_event WHERE event_id = ?", String.class, pinned.eventId()))
                .get("snapshot").toString());
        historical.remove(List.of("requestedBy", "completenessScore", "latestRcaRevision"));
        writePinnedSnapshot(json, pinned.eventId(), historical);
        var optionalOmitted = flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId());
        assertEquals(snapshotDigest(json, historical), optionalOmitted.manifestHash());
        assertNull(optionalOmitted.bundle().completenessScore(),
                "Historical omission of completenessScore must remain absent, not default to 0");
        assertNull(optionalOmitted.completenessScore());
        var explicitNullScore = historical.deepCopy();
        explicitNullScore.putNull("completenessScore");
        writePinnedSnapshot(json, pinned.eventId(), explicitNullScore);
        var nullScoreLoaded = flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId());
        assertEquals(snapshotDigest(json, explicitNullScore), nullScoreLoaded.manifestHash());
        assertNull(nullScoreLoaded.bundle().completenessScore(),
                "Explicit JSON null completenessScore must remain unavailable, not reject or fabricate 0");

        List<java.util.function.Consumer<com.fasterxml.jackson.databind.node.ObjectNode>> corruptions = List.of(
                n -> n.put("unknownSchemaField", true),
                n -> ((com.fasterxml.jackson.databind.node.ObjectNode) n.get("incident")).put("unknownNestedField", true),
                n -> n.remove("windowStart"),
                n -> n.put("windowEnd", now.minusSeconds(3600).toString()),
                n -> n.remove("capturedAt"),
                n -> n.remove("incidentEvents"),
                n -> n.put("completenessScore", 101),
                n -> n.put("tenantId", UUID.randomUUID().toString()),
                n -> n.put("incidentId", UUID.randomUUID().toString()),
                n -> n.put("evidenceWindowId", UUID.randomUUID().toString()),
                n -> ((com.fasterxml.jackson.databind.node.ObjectNode) n.get("incident")).put("tenantId", UUID.randomUUID().toString()),
                n -> ((com.fasterxml.jackson.databind.node.ObjectNode) n.get("incident")).put("incidentId", UUID.randomUUID().toString()));
        for (int i = 0; i < corruptions.size(); i++) {
            var malformed = original.deepCopy();
            corruptions.get(i).accept(malformed);
            writePinnedSnapshot(json, pinned.eventId(), malformed); // Deliberately hash-valid malformed payload.
            DomainException ex = assertThrows(DomainException.class,
                    () -> flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId()), "corruption " + i);
            assertEquals("DATA_INTEGRITY_ERROR", ex.getCode(), "corruption " + i);
        }
        writePinnedSnapshot(json, pinned.eventId(), original);
        jdbc.update("UPDATE platform.incident_event SET detail = jsonb_set(detail, '{manifestHash}', '\"bad\"'::jsonb) WHERE event_id = ?",
                pinned.eventId());
        assertEquals("DATA_INTEGRITY_ERROR", assertThrows(DomainException.class,
                () -> flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId())).getCode());
        for (String key : List.of("snapshot", "manifestHash")) {
            jdbc.update("UPDATE platform.incident_event SET detail = CAST(? AS jsonb) - ? WHERE event_id = ?",
                    originalDetail, key, pinned.eventId());
            assertEquals("DATA_INTEGRITY_ERROR", assertThrows(DomainException.class,
                    () -> flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId())).getCode());
        }
        jdbc.update("UPDATE platform.incident_event SET detail = CAST(? AS jsonb) WHERE event_id = ?", originalDetail, pinned.eventId());
        assertEquals(pinned.manifestHash(), flightRecorder.getPinnedWindow(tenant, incidentId, pinned.evidenceWindowId()).manifestHash());
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'ifr-other', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, otherTenant);
        assertEquals("INCIDENT_NOT_FOUND", assertThrows(DomainException.class,
                () -> flightRecorder.getPinnedWindow(otherTenant, incidentId, pinned.evidenceWindowId())).getCode());
        assertEquals("INCIDENT_NOT_FOUND", assertThrows(DomainException.class,
                () -> flightRecorder.getPinnedWindow(tenant, UUID.randomUUID(), pinned.evidenceWindowId())).getCode());
    }

    @Test
    void concurrentActivationRejectsOldVersionEvaluationAfterTelemetryAcquisition() throws Exception {
        UUID tenant = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'activation-fence', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenant);
        Entity entity = reqNewTx.execute(tx -> entities.create(tenant, "server", "activation-fence", null, null,
                LifecycleState.ACTIVE, null, null, null, null, null, "pg-test", List.of()));
        AlertPolicyDefinitionV1 v1 = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("ENTITY", entity.entityId(), "cpu.utilization", null, false), "CPU",
                ThresholdExprV1.staticExpr("cpu", "cpu.utilization", ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")), null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300), "cpu-v1", Map.of());
        UUID policyId = reqNewTx.execute(tx -> policyService.create(tenant, "activation-fence", "CPU", Map.of(), v1, "alice"))
                .policy().policyId();
        reqNewTx.executeWithoutResult(tx -> policyService.advanceLifecycle(tenant, policyId, 1, "BACKTEST", "bt-1", 1L, "alice"));
        reqNewTx.executeWithoutResult(tx -> policyService.advanceLifecycle(tenant, policyId, 1, "SHADOW", "sh-1", 2L, "alice"));
        reqNewTx.executeWithoutResult(tx -> policyService.advanceLifecycle(tenant, policyId, 1, "ACTIVE", null, 3L, "alice"));
        AlertPolicyDefinitionV1 v2 = new AlertPolicyDefinitionV1("1.0", v1.subjectSelector(), "CPU",
                ThresholdExprV1.staticExpr("cpu-v2", "cpu.utilization", ComparisonV1.simple("GT", 10.0, "%"),
                        ComparisonV1.simple("LE", 5.0, "%")), null, v1.severityMapping(), v1.evaluationCadence(),
                "cpu-v2", Map.of());
        long beforeCreate = policyRepo.findPolicy(tenant, policyId).orElseThrow().version();
        reqNewTx.execute(tx -> policyService.createVersion(tenant, policyId, beforeCreate, v2));
        long beforeBacktest = policyRepo.findPolicy(tenant, policyId).orElseThrow().version();
        reqNewTx.executeWithoutResult(tx -> policyService.advanceLifecycle(tenant, policyId, 2, "BACKTEST", "bt-2", beforeBacktest, "alice"));
        reqNewTx.executeWithoutResult(tx -> policyService.advanceLifecycle(tenant, policyId, 2, "SHADOW", "sh-2", beforeBacktest + 1, "alice"));
        Instant observed = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var samples = Map.of(entity.entityId(), Map.of("cpu.utilization",
                new com.platform.core.domain.alert.MetricSample("cpu.utilization", 20.0, null, 1, observed, "%")));
        reqNewTx.execute(tx -> alertGeneration.evaluatePolicy(tenant, policyId, Instant.now(), samples, null, null, "v1-clear"));
        assertEquals(com.platform.core.domain.alert.TriState.FALSE,
                policyRepo.loadEvalState(tenant, policyId, entity.entityId()).lastEvalResult());

        CountDownLatch fetched = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TelemetryHealthEvidencePort blockedTelemetry = (t, ids, from, to) -> {
            fetched.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("fixture release timeout");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            return new TelemetryEvidenceBatch(true, Map.of(entity.entityId(), new EntityTelemetrySnapshot(
                    entity.entityId(), 1, observed, 1, "sensor-pg", "SNMP",
                    Map.of("cpu.utilization", 20.0), Map.of("cpu.utilization", 1), Map.of())));
        };
        CollectorHealthPort collectors = (t, ids, asOf) -> Map.of(entity.entityId(),
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-pg", observed));
        AlertGenerationService evaluator = new AlertGenerationService(tenants, entities, policyRepo, alertRepo,
                alertEventRepo, evidenceRepo, blockedTelemetry, collectors, new MembershipRepository(pg.namedJdbc()),
                maintenanceRepo, muteRepo, suppressionRepo, topologyRepo,
                reqNewTx.getTransactionManager());
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<DomainException> stale = pool.submit(() -> assertThrows(DomainException.class,
                    () -> reqNewTx.execute(tx -> evaluator.evaluatePolicy(tenant, policyId, Instant.now(), null, null, null, "old-v1"))));
            assertTrue(fetched.await(10, TimeUnit.SECONDS));
            // Activation must finish while telemetry I/O is blocked: no policy lock across remote reads.
            long expected = policyRepo.findPolicy(tenant, policyId).orElseThrow().version();
            reqNewTx.executeWithoutResult(tx -> policyService.advanceLifecycle(tenant, policyId, 2, "ACTIVE", null, expected, "alice"));
            assertEquals(com.platform.core.domain.alert.TriState.UNKNOWN,
                    policyRepo.loadEvalState(tenant, policyId, entity.entityId()).lastEvalResult());
            assertNull(policyRepo.loadEvalState(tenant, policyId, entity.entityId()).lastObservedAt());
            release.countDown();
            assertEquals("STALE_VERSION", stale.get(15, TimeUnit.SECONDS).getCode());
            assertEquals(com.platform.core.domain.alert.TriState.UNKNOWN,
                    policyRepo.loadEvalState(tenant, policyId, entity.entityId()).lastEvalResult());
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM platform.alert_current WHERE tenant_id = ?",
                    Integer.class, tenant));
            reqNewTx.execute(tx -> alertGeneration.evaluatePolicy(tenant, policyId, Instant.now(), samples, null, null, "v2-eval"));
            assertEquals(com.platform.core.domain.alert.TriState.TRUE,
                    policyRepo.loadEvalState(tenant, policyId, entity.entityId()).lastEvalResult());
            assertEquals(2, alertRepo.listFiltered(tenant, null, null, null, entity.entityId(), null, null, null, 10, 0L)
                    .get(0).policyVersionNo());
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void f1ActivationResetsBothPersistedEntityStreaksAndRequiresTwoNewClears(
            org.junit.jupiter.api.TestReporter reporter) {
        UUID tenant = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, 'pg-f1-activation', 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenant);
        Site site = reqNewTx.execute(tx -> sites.create(tenant, null, "f1-site", null, "UTC"));
        Entity a = reqNewTx.execute(tx -> entities.create(tenant, "server", "f1-a", null, null,
                LifecycleState.ACTIVE, site.siteId(), null, null, null, null, "pg-test", List.of()));
        Entity b = reqNewTx.execute(tx -> entities.create(tenant, "server", "f1-b", null, null,
                LifecycleState.ACTIVE, site.siteId(), null, null, null, null, "pg-test", List.of()));
        AlertPolicyDefinitionV1 v1 = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("SITE", site.siteId(), "cpu.utilization", null, false), "CPU",
                ThresholdExprV1.staticExpr("f1-cpu-v1", "cpu.utilization", ComparisonV1.simple("GT", 90.0, "%"),
                        ComparisonV1.simple("LE", 75.0, "%")), null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, 2), "pg-f1-v1", Map.of());
        AlertPolicyDefinitionV1 v2 = new AlertPolicyDefinitionV1("1.0", v1.subjectSelector(), "CPU",
                ThresholdExprV1.staticExpr("f1-cpu-v2", "cpu.utilization", ComparisonV1.simple("GT", 85.0, "%"),
                        ComparisonV1.simple("LE", 70.0, "%")), null, v1.severityMapping(),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300, 2), "pg-f1-v2", Map.of());
        UUID policy = reqNewTx.execute(tx -> policyService.create(tenant, "f1-activation", "CPU", Map.of(), v1, "alice"))
                .policy().policyId();
        progressF1Policy(tenant, policy, 1, "BACKTEST", "pg-bt-1");
        progressF1Policy(tenant, policy, 1, "SHADOW", "pg-sh-1");
        progressF1Policy(tenant, policy, 1, "ACTIVE", null);
        reqNewTx.execute(tx -> policyService.createVersion(
                tenant, policy, policyRepo.findPolicy(tenant, policy).orElseThrow().version(), v2));
        progressF1Policy(tenant, policy, 2, "BACKTEST", "pg-bt-2");
        progressF1Policy(tenant, policy, 2, "SHADOW", "pg-sh-2");

        SimulatedTelemetry savedTelemetry = SIMULATED_TELEMETRY.get();
        Map<UUID, String> savedCollector = SIMULATED_COLLECTOR.get();
        try {
            SIMULATED_COLLECTOR.set(Map.of(a.entityId(), CollectorHealthAssessment.HEALTHY,
                    b.entityId(), CollectorHealthAssessment.HEALTHY));
            Instant fireAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            var fired = evaluateF1PostgresTick(tenant, policy, a, b, fireAt, 99.0);
            assertEquals(1, fired.versionNo());
            assertEquals(2, fired.evaluatedEntities());
            assertEquals(2, fired.alertsCreated());
            Map<UUID, UUID> alertIds = fired.alerts().stream().collect(java.util.stream.Collectors.toMap(
                    AlertCurrent::entityId, AlertCurrent::alertId));
            assertEquals(java.util.Set.of(a.entityId(), b.entityId()), alertIds.keySet());

            Instant v1ClearAt = fireAt.plus(1, java.time.temporal.ChronoUnit.MICROS);
            var seeded = evaluateF1PostgresTick(tenant, policy, a, b, v1ClearAt, 20.0);
            assertEquals(1, seeded.versionNo());
            assertEquals(2, seeded.evaluatedEntities());
            assertEquals(0, seeded.alertsResolved());
            var v1Seed = new F1ActivationRow(1, v1ClearAt, v1ClearAt, v1ClearAt);
            for (UUID entity : List.of(a.entityId(), b.entityId())) {
                assertEquals(v1Seed, readF1ActivationRow(tenant, policy, entity));
                assertEquals("NEW", alertRepo.findByTenantAndId(tenant, alertIds.get(entity)).orElseThrow().lifecycleState());
            }

            progressF1Policy(tenant, policy, 2, "ACTIVE", null);
            Instant activatedAt = policyRepo.findVersion(tenant, policy, 2).orElseThrow().activatedAt();
            assertTrue(activatedAt.isAfter(v1ClearAt), "v2 must activate after both v1 streak seeds");
            var expectedReset = new F1ActivationRow(0, activatedAt, null, activatedAt);
            var resetA = readF1ActivationRow(tenant, policy, a.entityId());
            var resetB = readF1ActivationRow(tenant, policy, b.entityId());
            reporter.publishEntry("activationReset", "A=" + resetA + " B=" + resetB);
            org.junit.jupiter.api.Assertions.assertAll("both real rows reset before any v2 evaluation",
                    () -> assertEquals(expectedReset, resetA),
                    () -> assertEquals(expectedReset, resetB),
                    () -> assertEquals(com.platform.core.domain.alert.TriState.UNKNOWN,
                            policyRepo.loadEvalState(tenant, policy, a.entityId()).lastEvalResult()),
                    () -> assertEquals(com.platform.core.domain.alert.TriState.UNKNOWN,
                            policyRepo.loadEvalState(tenant, policy, b.entityId()).lastEvalResult()));

            Instant firstClearAt = activatedAt.plusSeconds(60);
            var first = evaluateF1PostgresTick(tenant, policy, a, b, firstClearAt, 20.0);
            assertEquals(2, first.versionNo());
            assertEquals(2, first.evaluatedEntities());
            assertEquals(0, first.alertsResolved(), "first genuinely new v2 clear cannot resolve either alert");
            var firstRow = new F1ActivationRow(1, firstClearAt, firstClearAt, firstClearAt);
            for (UUID entity : List.of(a.entityId(), b.entityId())) {
                assertEquals(firstRow, readF1ActivationRow(tenant, policy, entity));
                assertEquals("NEW", alertRepo.findByTenantAndId(tenant, alertIds.get(entity)).orElseThrow().lifecycleState());
            }

            Instant secondClearAt = firstClearAt.plusSeconds(60);
            var second = evaluateF1PostgresTick(tenant, policy, a, b, secondClearAt, 20.0);
            assertEquals(2, second.versionNo());
            assertEquals(2, second.evaluatedEntities());
            assertEquals(2, second.alertsResolved());
            for (UUID entity : List.of(a.entityId(), b.entityId())) {
                UUID alertId = alertIds.get(entity);
                AlertCurrent stored = alertRepo.findByTenantAndId(tenant, alertId).orElseThrow();
                assertEquals("RESOLVED", stored.lifecycleState());
                assertEquals(2, stored.policyVersionNo());
                var resolutionTimes = alertEventRepo.listForAlert(tenant, alertId).stream()
                        .filter(event -> "RESOLVED".equals(event.toState()))
                        .map(com.platform.core.domain.alert.AlertLifecycleEvent::occurredAt)
                        .toList();
                assertEquals(List.of(secondClearAt), resolutionTimes);
                reporter.publishEntry(entity.equals(a.entityId()) ? "entityAResolvedAt" : "entityBResolvedAt",
                        resolutionTimes.get(0).toString());
            }
        } finally {
            SIMULATED_TELEMETRY.set(savedTelemetry);
            SIMULATED_COLLECTOR.set(savedCollector);
        }
    }

    private static void progressF1Policy(UUID tenant, UUID policy, int version, String target, String evidence) {
        reqNewTx.executeWithoutResult(tx -> {
            long expected = policyRepo.findPolicy(tenant, policy).orElseThrow().version();
            policyService.advanceLifecycle(tenant, policy, version, target, evidence, expected, "alice");
        });
    }

    private static AlertGenerationService.PolicyEvaluationSummary evaluateF1PostgresTick(
            UUID tenant, UUID policy, Entity a, Entity b, Instant tick, double cpu) {
        SIMULATED_TELEMETRY.set(new SimulatedTelemetry(Map.of(a.entityId(), cpu, b.entityId(), cpu), tick));
        return reqNewTx.execute(tx -> alertGeneration.evaluatePolicy(tenant, policy, tick, null, null, null, "pg-f1"));
    }

    private record F1ActivationRow(int count, Instant lastUnknownAt, Instant lastObservedAt, Instant updatedAt) {}

    private static F1ActivationRow readF1ActivationRow(UUID tenant, UUID policy, UUID entity) {
        return jdbc.queryForObject("""
                SELECT consecutive_clear_count, last_unknown_at, last_observed_at, updated_at
                  FROM platform.alert_policy_eval_state
                 WHERE tenant_id = ? AND policy_id = ? AND entity_id = ?
                """, (rs, index) -> {
                    var marker = rs.getTimestamp("last_unknown_at");
                    var watermark = rs.getTimestamp("last_observed_at");
                    return new F1ActivationRow(rs.getInt("consecutive_clear_count"),
                            marker == null ? null : marker.toInstant(),
                            watermark == null ? null : watermark.toInstant(),
                            rs.getTimestamp("updated_at").toInstant());
                }, tenant, policy, entity);
    }

    private static String snapshotDigest(ObjectMapper json, com.fasterxml.jackson.databind.JsonNode snapshot) throws Exception {
        Object javaValue = json.readValue(snapshot.toString(), Object.class);
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsBytes(javaValue)));
    }

    private static void writePinnedSnapshot(ObjectMapper json, UUID eventId,
                                            com.fasterxml.jackson.databind.JsonNode snapshot) throws Exception {
        jdbc.update("""
                UPDATE platform.incident_event
                   SET detail = jsonb_set(jsonb_set(detail, '{snapshot}', CAST(? AS jsonb)),
                                          '{manifestHash}', to_jsonb(CAST(? AS text)))
                 WHERE event_id = ?
                """, snapshot.toString(), snapshotDigest(json, snapshot), eventId);
    }

}
