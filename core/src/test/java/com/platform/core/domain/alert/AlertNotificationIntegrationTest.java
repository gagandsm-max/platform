package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.AlertNotifyRepository;
import com.platform.core.persistence.ThresholdAlertRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real PostgreSQL proof that alert open and clear enqueue one email and one webhook,
 * delivery status is stored, retries stop, and a slow sender does not hold evaluation.
 */
@Tag("postgres")
class AlertNotificationIntegrationTest {

    private static final String PASSWORD = "sealed-mail-login-fixture";

    private PostgresTestSupport pg;
    private AnnotationConfigApplicationContext ctx;
    private Path keyFile;
    private ThresholdAlertService alerts;
    private AlertNotificationService notifications;
    private MutableClock clock;
    private UUID tenantA;
    private UUID tenantB;
    private UUID entityA;
    private UUID entityB;
    private final CopyOnWriteArrayList<String> mailSubjects = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> webhookBodies = new CopyOnWriteArrayList<>();
    private final AtomicInteger mailCalls = new AtomicInteger();
    private final AtomicInteger webhookCalls = new AtomicInteger();
    private volatile boolean failMail;
    private volatile CountDownLatch mailEntered;
    private volatile CountDownLatch mailRelease;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        keyFile = Files.createTempFile("alert-notify-key-", ".bin");
        Files.write(keyFile, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

        NamedParameterJdbcTemplate named = pg.namedJdbc();
        clock = new MutableClock(Instant.parse("2026-12-31T08:00:00Z"));
        InetAddress remote = InetAddress.getByAddress(new byte[] { (byte) 203, 0, 113, 20 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { remote }, Set.of());

        ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(DataSource.class, pg::dataSource, def -> def.setDestroyMethodName(""));
        ctx.registerBean(NamedParameterJdbcTemplate.class, () -> named);
        ctx.registerBean("transactionManager", PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(pg.dataSource()));
        ctx.registerBean(ThresholdAlertRepository.class, () -> new ThresholdAlertRepository(named));
        ctx.registerBean(AlertNotifyRepository.class, () -> new AlertNotifyRepository(named));
        ctx.registerBean(SecretSealer.class, () -> new SecretSealer(keyFile.toString()));
        ctx.registerBean(WebhookTargetGuard.class, () -> guard);
        AlertNotifyRepository notifyStore = new AlertNotifyRepository(named);
        SecretSealer sealer = new SecretSealer(keyFile.toString());
        ctx.registerBean(AlertNotificationService.class, () -> new AlertNotificationService(
                notifyStore,
                sealer,
                guard,
                clock,
                (target, subject, body) -> {
                    mailCalls.incrementAndGet();
                    if (target.toString().contains(PASSWORD) || body.contains(PASSWORD) || subject.contains(PASSWORD)) {
                        throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
                    }
                    CountDownLatch entered = mailEntered;
                    CountDownLatch release = mailRelease;
                    if (entered != null) {
                        entered.countDown();
                    }
                    if (release != null) {
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) {
                                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
                        }
                    }
                    if (failMail) {
                        throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
                    }
                    mailSubjects.add(subject);
                },
                (url, json) -> {
                    webhookCalls.incrementAndGet();
                    webhookBodies.add(json);
                }
        ));
        ctx.register(TxConfig.class, ThresholdAlertService.class);
        ctx.refresh();

        notifications = ctx.getBean(AlertNotificationService.class);
        alerts = ctx.getBean(ThresholdAlertService.class);
        alerts.setNotifications(notifications);

        tenantA = UUID.randomUUID();
        tenantB = UUID.randomUUID();
        entityA = UUID.randomUUID();
        entityB = UUID.randomUUID();
        JdbcTemplate jdbc = pg.jdbc();
        insertTenant(jdbc, tenantA, "notify-a");
        insertTenant(jdbc, tenantB, "notify-b");
        insertEntity(jdbc, tenantA, entityA);
        insertEntity(jdbc, tenantB, entityB);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) {
            ctx.close();
        }
        if (pg != null) {
            pg.stop();
        }
        if (keyFile != null) {
            Files.deleteIfExists(keyFile);
        }
    }

    @Test
    void everyAlertKindOpensClearsAndIsDeliveredSeparatelyForEachDiskAndService() {
        notifications.configure(tenantA, settings(true, true, "https://hooks.example.test/alert"));
        Instant start = Instant.now().minusSeconds(100);
        record Case(String metric, String label, String instance, double bad, double good) { }
        List<Case> cases = List.of(
                new Case("icmp.packet_loss_pct", null, null, 100, 0),
                new Case("system.cpu.utilization", null, null, 95, 10),
                new Case("system.filesystem.utilization", "mount", "/var", 97, 20),
                new Case("system.filesystem.utilization", "mount", "/home", 91, 20),
                new Case("system.service.state", "service", "nginx", 0, 1));
        for (int sample = 0; sample < 2; sample++) {
            for (int i = 0; i < cases.size(); i++) {
                Case c = cases.get(i);
                alerts.evaluate(List.of(reading(c.metric(), c.label(), c.instance(), c.bad(),
                        "bad-" + i + "-" + sample, start.plusSeconds(sample))));
            }
        }
        for (int i = 0; i < 4; i++) {
            notifications.drainDue();
        }
        assertEquals(cases.size(), mailCalls.get());
        assertEquals(cases.size(), webhookCalls.get());

        // Recovery of one disk leaves the other disk's alert open.
        alerts.evaluate(List.of(reading("system.filesystem.utilization", "mount", "/var", 20, "good-var",
                start.plusSeconds(10))));
        assertEquals(cases.size() - 1, openAlertCount(tenantA));
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            alerts.evaluate(List.of(reading(c.metric(), c.label(), c.instance(), c.good(), "good-" + i,
                    start.plusSeconds(20))));
        }
        for (int i = 0; i < 4; i++) {
            notifications.drainDue();
        }
        assertEquals(0, openAlertCount(tenantA));
        assertEquals(2 * cases.size(), mailCalls.get());
        assertEquals(2 * cases.size(), webhookCalls.get());
        assertEquals(cases.size(), webhookBodies.stream().filter(b -> b.contains("\"event\":\"CLEAR\"")).count());
    }

    private int openAlertCount(UUID tenant) {
        return pg.jdbc().queryForObject("SELECT COUNT(*) FROM platform.alert_current "
                + "WHERE tenant_id = ? AND lifecycle_state <> 'CLOSED'", Integer.class, tenant);
    }

    private CanonicalObservation reading(String metric, String label, String instance, double value,
                                         String sequence, Instant at) {
        return new CanonicalObservation(tenantA.toString(), entityA.toString(), metric, "sensor-a", at, value, 1, 0,
                sequence, "test", null, null, null, null, null, null, null, null,
                label == null ? Map.of() : Map.of(label, instance));
    }

    @Test
    void openAndClearSendOnceAndKeepTheMailLoginSealed() {
        notifications.configure(tenantA, settings(true, true, "https://hooks.example.test/alert"));

        byte[] stored = pg.jdbc().queryForObject(
                "SELECT smtp_secret_ciphertext FROM platform.alert_notify_config WHERE tenant_id = ?",
                byte[].class,
                tenantA
        );
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains(PASSWORD));
        assertFalse(notifications.toString().contains(PASSWORD));
        ConfigView view = readConfig(tenantA);
        assertFalse(view.toString().contains(PASSWORD));

        Instant sample = Instant.now().minusSeconds(20);
        alerts.evaluate(List.of(loss(tenantA, entityA, 100, "seq-open", sample)));
        assertEquals(2, deliveryCount(tenantA));
        assertEquals(0, mailCalls.get());

        notifications.drainDue();
        assertEquals(1, mailCalls.get());
        assertEquals(1, webhookCalls.get());
        assertEquals(2, statusCount(tenantA, "DELIVERED"));
        assertTrue(mailSubjects.get(0).contains("OPEN"));
        assertTrue(webhookBodies.get(0).contains("\"event\":\"OPEN\""));
        assertFalse(webhookBodies.get(0).contains(PASSWORD));

        notifications.drainDue();
        alerts.evaluate(List.of(loss(tenantA, entityA, 100, "seq-still", sample.plusSeconds(1))));
        notifications.drainDue();
        assertEquals(1, mailCalls.get());
        assertEquals(1, webhookCalls.get());
        assertEquals(2, deliveryCount(tenantA));

        alerts.evaluate(List.of(loss(tenantA, entityA, 0, "seq-clear", sample.plusSeconds(2))));
        notifications.drainDue();
        assertEquals(2, mailCalls.get());
        assertEquals(2, webhookCalls.get());
        assertEquals(4, deliveryCount(tenantA));
        assertEquals(4, statusCount(tenantA, "DELIVERED"));
        assertTrue(mailSubjects.get(1).contains("CLEAR"));
    }

    @Test
    void unconfiguredTenantSendsNothingAndFailedDeliveryDoesNotUndoTheAlert() {
        Instant sample = Instant.now().minusSeconds(20);
        alerts.evaluate(List.of(loss(tenantB, entityB, 100, "seq-off", sample)));
        assertEquals(0, deliveryCount(tenantB));
        assertEquals(1, alertCount(tenantB, entityB));

        notifications.configure(tenantA, settings(true, false, null));
        failMail = true;
        alerts.evaluate(List.of(loss(tenantA, entityA, 100, "seq-fail", sample)));
        assertEquals(1, alertCount(tenantA, entityA));
        notifications.drainDue();
        assertEquals("PENDING", statusOf(tenantA, "OPEN", "EMAIL"));
        assertEquals("SMTP_DELIVERY_FAILED", errorOf(tenantA, "OPEN", "EMAIL"));

        clock.advanceSeconds(10);
        notifications.drainDue();
        clock.advanceSeconds(10);
        notifications.drainDue();
        assertEquals("FAILED", statusOf(tenantA, "OPEN", "EMAIL"));
        assertEquals(3, attemptsOf(tenantA, "OPEN", "EMAIL"));
        assertEquals(1, alertCount(tenantA, entityA));

        notifications.drainDue();
        assertEquals(3, mailCalls.get());
    }

    @Test
    void slowDeliveryDoesNotHoldAlertEvaluation() throws Exception {
        notifications.configure(tenantA, settings(true, false, null));
        mailEntered = new CountDownLatch(1);
        mailRelease = new CountDownLatch(1);
        Instant sample = Instant.now().minusSeconds(20);
        alerts.evaluate(List.of(loss(tenantA, entityA, 100, "seq-slow", sample)));

        Thread drain = new Thread(notifications::drainDue, "notify-drain");
        drain.start();
        assertTrue(mailEntered.await(5, TimeUnit.SECONDS));

        long started = System.nanoTime();
        alerts.evaluate(List.of(loss(tenantA, entityA, 100, "seq-during", sample.plusSeconds(1))));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs < 1_000, "evaluation waited on delivery");
        assertEquals(1, alertCount(tenantA, entityA));

        mailRelease.countDown();
        drain.join(5_000L);
        assertEquals("DELIVERED", statusOf(tenantA, "OPEN", "EMAIL"));
    }

    @Test
    void slowTenantDeliveryDoesNotHoldFastTenantDeliveryInPostgresDrain() throws Exception {
        notifications.configure(tenantA, settings(true, false, null));
        notifications.configure(tenantB, settings(false, true, "https://fast-b.example.test/hook"));
        mailEntered = new CountDownLatch(1);
        mailRelease = new CountDownLatch(1);
        Instant sample = Instant.now().minusSeconds(20);
        alerts.evaluate(List.of(
                loss(tenantA, entityA, 100, "seq-slow-a", sample),
                loss(tenantB, entityB, 100, "seq-fast-b", sample)
        ));

        Thread drain = new Thread(notifications::drainDue, "notify-drain-multi");
        drain.start();
        try {
            assertTrue(mailEntered.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (webhookCalls.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(1, webhookCalls.get(), "fast tenant B waited for slow tenant A");
            while (!"DELIVERED".equals(statusOf(tenantB, "OPEN", "WEBHOOK")) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals("DELIVERED", statusOf(tenantB, "OPEN", "WEBHOOK"));

            // Even after advancing past the 60s stale window while tenant A's delivery is still running,
            // another drainDue must not re-claim tenant A's in-flight row.
            clock.advanceSeconds(120);
            notifications.drainDue();
            assertEquals(1, mailCalls.get());
        } finally {
            mailRelease.countDown();
            drain.join(5_000L);
        }
        assertEquals("DELIVERED", statusOf(tenantA, "OPEN", "EMAIL"));
    }

    @Test
    void webhookThatPointsAtThisServerIsRejected() {
        AlertNotificationService guarded = new AlertNotificationService(
                new AlertNotifyRepository(pg.namedJdbc()),
                new SecretSealer(keyFile.toString()),
                new WebhookTargetGuard(),
                clock,
                (target, subject, body) -> { },
                (url, json) -> { }
        );
        DomainException blocked = assertThrows(DomainException.class, () ->
                guarded.configure(tenantA, settings(false, true, "http://127.0.0.1/alert")));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked.getCode());
        assertEquals(0, pg.jdbc().queryForObject(
                "SELECT COUNT(*) FROM platform.alert_notify_config WHERE tenant_id = ?",
                Integer.class,
                tenantA
        ));
    }

    private AlertNotificationService.Settings settings(boolean email, boolean webhook, String url) {
        return new AlertNotificationService.Settings(
                email,
                email ? "smtp.example.test" : null,
                email ? 587 : null,
                true,
                email ? "mailer" : null,
                email ? PASSWORD : null,
                email ? "alerts@example.test" : null,
                email ? "noc@example.test" : null,
                webhook,
                url
        );
    }

    private CanonicalObservation loss(UUID tenantId, UUID entityId, double value, String sequence, Instant timestamp) {
        return new CanonicalObservation(
                tenantId.toString(),
                entityId.toString(),
                "icmp.packet_loss_pct",
                "sensor-notify",
                timestamp,
                value,
                2,
                0,
                sequence,
                "icmp"
        );
    }

    private static void insertTenant(JdbcTemplate jdbc, UUID tenantId, String name) {
        jdbc.update("""
                INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
                VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())
                """, tenantId, name);
    }

    private static void insertEntity(JdbcTemplate jdbc, UUID tenantId, UUID entityId) {
        jdbc.update("""
                INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name,
                    lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at)
                VALUES (?, ?, 'HOST', ?, 'ACTIVE', NOW(), NOW(), 'fixture', NOW(), NOW())
                """, entityId, tenantId, "notify-host-" + entityId);
    }

    private int deliveryCount(UUID tenantId) {
        Integer count = pg.jdbc().queryForObject(
                "SELECT COUNT(*) FROM platform.alert_notify_delivery WHERE tenant_id = ?",
                Integer.class,
                tenantId
        );
        return count == null ? 0 : count;
    }

    private int statusCount(UUID tenantId, String status) {
        Integer count = pg.jdbc().queryForObject(
                "SELECT COUNT(*) FROM platform.alert_notify_delivery WHERE tenant_id = ? AND status = ?",
                Integer.class,
                tenantId,
                status
        );
        return count == null ? 0 : count;
    }

    private int alertCount(UUID tenantId, UUID entityId) {
        Integer count = pg.jdbc().queryForObject(
                "SELECT COUNT(*) FROM platform.alert_current WHERE tenant_id = ? AND entity_id = ? AND lifecycle_state <> 'CLOSED'",
                Integer.class,
                tenantId,
                entityId
        );
        return count == null ? 0 : count;
    }

    private String statusOf(UUID tenantId, String eventKind, String channel) {
        return pg.jdbc().queryForObject(
                """
                SELECT status FROM platform.alert_notify_delivery
                 WHERE tenant_id = ? AND event_kind = ? AND channel = ?
                """,
                String.class,
                tenantId,
                eventKind,
                channel
        );
    }

    private String errorOf(UUID tenantId, String eventKind, String channel) {
        return pg.jdbc().queryForObject(
                """
                SELECT last_error_code FROM platform.alert_notify_delivery
                 WHERE tenant_id = ? AND event_kind = ? AND channel = ?
                """,
                String.class,
                tenantId,
                eventKind,
                channel
        );
    }

    private int attemptsOf(UUID tenantId, String eventKind, String channel) {
        Integer attempts = pg.jdbc().queryForObject(
                """
                SELECT attempts FROM platform.alert_notify_delivery
                 WHERE tenant_id = ? AND event_kind = ? AND channel = ?
                """,
                Integer.class,
                tenantId,
                eventKind,
                channel
        );
        return attempts == null ? 0 : attempts;
    }

    private ConfigView readConfig(UUID tenantId) {
        return pg.jdbc().queryForObject(
                "SELECT smtp_username FROM platform.alert_notify_config WHERE tenant_id = ?",
                (rs, n) -> new ConfigView(rs.getString("smtp_username")),
                tenantId
        );
    }

    private record ConfigView(String username) {
        @Override
        public String toString() {
            return "ConfigView[login omitted]";
        }
    }

    @EnableTransactionManagement
    static class TxConfig {
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advanceSeconds(long seconds) {
            instant = instant.plusSeconds(seconds);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
