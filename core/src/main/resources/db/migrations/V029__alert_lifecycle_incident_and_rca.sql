-- MIG-PLAN-004 (Antigravity Operational Intelligence reservation: V029 after Codex V024-V027)
-- Alert lifecycle audit ledger, deterministic incident grouping & lifecycle,
-- active alert->incident linking, and revisioned RCA investigations with counterfactual feedback.

CREATE TABLE IF NOT EXISTS platform.alert_lifecycle_event (
    event_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    alert_id UUID NOT NULL,
    seq BIGINT NOT NULL,
    from_state VARCHAR(20) NOT NULL,
    to_state VARCHAR(20) NOT NULL,
    actor_type VARCHAR(16) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    reason VARCHAR(2000) NULL,
    detail JSONB NOT NULL DEFAULT '{}'::jsonb,
    occurred_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (event_id),
    UNIQUE (alert_id, seq),
    CONSTRAINT fk_alert_lifecycle_event_alert_same_tenant
        FOREIGN KEY (tenant_id, alert_id)
        REFERENCES platform.alert_current (tenant_id, alert_id)
);

CREATE INDEX IF NOT EXISTS idx_alert_lifecycle_event_alert_seq
    ON platform.alert_lifecycle_event (tenant_id, alert_id, seq ASC);

