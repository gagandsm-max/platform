package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.ThresholdRuleService.RuleCommand;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.ThresholdAlertRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ThresholdRuleServiceTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");
    private static final UUID TENANT_A = UUID.fromString("018f0e12-0000-7000-8000-0000000000a1");
    private static final UUID TENANT_B = UUID.fromString("018f0e12-0000-7000-8000-0000000000b1");
    private static final UUID SHARED_DEFAULT = UUID.fromString("018f0e12-0000-7000-8000-000000000301");

    private RuleMemoryStore store;
    private ThresholdRuleService service;

    @BeforeEach
    void setUp() {
        store = new RuleMemoryStore();
        store.rules.put(SHARED_DEFAULT, new ThresholdRule(
                SHARED_DEFAULT, null, "Not responding to ping", "icmp.packet_loss_pct",
                "GE", 100.0, 1, "CRITICAL", "SKIP", true, NOW, NOW));
        TenantService tenants = mock(TenantService.class);
        doNothing().when(tenants).requireExists(TENANT_A);
        doNothing().when(tenants).requireExists(TENANT_B);
        service = new ThresholdRuleService(store, tenants, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void createListEditEnableAndDisableSupportedMetrics() {
        ThresholdRule mem = service.create(TENANT_A, new RuleCommand(
                "Memory high", "system.memory.utilization", "GE", 85.0, 2, "WARNING", null, true));
        ThresholdRule ifDown = service.create(TENANT_A, new RuleCommand(
                "Interface 1 down", ".1.3.6.1.2.1.2.2.1.8.1", "NE", 1.0, 1, "CRITICAL", "SKIP", true));
        ThresholdRule rtt = service.create(TENANT_A, new RuleCommand(
                "Ping latency high", "icmp.rtt_avg_micros", "GT", 25000.0, 3, "MAJOR", "RESET", false));

        assertEquals(TENANT_A, mem.tenantId());
        assertFalse(mem.sharedDefault());
        assertTrue(mem.enabled());
        assertFalse(rtt.enabled());

        List<ThresholdRule> visibleA = service.list(TENANT_A);
        assertEquals(4, visibleA.size());
        assertEquals(1, service.list(TENANT_B).size());

        ThresholdRule edited = service.update(TENANT_A, mem.ruleId(), new RuleCommand(
                "Memory critical", "system.cpu.utilization", "GT", 92.5, 4, "CRITICAL", "SKIP", true));
        assertEquals("Memory critical", edited.title());
        assertEquals("system.cpu.utilization", edited.metricId());
        assertEquals(1, store.resetCount);
        assertTrue(store.closedAlertsForRules.contains(TENANT_A + ":" + mem.ruleId()));

        ThresholdRule disabled = service.setEnabled(TENANT_A, ifDown.ruleId(), false);
        assertFalse(disabled.enabled());
        assertTrue(store.closedAlertsForRules.contains(TENANT_A + ":" + ifDown.ruleId()));

        ThresholdRule enabled = service.setEnabled(TENANT_A, rtt.ruleId(), true);
        assertTrue(enabled.enabled());
    }

    @Test
    void rejectsModifyingSharedDefaultsAndOtherTenantRules() {
        ThresholdRule ruleA = service.create(TENANT_A, new RuleCommand(
                "Tenant A CPU", "system.cpu.utilization", "GE", 80.0, 2, "WARNING", "SKIP", true));

        DomainException sharedEdit = assertThrows(DomainException.class, () ->
                service.update(TENANT_A, SHARED_DEFAULT, new RuleCommand(
                        "Tamper default", "system.cpu.utilization", "GE", 10.0, 1, "INFO", "SKIP", true)));
        assertEquals("THRESHOLD_RULE_SHARED_DEFAULT", sharedEdit.getCode());

        DomainException sharedDisable = assertThrows(DomainException.class, () ->
                service.setEnabled(TENANT_A, SHARED_DEFAULT, false));
        assertEquals("THRESHOLD_RULE_SHARED_DEFAULT", sharedDisable.getCode());

        DomainException crossGet = assertThrows(DomainException.class, () ->
                service.get(TENANT_B, ruleA.ruleId()));
        assertEquals("THRESHOLD_RULE_NOT_FOUND", crossGet.getCode());

        DomainException crossUpdate = assertThrows(DomainException.class, () ->
                service.update(TENANT_B, ruleA.ruleId(), new RuleCommand(
                        "Hijack", "system.cpu.utilization", "GE", 10.0, 1, "CRITICAL", "SKIP", true)));
        assertEquals("THRESHOLD_RULE_NOT_FOUND", crossUpdate.getCode());

        DomainException crossToggle = assertThrows(DomainException.class, () ->
                service.setEnabled(TENANT_B, ruleA.ruleId(), false));
        assertEquals("THRESHOLD_RULE_NOT_FOUND", crossToggle.getCode());
    }

    @Test
    void rejectsInvalidMetricBoundsTitleOperatorsAndCounts() {
        assertValidationError(new RuleCommand("", "system.cpu.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Bad\nTitle", "system.cpu.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Unsupported", "system.disk.bytes", "GE", 80.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Bad oid", ".1.3.6.1.2.1.2.2.1.8.0", "EQ", 2.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Bad op", "system.cpu.utilization", "LIKE", 80.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("High pct", "system.cpu.utilization", "GE", 101.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Neg pct", "icmp.packet_loss_pct", "GE", -1.0, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("NaN", "system.memory.utilization", "GE", Double.NaN, 1, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Zero samples", "system.cpu.utilization", "GE", 80.0, 0, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Too many samples", "system.cpu.utilization", "GE", 80.0, 101, "WARNING", "SKIP", true));
        assertValidationError(new RuleCommand("Bad severity", "system.cpu.utilization", "GE", 80.0, 1, "PANIC", "SKIP", true));
        assertValidationError(new RuleCommand("Bad unknown", "system.cpu.utilization", "GE", 80.0, 1, "WARNING", "FAIL", true));
    }

    @Test
    void disablingOrMovingAMetricQueuesClearForEachClosedAlert() {
        AlertNotificationService notifications = mock(AlertNotificationService.class);
        service.setNotifications(notifications);
        ThresholdRule memory = service.create(TENANT_A, new RuleCommand(
                "Memory high", "system.memory.utilization", "GE", 85.0, 1, "WARNING", "SKIP", true));
        UUID memoryAlert = UUID.fromString("018f0e12-0000-7000-8000-0000000000c1");
        store.rememberOpenAlert(TENANT_A, memory.ruleId(), memoryAlert);

        service.setEnabled(TENANT_A, memory.ruleId(), false);
        verify(notifications).enqueue(TENANT_A, memoryAlert, "CLEAR");

        ThresholdRule cpu = service.create(TENANT_A, new RuleCommand(
                "CPU high", "system.cpu.utilization", "GE", 90.0, 1, "MAJOR", "SKIP", true));
        UUID cpuAlert = UUID.fromString("018f0e12-0000-7000-8000-0000000000c2");
        store.rememberOpenAlert(TENANT_A, cpu.ruleId(), cpuAlert);
        service.update(TENANT_A, cpu.ruleId(), new RuleCommand(
                "CPU high", "system.memory.utilization", "GE", 90.0, 1, "MAJOR", "SKIP", true));
        verify(notifications).enqueue(TENANT_A, cpuAlert, "CLEAR");
    }

    @Test
    void titleOnlyEditDoesNotQueueClear() {
        AlertNotificationService notifications = mock(AlertNotificationService.class);
        service.setNotifications(notifications);
        ThresholdRule memory = service.create(TENANT_A, new RuleCommand(
                "Memory high", "system.memory.utilization", "GE", 85.0, 1, "WARNING", "SKIP", true));
        store.rememberOpenAlert(TENANT_A, memory.ruleId(), UUID.randomUUID());

        service.update(TENANT_A, memory.ruleId(), new RuleCommand(
                "Memory warning", "system.memory.utilization", "GE", 85.0, 1, "WARNING", "SKIP", true));
        verifyNoInteractions(notifications);
    }

    @Test
    void refusesMoreEnabledRulesOnOneMetricThanEvaluationWillApply() {
        for (int i = 0; i < ThresholdRuleService.MAX_ENABLED_RULES_PER_METRIC; i++) {
            service.create(TENANT_A, new RuleCommand(
                    "Memory " + i, "system.memory.utilization", "GE", 80.0 + i, 1, "WARNING", "SKIP", true));
        }
        DomainException create = assertThrows(DomainException.class, () -> service.create(TENANT_A, new RuleCommand(
                "Memory overflow", "system.memory.utilization", "GE", 70.0, 1, "WARNING", "SKIP", true)));
        assertEquals("THRESHOLD_RULE_LIMIT_EXCEEDED", create.getCode());

        ThresholdRule disabled = service.create(TENANT_A, new RuleCommand(
                "Memory parked", "system.memory.utilization", "GE", 60.0, 1, "INFO", "SKIP", false));
        DomainException enable = assertThrows(DomainException.class, () ->
                service.setEnabled(TENANT_A, disabled.ruleId(), true));
        assertEquals("THRESHOLD_RULE_LIMIT_EXCEEDED", enable.getCode());

        ThresholdRule other = service.create(TENANT_A, new RuleCommand(
                "CPU high", "system.cpu.utilization", "GE", 90.0, 1, "WARNING", "SKIP", true));
        DomainException moved = assertThrows(DomainException.class, () -> service.update(TENANT_A, other.ruleId(),
                new RuleCommand("CPU high", "system.memory.utilization", "GE", 90.0, 1, "WARNING", "SKIP", true)));
        assertEquals("THRESHOLD_RULE_LIMIT_EXCEEDED", moved.getCode());
        assertEquals("system.cpu.utilization", service.get(TENANT_A, other.ruleId()).metricId());
    }

    private void assertValidationError(RuleCommand cmd) {
        DomainException ex = assertThrows(DomainException.class, () -> service.create(TENANT_A, cmd));
        assertEquals("VALIDATION_FAILED", ex.getCode());
    }

    private static final class RuleMemoryStore extends ThresholdAlertRepository {
        private final Map<UUID, ThresholdRule> rules = new LinkedHashMap<>();
        private int resetCount;
        private final List<String> closedAlertsForRules = new java.util.ArrayList<>();

        private RuleMemoryStore() {
            super(null);
        }

        @Override
        public List<ThresholdRule> listVisibleForTenant(UUID tenantId) {
            return rules.values().stream()
                    .filter(r -> r.tenantId() == null || r.tenantId().equals(tenantId))
                    .toList();
        }

        @Override
        public Optional<ThresholdRule> findRuleById(UUID ruleId) {
            return Optional.ofNullable(rules.get(ruleId));
        }

        @Override
        public long countTenantRules(UUID tenantId) {
            return rules.values().stream().filter(r -> tenantId.equals(r.tenantId())).count();
        }

        @Override
        public long countEnabledTenantRulesForMetric(UUID tenantId, String metricId, UUID excludingRuleId) {
            return rules.values().stream()
                    .filter(r -> tenantId.equals(r.tenantId()))
                    .filter(r -> metricId.equals(r.metricId()))
                    .filter(ThresholdRule::enabled)
                    .filter(r -> excludingRuleId == null || !excludingRuleId.equals(r.ruleId()))
                    .count();
        }

        @Override
        public ThresholdRule insertRule(
                UUID ruleId, UUID tenantId, String title, String metricId, String operator,
                double limitValue, int consecutiveSamples, String severity, String unknownBehavior,
                boolean enabled, Instant now
        ) {
            ThresholdRule created = new ThresholdRule(
                    ruleId, tenantId, title, metricId, operator, limitValue,
                    consecutiveSamples, severity, unknownBehavior, enabled, now, now);
            rules.put(ruleId, created);
            return created;
        }

        @Override
        public Optional<ThresholdRule> updateTenantRule(
                UUID tenantId, UUID ruleId, String title, String metricId, String operator,
                double limitValue, int consecutiveSamples, String severity, String unknownBehavior, Instant now
        ) {
            ThresholdRule existing = rules.get(ruleId);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                return Optional.empty();
            }
            ThresholdRule updated = new ThresholdRule(
                    ruleId, tenantId, title, metricId, operator, limitValue,
                    consecutiveSamples, severity, unknownBehavior, existing.enabled(), existing.createdAt(), now);
            rules.put(ruleId, updated);
            return Optional.of(updated);
        }

        @Override
        public Optional<ThresholdRule> setTenantRuleEnabled(UUID tenantId, UUID ruleId, boolean enabled, Instant now) {
            ThresholdRule existing = rules.get(ruleId);
            if (existing == null || !tenantId.equals(existing.tenantId())) {
                return Optional.empty();
            }
            ThresholdRule updated = new ThresholdRule(
                    ruleId, tenantId, existing.title(), existing.metricId(), existing.operator(),
                    existing.limitValue(), existing.consecutiveSamples(), existing.severity(),
                    existing.unknownBehavior(), enabled, existing.createdAt(), now);
            rules.put(ruleId, updated);
            return Optional.of(updated);
        }

        @Override
        public void resetRuleEvalState(UUID tenantId, UUID ruleId, boolean clearOpenAlert) {
            resetCount++;
        }

        @Override
        public List<UUID> closeOpenAlertsForRule(UUID tenantId, UUID ruleId, Instant evaluatedAt) {
            closedAlertsForRules.add(tenantId + ":" + ruleId);
            List<UUID> open = openAlerts.remove(tenantId + ":" + ruleId);
            return open == null ? List.of() : List.copyOf(open);
        }

        void rememberOpenAlert(UUID tenantId, UUID ruleId, UUID alertId) {
            openAlerts.computeIfAbsent(tenantId + ":" + ruleId, key -> new java.util.ArrayList<>()).add(alertId);
        }

        private final Map<String, List<UUID>> openAlerts = new LinkedHashMap<>();
    }
}
