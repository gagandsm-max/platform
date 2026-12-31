-- V026: tenant alert notification settings and delivery status.
-- Off until a tenant row enables email or webhook. Mail login is stored sealed.
-- This migration does not edit earlier migrations.

CREATE TABLE platform.alert_notify_config (
    tenant_id UUID PRIMARY KEY,
    email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    smtp_host VARCHAR(255),
    smtp_port INT,
    smtp_starttls BOOLEAN NOT NULL DEFAULT TRUE,
    smtp_username VARCHAR(128),
    smtp_secret_nonce BYTEA,
    smtp_secret_ciphertext BYTEA,
    smtp_key_id VARCHAR(32),
    mail_from VARCHAR(320),
    mail_to VARCHAR(320),
    webhook_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    webhook_url VARCHAR(1024),
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_alert_notify_config_tenant
        FOREIGN KEY (tenant_id) REFERENCES platform.tenant (tenant_id),
    CONSTRAINT chk_alert_notify_smtp_port
        CHECK (smtp_port IS NULL OR smtp_port BETWEEN 1 AND 65535),
    CONSTRAINT chk_alert_notify_secret_parts
        CHECK (
            (smtp_secret_nonce IS NULL AND smtp_secret_ciphertext IS NULL AND smtp_key_id IS NULL)
            OR (smtp_secret_nonce IS NOT NULL AND smtp_secret_ciphertext IS NOT NULL AND smtp_key_id IS NOT NULL)
        )
);

CREATE TABLE platform.alert_notify_delivery (
    delivery_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    alert_id UUID NOT NULL,
    event_kind VARCHAR(8) NOT NULL,
    channel VARCHAR(8) NOT NULL,
    status VARCHAR(12) NOT NULL,
    attempts INT NOT NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    last_error_code VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_alert_notify_delivery
        UNIQUE (tenant_id, alert_id, event_kind, channel),
    CONSTRAINT fk_alert_notify_delivery_tenant
        FOREIGN KEY (tenant_id) REFERENCES platform.tenant (tenant_id),
    CONSTRAINT fk_alert_notify_delivery_alert
        FOREIGN KEY (alert_id) REFERENCES platform.alert_current (alert_id),
    CONSTRAINT chk_alert_notify_event
        CHECK (event_kind IN ('OPEN', 'CLEAR')),
    CONSTRAINT chk_alert_notify_channel
        CHECK (channel IN ('EMAIL', 'WEBHOOK')),
    CONSTRAINT chk_alert_notify_status
        CHECK (status IN ('PENDING', 'SENDING', 'DELIVERED', 'FAILED')),
    CONSTRAINT chk_alert_notify_attempts
        CHECK (attempts >= 0)
);

CREATE INDEX idx_alert_notify_delivery_due
    ON platform.alert_notify_delivery (status, next_attempt_at);

COMMENT ON TABLE platform.alert_notify_config IS
    'Tenant alert email and webhook settings. Notification stays off until a channel is enabled.';
COMMENT ON TABLE platform.alert_notify_delivery IS
    'One delivery row per alert open or clear and channel. Retries update the same row.';
