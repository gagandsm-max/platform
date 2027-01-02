-- Incidents: open reachability alerts grouped under the upstream device that explains them (corr-v1).
-- Correlation never edits or closes an alert; it only links it and may hold back its notification.

CREATE TABLE IF NOT EXISTS platform.incident (
    incident_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    root_entity_id UUID NOT NULL,
    state VARCHAR(12) NOT NULL,
    cause VARCHAR(12) NOT NULL,
    rule_version VARCHAR(16) NOT NULL,
    opened_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ NULL,
    CONSTRAINT fk_incident_root
        FOREIGN KEY (tenant_id, root_entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT chk_incident_state CHECK (state IN ('OPEN', 'RECOVERING', 'RESOLVED')),
    CONSTRAINT chk_incident_cause CHECK (cause IN ('PROBABLE', 'INCONCLUSIVE'))
);

CREATE INDEX IF NOT EXISTS idx_incident_tenant_state ON platform.incident (tenant_id, state, opened_at DESC);

CREATE TABLE IF NOT EXISTS platform.incident_member (
    member_id UUID PRIMARY KEY,
    incident_id UUID NOT NULL REFERENCES platform.incident (incident_id),
    alert_id UUID NOT NULL REFERENCES platform.alert_current (alert_id),
    entity_id UUID NOT NULL,
    causal_role VARCHAR(8) NOT NULL,
    suppressed BOOLEAN NOT NULL,
    reason VARCHAR(64) NOT NULL,
    joined_at TIMESTAMPTZ NOT NULL,
    left_at TIMESTAMPTZ NULL,
    CONSTRAINT chk_incident_member_role CHECK (causal_role IN ('ROOT', 'SYMPTOM'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_incident_member_current
    ON platform.incident_member (incident_id, alert_id) WHERE left_at IS NULL;

ALTER TABLE platform.alert_notify_delivery DROP CONSTRAINT IF EXISTS chk_alert_notify_status;
ALTER TABLE platform.alert_notify_delivery ADD CONSTRAINT chk_alert_notify_status
    CHECK (status IN ('PENDING', 'SENDING', 'DELIVERED', 'FAILED', 'SUPPRESSED'));
