package com.platform.core.api;

import com.platform.core.domain.alert.AlertNotificationService;
import com.platform.core.domain.alert.AlertNotificationService.Settings;
import com.platform.core.domain.alert.AlertNotificationService.SettingsView;
import com.platform.core.domain.alert.AlertNotificationService.TestResult;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Tenant alert notification settings. The mail login can be set and is never returned.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/alert-notifications")
public class AlertNotificationController {

    private final AlertNotificationService notifications;
    private final SecurityAuditEmitter audit;

    public AlertNotificationController(AlertNotificationService notifications, SecurityAuditEmitter audit) {
        this.notifications = notifications;
        this.audit = audit;
    }

    public record SaveRequest(
            Boolean emailEnabled,
            String smtpHost,
            Integer smtpPort,
            Boolean smtpStartTls,
            String smtpUsername,
            String smtpPassword,
            String mailFrom,
            String mailTo,
            Boolean webhookEnabled,
            String webhookUrl,
            String smtpSecurity,
            String smtpAuth,
            String oauthTenant,
            String oauthClientId,
            String smtpCaCertificate
    ) {
        /** A request that only uses the STARTTLS switch and a password. */
        public SaveRequest(Boolean emailEnabled, String smtpHost, Integer smtpPort, Boolean smtpStartTls,
                           String smtpUsername, String smtpPassword, String mailFrom, String mailTo,
                           Boolean webhookEnabled, String webhookUrl) {
            this(emailEnabled, smtpHost, smtpPort, smtpStartTls, smtpUsername, smtpPassword, mailFrom, mailTo,
                    webhookEnabled, webhookUrl, null, null, null, null, null);
        }

        @Override
        public String toString() {
            return "AlertNotifySaveRequest[login omitted]";
        }
    }

    @GetMapping
    public SettingsView read(@PathVariable UUID tenantId) {
        return notifications.readSettings(tenantId);
    }

    @PutMapping
    public SettingsView save(@PathVariable UUID tenantId, @RequestBody SaveRequest request) {
        SaveRequest body = request == null
                ? new SaveRequest(false, null, null, true, null, null, null, null, false, null,
                        null, null, null, null, null)
                : request;
        notifications.configure(tenantId, new Settings(
                Boolean.TRUE.equals(body.emailEnabled()),
                body.smtpHost(),
                body.smtpPort(),
                body.smtpStartTls() == null || body.smtpStartTls(),
                body.smtpUsername(),
                body.smtpPassword(),
                body.mailFrom(),
                body.mailTo(),
                Boolean.TRUE.equals(body.webhookEnabled()),
                body.webhookUrl(),
                body.smtpSecurity(),
                body.smtpAuth(),
                body.oauthTenant(),
                body.oauthClientId(),
                body.smtpCaCertificate()
        ));
        SettingsView saved = notifications.readSettings(tenantId);
        recordChange(tenantId, saved, body.smtpPassword() != null && !body.smtpPassword().isBlank());
        return saved;
    }

    @PostMapping("/test")
    public TestResult sendTest(@PathVariable UUID tenantId) {
        try {
            TestResult result = notifications.sendTest(tenantId);
            recordTest(tenantId, result.ok() ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE,
                    result.ok() ? "ALERT_NOTIFY_TEST_SENT" : "ALERT_NOTIFY_TEST_FAILED",
                    result.email(), result.webhook());
            return result;
        } catch (RuntimeException ex) {
            recordTest(tenantId, AuditOutcome.FAILURE, "ALERT_NOTIFY_TEST_REFUSED", "skipped", "skipped");
            throw ex;
        }
    }

    private void recordChange(UUID tenantId, SettingsView saved, boolean loginChanged) {
        PrincipalContext principal = PlatformSecurityContext.requirePrincipal();
        UUID actor = parseSubject(principal.subjectId());
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("email_enabled", Boolean.toString(saved.emailEnabled()));
        metadata.put("smtp_host", saved.smtpHost() == null ? "" : saved.smtpHost());
        metadata.put("smtp_port", saved.smtpPort() == null ? "" : Integer.toString(saved.smtpPort()));
        metadata.put("smtp_start_tls", Boolean.toString(saved.smtpStartTls()));
        metadata.put("smtp_security", saved.smtpSecurity());
        metadata.put("smtp_auth", saved.smtpAuth());
        metadata.put("smtp_private_ca", Boolean.toString(saved.smtpCaCertificate() != null));
        metadata.put("webhook_enabled", Boolean.toString(saved.webhookEnabled()));
        metadata.put("mail_login_set", Boolean.toString(saved.mailLoginSet()));
        metadata.put("mail_login_changed", Boolean.toString(loginChanged));
        audit.emitUserEvent(
                AuditCategory.SECURITY_ADMINISTRATION,
                AuditActions.ALERT_NOTIFY_SETTINGS_UPDATE,
                AuditOutcome.SUCCESS,
                actor,
                tenantId,
                "ALERT_NOTIFY_SETTINGS_UPDATED",
                metadata
        );
    }

    private void recordTest(
            UUID tenantId,
            AuditOutcome outcome,
            String reasonCode,
            String emailStatus,
            String webhookStatus
    ) {
        PrincipalContext principal = PlatformSecurityContext.requirePrincipal();
        UUID actor = parseSubject(principal.subjectId());
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("email_status", emailStatus == null ? "skipped" : emailStatus);
        metadata.put("webhook_status", webhookStatus == null ? "skipped" : webhookStatus);
        audit.emitUserEvent(
                AuditCategory.SECURITY_ADMINISTRATION,
                AuditActions.ALERT_NOTIFY_TEST_SEND,
                outcome,
                actor,
                tenantId,
                reasonCode,
                metadata
        );
    }

    private static UUID parseSubject(String subjectId) {
        try {
            return UUID.fromString(subjectId);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
