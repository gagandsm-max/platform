-- NCM v1 (Stage 1): credential profiles, devices, backup jobs and configuration versions.
-- Names follow Platform_17 section 15.2. Secrets and configurations are stored sealed (AES-256-GCM).
-- Deviation from Platform_17: no UNIQUE (tenant_id, entity_id, scope, content_hash), because a revert
-- to an earlier configuration must be recorded as a new version. See docs/stage1/NCM_V1.md.

CREATE TABLE IF NOT EXISTS platform.credential_profile (
    profile_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    profile_type VARCHAR(16) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    username VARCHAR(128) NOT NULL,
    auth_kind VARCHAR(16) NOT NULL,
    secret_nonce BYTEA NOT NULL,
    secret_ciphertext BYTEA NOT NULL,
    key_id VARCHAR(32) NOT NULL,
    created_by VARCHAR(256) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_credential_profile_tenant_id UNIQUE (tenant_id, profile_id),
    CONSTRAINT uq_credential_profile_name UNIQUE (tenant_id, display_name),
    CONSTRAINT chk_credential_profile_type CHECK (profile_type IN ('SSH')),
    CONSTRAINT chk_credential_profile_auth CHECK (auth_kind IN ('PASSWORD', 'PRIVATE_KEY'))
);

CREATE TABLE IF NOT EXISTS platform.ncm_device (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    vendor VARCHAR(32) NOT NULL,
    ssh_port INT NOT NULL,
    credential_profile_id UUID NOT NULL,
    sensor_id VARCHAR(128) NOT NULL,
    interval_seconds INT NOT NULL,
    host_key_policy VARCHAR(16) NOT NULL,
    host_key_sha256 VARCHAR(64) NULL,
    enabled BOOLEAN NOT NULL,
    next_run_at TIMESTAMPTZ NOT NULL,
    updated_by VARCHAR(256) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, entity_id),
    CONSTRAINT fk_ncm_device_entity
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_ncm_device_sensor
        FOREIGN KEY (tenant_id, sensor_id) REFERENCES platform.sensor (tenant_id, sensor_id),
    CONSTRAINT fk_ncm_device_profile
        FOREIGN KEY (tenant_id, credential_profile_id)
        REFERENCES platform.credential_profile (tenant_id, profile_id),
    CONSTRAINT chk_ncm_device_vendor CHECK (vendor IN
        ('cisco_ios', 'cisco_nxos', 'arista_eos', 'juniper_junos', 'fortinet_fortios', 'linux')),
    CONSTRAINT chk_ncm_device_port CHECK (ssh_port BETWEEN 1 AND 65535),
    CONSTRAINT chk_ncm_device_interval CHECK (interval_seconds BETWEEN 300 AND 2592000),
    CONSTRAINT chk_ncm_device_policy CHECK (host_key_policy IN ('STRICT', 'ACCEPT_NEW')),
    CONSTRAINT chk_ncm_device_strict_key CHECK (host_key_policy <> 'STRICT' OR host_key_sha256 IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS idx_ncm_device_due ON platform.ncm_device (sensor_id, next_run_at) WHERE enabled;

CREATE TABLE IF NOT EXISTS platform.ncm_job (
    job_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    kind VARCHAR(12) NOT NULL,
    mode VARCHAR(16) NOT NULL,
    state VARCHAR(20) NOT NULL,
    reason VARCHAR(1000) NULL,
    requested_by VARCHAR(256) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_ncm_job_tenant_id UNIQUE (tenant_id, job_id),
    CONSTRAINT chk_ncm_job_kind CHECK (kind IN ('BACKUP')),
    CONSTRAINT chk_ncm_job_mode CHECK (mode IN ('SCHEDULED', 'ON_DEMAND')),
    CONSTRAINT chk_ncm_job_state CHECK (state IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'))
);

CREATE INDEX IF NOT EXISTS idx_ncm_job_tenant ON platform.ncm_job (tenant_id, created_at DESC);

CREATE TABLE IF NOT EXISTS platform.ncm_job_target (
    job_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    state VARCHAR(16) NOT NULL,
    error_code VARCHAR(48) NULL,
    result_config_version_id UUID NULL,
    sensor_id VARCHAR(128) NULL,
    lease_generation BIGINT NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMPTZ NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (job_id, entity_id),
    CONSTRAINT fk_ncm_target_job FOREIGN KEY (tenant_id, job_id) REFERENCES platform.ncm_job (tenant_id, job_id),
    CONSTRAINT fk_ncm_target_entity
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT chk_ncm_target_state CHECK (state IN ('PENDING', 'CAPTURING', 'STORED', 'UNCHANGED', 'FAILED', 'SKIPPED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_ncm_target_open
    ON platform.ncm_job_target (tenant_id, entity_id) WHERE state IN ('PENDING', 'CAPTURING');

CREATE TABLE IF NOT EXISTS platform.ncm_config_content (
    content_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    secret_nonce BYTEA NOT NULL,
    ciphertext BYTEA NOT NULL,
    key_id VARCHAR(32) NOT NULL
);

CREATE TABLE IF NOT EXISTS platform.ncm_config_version (
    config_version_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    scope VARCHAR(10) NOT NULL,
    content_hash BYTEA NOT NULL,
    content_ref UUID NOT NULL REFERENCES platform.ncm_config_content (content_id),
    size_bytes BIGINT NOT NULL,
    redaction_state VARCHAR(24) NOT NULL,
    diff_base_id UUID NULL,
    golden BOOLEAN NOT NULL DEFAULT FALSE,
    captured_at TIMESTAMPTZ NOT NULL,
    capture_job_id UUID NULL,
    sensor_id VARCHAR(128) NULL,
    CONSTRAINT fk_ncm_version_entity
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT chk_ncm_version_scope CHECK (scope IN ('RUNNING', 'STARTUP')),
    CONSTRAINT chk_ncm_version_hash CHECK (OCTET_LENGTH(content_hash) = 32),
    CONSTRAINT chk_ncm_version_redaction CHECK (redaction_state IN ('UNREDACTED_RESTRICTED'))
);

CREATE INDEX IF NOT EXISTS idx_ncm_version_entity
    ON platform.ncm_config_version (tenant_id, entity_id, captured_at DESC, config_version_id DESC);
