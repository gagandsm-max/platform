package com.platform.core.domain.alert;

import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.ThresholdAlertRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThresholdAlertServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");
    private static final UUID TENANT_A = UUID.fromString("018f0e12-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e12-0000-7000-8000-0000000000b1");
    private static final UUID ENTITY_A = UUID.fromString("018f0e12-0000-7000-8000-0000000000a2");
    private static final UUID ENTITY_B = UUID.fromString("018f0e12-0000-7000-8000-0000000000b2");
    private static final UUID PING_RULE = UUID.fromString("018f0e12-0000-7000-8000-000000000301");
    private static final UUID CPU_RULE = UUID.fromString("018f0e12-0000-7000-8000-000000000302");

    private MemoryStore store;
    private ThresholdAlertService service;

    @BeforeEach
    void setUp() {
        store = new MemoryStore();
        store.entities.add(TENANT_A + ":" + ENTITY_A);
        store.entities.add(TENANT_B + ":" + ENTITY_B);
        store.rules.add(new ThresholdRule(
                PING_RULE, "Not responding to ping", "icmp.packet_loss_pct", "GE", 100, 1, "CRITICAL", "SKIP"));
        store.rules.add(new ThresholdRule(
                CPU_RULE, "CPU utilization high", "system.cpu.utilization", "GE", 90, 2, "WARNING", "SKIP"));
        service = new ThresholdAlertService(store, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void pingLossRaisesOneAlertAndDoesNotDuplicateWhileTrue() {
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, "seq-1", NOW.minusSeconds(40))));
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, "seq-2", NOW.minusSeconds(10))));

        assertEquals(1, store.openAlerts(TENANT_A).size());
        MemoryStore.Alert alert = store.openAlerts(TENANT_A).get(0);
        assertEquals("Not responding to ping", alert.evidenceRef);
        assertEquals("CRITICAL", alert.severity);
        assertEquals("DEGRADED", alert.semanticState);
        assertEquals("NEW", alert.lifecycle);
        assertTrue(store.openAlerts(TENANT_B).isEmpty());
    }

    @Test
    void normalPingClearsTheOpenAlert() {
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, "seq-1", NOW.minusSeconds(40))));
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 0, 1, "seq-2", NOW.minusSeconds(10))));

        assertTrue(store.openAlerts(TENANT_A).isEmpty());
        assertEquals("CLOSED", store.alerts.get(0).lifecycle);
    }

    @Test
    void cpuRuleNeedsTwoQualifiedSamplesInARow() {
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "system.cpu.utilization", 95, 1, "cpu-1", NOW.minusSeconds(40))));
        assertTrue(store.openAlerts(TENANT_A).isEmpty());

        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "system.cpu.utilization", 96, 1, "cpu-2", NOW.minusSeconds(10))));
        assertEquals(1, store.openAlerts(TENANT_A).size());
        assertEquals("WARNING", store.openAlerts(TENANT_A).get(0).severity);
    }

    @Test
    void missingUnknownAndOldSamplesNeitherRaiseNorClear() {
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, "seq-1", NOW.minusSeconds(40))));
        assertEquals(1, store.openAlerts(TENANT_A).size());

        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 0, 0, "seq-unknown", NOW.minusSeconds(20))));
        service.evaluate(List.of(sample(
                TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 0, 1, "seq-old", NOW.minusSeconds(301))));
        service.evaluate(List.of());

        assertEquals(1, store.openAlerts(TENANT_A).size());
        assertEquals("NEW", store.openAlerts(TENANT_A).get(0).lifecycle);

        MemoryStore fresh = new MemoryStore();
        fresh.entities.add(TENANT_A + ":" + ENTITY_A);
        fresh.rules.addAll(store.rules);
        ThresholdAlertService isolated = new ThresholdAlertService(fresh, Clock.fixed(NOW, ZoneOffset.UTC));
        isolated.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 0, "bad", NOW.minusSeconds(5))));
        isolated.evaluate(List.of(sample(
                TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, "stale", NOW.minusSeconds(400))));
        assertTrue(fresh.openAlerts(TENANT_A).isEmpty());
    }

    @Test
    void replayOfTheSameSampleDoesNotCountTwice() {
        CanonicalObservation first = sample(TENANT_A, ENTITY_A, "system.cpu.utilization", 99, 1, "cpu-1", NOW.minusSeconds(20));
        service.evaluate(List.of(first));
        service.evaluate(List.of(first));
        assertTrue(store.openAlerts(TENANT_A).isEmpty());
        assertEquals(1, store.state(TENANT_A, ENTITY_A, CPU_RULE).consecutiveCount());
    }

    @Test
    void otherTenantMeasurementDoesNotOpenOrClearThisTenantAlert() {
        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, "a-1", NOW.minusSeconds(20))));
        service.evaluate(List.of(sample(TENANT_B, ENTITY_B, "icmp.packet_loss_pct", 0, 1, "b-1", NOW.minusSeconds(10))));

        assertEquals(1, store.openAlerts(TENANT_A).size());
        assertTrue(store.openAlerts(TENANT_B).isEmpty());
        assertNull(store.state(TENANT_B, ENTITY_A, PING_RULE));
    }

    @Test
    void disabledAndOtherTenantRulesDoNotEvaluateThisTenant() {
        UUID tenantARule = UUID.fromString("018f0e12-0000-7000-8000-000000000399");
        UUID tenantBRule = UUID.fromString("018f0e12-0000-7000-8000-000000000398");
        store.rules.add(new ThresholdRule(
                tenantARule, TENANT_A, "Memory high disabled", "system.memory.utilization",
                "GE", 80, 1, "WARNING", "SKIP", false, NOW, NOW));
        store.rules.add(new ThresholdRule(
                tenantBRule, TENANT_B, "Tenant B memory rule", "system.memory.utilization",
                "GE", 50, 1, "CRITICAL", "SKIP", true, NOW, NOW));

        service.evaluate(List.of(sample(TENANT_A, ENTITY_A, "system.memory.utilization", 95, 1, "mem-a", NOW.minusSeconds(10))));
        assertTrue(store.openAlerts(TENANT_A).isEmpty());

        service.evaluate(List.of(sample(TENANT_B, ENTITY_B, "system.memory.utilization", 75, 1, "mem-b", NOW.minusSeconds(10))));
        assertEquals(1, store.openAlerts(TENANT_B).size());
        assertEquals("Tenant B memory rule", store.openAlerts(TENANT_B).get(0).evidenceRef);
    }

    @Test
    void concurrentBatchesForOneDeviceAndRuleDoNotDuplicateTheOpenAlert() throws Exception {
        store.serializeEvaluation = true;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<?> first = pool.submit(() -> evaluateAfter(start, "ping-a", NOW.minusSeconds(40)));
            Future<?> second = pool.submit(() -> evaluateAfter(start, "ping-b", NOW.minusSeconds(10)));
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, store.openAlerts(TENANT_A).size());
        assertEquals("Not responding to ping", store.openAlerts(TENANT_A).get(0).evidenceRef);
    }

    private void evaluateAfter(CyclicBarrier start, String sequence, Instant timestamp) {
        try {
            start.await(5, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        service.evaluate(List.of(sample(
                TENANT_A, ENTITY_A, "icmp.packet_loss_pct", 100, 2, sequence, timestamp)));
    }

    @Test
    void batchLoadsEachMetricOnceAndEvaluatesAtMostTheEnabledRuleCap() {
        store.rules.clear();
        for (int i = 0; i < ThresholdRuleService.MAX_ENABLED_RULES_PER_METRIC + 3; i++) {
            store.rules.add(new ThresholdRule(
                    UUID.randomUUID(),
                    TENANT_A,
                    "Memory " + i,
                    "system.memory.utilization",
                    "GE",
                    50.0,
                    1,
                    "WARNING",
                    "SKIP",
                    true,
                    NOW,
                    NOW
            ));
        }
        List<CanonicalObservation> batch = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            batch.add(sample(
                    TENANT_A,
                    ENTITY_A,
                    "system.memory.utilization",
                    90,
                    1,
                    "seq-cap-" + i,
                    NOW.minusSeconds(50 - i)
            ));
        }

        service.evaluate(batch);

        assertEquals(1, store.ruleLoads);
        assertEquals(1, store.entityChecks);
        assertEquals(ThresholdRuleService.MAX_ENABLED_RULES_PER_METRIC, store.openAlerts(TENANT_A).size());
    }

    @Test
    void productionConstructorIsTheSpringInjectionPoint() throws Exception {
        Constructor<ThresholdAlertService> production =
                ThresholdAlertService.class.getConstructor(ThresholdAlertRepository.class);
        assertNotNull(production.getAnnotation(Autowired.class));
        long publicConstructors = Arrays.stream(ThresholdAlertService.class.getDeclaredConstructors())
                .filter(constructor -> Modifier.isPublic(constructor.getModifiers()))
                .count();
        assertEquals(1, publicConstructors);
    }

    private static CanonicalObservation sample(
            UUID tenant,
            UUID entity,
            String metric,
            double value,
            int quality,
            String sequence,
            Instant timestamp
    ) {
        return new CanonicalObservation(
                tenant.toString(),
                entity.toString(),
                metric,
                "sensor-1",
                timestamp,
                value,
                quality,
                0,
                sequence,
                "icmp"
        );
    }

    private static final class MemoryStore extends ThresholdAlertRepository {
        private final List<ThresholdRule> rules = new ArrayList<>();
        private final List<String> entities = new ArrayList<>();
        private final Map<String, EvalState> states = new HashMap<>();
        private final List<Alert> alerts = new ArrayList<>();
        private final ReentrantLock evaluationLock = new ReentrantLock();
        private boolean serializeEvaluation;
        private int ruleLoads;
        private int entityChecks;

        private MemoryStore() {
            super(null);
        }

        @Override
        public EvalState lockState(UUID tenantId, UUID entityId, UUID ruleId, String instance) {
            if (serializeEvaluation) {
                evaluationLock.lock();
            }
            return findState(tenantId, entityId, ruleId, instance).orElse(new EvalState(0, null, null, null));
        }

        @Override
        public void unlockState(UUID tenantId, UUID entityId, UUID ruleId, String instance) {
            if (serializeEvaluation && evaluationLock.isHeldByCurrentThread()) {
                evaluationLock.unlock();
            }
        }

        @Override
        public List<ThresholdRule> rulesForMetric(String metricId) {
            return rules.stream()
                    .filter(rule -> rule.enabled() && rule.tenantId() == null && rule.metricId().equals(metricId))
                    .toList();
        }

        @Override
        public List<ThresholdRule> rulesForTenantMetric(UUID tenantId, String metricId) {
            ruleLoads++;
            return rules.stream()
                    .filter(rule -> rule.enabled() && rule.metricId().equals(metricId))
                    .filter(rule -> rule.tenantId() == null || rule.tenantId().equals(tenantId))
                    .toList();
        }

        @Override
        public boolean entityExists(UUID tenantId, UUID entityId) {
            entityChecks++;
            return entities.contains(tenantId + ":" + entityId);
        }

        @Override
        public Optional<EvalState> findState(UUID tenantId, UUID entityId, UUID ruleId, String instance) {
            return Optional.ofNullable(states.get(tenantId + ":" + entityId + ":" + ruleId + ":" + instance));
        }

        @Override
        public void saveState(UUID tenantId, UUID entityId, UUID ruleId, String instance, EvalState state) {
            states.put(tenantId + ":" + entityId + ":" + ruleId + ":" + instance, state);
        }

        @Override
        public Optional<UUID> findOpenAlert(UUID tenantId, String alertKey) {
            return alerts.stream()
                    .filter(alert -> alert.tenantId.equals(tenantId) && alert.alertKey.equals(alertKey))
                    .filter(alert -> !"CLOSED".equals(alert.lifecycle))
                    .map(alert -> alert.alertId)
                    .findFirst();
        }

        @Override
        public synchronized void insertAlert(
                UUID alertId,
                UUID tenantId,
                String alertKey,
                UUID entityId,
                UUID policyId,
                String severity,
                Instant firedAt,
                String evidenceRef
        ) {
            boolean duplicate = alerts.stream().anyMatch(alert ->
                    alert.tenantId.equals(tenantId)
                            && alert.alertKey.equals(alertKey)
                            && !"CLOSED".equals(alert.lifecycle));
            if (duplicate) {
                throw new IllegalStateException("duplicate open alert");
            }
            alerts.add(new Alert(alertId, tenantId, alertKey, severity, "DEGRADED", "NEW", evidenceRef));
        }

        @Override
        public void touchAlert(UUID tenantId, UUID alertId, Instant evaluatedAt) {
        }

        @Override
        public void closeAlert(UUID tenantId, UUID alertId, Instant evaluatedAt) {
            for (Alert alert : alerts) {
                if (alert.tenantId.equals(tenantId) && alert.alertId.equals(alertId)) {
                    alert.lifecycle = "CLOSED";
                }
            }
        }

        private List<Alert> openAlerts(UUID tenantId) {
            return alerts.stream()
                    .filter(alert -> alert.tenantId.equals(tenantId) && !"CLOSED".equals(alert.lifecycle))
                    .toList();
        }

        private EvalState state(UUID tenantId, UUID entityId, UUID ruleId) {
            return states.get(tenantId + ":" + entityId + ":" + ruleId + ":");
        }

        private static final class Alert {
            private final UUID alertId;
            private final UUID tenantId;
            private final String alertKey;
            private final String severity;
            private final String semanticState;
            private String lifecycle;
            private final String evidenceRef;

            private Alert(
                    UUID alertId,
                    UUID tenantId,
                    String alertKey,
                    String severity,
                    String semanticState,
                    String lifecycle,
                    String evidenceRef
            ) {
                this.alertId = alertId;
                this.tenantId = tenantId;
                this.alertKey = alertKey;
                this.severity = severity;
                this.semanticState = semanticState;
                this.lifecycle = lifecycle;
                this.evidenceRef = evidenceRef;
            }
        }
    }
}