CREATE TABLE IF NOT EXISTS platform.incident (
    incident_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    correlation_key VARCHAR(256) NOT NULL,
    title VARCHAR(240) NOT NULL,
    state VARCHAR(16) NOT NULL,
    priority VARCHAR(8) NOT NULL,
    owner_ref VARCHAR(256) NULL,
    root_scope JSONB NOT NULL DEFAULT '{}'::jsonb,
    rca_status VARCHAR(16) NOT NULL,
    itsm_sync_state VARCHAR(16) NOT NULL DEFAULT 'NONE',
    opened_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ NULL,
    closed_at TIMESTAMPTZ NULL,
    reopen_of UUID NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (incident_id),
    UNIQUE (tenant_id, incident_id),
    CONSTRAINT chk_incident_state CHECK (
        state IN ('OPEN', 'ACKNOWLEDGED', 'INVESTIGATING', 'RESOLVED', 'CLOSED')
    ),
    CONSTRAINT chk_incident_priority CHECK (priority IN ('P1', 'P2', 'P3', 'P4')),
    CONSTRAINT chk_incident_rca_status CHECK (rca_status IN ('PENDING', 'CONCLUDED', 'INCONCLUSIVE')),
    CONSTRAINT chk_incident_itsm_state CHECK (itsm_sync_state IN ('NONE', 'PENDING', 'SYNCED', 'CONFLICT', 'FAILED')),
    CONSTRAINT chk_incident_version CHECK (version >= 1),
    CONSTRAINT fk_incident_reopen_same_tenant
        FOREIGN KEY (tenant_id, reopen_of)
        REFERENCES platform.incident (tenant_id, incident_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_incident_open_correlation_key
    ON platform.incident (tenant_id, correlation_key)
    WHERE state IN ('OPEN', 'ACKNOWLEDGED', 'INVESTIGATING');

CREATE INDEX IF NOT EXISTS idx_incident_tenant_state_priority
    ON platform.incident (tenant_id, state, priority);

CREATE TABLE IF NOT EXISTS platform.incident_alert_link (
    incident_id UUID NOT NULL,
    alert_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    linked_at TIMESTAMPTZ NOT NULL,
    linked_by VARCHAR(128) NOT NULL,
    link_state VARCHAR(8) NOT NULL,
    PRIMARY KEY (incident_id, alert_id),
    CONSTRAINT chk_incident_alert_link_state CHECK (link_state IN ('ACTIVE', 'REMOVED')),
    CONSTRAINT fk_incident_alert_link_incident_same_tenant
        FOREIGN KEY (tenant_id, incident_id)
        REFERENCES platform.incident (tenant_id, incident_id),
    CONSTRAINT fk_incident_alert_link_alert_same_tenant
        FOREIGN KEY (tenant_id, alert_id)
        REFERENCES platform.alert_current (tenant_id, alert_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_incident_alert_active_link
    ON platform.incident_alert_link (tenant_id, alert_id)
    WHERE link_state = 'ACTIVE';

CREATE TABLE IF NOT EXISTS platform.incident_event (
    event_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    incident_id UUID NOT NULL,
    seq BIGINT NOT NULL,
    type VARCHAR(32) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    reason VARCHAR(2000) NULL,
    detail JSONB NOT NULL DEFAULT '{}'::jsonb,
    occurred_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (event_id),
    UNIQUE (incident_id, seq),
    CONSTRAINT fk_incident_event_incident_same_tenant
        FOREIGN KEY (tenant_id, incident_id)
        REFERENCES platform.incident (tenant_id, incident_id)
);

CREATE INDEX IF NOT EXISTS idx_incident_event_seq
    ON platform.incident_event (tenant_id, incident_id, seq ASC);

CREATE TABLE IF NOT EXISTS platform.rca_investigation (
    rca_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    incident_id UUID NOT NULL,
    state VARCHAR(16) NOT NULL,
    current_revision_no INT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (rca_id),
    UNIQUE (tenant_id, rca_id),
    UNIQUE (tenant_id, incident_id),
    CONSTRAINT chk_rca_investigation_state CHECK (
        state IN ('OPEN', 'CONCLUDED', 'INCONCLUSIVE', 'SUPERSEDED')
    ),
    CONSTRAINT fk_rca_investigation_incident_same_tenant
        FOREIGN KEY (tenant_id, incident_id)
        REFERENCES platform.incident (tenant_id, incident_id)
);

CREATE TABLE IF NOT EXISTS platform.rca_revision (
    rca_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    revision_no INT NOT NULL,
    outcome VARCHAR(20) NOT NULL,
    likely_cause JSONB NULL,
    confidence VARCHAR(12) NOT NULL,
    hypotheses JSONB NOT NULL,
    supporting_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    contradicting_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    missing_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    impacted_service_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    engine_version VARCHAR(64) NOT NULL,
    rule_set_version VARCHAR(64) NOT NULL,
    evidence_set_hash BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, rca_id, revision_no),
    CONSTRAINT chk_rca_revision_no CHECK (revision_no >= 1),
    CONSTRAINT chk_rca_revision_outcome CHECK (
        outcome IN ('CONCLUDED', 'INCONCLUSIVE', 'PARTIAL_EVIDENCE')
    ),
    CONSTRAINT chk_rca_revision_confidence CHECK (
        confidence IN ('HIGH', 'MEDIUM', 'LOW', 'UNKNOWN')
    ),
    CONSTRAINT fk_rca_revision_inv_same_tenant
        FOREIGN KEY (tenant_id, rca_id)
        REFERENCES platform.rca_investigation (tenant_id, rca_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_rca_revision_evidence_dedupe
    ON platform.rca_revision (tenant_id, rca_id, evidence_set_hash, rule_set_version);

CREATE TABLE IF NOT EXISTS platform.rca_feedback (
    feedback_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    rca_id UUID NOT NULL,
    revision_no INT NOT NULL,
    verdict VARCHAR(12) NOT NULL,
    reason_code VARCHAR(48) NOT NULL,
    note VARCHAR(1000) NULL,
    actor_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (feedback_id),
    UNIQUE (rca_id, revision_no, actor_id),
    CONSTRAINT chk_rca_feedback_verdict CHECK (verdict IN ('ACCEPT', 'REJECT', 'PARTIAL')),
    CONSTRAINT fk_rca_feedback_revision_same_tenant
        FOREIGN KEY (tenant_id, rca_id, revision_no)
        REFERENCES platform.rca_revision (tenant_id, rca_id, revision_no)
);
