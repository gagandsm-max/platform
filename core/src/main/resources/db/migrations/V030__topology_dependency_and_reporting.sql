-- MIG-PLAN-007 + Operational Topology/Service Impact (Antigravity reservation: V030 after Codex V024-V027)
-- Evidence-qualified topology dependency edges, service definitions/redundancy groups,
-- and PDF/CSV operational reporting definitions, runs, and immutable artifacts.

CREATE TABLE IF NOT EXISTS platform.entity_dependency_edge (
    edge_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    src_entity_id UUID NOT NULL,
    dst_entity_id UUID NOT NULL,
    relationship VARCHAR(24) NOT NULL,
    provenance VARCHAR(16) NOT NULL,
    confidence VARCHAR(12) NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    freshness_ttl_seconds INT NOT NULL DEFAULT 3600,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (edge_id),
    UNIQUE (tenant_id, src_entity_id, dst_entity_id, relationship),
    CONSTRAINT chk_dep_edge_not_self CHECK (src_entity_id <> dst_entity_id),
    CONSTRAINT chk_dep_edge_rel CHECK (
        relationship IN ('DEPENDS_ON', 'UPSTREAM_OF', 'HOSTED_ON', 'MEMBER_OF', 'SERVES')
    ),
    CONSTRAINT chk_dep_edge_prov CHECK (
        provenance IN ('DECLARED', 'LLDP', 'CDP', 'ROUTING', 'PATH', 'FLOW')
    ),
    CONSTRAINT chk_dep_edge_conf CHECK (confidence IN ('HIGH', 'MEDIUM', 'LOW')),
    CONSTRAINT chk_dep_edge_ttl CHECK (freshness_ttl_seconds > 0),
    CONSTRAINT fk_dep_edge_src_same_tenant
        FOREIGN KEY (tenant_id, src_entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_dep_edge_dst_same_tenant
        FOREIGN KEY (tenant_id, dst_entity_id) REFERENCES platform.entity (tenant_id, entity_id)
);

CREATE INDEX IF NOT EXISTS idx_dep_edge_tenant_src
    ON platform.entity_dependency_edge (tenant_id, src_entity_id)
    WHERE active = TRUE;

CREATE INDEX IF NOT EXISTS idx_dep_edge_tenant_dst
    ON platform.entity_dependency_edge (tenant_id, dst_entity_id)
    WHERE active = TRUE;

CREATE TABLE IF NOT EXISTS platform.service_definition (
    service_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    name VARCHAR(160) NOT NULL,
    criticality VARCHAR(24) NOT NULL DEFAULT 'HIGH',
    min_healthy_members INT NOT NULL DEFAULT 1,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (service_id),
    UNIQUE (tenant_id, service_id),
    UNIQUE (tenant_id, name),
    CONSTRAINT chk_service_min_healthy CHECK (min_healthy_members >= 1)
);

CREATE TABLE IF NOT EXISTS platform.service_member (
    service_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    role VARCHAR(24) NOT NULL,
    weight INT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (service_id, entity_id),
    CONSTRAINT chk_service_member_role CHECK (role IN ('PRIMARY', 'REDUNDANT', 'DEPENDENCY')),
    CONSTRAINT fk_service_member_service_same_tenant
        FOREIGN KEY (tenant_id, service_id) REFERENCES platform.service_definition (tenant_id, service_id),
    CONSTRAINT fk_service_member_entity_same_tenant
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id)
);

CREATE TABLE IF NOT EXISTS platform.report_definition (
    report_def_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    name VARCHAR(160) NOT NULL,
    type VARCHAR(48) NOT NULL,
    scope JSONB NOT NULL DEFAULT '{}'::jsonb,
    period_spec JSONB NOT NULL DEFAULT '{}'::jsonb,
    format VARCHAR(3) NOT NULL,
    branding_ref VARCHAR(128) NULL,
    current_version_no INT NOT NULL DEFAULT 1,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (report_def_id),
    UNIQUE (tenant_id, report_def_id),
    UNIQUE (tenant_id, name),
    CONSTRAINT chk_report_def_format CHECK (format IN ('PDF', 'CSV')),
    CONSTRAINT chk_report_def_version CHECK (version >= 1)
);

