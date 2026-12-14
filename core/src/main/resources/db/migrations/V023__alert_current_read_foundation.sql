-- MIG-PLAN-004 bounded slice: alert_current persistence for OP-ALERT-LIST/GET reads.
-- Incident/RCA tables and alert_policy FK remain deferred (MIG-PLAN-003 / BUILD-084).
-- policy_id is stored without FK until alert_policy exists (same deferred-FK pattern as ncm cli_session).
-- incident_id is a nullable column only — no incident table FK in this slice.
-- No seed/alert fabrication.

CREATE TABLE IF NOT EXISTS platform.alert_current (
    alert_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    alert_key VARCHAR(256) NOT NULL,
    entity_id UUID NOT NULL,
    policy_id UUID NOT NULL,
    policy_version_no INT NOT NULL,
    semantic_state VARCHAR(24) NOT NULL,
    severity VARCHAR(12) NOT NULL,
    confidence VARCHAR(12) NOT NULL,
    lifecycle_state VARCHAR(20) NOT NULL,
    assignee_ref VARCHAR(256) NULL,
    acked_by VARCHAR(128) NULL,
    acked_at TIMESTAMPTZ NULL,
    overlay_flags VARCHAR[] NOT NULL DEFAULT '{}',
    occurrence_count INT NOT NULL,
    first_fired_at TIMESTAMPTZ NOT NULL,
    last_evaluated_at TIMESTAMPTZ NOT NULL,
    evidence_ref VARCHAR(256) NOT NULL,
    incident_id UUID NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    created_by VARCHAR(128) NULL,
    updated_by VARCHAR(128) NULL,
    correlation_id VARCHAR(128) NULL,
    PRIMARY KEY (alert_id),
    UNIQUE (tenant_id, alert_id),
    CONSTRAINT chk_alert_current_version CHECK (version >= 1),
    CONSTRAINT chk_alert_current_occurrence CHECK (occurrence_count >= 1),
    CONSTRAINT chk_alert_current_semantic CHECK (semantic_state IN (
        'UP', 'DOWN', 'DEGRADED', 'UNKNOWN', 'NO_DATA', 'STALE',
        'MONITORING_DEGRADED', 'REDUNDANCY_LOST', 'SLA_DEGRADED', 'EXPECTED_STATE'
    )),
    CONSTRAINT chk_alert_current_lifecycle CHECK (lifecycle_state IN (
        'NEW', 'ACKNOWLEDGED', 'ASSIGNED', 'INVESTIGATING',
        'MONITORING_RECOVERY', 'RESOLVED', 'CLOSED'
    )),
    CONSTRAINT chk_alert_current_confidence CHECK (confidence IN ('HIGH', 'MEDIUM', 'LOW', 'UNKNOWN')),
    CONSTRAINT fk_alert_current_entity_same_tenant
        FOREIGN KEY (tenant_id, entity_id)
        REFERENCES platform.entity (tenant_id, entity_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_alert_current_open_key
    ON platform.alert_current (tenant_id, alert_key)
    WHERE lifecycle_state <> 'CLOSED';

CREATE INDEX IF NOT EXISTS idx_alert_current_tenant_lifecycle_severity
    ON platform.alert_current (tenant_id, lifecycle_state, severity);

CREATE INDEX IF NOT EXISTS idx_alert_current_tenant_entity
    ON platform.alert_current (tenant_id, entity_id);

CREATE INDEX IF NOT EXISTS idx_alert_current_tenant_incident
    ON platform.alert_current (tenant_id, incident_id)
    WHERE incident_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_alert_current_tenant_evaluated
    ON platform.alert_current (tenant_id, last_evaluated_at DESC, alert_id DESC);
