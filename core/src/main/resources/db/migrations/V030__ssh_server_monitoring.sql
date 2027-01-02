-- Agentless monitoring of Linux servers over SSH. One row per monitored server; the Sensor's work is
-- leased on the row itself. Credentials are the sealed SSH profiles of V023.
-- V028 and V029 belong to other open pull requests.

CREATE TABLE IF NOT EXISTS platform.ssh_monitor_device (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    -- The address approved when the monitor was configured. A changed address gets no credential.
    address VARCHAR(255) NOT NULL,
    ssh_port INT NOT NULL,
    credential_profile_id UUID NOT NULL,
    sensor_id VARCHAR(128) NOT NULL,
    interval_seconds INT NOT NULL,
    host_key_policy VARCHAR(16) NOT NULL,
    host_key_sha256 VARCHAR(64) NULL,
    services VARCHAR(2000) NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL,
    consecutive_failures INT NOT NULL DEFAULT 0,
    next_run_at TIMESTAMPTZ NOT NULL,
    lease_id UUID NULL,
    lease_until TIMESTAMPTZ NULL,
    last_status VARCHAR(16) NULL,
    last_error_code VARCHAR(48) NULL,
    last_run_at TIMESTAMPTZ NULL,
    updated_by VARCHAR(256) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, entity_id),
    CONSTRAINT fk_sshmon_entity
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_sshmon_sensor
        FOREIGN KEY (tenant_id, sensor_id) REFERENCES platform.sensor (tenant_id, sensor_id),
    CONSTRAINT fk_sshmon_profile
        FOREIGN KEY (tenant_id, credential_profile_id)
        REFERENCES platform.credential_profile (tenant_id, profile_id),
    CONSTRAINT chk_sshmon_port CHECK (ssh_port BETWEEN 1 AND 65535),
    CONSTRAINT chk_sshmon_interval CHECK (interval_seconds BETWEEN 60 AND 3600),
    CONSTRAINT chk_sshmon_policy CHECK (host_key_policy IN ('STRICT', 'ACCEPT_NEW')),
    CONSTRAINT chk_sshmon_strict_key CHECK (host_key_policy <> 'STRICT' OR host_key_sha256 IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS idx_sshmon_due ON platform.ssh_monitor_device (sensor_id, next_run_at) WHERE enabled;
