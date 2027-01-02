package com.platform.core.persistence;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AlertNotifyRepository {

    public record Config(
            UUID tenantId,
            boolean emailEnabled,
            String smtpHost,
            Integer smtpPort,
            boolean smtpStartTls,
            String smtpUsername,
            byte[] secretNonce,
            byte[] secretCiphertext,
            String keyId,
            String mailFrom,
            String mailTo,
            boolean webhookEnabled,
            String webhookUrl,
            String smtpSecurity,
            String smtpAuth,
            String oauthTenant,
            String oauthClientId,
            String smtpCaPem
    ) {
        /** A row that only uses the STARTTLS switch and a password. */
        public Config(UUID tenantId, boolean emailEnabled, String smtpHost, Integer smtpPort, boolean smtpStartTls,
                      String smtpUsername, byte[] secretNonce, byte[] secretCiphertext, String keyId,
                      String mailFrom, String mailTo, boolean webhookEnabled, String webhookUrl) {
            this(tenantId, emailEnabled, smtpHost, smtpPort, smtpStartTls, smtpUsername, secretNonce,
                    secretCiphertext, keyId, mailFrom, mailTo, webhookEnabled, webhookUrl,
                    smtpStartTls ? "STARTTLS" : "NONE", "PASSWORD", null, null, null);
        }

        @Override
        public String toString() {
            return "AlertNotifyConfig[tenantId=" + tenantId + ", login omitted]";
        }
    }

    public record Delivery(
            UUID deliveryId,
            UUID tenantId,
            UUID alertId,
            String eventKind,
            String channel,
            String status,
            int attempts
    ) {
    }

    public record AlertNotice(
            UUID alertId,
            UUID tenantId,
            UUID entityId,
            String severity,
            String title,
            String lifecycleState
    ) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public AlertNotifyRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Config> findConfig(UUID tenantId) {
        List<Config> rows = jdbc.query(
                """
                SELECT tenant_id, email_enabled, smtp_host, smtp_port, smtp_starttls, smtp_username,
                       smtp_secret_nonce, smtp_secret_ciphertext, smtp_key_id, mail_from, mail_to,
                       webhook_enabled, webhook_url, smtp_security, smtp_auth, oauth_tenant,
                       oauth_client_id, smtp_ca_pem
                  FROM platform.alert_notify_config
                 WHERE tenant_id = :tenantId
                """,
                new MapSqlParameterSource("tenantId", tenantId),
                (rs, n) -> new Config(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getBoolean("email_enabled"),
                        rs.getString("smtp_host"),
                        (Integer) rs.getObject("smtp_port"),
                        rs.getBoolean("smtp_starttls"),
                        rs.getString("smtp_username"),
                        rs.getBytes("smtp_secret_nonce"),
                        rs.getBytes("smtp_secret_ciphertext"),
                        rs.getString("smtp_key_id"),
                        rs.getString("mail_from"),
                        rs.getString("mail_to"),
                        rs.getBoolean("webhook_enabled"),
                        rs.getString("webhook_url"),
                        rs.getString("smtp_security"),
                        rs.getString("smtp_auth"),
                        rs.getString("oauth_tenant"),
                        rs.getString("oauth_client_id"),
                        rs.getString("smtp_ca_pem")
                )
        );
        return rows.stream().findFirst();
    }

    public void upsertConfig(Config config, Instant updatedAt) {
        jdbc.update(
                """
                INSERT INTO platform.alert_notify_config (
                    tenant_id, email_enabled, smtp_host, smtp_port, smtp_starttls, smtp_username,
                    smtp_secret_nonce, smtp_secret_ciphertext, smtp_key_id, mail_from, mail_to,
                    webhook_enabled, webhook_url, updated_at, smtp_security, smtp_auth, oauth_tenant,
                    oauth_client_id, smtp_ca_pem
                ) VALUES (
                    :tenantId, :emailEnabled, :smtpHost, :smtpPort, :smtpStartTls, :smtpUsername,
                    :nonce, :ciphertext, :keyId, :mailFrom, :mailTo,
                    :webhookEnabled, :webhookUrl, :updatedAt, :smtpSecurity, :smtpAuth, :oauthTenant,
                    :oauthClientId, :smtpCaPem
                )
                ON CONFLICT (tenant_id) DO UPDATE SET
                    email_enabled = EXCLUDED.email_enabled,
                    smtp_host = EXCLUDED.smtp_host,
                    smtp_port = EXCLUDED.smtp_port,
                    smtp_starttls = EXCLUDED.smtp_starttls,
                    smtp_username = EXCLUDED.smtp_username,
                    smtp_secret_nonce = EXCLUDED.smtp_secret_nonce,
                    smtp_secret_ciphertext = EXCLUDED.smtp_secret_ciphertext,
                    smtp_key_id = EXCLUDED.smtp_key_id,
                    mail_from = EXCLUDED.mail_from,
                    mail_to = EXCLUDED.mail_to,
                    webhook_enabled = EXCLUDED.webhook_enabled,
                    webhook_url = EXCLUDED.webhook_url,
                    updated_at = EXCLUDED.updated_at,
                    smtp_security = EXCLUDED.smtp_security,
                    smtp_auth = EXCLUDED.smtp_auth,
                    oauth_tenant = EXCLUDED.oauth_tenant,
                    oauth_client_id = EXCLUDED.oauth_client_id,
                    smtp_ca_pem = EXCLUDED.smtp_ca_pem
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", config.tenantId())
                        .addValue("emailEnabled", config.emailEnabled())
                        .addValue("smtpHost", config.smtpHost())
                        .addValue("smtpPort", config.smtpPort())
                        .addValue("smtpStartTls", config.smtpStartTls())
                        .addValue("smtpUsername", config.smtpUsername())
                        .addValue("nonce", config.secretNonce())
                        .addValue("ciphertext", config.secretCiphertext())
                        .addValue("keyId", config.keyId())
                        .addValue("mailFrom", config.mailFrom())
                        .addValue("mailTo", config.mailTo())
                        .addValue("webhookEnabled", config.webhookEnabled())
                        .addValue("webhookUrl", config.webhookUrl())
                        .addValue("updatedAt", Timestamp.from(updatedAt))
                        .addValue("smtpSecurity", config.smtpSecurity())
                        .addValue("smtpAuth", config.smtpAuth())
                        .addValue("oauthTenant", config.oauthTenant())
                        .addValue("oauthClientId", config.oauthClientId())
                        .addValue("smtpCaPem", config.smtpCaPem())
        );
    }

    public void enqueue(
            UUID deliveryId,
            UUID tenantId,
            UUID alertId,
            String eventKind,
            String channel,
            Instant now
    ) {
        jdbc.update(
                """
                INSERT INTO platform.alert_notify_delivery (
                    delivery_id, tenant_id, alert_id, event_kind, channel, status, attempts,
                    next_attempt_at, last_error_code, created_at, updated_at
                ) VALUES (
                    :deliveryId, :tenantId, :alertId, :eventKind, :channel, 'PENDING', 0,
                    :now, NULL, :now, :now
                )
                ON CONFLICT (tenant_id, alert_id, event_kind, channel) DO NOTHING
                """,
                new MapSqlParameterSource()
                        .addValue("deliveryId", deliveryId)
                        .addValue("tenantId", tenantId)
                        .addValue("alertId", alertId)
                        .addValue("eventKind", eventKind)
                        .addValue("channel", channel)
                        .addValue("now", Timestamp.from(now))
        );
    }

    public void failExhausted(Instant now, int maxAttempts) {
        failExhausted(now, maxAttempts, List.of());
    }

    public void failExhausted(Instant now, int maxAttempts, Collection<UUID> excludeIds) {
        if (jdbc == null) {
            return;
        }
        boolean hasExcluded = excludeIds != null && !excludeIds.isEmpty();
        String sql = """
                UPDATE platform.alert_notify_delivery
                   SET status = 'FAILED',
                       last_error_code = 'NOTIFY_ATTEMPTS_EXHAUSTED',
                       updated_at = :now
                 WHERE status = 'SENDING'
                   AND attempts >= :maxAttempts
                   AND updated_at <= :staleBefore
                """ + (hasExcluded ? "   AND delivery_id NOT IN (:excludeIds)\n" : "");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("maxAttempts", maxAttempts)
                .addValue("staleBefore", Timestamp.from(now.minusSeconds(60)));
        if (hasExcluded) {
            params.addValue("excludeIds", excludeIds);
        }
        jdbc.update(sql, params);
    }

    public List<Delivery> claimDue(Instant now, int limit, int maxAttempts) {
        return claimDueSql(now, limit, maxAttempts, List.of());
    }

    public List<Delivery> claimDue(Instant now, int limit, int maxAttempts, Collection<UUID> excludeIds) {
        if (jdbc == null) {
            return claimDue(now, limit, maxAttempts);
        }
        return claimDueSql(now, limit, maxAttempts, excludeIds);
    }

    private List<Delivery> claimDueSql(Instant now, int limit, int maxAttempts, Collection<UUID> excludeIds) {
        boolean hasExcluded = excludeIds != null && !excludeIds.isEmpty();
        String sql = """
                UPDATE platform.alert_notify_delivery
                   SET status = 'SENDING',
                       attempts = attempts + 1,
                       updated_at = :now
                 WHERE delivery_id IN (
                    SELECT delivery_id
                      FROM platform.alert_notify_delivery
                     WHERE attempts < :maxAttempts
                       AND (
                            (status = 'PENDING' AND next_attempt_at <= :now)
                         OR (status = 'SENDING' AND updated_at <= :staleBefore)
                       )
                """ + (hasExcluded ? "                       AND delivery_id NOT IN (:excludeIds)\n" : "") + """
                     ORDER BY created_at
                     LIMIT :limit
                     FOR UPDATE SKIP LOCKED
                 )
                RETURNING delivery_id, tenant_id, alert_id, event_kind, channel, status, attempts
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("staleBefore", Timestamp.from(now.minusSeconds(60)))
                .addValue("limit", limit)
                .addValue("maxAttempts", maxAttempts);
        if (hasExcluded) {
            params.addValue("excludeIds", excludeIds);
        }
        return jdbc.query(
                sql,
                params,
                (rs, n) -> new Delivery(
                        rs.getObject("delivery_id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("alert_id", UUID.class),
                        rs.getString("event_kind"),
                        rs.getString("channel"),
                        rs.getString("status"),
                        rs.getInt("attempts")
                )
        );
    }

    public void markDelivered(UUID deliveryId, Instant now) {
        jdbc.update(
                """
                UPDATE platform.alert_notify_delivery
                   SET status = 'DELIVERED', last_error_code = NULL, updated_at = :now
                 WHERE delivery_id = :deliveryId
                """,
                new MapSqlParameterSource()
                        .addValue("deliveryId", deliveryId)
                        .addValue("now", Timestamp.from(now))
        );
    }

    public void markRetryOrFailed(UUID deliveryId, int attempts, String errorCode, Instant now, int maxAttempts) {
        boolean failed = attempts >= maxAttempts;
        jdbc.update(
                """
                UPDATE platform.alert_notify_delivery
                   SET status = :status,
                       last_error_code = :errorCode,
                       next_attempt_at = :nextAttempt,
                       updated_at = :now
                 WHERE delivery_id = :deliveryId
                """,
                new MapSqlParameterSource()
                        .addValue("deliveryId", deliveryId)
                        .addValue("status", failed ? "FAILED" : "PENDING")
                        .addValue("errorCode", errorCode)
                        .addValue("nextAttempt", Timestamp.from(now.plusSeconds(failed ? 0 : attempts * 2L)))
                        .addValue("now", Timestamp.from(now))
        );
    }

    public Optional<AlertNotice> findAlert(UUID tenantId, UUID alertId) {
        List<AlertNotice> rows = jdbc.query(
                """
                SELECT alert_id, tenant_id, entity_id, severity, evidence_ref, lifecycle_state
                  FROM platform.alert_current
                 WHERE tenant_id = :tenantId AND alert_id = :alertId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertId", alertId),
                (rs, n) -> new AlertNotice(
                        rs.getObject("alert_id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("entity_id", UUID.class),
                        rs.getString("severity"),
                        rs.getString("evidence_ref"),
                        rs.getString("lifecycle_state")
                )
        );
        return rows.stream().findFirst();
    }

    public int countDeliveries(UUID tenantId, UUID alertId) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM platform.alert_notify_delivery
                 WHERE tenant_id = :tenantId AND alert_id = :alertId
                """,
                new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("alertId", alertId),
                Integer.class
        );
        return count == null ? 0 : count;
    }
}
