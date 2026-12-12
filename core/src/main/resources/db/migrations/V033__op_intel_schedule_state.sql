-- V033: Forward operational intelligence evaluation scheduler durable lease and status state
-- Reserved V031-V032 remain owned by Codex backend lane (sensor poll leases & discovery/provisioning).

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
