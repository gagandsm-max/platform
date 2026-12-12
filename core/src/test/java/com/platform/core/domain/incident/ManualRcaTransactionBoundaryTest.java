package com.platform.core.domain.incident;

import com.platform.core.api.IncidentAndRcaController;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.EvalStateSnapshot;
import com.platform.core.domain.alert.TriState;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.AlertPolicyRepository.ActivePolicyEvalEvidence;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Spring AOP proxy + controller regression for OI-CUM-02: proves manual HTTP
 * {@code /rca:evaluate} and {@code /rca/{rcaId}:rerun} execute external ClickHouse/collector
 * prefetch strictly outside any Spring transaction / {@code FOR UPDATE} lock, fail safely on
 * telemetry outages without acquiring row locks, and reject post-prefetch membership drift.
 */
class ManualRcaTransactionBoundaryTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000101");
    private static final UUID INCIDENT_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000201");
    private static final UUID RCA_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000301");
    private static final UUID SVC_ID = UUID.fromString("018f0e0a-0000-7000-8000-000000000401");
    private static final UUID POLICY_1 = UUID.fromString("018f0e0a-0000-7000-8000-00000000f511");
    private static final UUID ALERT_1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000501");
    private static final UUID M1 = UUID.fromString("018f0e0a-0000-7000-8000-000000000601");
    private static final UUID M2 = UUID.fromString("018f0e0a-0000-7000-8000-000000000602");
    private static final Instant NOW = Instant.parse("2026-12-10T05:00:00Z");

    private TenantService tenants;
    private IncidentRepository incidentRepo;
    private AlertCurrentRepository alertRepo;
    private RcaRepository rcaRepo;
    private TopologyDependencyRepository topologyRepo;
    private CollectorHealthPort collectorPort;
    private TelemetryHealthEvidencePort telemetryPort;
    private AlertPolicyRepository policyRepo;

    @BeforeEach
    void setUp() {
        tenants = mock(TenantService.class);
        incidentRepo = mock(IncidentRepository.class);
        alertRepo = mock(AlertCurrentRepository.class);
        rcaRepo = mock(RcaRepository.class);
        topologyRepo = mock(TopologyDependencyRepository.class);
        collectorPort = mock(CollectorHealthPort.class);
        telemetryPort = mock(TelemetryHealthEvidencePort.class);
        policyRepo = mock(AlertPolicyRepository.class);

        doNothing().when(tenants).requireExists(TENANT);
        Incident openInc = new Incident(
                INCIDENT_ID, TENANT, "root:" + M1, "Core link flap", "OPEN", "HIGH",
                null, Map.of(), "INCONCLUSIVE", null, NOW.minusSeconds(120),
                null, null, null, 1L, NOW.minusSeconds(120), NOW.minusSeconds(120));
        when(incidentRepo.findByTenantAndId(TENANT, INCIDENT_ID)).thenReturn(Optional.of(openInc));
        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, INCIDENT_ID)).thenReturn(Optional.of(openInc));
        when(incidentRepo.listLinkedAlertIds(TENANT, INCIDENT_ID)).thenReturn(List.of(ALERT_1));
        when(alertRepo.findByTenantAndId(TENANT, ALERT_1)).thenReturn(Optional.of(alert(ALERT_1, M1)));
        when(alertRepo.listFiltered(eq(TENANT), any(), any(), any(), eq(M1), any(), any(), any(), anyInt(), anyLong()))
                .thenReturn(List.of(alert(ALERT_1, M1)));

        ServiceDefinition svc = new ServiceDefinition(SVC_ID, TENANT, "Edge Service", "CRITICAL", 1, 1L, NOW, NOW);
        when(topologyRepo.listServicesForEntitiesBounded(eq(TENANT), any(), anyInt())).thenReturn(List.of(svc));
        when(topologyRepo.listServiceMembersBounded(TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenReturn(List.of(new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW)));
        when(topologyRepo.listActiveEdges(TENANT)).thenReturn(List.of());
        when(policyRepo.listActivePolicyEvalEvidenceByEntity(eq(TENANT), any()))
                .thenReturn(Map.of(M1, List.of(new ActivePolicyEvalEvidence(POLICY_1, 1, new EvalStateSnapshot(
                        2, 0, NOW.minusSeconds(60), null, TriState.TRUE, NOW.minusSeconds(5), null, 95.0, 0, null, false)))));
        when(collectorPort.assessEntities(eq(TENANT), any(), any()))
                .thenReturn(Map.of(M1, new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "s1", NOW)));
        when(incidentRepo.updateIncidentStateWithVersionCheck(
                any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), any())).thenReturn(1);
    }

    @Test
    void manualEvaluateAndRerunPrefetchTelemetryBeforeSpringTransactionAndRowLock() {
        List<String> timeline = new ArrayList<>();
        AtomicInteger telemetryCallsInsideTx = new AtomicInteger();

        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any())).thenAnswer(inv -> {
            assertFalse(
                    TransactionSynchronizationManager.isActualTransactionActive(),
                    "External telemetry prefetch must execute outside any Spring transaction");
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                telemetryCallsInsideTx.incrementAndGet();
            }
            timeline.add("telemetry-prefetch");
            return new TelemetryEvidenceBatch(true, Map.of(
                    M1, new EntityTelemetrySnapshot(M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp",
                            Map.of("cpu", 95.0), Map.of("cpu", 1), Map.of())));
        });
        when(incidentRepo.findByTenantAndIdForUpdate(TENANT, INCIDENT_ID)).thenAnswer(inv -> {
            assertTrue(
                    TransactionSynchronizationManager.isActualTransactionActive(),
                    "Row lock acquisition must run inside active Spring transaction");
            timeline.add("row-lock");
            return Optional.of(new Incident(
                    INCIDENT_ID, TENANT, "root:" + M1, "Core link flap", "OPEN", "HIGH",
                    null, Map.of(), "INCONCLUSIVE", null, NOW.minusSeconds(120),
                    null, null, null, 1L, NOW.minusSeconds(120), NOW.minusSeconds(120)));
        });
        when(rcaRepo.findByTenantAndIncident(TENANT, INCIDENT_ID)).thenReturn(Optional.empty());
        when(rcaRepo.findByTenantAndId(TENANT, RCA_ID)).thenReturn(Optional.of(
                new RcaInvestigation(RCA_ID, TENANT, INCIDENT_ID, "CONCLUDED", 1, 1L, NOW, NOW)));

        try (AnnotationConfigApplicationContext ctx = buildSpringContext()) {
            IncidentAndRcaController controller = ctx.getBean(IncidentAndRcaController.class);
            TestingAuthenticationToken auth = new TestingAuthenticationToken("alice", "n/a");

            RcaRevision rev = controller.evaluateIncidentRca(TENANT, INCIDENT_ID, auth);
            assertNotNull(rev);
            assertEquals("CONCLUDED", rev.outcome());
            assertEquals(List.of("telemetry-prefetch", "row-lock"), timeline);
            assertEquals(0, telemetryCallsInsideTx.get());

            timeline.clear();
            controller.rerun(TENANT, RCA_ID, auth);
            assertEquals(List.of("telemetry-prefetch", "row-lock"), timeline);
            assertEquals(0, telemetryCallsInsideTx.get());
        }
    }

    @Test
    void telemetryStoreOutageDuringPrefetchNeverAcquiresRowLockOrWritesUnsupportedRevision() {
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(false, Map.of()));

        try (AnnotationConfigApplicationContext ctx = buildSpringContext()) {
            IncidentAndRcaController controller = ctx.getBean(IncidentAndRcaController.class);
            DomainException ex = assertThrows(
                    DomainException.class,
                    () -> controller.evaluateIncidentRca(TENANT, INCIDENT_ID, new TestingAuthenticationToken("alice", "n/a")));
            assertEquals("ALERT_STORE_UNAVAILABLE", ex.getCode());
            verify(incidentRepo, never()).findByTenantAndIdForUpdate(any(), any());
            verify(rcaRepo, never()).insertRevision(any());
        }
    }

    @Test
    void postPrefetchServiceMembershipDriftIsRejectedInsideLockWithoutRequeryingTelemetry() {
        AtomicReference<List<ServiceMember>> currentMembers = new AtomicReference<>(
                List.of(new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW)));
        when(topologyRepo.listServiceMembersBounded(TENANT, SVC_ID, ServiceImpactService.MAX_MEMBERS_PER_SERVICE + 1))
                .thenAnswer(inv -> currentMembers.get());
        when(telemetryPort.readLatestForEntities(eq(TENANT), any(), any(), any()))
                .thenReturn(new TelemetryEvidenceBatch(true, Map.of(
                        M1, new EntityTelemetrySnapshot(M1, 1, NOW.minusSeconds(10), 1, "s1", "snmp",
                                Map.of("cpu", 95.0), Map.of("cpu", 1), Map.of()))));

        try (AnnotationConfigApplicationContext ctx = buildSpringContext()) {
            RcaEngineService rcaProxy = ctx.getBean(RcaEngineService.class);
            RcaEngineService.ManualRcaPrefetch prefetched = rcaProxy.prefetchManualIncidentRca(TENANT, INCIDENT_ID);

            // Simulate concurrent service membership expansion after ClickHouse prefetch and before row lock.
            currentMembers.set(List.of(
                    new ServiceMember(SVC_ID, TENANT, M1, "PRIMARY", 1, NOW),
                    new ServiceMember(SVC_ID, TENANT, M2, "REDUNDANT", 1, NOW)));

            DomainException ex = assertThrows(
                    DomainException.class,
                    () -> rcaProxy.evaluateManualRcaWithPrefetched(TENANT, INCIDENT_ID, "alice", prefetched));
            assertEquals("RESOURCE_CONFLICT", ex.getCode());
            verify(telemetryPort, org.mockito.Mockito.times(1)).readLatestForEntities(eq(TENANT), any(), any(), any());
            verify(rcaRepo, never()).insertRevision(any());
        }
    }

    private AnnotationConfigApplicationContext buildSpringContext() {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean("clock", Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC));
        ctx.registerBean("tenants", TenantService.class, () -> tenants);
        ctx.registerBean("incidentRepo", IncidentRepository.class, () -> incidentRepo);
        ctx.registerBean("alertRepo", AlertCurrentRepository.class, () -> alertRepo);
        ctx.registerBean("rcaRepo", RcaRepository.class, () -> rcaRepo);
        ctx.registerBean("topologyRepo", TopologyDependencyRepository.class, () -> topologyRepo);
        ctx.registerBean("collectorPort", CollectorHealthPort.class, () -> collectorPort);
        ctx.registerBean("telemetryPort", TelemetryHealthEvidencePort.class, () -> telemetryPort);
        ctx.registerBean("policyRepo", AlertPolicyRepository.class, () -> policyRepo);
        ctx.register(SpringTxConfig.class);
        ctx.refresh();
        return ctx;
    }

    private static AlertCurrent alert(UUID alertId, UUID entityId) {
        return new AlertCurrent(
                alertId, TENANT, "policy:" + entityId, entityId, POLICY_1, 1,
                "DOWN", "CRITICAL", "HIGH", "NEW", null, null, null,
                List.of(), 1, NOW.minusSeconds(60), NOW.minusSeconds(10), "ev:1", INCIDENT_ID, 1L, NOW, NOW);
    }

    @Configuration
    @EnableTransactionManagement
    static class SpringTxConfig {
        @Bean("transactionManager")
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                }
            };
        }

        @Bean
        ServiceImpactService serviceImpactService(
                TopologyDependencyRepository topologyRepo,
                AlertCurrentRepository alertRepo,
                CollectorHealthPort collectorPort,
                TelemetryHealthEvidencePort telemetryPort,
                AlertPolicyRepository policyRepo,
                Clock clock
        ) {
            return new ServiceImpactService(
                    topologyRepo, alertRepo, collectorPort, telemetryPort, policyRepo, 300L, clock);
        }

        @Bean
        RcaEngineService rcaEngineService(
                TenantService tenants,
                IncidentRepository incidentRepo,
                AlertCurrentRepository alertRepo,
                RcaRepository rcaRepo,
                TopologyDependencyRepository topologyRepo,
                CollectorHealthPort collectorPort,
                ServiceImpactService serviceImpactService,
                Clock clock
        ) {
            return new RcaEngineService(
                    tenants, incidentRepo, alertRepo, rcaRepo, topologyRepo,
                    collectorPort, serviceImpactService, null, clock);
        }

        @Bean
        IncidentAndRcaController incidentAndRcaController(RcaEngineService rcaEngineService) {
            return new IncidentAndRcaController(mock(IncidentCorrelationService.class), rcaEngineService);
        }
    }
}
