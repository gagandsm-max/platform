package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.persistence.AlertNotifyRepository;
import com.platform.core.persistence.AlertNotifyRepository.AlertNotice;
import com.platform.core.persistence.AlertNotifyRepository.Config;
import com.platform.core.persistence.AlertNotifyRepository.Delivery;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tenant alert notifications. Enqueue stays inside the alert transaction.
 * SMTP and webhook calls run later, off the ingestion path.
 */
@Service
public class AlertNotificationService {

    private static final Logger LOG = LoggerFactory.getLogger(AlertNotificationService.class);

    static final int MAX_ATTEMPTS = 3;
    static final int CLAIM_LIMIT = 20;
    static final int TEST_LIMIT = 3;
    static final Duration TEST_WINDOW = Duration.ofMinutes(10);

    public record SettingsView(
            boolean emailEnabled,
            String smtpHost,
            Integer smtpPort,
            boolean smtpStartTls,
            String smtpUsername,
            boolean mailLoginSet,
            String mailFrom,
            String mailTo,
            boolean webhookEnabled,
            String webhookUrl,
            String smtpSecurity,
            String smtpAuth,
            String oauthTenant,
            String oauthClientId,
            String smtpCaCertificate
    ) {
        @Override
        public String toString() {
            return "AlertNotifySettingsView[login omitted]";
        }
    }

    public record TestResult(boolean ok, String message, String email, String webhook) {
    }

    public record Settings(
            boolean emailEnabled,
            String smtpHost,
            Integer smtpPort,
            boolean smtpStartTls,
            String smtpUsername,
            String smtpPassword,
            String mailFrom,
            String mailTo,
            boolean webhookEnabled,
            String webhookUrl,
            String smtpSecurity,
            String smtpAuth,
            String oauthTenant,
            String oauthClientId,
            String smtpCaCertificate
    ) {
        /** Callers that only know the STARTTLS switch. */
        public Settings(boolean emailEnabled, String smtpHost, Integer smtpPort, boolean smtpStartTls,
                        String smtpUsername, String smtpPassword, String mailFrom, String mailTo,
                        boolean webhookEnabled, String webhookUrl) {
            this(emailEnabled, smtpHost, smtpPort, smtpStartTls, smtpUsername, smtpPassword, mailFrom, mailTo,
                    webhookEnabled, webhookUrl, null, null, null, null, null);
        }

        @Override
        public String toString() {
            return "AlertNotifySettings[login omitted]";
        }
    }

    @FunctionalInterface
    interface MailTransport {
        void send(SmtpMailSender.Target target, String subject, String body);
    }

    @FunctionalInterface
    interface WebhookTransport {
        void send(String url, String jsonBody);
    }

    private final AlertNotifyRepository store;
    private final SecretSealer sealer;
    private final WebhookTargetGuard webhookGuard;
    private final Clock clock;
    private final MailTransport mail;
    private final WebhookTransport webhook;
    private final ExecutorService deliveryExecutor;
    private final Duration drainWaitTimeout;
    private final Set<UUID> inFlightDeliveries = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Deque<Instant>> testAttempts = new ConcurrentHashMap<>();
    private final MailOAuthTokens oauthTokens = new MailOAuthTokens();

    @Autowired
    public AlertNotificationService(
            AlertNotifyRepository store,
            SecretSealer sealer,
            WebhookTargetGuard webhookGuard,
            @Value("${platform.alert-notify.workers:4}") int workers
    ) {
        this(store, sealer, webhookGuard, Clock.systemUTC(),
                new SmtpMailSender(webhookGuard)::send, new WebhookSender(webhookGuard)::send, workers,
                Duration.ofSeconds(15));
    }

    AlertNotificationService(
            AlertNotifyRepository store,
            SecretSealer sealer,
            WebhookTargetGuard webhookGuard,
            Clock clock,
            MailTransport mail,
            WebhookTransport webhook
    ) {
        this(store, sealer, webhookGuard, clock, mail, webhook, 4, Duration.ofSeconds(15));
    }

    AlertNotificationService(
            AlertNotifyRepository store,
            SecretSealer sealer,
            WebhookTargetGuard webhookGuard,
            Clock clock,
            MailTransport mail,
            WebhookTransport webhook,
            int workers
    ) {
        this(store, sealer, webhookGuard, clock, mail, webhook, workers, Duration.ofSeconds(15));
    }

