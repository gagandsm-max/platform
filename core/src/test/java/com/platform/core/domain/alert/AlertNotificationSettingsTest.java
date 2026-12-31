package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.persistence.AlertNotifyRepository;
import com.platform.core.persistence.AlertNotifyRepository.Config;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlertNotificationSettingsTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final String PASSWORD_MARK = "sealed-bytes-must-not-appear";

    @TempDir
    Path dir;

    private SecretSealer sealer;

    @BeforeEach
    void sealKey() throws Exception {
        Path file = dir.resolve("notify.key");
        Files.write(file, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        sealer = new SecretSealer(file.toString());
    }

    @Test
    void readSettingsNeverReturnsTheMailLogin() {
        MemoryStore store = new MemoryStore();
        store.config = config(true, false);
        AlertNotificationService service = service(store, Clock.systemUTC(), (target, subject, body) -> { }, (url, body) -> { });

        AlertNotificationService.SettingsView view = service.readSettings(TENANT);

        assertTrue(view.mailLoginSet());
        assertEquals("mailer", view.smtpUsername());
        assertFalse(view.toString().contains(PASSWORD_MARK));
        assertFalse(String.valueOf(view).contains(PASSWORD_MARK));
    }

    @Test
    void sendTestReportsSuccessAndSafeFailureWithoutTheLogin() {
        MemoryStore store = new MemoryStore();
        store.config = config(true, true);
        AtomicInteger mail = new AtomicInteger();
        AlertNotificationService ok = service(store, Clock.systemUTC(), (target, subject, body) -> {
            mail.incrementAndGet();
            assertFalse(String.valueOf(target).contains(PASSWORD_MARK));
            assertEquals("Notification test", subject);
        }, (url, body) -> assertEquals("https://hooks.example.test/alert", url));

        AlertNotificationService.TestResult sent = ok.sendTest(TENANT);
        assertTrue(sent.ok());
        assertEquals("The test was sent.", sent.message());
        assertEquals(1, mail.get());

        AlertNotificationService failing = service(store, Clock.systemUTC(), (target, subject, body) -> {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        }, (url, body) -> { });
        AlertNotificationService.TestResult failed = failing.sendTest(TENANT);
        assertFalse(failed.ok());
        assertEquals("The test email could not be sent.", failed.message());
        assertFalse(failed.message().contains(PASSWORD_MARK));
        assertFalse(failed.message().contains("SMTP"));
    }

    @Test
    void sendTestIsRateLimited() {
        MemoryStore store = new MemoryStore();
        store.config = config(true, false);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-31T10:00:00Z"));
        AlertNotificationService service = service(store, clock, (target, subject, body) -> { }, (url, body) -> { });

        service.sendTest(TENANT);
        service.sendTest(TENANT);
        service.sendTest(TENANT);
        DomainException limited = assertThrows(DomainException.class, () -> service.sendTest(TENANT));
        assertEquals("NOTIFY_TEST_RATE_LIMITED", limited.getCode());
        assertEquals("Wait before sending another test.", limited.getMessage());

        clock.instant = clock.instant.plusSeconds(601);
        assertTrue(service.sendTest(TENANT).ok());
    }

    @Test
    void sendTestRequiresASavedChannel() {
        AlertNotificationService service = service(new MemoryStore(), Clock.systemUTC(), (target, subject, body) -> { }, (url, body) -> { });
        DomainException missing = assertThrows(DomainException.class, () -> service.sendTest(TENANT));
        assertEquals("VALIDATION_FAILED", missing.getCode());
        assertEquals("Turn on email or the webhook and save before sending a test.", missing.getMessage());
    }

    private AlertNotificationService service(
            MemoryStore store,
            Clock clock,
            AlertNotificationService.MailTransport mail,
            AlertNotificationService.WebhookTransport webhook
    ) {
        InetAddress remote;
        try {
            remote = InetAddress.getByAddress(new byte[] { (byte) 203, 0, 113, 10 });
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { remote }, Set.of());
        return new AlertNotificationService(store, sealer, guard, clock, mail, webhook);
    }

    private Config config(boolean email, boolean webhook) {
        SecretSealer.Sealed sealed = sealer.seal(
                PASSWORD_MARK.getBytes(StandardCharsets.UTF_8),
                AlertNotificationService.associatedData(TENANT)
        );
        return new Config(
                TENANT,
                email,
                "smtp.example.test",
                587,
                true,
                "mailer",
                sealed.nonce(),
                sealed.ciphertext(),
                sealed.keyId(),
                "alerts@example.test",
                "noc@example.test",
                webhook,
                webhook ? "https://hooks.example.test/alert" : null
        );
    }

    private static final class MemoryStore extends AlertNotifyRepository {
        private Config config;

        private MemoryStore() {
            super(null);
        }

        @Override
        public Optional<Config> findConfig(UUID tenantId) {
            if (config == null || !TENANT.equals(tenantId)) {
                return Optional.empty();
            }
            return Optional.of(config);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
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
