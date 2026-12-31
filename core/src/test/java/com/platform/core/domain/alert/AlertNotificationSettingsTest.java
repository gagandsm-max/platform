package com.platform.core.domain.alert;

import com.platform.core.api.AlertNotificationController;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.persistence.AlertNotifyRepository;
import com.platform.core.persistence.AlertNotifyRepository.Config;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.authorization.AuthenticationState;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.security.identity.AuthenticatedExternalIdentity;
import com.platform.core.security.identity.AuthenticationAssurance;
import com.platform.core.security.identity.ExternalSubject;
import com.platform.core.security.identity.IdentityProviderType;
import com.platform.core.security.identity.PlatformSubject;
import com.platform.core.security.identity.ProviderInstanceId;
import com.platform.core.security.identity.ResolvedAuthenticatedIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.context.SecurityContextHolder;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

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

    @Test
    void changingMailServerPortLoginOrStartTlsDiscardsSavedPassword() {
        MemoryStore store = new MemoryStore();
        AtomicReference<SmtpMailSender.Target> sent = new AtomicReference<>();
        AlertNotificationService service = service(store, Clock.systemUTC(),
                (target, subject, body) -> sent.set(target), (url, body) -> { });

        service.configure(TENANT, emailSettings("smtp.example.test", 587, true, "mailer", PASSWORD_MARK, "noc@example.test"));
        assertTrue(service.readSettings(TENANT).mailLoginSet());

        // Changing recipient only preserves the saved secret for the exact same server/port/login/TLS tuple.
        service.configure(TENANT, emailSettings("smtp.example.test", 587, true, "mailer", "", "oncall@example.test"));
        assertTrue(service.sendTest(TENANT).ok());
        assertEquals(PASSWORD_MARK, sent.get().password());

        // Changing host, port, or login name with a blank password refuses to reuse the old secret.
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("attacker.example.test", 587, true, "mailer", "", "noc@example.test")))
                .getCode());
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("smtp.example.test", 2525, true, "mailer", "", "noc@example.test")))
                .getCode());
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("smtp.example.test", 587, true, "other-user", "", "noc@example.test")))
                .getCode());

        // Disabling email while changing the server or clearing STARTTLS discards the secret so re-enabling requires re-entry.
        service.configure(TENANT, new AlertNotificationService.Settings(
                false, "attacker.example.test", 587, true, "mailer", "", "alerts@example.test", "noc@example.test", false, null
        ));
        assertFalse(service.readSettings(TENANT).mailLoginSet());
        assertNull(store.config.secretCiphertext());
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("attacker.example.test", 587, true, "mailer", "", "noc@example.test")))
                .getCode());

        // Flipping STARTTLS alone (with email temporarily disabled) must also discard the stored secret.
        service.configure(TENANT, emailSettings("smtp.example.test", 587, true, "mailer", PASSWORD_MARK, "noc@example.test"));
        assertTrue(service.readSettings(TENANT).mailLoginSet());
        service.configure(TENANT, new AlertNotificationService.Settings(
                false, "smtp.example.test", 587, false, "mailer", "", "alerts@example.test", "noc@example.test", false, null
        ));
        assertFalse(service.readSettings(TENANT).mailLoginSet());
        assertNull(store.config.secretCiphertext());
    }

    @Test
    void withoutSecretKeyCoreStartsAllowsNonSecretSettingsAndRefusesSecretWrites() {
        SecretSealer noKey = new SecretSealer("");
        InetAddress remote;
        try {
            remote = InetAddress.getByAddress(new byte[] { (byte) 203, 0, 113, 10 });
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { remote }, Set.of());
        MemoryStore store = new MemoryStore();
        AlertNotificationService service = new AlertNotificationService(
                store, noKey, guard, Clock.systemUTC(), (t, s, b) -> { }, (u, j) -> { });

        // Core starts cleanly, reads empty settings, and saves non-secret webhook / unauthenticated email settings.
        assertFalse(service.readSettings(TENANT).emailEnabled());
        service.configure(TENANT, new AlertNotificationService.Settings(
                true, "smtp.example.test", 25, false, null, null,
                "alerts@example.test", "noc@example.test", true, "https://hooks.example.test/alert"
        ));
        assertTrue(service.readSettings(TENANT).webhookEnabled());

        // Saving a mail password or device credential without a key fails cleanly with 503 NCM_SECRET_KEY_UNAVAILABLE.
        DomainException mailDenied = assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("smtp.example.test", 587, true, "mailer", PASSWORD_MARK, "noc@example.test")));
        assertEquals(SecretSealer.ERR_KEY_UNAVAILABLE, mailDenied.getCode());
        assertEquals(503, new ApiExceptionHandler().handleDomain(mailDenied, null).getStatusCode().value());

        DomainException credDenied = assertThrows(DomainException.class, () ->
                noKey.seal("ssh-password".getBytes(StandardCharsets.UTF_8), "cred-1"));
        assertEquals(SecretSealer.ERR_KEY_UNAVAILABLE, credDenied.getCode());
        assertEquals(503, new ApiExceptionHandler().handleDomain(credDenied, null).getStatusCode().value());
    }

    @Test
    void configureRefusesCleartextLoginAndInternalMailServersUnlessAllowlisted() throws Exception {
        MemoryStore store = new MemoryStore();
        AlertNotificationService service = service(store, Clock.systemUTC(), (target, subject, body) -> { }, (url, body) -> { });

        DomainException noTls = assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("smtp.example.test", 587, false, "mailer", PASSWORD_MARK, "noc@example.test")));
        assertEquals("VALIDATION_FAILED", noTls.getCode());

        assertEquals("SMTP_TARGET_BLOCKED", assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("127.0.0.1", 587, true, "mailer", PASSWORD_MARK, "noc@example.test")))
                .getCode());
        assertEquals("SMTP_TARGET_BLOCKED", assertThrows(DomainException.class, () ->
                service.configure(TENANT, emailSettings("postgres", 587, true, "mailer", PASSWORD_MARK, "noc@example.test")))
                .getCode());

        InetAddress customerInternal = InetAddress.getByAddress(new byte[] { 10, 40, 0, 25 });
        WebhookTargetGuard blockedPrivate = new WebhookTargetGuard(
                host -> new InetAddress[] { customerInternal }, Set.of(), List.of(), Set.of(), List.of());
        AlertNotificationService withoutAllowlist = new AlertNotificationService(
                store, sealer, blockedPrivate, Clock.systemUTC(), (t, s, b) -> { }, (u, j) -> { });
        assertEquals("SMTP_TARGET_BLOCKED", assertThrows(DomainException.class, () ->
                withoutAllowlist.configure(TENANT, emailSettings("mail.corp.test", 587, true, "mailer", PASSWORD_MARK, "noc@example.test")))
                .getCode());

        WebhookTargetGuard allowlistedPrivate = new WebhookTargetGuard(
                host -> new InetAddress[] { customerInternal },
                Set.of(),
                List.of(),
                Set.of(),
                WebhookTargetGuard.parseCidrs("10.40.0.0/24")
        );
        AlertNotificationService withAllowlist = new AlertNotificationService(
                store, sealer, allowlistedPrivate, Clock.systemUTC(), (t, s, b) -> { }, (u, j) -> { });
        withAllowlist.configure(TENANT, emailSettings("mail.corp.test", 587, true, "mailer", PASSWORD_MARK, "noc@example.test"));
        assertTrue(withAllowlist.readSettings(TENANT).emailEnabled());
    }

    @Test
    @SuppressWarnings("unchecked")
    void controllerAuditsSettingsChangeEndpointAndTestSendOutcome() {
        MemoryStore store = new MemoryStore();
        AlertNotificationService service = service(store, Clock.systemUTC(), (target, subject, body) -> { }, (url, body) -> { });
        SecurityAuditEmitter audit = mock(SecurityAuditEmitter.class);
        AlertNotificationController controller = new AlertNotificationController(service, audit);
        UUID actor = UUID.fromString("018f0e12-0000-7000-8000-000000000101");
        Instant now = Instant.parse("2026-12-31T10:00:00Z");
        AuthenticatedExternalIdentity evidence = new AuthenticatedExternalIdentity(
                IdentityProviderType.OIDC,
                new ProviderInstanceId("poc-lab-keycloak"),
                new ExternalSubject("operator"),
                now.minusSeconds(60),
                AuthenticationAssurance.withoutVerifiedMfa(),
                now.plusSeconds(3600)
        );
        PrincipalContext principal = new PrincipalContext(
                actor.toString(), AuthenticationState.AUTHENTICATED, Set.of(TENANT), Set.of());
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(
                ResolvedAuthenticatedIdentity.current(new PlatformSubject(actor), evidence, now), principal));
        try {
            controller.save(TENANT, new AlertNotificationController.SaveRequest(
                    true, "smtp.example.test", 587, true, "mailer", PASSWORD_MARK,
                    "alerts@example.test", "noc@example.test", false, null));
            ArgumentCaptor<Map<String, String>> saveMeta = ArgumentCaptor.forClass(Map.class);
            verify(audit).emitUserEvent(
                    eq(AuditCategory.SECURITY_ADMINISTRATION),
                    eq(AuditActions.ALERT_NOTIFY_SETTINGS_UPDATE),
                    eq(AuditOutcome.SUCCESS),
                    eq(actor),
                    eq(TENANT),
                    eq("ALERT_NOTIFY_SETTINGS_UPDATED"),
                    saveMeta.capture()
            );
            assertEquals("smtp.example.test", saveMeta.getValue().get("smtp_host"));
            assertFalse(saveMeta.getValue().toString().contains(PASSWORD_MARK));

            AlertNotificationService.TestResult testResult = controller.sendTest(TENANT);
            assertTrue(testResult.ok());
            ArgumentCaptor<Map<String, String>> testMeta = ArgumentCaptor.forClass(Map.class);
            verify(audit).emitUserEvent(
                    eq(AuditCategory.SECURITY_ADMINISTRATION),
                    eq(AuditActions.ALERT_NOTIFY_TEST_SEND),
                    eq(AuditOutcome.SUCCESS),
                    eq(actor),
                    eq(TENANT),
                    eq("ALERT_NOTIFY_TEST_SENT"),
                    testMeta.capture()
            );
            assertEquals("sent", testMeta.getValue().get("email_status"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private AlertNotificationService.Settings emailSettings(
            String host, int port, boolean startTls, String username, String password, String mailTo
    ) {
        return new AlertNotificationService.Settings(
                true, host, port, startTls, username, password, "alerts@example.test", mailTo, false, null
        );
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

        @Override
        public void upsertConfig(Config next, Instant now) {
            this.config = next;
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
