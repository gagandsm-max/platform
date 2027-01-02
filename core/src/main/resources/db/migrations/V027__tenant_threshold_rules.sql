-- V027: tenant-scoped threshold rules alongside immutable shared defaults (V025).
-- tenant_id IS NULL identifies built-in shared defaults; non-null tenant_id identifies tenant-owned rules.

ALTER TABLE platform.threshold_rule
    ADD COLUMN IF NOT EXISTS tenant_id UUID NULL REFERENCES platform.tenant (tenant_id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS enabled BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_threshold_rule_tenant_metric
    ON platform.threshold_rule (tenant_id, metric_id)
    WHERE enabled = TRUE;

COMMENT ON TABLE platform.threshold_rule IS
    'Threshold rules: tenant_id IS NULL rows are immutable shared defaults; tenant-owned rows are editable per tenant.';