CREATE TABLE IF NOT EXISTS platform.report_definition_version (
    report_def_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    version_no INT NOT NULL,
    definition JSONB NOT NULL,
    content_hash BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, report_def_id, version_no),
    CONSTRAINT fk_report_def_version_same_tenant
        FOREIGN KEY (tenant_id, report_def_id)
        REFERENCES platform.report_definition (tenant_id, report_def_id)
);

CREATE TABLE IF NOT EXISTS platform.report_obligation (
    obligation_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    report_def_id UUID NOT NULL,
    rrule VARCHAR(256) NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    recipients JSONB NOT NULL DEFAULT '[]'::jsonb,
    delivery VARCHAR(16) NOT NULL,
    state VARCHAR(12) NOT NULL,
    owner_principal VARCHAR(128) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (obligation_id),
    UNIQUE (tenant_id, obligation_id),
    CONSTRAINT chk_report_obligation_state CHECK (state IN ('ACTIVE', 'PAUSED', 'CANCELLED')),
    CONSTRAINT fk_report_obligation_def_same_tenant
        FOREIGN KEY (tenant_id, report_def_id)
        REFERENCES platform.report_definition (tenant_id, report_def_id)
);

CREATE INDEX IF NOT EXISTS idx_report_obligation_tenant_state
    ON platform.report_obligation (tenant_id, state);

CREATE TABLE IF NOT EXISTS platform.report_run (
    run_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    report_def_id UUID NOT NULL,
    definition_version_no INT NOT NULL,
    obligation_id UUID NULL,
    planned_at TIMESTAMPTZ NULL,
    requested_by VARCHAR(128) NOT NULL,
    state VARCHAR(12) NOT NULL,
    quality JSONB NOT NULL DEFAULT '{}'::jsonb,
    failure_code VARCHAR(48) NULL,
    lease_expires_at TIMESTAMPTZ NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (run_id),
    UNIQUE (tenant_id, run_id),
    UNIQUE (tenant_id, obligation_id, planned_at),
    CONSTRAINT chk_report_run_state CHECK (
        state IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED', 'EXPIRED')
    ),
    CONSTRAINT fk_report_run_def_same_tenant
        FOREIGN KEY (tenant_id, report_def_id)
        REFERENCES platform.report_definition (tenant_id, report_def_id)
);

CREATE INDEX IF NOT EXISTS idx_report_run_tenant_state
    ON platform.report_run (tenant_id, state, created_at DESC);

CREATE TABLE IF NOT EXISTS platform.report_artifact (
    artifact_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    run_id UUID NOT NULL,
    format VARCHAR(3) NOT NULL,
    checksum BYTEA NOT NULL,
    size_bytes BIGINT NOT NULL,
    storage_ref VARCHAR(512) NOT NULL,
    payload_bytes BYTEA NOT NULL,
    branding_ref VARCHAR(128) NULL,
    state VARCHAR(12) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (artifact_id),
    UNIQUE (tenant_id, run_id),
    CONSTRAINT chk_report_artifact_format CHECK (format IN ('PDF', 'CSV')),
    CONSTRAINT chk_report_artifact_state CHECK (
        state IN ('GENERATING', 'AVAILABLE', 'EXPIRED', 'REVOKED')
    ),
    CONSTRAINT fk_report_artifact_run_same_tenant
        FOREIGN KEY (tenant_id, run_id) REFERENCES platform.report_run (tenant_id, run_id)
);

CREATE TABLE IF NOT EXISTS platform.op_intel_schedule_state (
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    last_run_at TIMESTAMPTZ NULL,
    last_telemetry_at TIMESTAMPTZ NULL,
    last_status VARCHAR(24) NOT NULL DEFAULT 'IDLE',
    last_error_code VARCHAR(64) NULL,
    policies_evaluated INT NOT NULL DEFAULT 0,
    alerts_touched INT NOT NULL DEFAULT 0,
    incidents_touched INT NOT NULL DEFAULT 0,
    rca_evaluated INT NOT NULL DEFAULT 0,
    reports_executed INT NOT NULL DEFAULT 0,
    lease_owner VARCHAR(128) NULL,
    lease_expires_at TIMESTAMPTZ NULL,
    version BIGINT NOT NULL DEFAULT 1,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id),
    CONSTRAINT chk_op_intel_schedule_status CHECK (
        last_status IN ('IDLE', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED')
    )
);
