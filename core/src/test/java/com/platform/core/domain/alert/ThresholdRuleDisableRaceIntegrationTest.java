package com.platform.core.domain.alert;

import com.platform.core.domain.alert.ThresholdRuleService.RuleCommand;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.TenantRepository;
import com.platform.core.persistence.ThresholdAlertRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A disable or metric change that lands while a batch is evaluating must not
 * leave that rule's alert open. The evaluation transaction share-locks the rule
 * rows, so the lifecycle update waits and then closes whatever the batch opened.
 */
@Tag("postgres")
class ThresholdRuleDisableRaceIntegrationTest {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");

    private PostgresTestSupport pg;
    private AnnotationConfigApplicationContext ctx;
    private PausingRuleRepository rules;
    private ThresholdRuleService ruleService;
    private ThresholdAlertService alertService;
    private UUID tenantId;
    private UUID entityId;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();

        NamedParameterJdbcTemplate named = pg.namedJdbc();
        rules = new PausingRuleRepository(named);
        TenantService tenants = new TenantService(new TenantRepository(named));

        ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(DataSource.class, pg::dataSource, def -> def.setDestroyMethodName(""));
        ctx.registerBean(
                "transactionManager",
                PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(pg.dataSource())
        );
        ctx.registerBean(ThresholdAlertRepository.class, () -> rules);
        ctx.registerBean(TenantService.class, () -> tenants);
        ctx.registerBean(ThresholdAlertService.class, () -> new ThresholdAlertService(rules, Clock.fixed(NOW, ZoneOffset.UTC)));
        ctx.registerBean(
                ThresholdRuleService.class,
                () -> new ThresholdRuleService(rules, tenants, Clock.fixed(NOW, ZoneOffset.UTC))
        );
        ctx.register(TxConfig.class);
        ctx.refresh();

        ruleService = ctx.getBean(ThresholdRuleService.class);
        alertService = ctx.getBean(ThresholdAlertService.class);

        tenantId = UUID.randomUUID();
        entityId = UUID.randomUUID();
        JdbcTemplate jdbc = pg.jdbc();
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenantId, "rule-race-" + tenantId);
        jdbc.update("""
                INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                    lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                VALUES (?, ?, 'NETWORK_DEVICE', 'dev-race', 'ACTIVE', NOW(), NOW(), 'fixture', NOW(), NOW())
                """, entityId, tenantId);
    }

    @AfterEach
    void tearDown() {
        if (rules != null) {
            rules.release();
        }
        if (ctx != null) {
            ctx.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void disableDuringEvaluationClosesTheAlertTheBatchOpens() throws Exception {
        ThresholdRule rule = ruleService.create(tenantId, new RuleCommand(
                "Memory high", "system.memory.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        rules.pauseNextLoad();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> evaluation = pool.submit(() -> alertService.evaluate(List.of(breach("seq-race-1"))));
            assertTrue(rules.awaitLoad(10, TimeUnit.SECONDS), "evaluation did not read the rule");

            Future<?> disable = pool.submit(() -> ruleService.setEnabled(tenantId, rule.ruleId(), false));
            // Without the rule-row share lock the disable finishes while evaluation is paused.
            Thread.sleep(400);
            assertFalse(disable.isDone(), "disable completed before the evaluating batch committed");

            rules.release();
            evaluation.get(10, TimeUnit.SECONDS);
            disable.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertFalse(ruleService.get(tenantId, rule.ruleId()).enabled());
        assertEquals(0, openAlertCount());
        assertEquals(1, closedAlertCount());
    }

    @Test
    void metricChangeDuringEvaluationClosesTheAlertTheBatchOpens() throws Exception {
        ThresholdRule rule = ruleService.create(tenantId, new RuleCommand(
                "Memory high", "system.memory.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true));
        rules.pauseNextLoad();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> evaluation = pool.submit(() -> alertService.evaluate(List.of(breach("seq-race-2"))));
            assertTrue(rules.awaitLoad(10, TimeUnit.SECONDS), "evaluation did not read the rule");

            Future<?> change = pool.submit(() -> ruleService.update(tenantId, rule.ruleId(), new RuleCommand(
                    "Memory high", "system.cpu.utilization", "GE", 80.0, 1, "WARNING", "SKIP", true)));
            Thread.sleep(400);
            assertFalse(change.isDone(), "metric change completed before the evaluating batch committed");

            rules.release();
            evaluation.get(10, TimeUnit.SECONDS);
            change.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals("system.cpu.utilization", ruleService.get(tenantId, rule.ruleId()).metricId());
        assertEquals(0, openAlertCount());
        assertEquals(1, closedAlertCount());
    }

    private CanonicalObservation breach(String sequence) {
        return new CanonicalObservation(
                tenantId.toString(),
                entityId.toString(),
                "system.memory.utilization",
                "sensor-race",
                NOW.minusSeconds(10),
                95.0,
                1,
                0,
                sequence,
                "snmp"
        );
    }

    private int openAlertCount() {
        Integer count = pg.jdbc().queryForObject(
                """
                SELECT COUNT(*) FROM platform.alert_current
                 WHERE tenant_id = ? AND lifecycle_state <> 'CLOSED'
                """,
                Integer.class,
                tenantId
        );
        return count == null ? 0 : count;
    }

    private int closedAlertCount() {
        Integer count = pg.jdbc().queryForObject(
                """
                SELECT COUNT(*) FROM platform.alert_current
                 WHERE tenant_id = ? AND lifecycle_state = 'CLOSED'
                """,
                Integer.class,
                tenantId
        );
        return count == null ? 0 : count;
    }

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
    }

    static final class PausingRuleRepository extends ThresholdAlertRepository {
        private volatile CountDownLatch loaded = new CountDownLatch(0);
        private volatile CountDownLatch resume = new CountDownLatch(0);

        PausingRuleRepository(NamedParameterJdbcTemplate jdbc) {
            super(jdbc);
        }

        void pauseNextLoad() {
            loaded = new CountDownLatch(1);
            resume = new CountDownLatch(1);
        }

        boolean awaitLoad(long timeout, TimeUnit unit) throws InterruptedException {
            return loaded.await(timeout, unit);
        }

        void release() {
            resume.countDown();
        }

        @Override
        public List<ThresholdRule> rulesForTenantMetric(UUID tenantId, String metricId) {
            List<ThresholdRule> found = super.rulesForTenantMetric(tenantId, metricId);
            loaded.countDown();
            try {
                if (!resume.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("evaluation pause was not released");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            return found;
        }
    }
}
