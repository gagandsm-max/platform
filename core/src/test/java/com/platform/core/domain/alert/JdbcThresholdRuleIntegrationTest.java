package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.ThresholdRuleService.RuleCommand;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.TenantRepository;
import com.platform.core.persistence.ThresholdAlertRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@Tag("postgres")
class JdbcThresholdRuleIntegrationTest {

    private static final UUID SHARED_PING_RULE = UUID.fromString("018f0e12-0000-7000-8000-000000000301");
    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");

    private PostgresTestSupport pg;
    private ThresholdRuleService ruleService;
    private ThresholdAlertService alertService;
    private AlertCurrentRepository alertRepo;
    private UUID tenantA;
    private UUID tenantB;
    private UUID entityA;
    private UUID entityB;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();

        NamedParameterJdbcTemplate named = pg.namedJdbc();
        ThresholdAlertRepository thresholdRepo = new ThresholdAlertRepository(named);
        alertRepo = new AlertCurrentRepository(named);
        TenantService tenants = new TenantService(new TenantRepository(named));
        ruleService = new ThresholdRuleService(thresholdRepo, tenants, Clock.fixed(NOW, ZoneOffset.UTC));
        alertService = new ThresholdAlertService(thresholdRepo, Clock.fixed(NOW, ZoneOffset.UTC));

        tenantA = UUID.randomUUID();
        tenantB = UUID.randomUUID();
        entityA = UUID.randomUUID();
        entityB = UUID.randomUUID();

        JdbcTemplate jdbc = pg.jdbc();
        for (UUID t : List.of(tenantA, tenantB)) {
            jdbc.update("""
                    INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                    VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                    """, t, "rule-it-" + t);
        }
        jdbc.update("""
                INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                    lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                VALUES (?, ?, 'NETWORK_DEVICE', 'dev-a', 'ACTIVE', NOW(), NOW(), 'fixture', NOW(), NOW())
                """, entityA, tenantA);
        jdbc.update("""
                INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                    lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                VALUES (?, ?, 'NETWORK_DEVICE', 'dev-b', 'ACTIVE', NOW(), NOW(), 'fixture', NOW(), NOW())
                """, entityB, tenantB);
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void tenantRuleEvaluatesOnlyForOwningTenantAndDisablingClosesOpenAlert() {
        ThresholdRule memRule = ruleService.create(tenantA, new RuleCommand(
                "Tenant A Memory", "system.memory.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        ThresholdRule ifRule = ruleService.create(tenantA, new RuleCommand(
                "Tenant A If1 Down", ".1.3.6.1.2.1.2.2.1.8.1", "NE", 1.0, 1, "CRITICAL", "SKIP", true));

        alertService.evaluate(List.of(
                new CanonicalObservation(tenantA.toString(), entityA.toString(), "system.memory.utilization",
                        "sensor-1", NOW.minusSeconds(10), 90.0, 1, 0, "seq-a1", "snmp"),
                new CanonicalObservation(tenantB.toString(), entityB.toString(), "system.memory.utilization",
                        "sensor-2", NOW.minusSeconds(10), 95.0, 1, 0, "seq-b1", "snmp"),
                new CanonicalObservation(tenantA.toString(), entityA.toString(), ".1.3.6.1.2.1.2.2.1.8.1",
                        "sensor-1", NOW.minusSeconds(10), 2.0, 1, 0, "seq-a2", "snmp")
        ));

        assertEquals(2, alertRepo.count(tenantA, null, null, null, null));
        assertEquals(0, alertRepo.count(tenantB, null, null, null, null));

        ThresholdRule disabled = ruleService.setEnabled(tenantA, memRule.ruleId(), false);
        assertFalse(disabled.enabled());
        assertEquals(1, alertRepo.count(tenantA, null, null, null, null));
        assertEquals(1, alertRepo.count(tenantA, "CLOSED", null, null, null));

        // Additional breaching sample for disabled rule must not reopen alert
        alertService.evaluate(List.of(
                new CanonicalObservation(tenantA.toString(), entityA.toString(), "system.memory.utilization",
                        "sensor-1", NOW.minusSeconds(5), 99.0, 1, 0, "seq-a3", "snmp")
        ));
        assertEquals(1, alertRepo.count(tenantA, null, null, null, null));

        // Cross-tenant and shared default protections enforced at persistence layer
        DomainException cross = assertThrows(DomainException.class, () ->
                ruleService.setEnabled(tenantB, ifRule.ruleId(), false));
        assertEquals("THRESHOLD_RULE_NOT_FOUND", cross.getCode());

        DomainException shared = assertThrows(DomainException.class, () ->
                ruleService.update(tenantA, SHARED_PING_RULE, new RuleCommand(
                        "Attempt", "icmp.packet_loss_pct", "GE", 50.0, 1, "INFO", "SKIP", true)));
        assertEquals("THRESHOLD_RULE_SHARED_DEFAULT", shared.getCode());
    }

    @Test
    void disableAndMetricChangeQueueClearForClosedAlerts() {
        AlertNotificationService notifications = mock(AlertNotificationService.class);
        ruleService.setNotifications(notifications);

        ThresholdRule memory = ruleService.create(tenantA, new RuleCommand(
                "Tenant A Memory", "system.memory.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        alertService.evaluate(List.of(
                new CanonicalObservation(tenantA.toString(), entityA.toString(), "system.memory.utilization",
                        "sensor-1", NOW.minusSeconds(10), 90.0, 1, 0, "seq-clear-1", "snmp")
        ));
        UUID memoryAlert = openAlertId(tenantA);
        ruleService.setEnabled(tenantA, memory.ruleId(), false);
        verify(notifications).enqueue(tenantA, memoryAlert, "CLEAR");
        assertEquals(1, alertRepo.count(tenantA, "CLOSED", null, null, null));

        ThresholdRule cpu = ruleService.create(tenantA, new RuleCommand(
                "Tenant A CPU", "system.cpu.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        alertService.evaluate(List.of(
                new CanonicalObservation(tenantA.toString(), entityA.toString(), "system.cpu.utilization",
                        "sensor-1", NOW.minusSeconds(8), 95.0, 1, 0, "seq-clear-2", "snmp")
        ));
        UUID cpuAlert = openAlertId(tenantA);
        ruleService.update(tenantA, cpu.ruleId(), new RuleCommand(
                "Tenant A CPU", "system.memory.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        verify(notifications).enqueue(tenantA, cpuAlert, "CLEAR");
        assertEquals(0, alertRepo.count(tenantA, null, null, null, null));
    }

    private UUID openAlertId(UUID tenantId) {
        return pg.jdbc().queryForObject(
                """
                SELECT alert_id FROM platform.alert_current
                 WHERE tenant_id = ? AND lifecycle_state <> 'CLOSED'
                """,
                UUID.class,
                tenantId
        );
    }
}