    AlertNotificationService(
            AlertNotifyRepository store,
            SecretSealer sealer,
            WebhookTargetGuard webhookGuard,
            Clock clock,
            MailTransport mail,
            WebhookTransport webhook,
            int workers,
            Duration drainWaitTimeout
    ) {
        this.store = store;
        this.sealer = sealer;
        this.webhookGuard = webhookGuard;
        this.clock = clock;
        this.mail = mail;
        this.webhook = webhook;
        this.drainWaitTimeout = Duration.ofMillis(Math.max(10L, drainWaitTimeout.toMillis()));
        int poolThreads = Math.max(2, Math.min(16, workers) * 2);
        AtomicInteger seq = new AtomicInteger();
        this.deliveryExecutor = Executors.newFixedThreadPool(poolThreads, runnable -> {
            Thread thread = new Thread(runnable, "alert-notify-delivery-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        deliveryExecutor.shutdownNow();
    }

    public SettingsView readSettings(UUID tenantId) {
        if (tenantId == null) {
            throw new DomainException("VALIDATION_FAILED", "Notification settings are required");
        }
        Config config = store.findConfig(tenantId).orElse(null);
        if (config == null) {
            return new SettingsView(false, null, null, true, null, false, null, null, false, null,
                    "STARTTLS", "PASSWORD", null, null, null);
        }
        boolean loginSet = config.secretNonce() != null
                && config.secretCiphertext() != null
                && config.keyId() != null;
        return new SettingsView(
                config.emailEnabled(),
                config.smtpHost(),
                config.smtpPort(),
                config.smtpStartTls(),
                config.smtpUsername(),
                loginSet,
                config.mailFrom(),
                config.mailTo(),
                config.webhookEnabled(),
                config.webhookUrl(),
                config.smtpSecurity(),
                config.smtpAuth(),
                config.oauthTenant(),
                config.oauthClientId(),
                config.smtpCaPem()
        );
    }

    public TestResult sendTest(UUID tenantId) {
        if (tenantId == null) {
            throw new DomainException("VALIDATION_FAILED", "Notification settings are required");
        }
        Config config = store.findConfig(tenantId).orElse(null);
        if (config == null || (!config.emailEnabled() && !config.webhookEnabled())) {
            throw new DomainException("VALIDATION_FAILED", "Turn on email or the webhook and save before sending a test.");
        }
        requireTestAllowance(tenantId);
        boolean emailOk = true;
        boolean webhookOk = true;
        String emailStatus = "skipped";
        String webhookStatus = "skipped";
        if (config.emailEnabled()) {
            try {
                sendTestEmail(config);
                emailStatus = "sent";
            } catch (RuntimeException ex) {
                String reason = ex instanceof NotifyDeliveryException delivery ? delivery.code() : "NOTIFY_DELIVERY_FAILED";
                LOG.warn("Test email failed tenantId={} code={}", tenantId, reason);
                emailOk = false;
                emailStatus = "failed";
            }
        }
        if (config.webhookEnabled()) {
            try {
                webhookGuard.requireAllowed(config.webhookUrl());
                webhook.send(config.webhookUrl(), "{\"event\":\"TEST\"}");
                webhookStatus = "sent";
            } catch (RuntimeException ex) {
                webhookOk = false;
                webhookStatus = "failed";
            }
        }
        if (emailOk && webhookOk) {
            return new TestResult(true, "The test was sent.", emailStatus, webhookStatus);
        }
        if (!emailOk && !webhookOk) {
            return new TestResult(false, "The test email and the test webhook could not be sent.", emailStatus, webhookStatus);
        }
        if (!emailOk) {
            return new TestResult(false, "The test email could not be sent.", emailStatus, webhookStatus);
        }
        return new TestResult(false, "The test webhook could not be sent.", emailStatus, webhookStatus);
    }

    private void requireTestAllowance(UUID tenantId) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(TEST_WINDOW);
        Deque<Instant> attempts = testAttempts.computeIfAbsent(tenantId, ignored -> new ArrayDeque<>());
        synchronized (attempts) {
            while (!attempts.isEmpty() && attempts.peekFirst().isBefore(cutoff)) {
                attempts.removeFirst();
            }
            if (attempts.size() >= TEST_LIMIT) {
                throw new DomainException("NOTIFY_TEST_RATE_LIMITED", "Wait before sending another test.");
            }
            attempts.addLast(now);
        }
        if (testAttempts.size() > 10_000) {
            testAttempts.entrySet().removeIf(entry -> {
                Deque<Instant> times = entry.getValue();
                synchronized (times) {
                    return times.isEmpty() || times.peekLast().isBefore(cutoff);
                }
            });
        }
    }

    private void sendTestEmail(Config config) {
        sendMail(config, "Notification test", "event=TEST\n");
    }

    private void sendMail(Config config, String subject, String body) {
        String secret = null;
        byte[] opened = null;
        SmtpMailSender.Security security = SmtpMailSender.Security.valueOf(config.smtpSecurity());
        try {
            if (config.smtpUsername() != null && !config.smtpUsername().isBlank()) {
                if (security == SmtpMailSender.Security.NONE) {
                    throw new NotifyDeliveryException("SMTP_TLS_REQUIRED");
                }
                if (config.secretNonce() == null || config.secretCiphertext() == null || config.keyId() == null) {
                    throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
                }
                opened = sealer.open(
                        new SecretSealer.Sealed(config.secretNonce(), config.secretCiphertext(), config.keyId()),
                        associatedData(config.tenantId())
                );
                secret = new String(opened, StandardCharsets.UTF_8);
            }
            SmtpMailSender.Auth auth = SmtpMailSender.Auth.PASSWORD;
            if ("MICROSOFT365".equals(config.smtpAuth())) {
                auth = SmtpMailSender.Auth.XOAUTH2;
                secret = oauthTokens.microsoft(config.oauthTenant(), config.oauthClientId(), secret);
            } else if ("GOOGLE".equals(config.smtpAuth())) {
                auth = SmtpMailSender.Auth.XOAUTH2;
                secret = oauthTokens.google(config.oauthClientId(), secret, config.smtpUsername());
            }
            mail.send(new SmtpMailSender.Target(
                    config.smtpHost(),
                    config.smtpPort() == null ? 0 : config.smtpPort(),
                    security,
                    auth,
                    config.smtpUsername(),
                    secret,
                    config.mailFrom(),
                    config.mailTo(),
                    config.smtpCaPem()
            ), subject, body);
        } finally {
            if (opened != null) {
                Arrays.fill(opened, (byte) 0);
            }
        }
    }

    @Transactional("transactionManager")
    public void configure(UUID tenantId, Settings settings) {
        if (tenantId == null || settings == null) {
            throw new DomainException("VALIDATION_FAILED", "Notification settings are required");
        }
        Config previous = store.findConfig(tenantId).orElse(null);
        boolean emailEnabled = settings.emailEnabled();
        String smtpHost = trimToNull(settings.smtpHost());
        Integer smtpPort = settings.smtpPort();
        boolean smtpStartTls = settings.smtpStartTls();
        String smtpUsername = trimToNull(settings.smtpUsername());
        String mailFrom = trimToNull(settings.mailFrom());
        String mailTo = trimToNull(settings.mailTo());
        String security = oneOf(settings.smtpSecurity(), smtpStartTls ? "STARTTLS" : "NONE",
                "NONE", "STARTTLS", "TLS");
        String auth = oneOf(settings.smtpAuth(), "PASSWORD", "PASSWORD", "MICROSOFT365", "GOOGLE");
        String oauthTenant = "MICROSOFT365".equals(auth) ? trimToNull(settings.oauthTenant()) : null;
        String oauthClientId = "MICROSOFT365".equals(auth) ? trimToNull(settings.oauthClientId()) : null;
        String caPem = trimToNull(settings.smtpCaCertificate());
        String secret = settings.smtpPassword() == null || settings.smtpPassword().isBlank()
                ? null : settings.smtpPassword();
        if (secret != null && secret.getBytes(StandardCharsets.UTF_8).length > 16_384) {
            throw new DomainException("VALIDATION_FAILED", "Mail login is too long");
        }
        if ("GOOGLE".equals(auth)) {
            if (secret != null) {
                // Only the private key is kept; the rest of the key file is not secret or not needed.
                try {
                    MailOAuthTokens.ServiceAccount account = MailOAuthTokens.parseServiceAccount(secret);
                    secret = account.privateKeyPem();
                    oauthClientId = account.clientEmail();
                } catch (NotifyDeliveryException ex) {
                    throw new DomainException("VALIDATION_FAILED", "Paste the whole Google service account key file");
                }
            } else if (previous != null && "GOOGLE".equals(previous.smtpAuth())) {
                oauthClientId = previous.oauthClientId();
            }
        }
        boolean bindingChanged = previous != null && (
                !sameHost(previous.smtpHost(), smtpHost)
                        || !Objects.equals(previous.smtpPort(), smtpPort)
                        || !Objects.equals(trimToNull(previous.smtpUsername()), smtpUsername)
                        || !previous.smtpSecurity().equals(security)
                        || !previous.smtpAuth().equals(auth)
                        || !Objects.equals(previous.oauthTenant(), oauthTenant)
                        || !Objects.equals(previous.oauthClientId(), oauthClientId)
                        || !Objects.equals(previous.smtpCaPem(), caPem)
        );
        byte[] nonce = previous == null ? null : previous.secretNonce();
        byte[] ciphertext = previous == null ? null : previous.secretCiphertext();
        String keyId = previous == null ? null : previous.keyId();
        if (secret != null && smtpUsername != null) {
            SecretSealer.Sealed sealed = sealer.seal(secret.getBytes(StandardCharsets.UTF_8), associatedData(tenantId));
            nonce = sealed.nonce();
            ciphertext = sealed.ciphertext();
            keyId = sealed.keyId();
        } else if (secret != null || previous == null || bindingChanged || smtpUsername == null) {
            nonce = null;
            ciphertext = null;
            keyId = null;
        }
        if (caPem != null) {
            try {
                MailTrust.parse(caPem);
            } catch (NotifyDeliveryException ex) {
                throw new DomainException("VALIDATION_FAILED", "The mail server certificate authority is not a valid PEM");
            }
        }
        if (emailEnabled && !"PASSWORD".equals(auth)) {
            if ("NONE".equals(security) || smtpUsername == null || !safeAddress(smtpUsername)) {
                throw new DomainException("VALIDATION_FAILED", "OAuth needs TLS and the mailbox address as the login name");
            }
            if ("MICROSOFT365".equals(auth) && (oauthTenant == null || oauthClientId == null
                    || !MailOAuthTokens.MICROSOFT_TENANT.matcher(oauthTenant).matches()
                    || !MailOAuthTokens.CLIENT_ID.matcher(oauthClientId).matches())) {
                throw new DomainException("VALIDATION_FAILED", "Microsoft 365 needs the directory ID and application ID");
            }
        }
        if (emailEnabled) {
            if (smtpHost == null || smtpHost.length() > 255 || hasBreak(smtpHost)
                    || smtpPort == null || smtpPort < 1 || smtpPort > 65535
                    || !safeAddress(mailFrom) || !safeAddress(mailTo)) {
                throw new DomainException("VALIDATION_FAILED", "Email notification settings are incomplete");
            }
            if (smtpUsername != null && (smtpUsername.length() > 128 || hasBreak(smtpUsername))) {
                throw new DomainException("VALIDATION_FAILED", "Mail login name is invalid");
            }
            if (smtpUsername != null && "NONE".equals(security)) {
                throw new DomainException("VALIDATION_FAILED", "STARTTLS is required when mail login is set");
            }
            if (smtpUsername != null && (nonce == null || ciphertext == null || keyId == null)) {
                throw new DomainException("VALIDATION_FAILED", "Mail login secret is required");
            }
            webhookGuard.requireAllowedSmtp(smtpHost, smtpPort);
        } else if (smtpHost != null && smtpPort != null) {
            webhookGuard.requireAllowedSmtp(smtpHost, smtpPort);
        }
        String webhookUrl = trimToNull(settings.webhookUrl());
        if (settings.webhookEnabled()) {
            webhookGuard.requireAllowed(webhookUrl);
        } else if (webhookUrl != null) {
            webhookGuard.requireAllowed(webhookUrl);
        }
        store.upsertConfig(new Config(
                tenantId,
                emailEnabled,
                smtpHost,
                smtpPort,
                "STARTTLS".equals(security),
                smtpUsername,
                nonce,
                ciphertext,
                keyId,
                mailFrom,
                mailTo,
                settings.webhookEnabled(),
                webhookUrl,
                security,
                auth,
                oauthTenant,
                oauthClientId,
                caPem
        ), clock.instant());
    }

    @Transactional("transactionManager")
    /** A notification about an incident that has no alert behind it. */
    public void enqueueIncident(UUID tenantId, UUID incidentId, String eventKind) {
        Config config = store.findConfig(tenantId).orElse(null);
        if (config == null) {
            return;
        }
        Instant now = clock.instant();
        if (config.emailEnabled()) {
            store.enqueueIncident(UUID.randomUUID(), tenantId, incidentId, eventKind, "EMAIL", now);
        }
        if (config.webhookEnabled()) {
            store.enqueueIncident(UUID.randomUUID(), tenantId, incidentId, eventKind, "WEBHOOK", now);
        }
    }

    public void enqueue(UUID tenantId, UUID alertId, String eventKind) {
        if (tenantId == null || alertId == null || eventKind == null) {
            return;
        }
        if (!"OPEN".equals(eventKind) && !"CLEAR".equals(eventKind)) {
            return;
        }
        Config config = store.findConfig(tenantId).orElse(null);
        if (config == null) {
            return;
        }
        Instant now = clock.instant();
        if (config.emailEnabled()) {
            store.enqueue(UUID.randomUUID(), tenantId, alertId, eventKind, "EMAIL", now);
        }
        if (config.webhookEnabled()) {
            store.enqueue(UUID.randomUUID(), tenantId, alertId, eventKind, "WEBHOOK", now);
        }
    }

    public void drainDue() {
        drainDue(CLAIM_LIMIT);
    }

    void drainDue(int limit) {
        Instant now = clock.instant();
        Set<UUID> activeSnapshot = Set.copyOf(inFlightDeliveries);
        store.failExhausted(now, MAX_ATTEMPTS, activeSnapshot);
        List<Delivery> claimed = store.claimDue(now, Math.max(1, limit), MAX_ATTEMPTS, activeSnapshot);
        if (claimed.isEmpty()) {
            return;
        }
        List<InFlightFuture> dispatched = new ArrayList<>(claimed.size());
        for (Delivery delivery : claimed) {
            if (!inFlightDeliveries.add(delivery.deliveryId())) {
                continue;
            }
            AtomicBoolean started = new AtomicBoolean();
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                if (!started.compareAndSet(false, true)) {
                    return;
                }
                try {
                    deliverOne(delivery);
                } finally {
                    inFlightDeliveries.remove(delivery.deliveryId());
                }
            }, deliveryExecutor);
            dispatched.add(new InFlightFuture(delivery.deliveryId(), started, future));
        }
        if (dispatched.isEmpty()) {
            return;
        }
        CompletableFuture<?>[] all = dispatched.stream()
                .map(InFlightFuture::future)
                .toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(all).get(drainWaitTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            LOG.warn("Alert notification batch wait timed out count={}", dispatched.size());
            for (InFlightFuture item : dispatched) {
                if (item.started().compareAndSet(false, true)) {
                    item.future().cancel(false);
                    inFlightDeliveries.remove(item.deliveryId());
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ex) {
            LOG.warn("Alert notification batch execution failed");
        }
    }

    private record InFlightFuture(UUID deliveryId, AtomicBoolean started, CompletableFuture<Void> future) {
    }

    private void deliverOne(Delivery delivery) {
        Instant now = clock.instant();
        try {
            Config config = store.findConfig(delivery.tenantId()).orElse(null);
            AlertNotice alert = store.findAlert(delivery.tenantId(), delivery.alertId()).orElse(null);
            if (config == null || alert == null) {
                store.markRetryOrFailed(delivery.deliveryId(), delivery.attempts(), "NOTIFY_CONTEXT_MISSING", now, MAX_ATTEMPTS);
                return;
            }
            if ("EMAIL".equals(delivery.channel())) {
                if (!config.emailEnabled()) {
                    store.markRetryOrFailed(delivery.deliveryId(), MAX_ATTEMPTS, "NOTIFY_CHANNEL_DISABLED", now, MAX_ATTEMPTS);
                    return;
                }
                sendEmail(config, alert, delivery.eventKind());
            } else if ("WEBHOOK".equals(delivery.channel())) {
                if (!config.webhookEnabled()) {
                    store.markRetryOrFailed(delivery.deliveryId(), MAX_ATTEMPTS, "NOTIFY_CHANNEL_DISABLED", now, MAX_ATTEMPTS);
                    return;
                }
                webhookGuard.requireAllowed(config.webhookUrl());
                webhook.send(config.webhookUrl(), webhookBody(alert, delivery.eventKind()));
            } else {
                store.markRetryOrFailed(delivery.deliveryId(), MAX_ATTEMPTS, "NOTIFY_CHANNEL_UNKNOWN", now, MAX_ATTEMPTS);
                return;
            }
            store.markDelivered(delivery.deliveryId(), clock.instant());
        } catch (NotifyDeliveryException ex) {
            recordFailure(delivery, ex.code());
        } catch (DomainException ex) {
            String code = ex.getCode() == null ? "NOTIFY_DELIVERY_FAILED" : ex.getCode();
            recordFailure(delivery, code);
        } catch (RuntimeException ex) {
            recordFailure(delivery, "NOTIFY_DELIVERY_FAILED");
        }
    }

    private void sendEmail(Config config, AlertNotice alert, String eventKind) {
            String subject = "Alert " + eventKind + ": " + safeText(alert.title());
        String body = "event=" + eventKind
                + "\nalertId=" + alert.alertId()
                + "\ntenantId=" + alert.tenantId()
                + "\nentityId=" + Objects.toString(alert.entityId(), "")
                + "\nseverity=" + safeText(alert.severity())
                + "\ntitle=" + safeText(alert.title())
                + "\nstate=" + safeText(alert.lifecycleState())
                + "\n";
        sendMail(config, subject, body);
    }

    private void recordFailure(Delivery delivery, String errorCode) {
        String code = errorCode == null || errorCode.isBlank() ? "NOTIFY_DELIVERY_FAILED" : errorCode;
        if (code.length() > 64) {
            code = code.substring(0, 64);
        }
        store.markRetryOrFailed(delivery.deliveryId(), delivery.attempts(), code, clock.instant(), MAX_ATTEMPTS);
        LOG.warn("Alert notification delivery failed deliveryId={} channel={} code={}",
                delivery.deliveryId(), delivery.channel(), code);
    }

    static String associatedData(UUID tenantId) {
        return "alert-notify|" + tenantId;
    }

    private static String webhookBody(AlertNotice alert, String eventKind) {
        return "{"
                + "\"event\":\"" + json(eventKind) + "\","
                + "\"alertId\":\"" + alert.alertId() + "\","
                + "\"tenantId\":\"" + alert.tenantId() + "\","
                + "\"entityId\":\"" + Objects.toString(alert.entityId(), "") + "\","
                + "\"severity\":\"" + json(alert.severity()) + "\","
                + "\"title\":\"" + json(alert.title()) + "\","
                + "\"state\":\"" + json(alert.lifecycleState()) + "\""
                + "}";
    }

    private static String json(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(' ');
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String safeText(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\r', ' ').replace('\n', ' ');
    }

    private static String oneOf(String value, String fallback, String... allowed) {
        String chosen = trimToNull(value);
        if (chosen == null) {
            return fallback;
        }
        for (String option : allowed) {
            if (option.equalsIgnoreCase(chosen)) {
                return option;
            }
        }
        throw new DomainException("VALIDATION_FAILED", "Unsupported mail security or sign-in method");
    }

    private static boolean sameHost(String previous, String current) {
        String left = trimToNull(previous);
        String right = trimToNull(current);
        return left == null ? right == null : left.equalsIgnoreCase(right);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean safeAddress(String value) {
        return value != null && value.indexOf('@') > 0 && !hasBreak(value)
                && value.indexOf('<') < 0 && value.indexOf('>') < 0 && value.length() <= 320;
    }

    private static boolean hasBreak(String value) {
        return value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0);
    }
}
