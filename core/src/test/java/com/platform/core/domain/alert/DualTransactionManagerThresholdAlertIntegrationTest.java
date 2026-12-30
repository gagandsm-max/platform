package com.platform.core.domain.alert;

import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.ThresholdAlertRepository;
import com.platform.core.support.PostgresTestSupport;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.transaction.KafkaTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ThresholdAlertService} binds explicitly to the PostgreSQL
 * {@code transactionManager} bean when Kafka's {@code kafkaTransactionManager}
 * is also registered, opens/clears alerts in PostgreSQL, and serializes
 * concurrent batches for the same entity and rule to a single open alert.
 */
@Tag("postgres")
class DualTransactionManagerThresholdAlertIntegrationTest {

    private PostgresTestSupport pg;
    private AnnotationConfigApplicationContext ctx;
    private ThresholdAlertService thresholdAlerts;
    private AlertCurrentRepository alertCurrentRepository;
    private UUID tenantId;
    private UUID entityA;
    private UUID entityB;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();

        NamedParameterJdbcTemplate named = pg.namedJdbc();
        DefaultKafkaProducerFactory<String, String> producerFactory = new DefaultKafkaProducerFactory<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class
        ));
        producerFactory.setTransactionIdPrefix("tx-threshold-alert-test-");
        KafkaTransactionManager<String, String> kafkaTransactionManager =
                new KafkaTransactionManager<>(producerFactory);
        assertTrue(producerFactory.transactionCapable(), "Kafka producer factory must remain transactional");

        ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(DataSource.class, pg::dataSource, def -> def.setDestroyMethodName(""));
        ctx.registerBean(NamedParameterJdbcTemplate.class, () -> named);
        ctx.registerBean(
                "transactionManager",
                PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(pg.dataSource())
        );
        ctx.registerBean(
                "kafkaTransactionManager",
                PlatformTransactionManager.class,
                () -> kafkaTransactionManager
        );
        ctx.registerBean(ThresholdAlertRepository.class, () -> new ThresholdAlertRepository(named));
        ctx.registerBean(AlertCurrentRepository.class, () -> new AlertCurrentRepository(named));
        ctx.register(
                TxManagementConfig.class,
                AmbiguousTransactionalProbe.class,
                ThresholdAlertService.class
        );
        ctx.refresh();

        assertEquals(2, ctx.getBeansOfType(PlatformTransactionManager.class).size());
        PlatformTransactionManager pgTxManager =
                ctx.getBean("transactionManager", PlatformTransactionManager.class);
        assertNotNull(pgTxManager);
        assertInstanceOf(
                KafkaTransactionManager.class,
                ctx.getBean("kafkaTransactionManager", PlatformTransactionManager.class)
        );

        tenantId = UUID.randomUUID();
        entityA = UUID.randomUUID();
        entityB = UUID.randomUUID();
        JdbcTemplate jdbc = pg.jdbc();
        new TransactionTemplate(pgTxManager).executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                    VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                    """, tenantId, "alert-dual-tm-" + tenantId);
            for (UUID entityId : List.of(entityA, entityB)) {
                jdbc.update("""
                        INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                            lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                        VALUES (?, ?, 'HOST', ?, 'ACTIVE', NOW(), NOW(), 'fixture', NOW(), NOW())
                        """, entityId, tenantId, "alert-host-" + entityId);
            }
        });

        thresholdAlerts = ctx.getBean(ThresholdAlertService.class);
        alertCurrentRepository = ctx.getBean(AlertCurrentRepository.class);
    }

    @AfterEach
    void tearDown() {
        if (ctx != null) {
            ctx.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void opensClearsAndSerializesConcurrentBatchesWithBothTransactionManagersPresent() throws Exception {
        AmbiguousTransactionalProbe probe = ctx.getBean(AmbiguousTransactionalProbe.class);
        Throwable ambiguous = assertThrows(Throwable.class, probe::touch);
        assertTrue(
                containsNoUniqueBeanDefinition(ambiguous),
                "unqualified @Transactional must remain ambiguous with dual TMs; got: " + ambiguous
        );

        Instant base = Instant.now().minusSeconds(60);

        // 1. Breach opens one alert in PostgreSQL.
        assertDoesNotThrow(() -> thresholdAlerts.evaluate(List.of(
                icmpLoss(entityA, 100.0, 2, "seq-open-1", base.plusSeconds(1))
        )));
        assertEquals(1L, alertCurrentRepository.count(tenantId, null, null, entityA, null));
        List<AlertCurrent> openForA = alertCurrentRepository.list(tenantId, null, null, entityA, null, 10, 0);
        assertEquals(1, openForA.size());
        assertEquals("NEW", openForA.get(0).lifecycleState());
        assertEquals("CRITICAL", openForA.get(0).severity());
        assertEquals("Not responding to ping", openForA.get(0).evidenceRef());

        // 2. Normal sample clears the open alert.
        assertDoesNotThrow(() -> thresholdAlerts.evaluate(List.of(
                icmpLoss(entityA, 0.0, 1, "seq-clear-1", base.plusSeconds(2))
        )));
        assertEquals(0L, alertCurrentRepository.count(tenantId, null, null, entityA, null));
        assertEquals(1L, alertCurrentRepository.count(tenantId, "CLOSED", null, entityA, null));

        // 3. Two concurrent breach batches for the same entity leave exactly one open alert.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                thresholdAlerts.evaluate(List.of(
                        icmpLoss(entityB, 100.0, 2, "seq-conc-1", base.plusSeconds(1))
                ));
                return null;
            });
            Future<?> second = pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                thresholdAlerts.evaluate(List.of(
                        icmpLoss(entityB, 100.0, 2, "seq-conc-2", base.plusSeconds(2))
                ));
                return null;
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1L, alertCurrentRepository.count(tenantId, null, null, entityB, null));
        Integer totalRowsB = pg.jdbc().queryForObject(
                "SELECT COUNT(*) FROM platform.alert_current WHERE tenant_id = ? AND entity_id = ?",
                Integer.class,
                tenantId,
                entityB
        );
        assertEquals(1, totalRowsB);
    }

    private CanonicalObservation icmpLoss(
            UUID entityId,
            double value,
            int quality,
            String sequenceId,
            Instant timestamp
    ) {
        return new CanonicalObservation(
                tenantId.toString(),
                entityId.toString(),
                "icmp.packet_loss_pct",
                "sensor-dual-tm",
                timestamp,
                value,
                quality,
                0,
                sequenceId,
                "icmp"
        );
    }

    private static boolean containsNoUniqueBeanDefinition(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (cur instanceof NoUniqueBeanDefinitionException) {
                return true;
            }
            if (cur.getMessage() != null && cur.getMessage().contains("NoUniqueBeanDefinitionException")) {
                return true;
            }
            if (cur.getMessage() != null
                    && cur.getMessage().contains("expected single matching bean but found 2")) {
                return true;
            }
        }
        return false;
    }

    @Configuration
    @EnableTransactionManagement
    static class TxManagementConfig {
    }

    @Service
    static class AmbiguousTransactionalProbe {
        @Transactional
        public void touch() {
            // Intentionally unqualified — proves dual-TM ambiguity triggers without qualifier.
        }
    }
}
