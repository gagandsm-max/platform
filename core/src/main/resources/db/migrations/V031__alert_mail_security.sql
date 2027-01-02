-- V031: mail connection security, sign-in method and optional private CA.
-- Existing rows keep their behaviour: STARTTLS stays STARTTLS, otherwise no TLS.

ALTER TABLE platform.alert_notify_config
    ADD COLUMN smtp_security VARCHAR(8) NOT NULL DEFAULT 'STARTTLS',
    ADD COLUMN smtp_auth VARCHAR(12) NOT NULL DEFAULT 'PASSWORD',
    ADD COLUMN oauth_tenant VARCHAR(255),
    ADD COLUMN oauth_client_id VARCHAR(320),
    ADD COLUMN smtp_ca_pem TEXT;

UPDATE platform.alert_notify_config SET smtp_security = 'NONE' WHERE smtp_starttls = FALSE;

ALTER TABLE platform.alert_notify_config
    ADD CONSTRAINT chk_alert_notify_smtp_security CHECK (smtp_security IN ('NONE', 'STARTTLS', 'TLS')),
    ADD CONSTRAINT chk_alert_notify_smtp_auth CHECK (smtp_auth IN ('PASSWORD', 'MICROSOFT365', 'GOOGLE'));
