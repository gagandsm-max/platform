-- V023: current-alert read foundation. No alert rows are seeded.
-- Policy and incident foreign keys are omitted because those tables are not on this schema.
-- alerts.read grants use the existing TENANT resource type; this migration does not widen permission_grant.

CREATE TABLE platform.alert_current (
    alert_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    alert_key VARCHAR(256) NOT NULL,
    entity_id UUID NOT NULL,
    policy_id UUID NOT NULL,
    policy_version_no INT NOT NULL,
    semantic_state VARCHAR(24) NOT NULL,
    severity VARCHAR(12) NOT NULL,
    confidence VARCHAR(12) NOT NULL,
    lifecycle_state VARCHAR(20) NOT NULL,
    assignee_ref VARCHAR(256),
    acked_by VARCHAR(256),
    acked_at TIMESTAMPTZ,
    overlay_flags TEXT[] NOT NULL DEFAULT '{}',
    occurrence_count INT NOT NULL,
    first_fired_at TIMESTAMPTZ NOT NULL,
    last_evaluated_at TIMESTAMPTZ NOT NULL,
    evidence_ref VARCHAR(256) NOT NULL,
    incident_id UUID,
    CONSTRAINT fk_alert_current_tenant
        FOREIGN KEY (tenant_id) REFERENCES platform.tenant (tenant_id),
    CONSTRAINT fk_alert_current_entity_same_tenant
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT chk_alert_current_lifecycle
        CHECK (lifecycle_state IN (
            'NEW', 'ACKNOWLEDGED', 'ASSIGNED', 'INVESTIGATING',
            'MONITORING_RECOVERY', 'RESOLVED', 'CLOSED'
        )),
    CONSTRAINT chk_alert_current_semantic
        CHECK (semantic_state IN (
            'UP', 'DOWN', 'DEGRADED', 'UNKNOWN', 'NO_DATA', 'STALE',
            'MONITORING_DEGRADED', 'REDUNDANCY_LOST', 'SLA_DEGRADED', 'EXPECTED_STATE'
        )),
    CONSTRAINT chk_alert_current_occurrence
        CHECK (occurrence_count >= 1),
    CONSTRAINT chk_alert_current_policy_version
        CHECK (policy_version_no >= 1),
    CONSTRAINT chk_alert_current_key
        CHECK (char_length(alert_key) BETWEEN 1 AND 256),
    CONSTRAINT chk_alert_current_severity
        CHECK (char_length(severity) BETWEEN 1 AND 12),
    CONSTRAINT chk_alert_current_confidence
        CHECK (char_length(confidence) BETWEEN 1 AND 12)
);

CREATE UNIQUE INDEX uq_alert_current_open_key
    ON platform.alert_current (tenant_id, alert_key)
    WHERE lifecycle_state <> 'CLOSED';

CREATE INDEX idx_alert_current_tenant_state_severity
    ON platform.alert_current (tenant_id, lifecycle_state, severity);

CREATE INDEX idx_alert_current_tenant_entity
    ON platform.alert_current (tenant_id, entity_id);

CREATE INDEX idx_alert_current_tenant_evaluated
    ON platform.alert_current (tenant_id, last_evaluated_at DESC, alert_id DESC);

-- Stable page order. alert_id does not change when last_evaluated_at is updated.
CREATE INDEX idx_alert_current_tenant_alert
    ON platform.alert_current (tenant_id, alert_id DESC);

COMMENT ON TABLE platform.alert_current IS
    'Tenant-scoped current alert rows for authorized read. This migration seeds no alerts.';
