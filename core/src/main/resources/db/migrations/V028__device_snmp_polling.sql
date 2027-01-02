-- V028: SNMP credential profiles (v2c community and v3 USM sealed at rest) and
-- tenant-authorized device polling configuration backed by V015 sensor_poll_grant.

ALTER TABLE platform.credential_profile
    DROP CONSTRAINT IF EXISTS chk_credential_profile_type,
    ADD CONSTRAINT chk_credential_profile_type CHECK (
        profile_type IN ('SSH', 'SNMP_V1', 'SNMP_V2C', 'SNMP_V3')
    );

ALTER TABLE platform.credential_profile
    DROP CONSTRAINT IF EXISTS chk_credential_profile_auth,
    ADD CONSTRAINT chk_credential_profile_auth CHECK (
        auth_kind IN (
            'PASSWORD',
            'PRIVATE_KEY',
            'COMMUNITY',
            'V3_NO_AUTH_NO_PRIV',
            'V3_AUTH_NO_PRIV',
            'V3_AUTH_PRIV'
        )
    );

ALTER TABLE platform.credential_profile
    ADD COLUMN IF NOT EXISTS auth_protocol VARCHAR(16) NULL,
    ADD COLUMN IF NOT EXISTS priv_protocol VARCHAR(16) NULL,
    ADD COLUMN IF NOT EXISTS priv_nonce BYTEA NULL,
    ADD COLUMN IF NOT EXISTS priv_ciphertext BYTEA NULL,
    ADD COLUMN IF NOT EXISTS priv_key_id VARCHAR(64) NULL;

ALTER TABLE platform.credential_profile
    DROP CONSTRAINT IF EXISTS chk_credential_profile_snmp_auth_alg,
    ADD CONSTRAINT chk_credential_profile_snmp_auth_alg CHECK (
        auth_protocol IS NULL OR auth_protocol IN ('SHA256', 'SHA512', 'SHA1', 'MD5')
    );

ALTER TABLE platform.credential_profile
    DROP CONSTRAINT IF EXISTS chk_credential_profile_snmp_priv_alg,
    ADD CONSTRAINT chk_credential_profile_snmp_priv_alg CHECK (
        priv_protocol IS NULL OR priv_protocol IN ('AES128', 'AES256', 'DES')
    );

CREATE TABLE IF NOT EXISTS platform.poll_device_config (
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    entity_id UUID NOT NULL,
    endpoint_id UUID NOT NULL REFERENCES platform.entity_management_endpoint (endpoint_id),
    sensor_id VARCHAR(128) NOT NULL,
    protocol VARCHAR(16) NOT NULL,
    snmp_port INTEGER NOT NULL DEFAULT 161,
    interval_seconds INTEGER NOT NULL DEFAULT 30,
    credential_profile_id UUID NULL,
    icmp_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by VARCHAR(256) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, entity_id),
    CONSTRAINT fk_pdc_entity
        FOREIGN KEY (tenant_id, entity_id)
        REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_pdc_sensor
        FOREIGN KEY (tenant_id, sensor_id)
        REFERENCES platform.sensor (tenant_id, sensor_id),
    CONSTRAINT fk_pdc_cred
        FOREIGN KEY (tenant_id, credential_profile_id)
        REFERENCES platform.credential_profile (tenant_id, profile_id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_pdc_protocol CHECK (protocol IN ('SNMP', 'ICMP')),
    CONSTRAINT chk_pdc_port CHECK (snmp_port BETWEEN 1 AND 65535),
    CONSTRAINT chk_pdc_interval CHECK (interval_seconds BETWEEN 10 AND 86400),
    CONSTRAINT chk_pdc_icmp_required CHECK (protocol = 'SNMP' OR icmp_enabled = TRUE),
    CONSTRAINT chk_pdc_cred_required CHECK (
        (protocol = 'ICMP' AND credential_profile_id IS NULL)
        OR (protocol = 'SNMP' AND credential_profile_id IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_pdc_tenant_sensor
    ON platform.poll_device_config (tenant_id, sensor_id)
    WHERE enabled = TRUE;
