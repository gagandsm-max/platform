-- Agentless monitoring of virtualization platforms. One row per management server or host; the Sensor's
-- work is leased on the row itself. Credentials are the sealed profiles of V023. V031 belongs to another
-- open pull request.

CREATE TABLE IF NOT EXISTS platform.hypervisor_source (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    kind VARCHAR(16) NOT NULL,
    -- The address approved when the source was configured. A changed address gets no credential.
    address VARCHAR(255) NOT NULL,
    port INT NOT NULL,
    credential_profile_id UUID NOT NULL,
    sensor_id VARCHAR(128) NOT NULL,
    interval_seconds INT NOT NULL,
    tls_policy VARCHAR(16) NOT NULL,
    tls_sha256 VARCHAR(64) NULL,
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
    CONSTRAINT fk_hyper_entity
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_hyper_sensor
        FOREIGN KEY (tenant_id, sensor_id) REFERENCES platform.sensor (tenant_id, sensor_id),
    CONSTRAINT fk_hyper_profile
        FOREIGN KEY (tenant_id, credential_profile_id)
        REFERENCES platform.credential_profile (tenant_id, profile_id),
    CONSTRAINT chk_hyper_kind CHECK (kind IN ('VMWARE')),
    CONSTRAINT chk_hyper_port CHECK (port BETWEEN 1 AND 65535),
    CONSTRAINT chk_hyper_interval CHECK (interval_seconds BETWEEN 60 AND 3600),
    CONSTRAINT chk_hyper_policy CHECK (tls_policy IN ('STRICT', 'ACCEPT_NEW')),
    CONSTRAINT chk_hyper_strict_pin CHECK (tls_policy <> 'STRICT' OR tls_sha256 IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS idx_hyper_due ON platform.hypervisor_source (sensor_id, next_run_at) WHERE enabled;

-- What the last successful read saw. An inventory only: nothing here becomes a monitored entity.
CREATE TABLE IF NOT EXISTS platform.hypervisor_object (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    object_kind VARCHAR(16) NOT NULL,
    object_ref VARCHAR(128) NOT NULL,
    name VARCHAR(128) NOT NULL,
    host_name VARCHAR(128) NULL,
    state VARCHAR(32) NULL,
    cpu_percent DOUBLE PRECISION NULL,
    memory_percent DOUBLE PRECISION NULL,
    capacity_bytes BIGINT NULL,
    used_bytes BIGINT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, entity_id, object_kind, object_ref),
    CONSTRAINT fk_hyper_object_source
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.hypervisor_source (tenant_id, entity_id),
    CONSTRAINT chk_hyper_object_kind CHECK (object_kind IN ('HOST', 'VM', 'DATASTORE'))
);
