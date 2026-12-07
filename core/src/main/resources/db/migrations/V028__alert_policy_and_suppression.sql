-- MIG-PLAN-003 (Antigravity Operational Intelligence reservation: V028 after Codex V024-V027)
-- Alert policy, immutable version definitions, stateful temporal evaluation state,
-- maintenance windows, suppression rules, alert mutes, and immutable evidence references.

CREATE TABLE IF NOT EXISTS platform.alert_policy (
    policy_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    name VARCHAR(160) NOT NULL,
    evidence_class VARCHAR(48) NOT NULL,
    scope JSONB NOT NULL,
    lifecycle_state VARCHAR(12) NOT NULL,
    current_version_no INT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    created_by VARCHAR(128) NULL,
    PRIMARY KEY (policy_id),
    UNIQUE (tenant_id, policy_id),
    UNIQUE (tenant_id, name),
    CONSTRAINT chk_alert_policy_lifecycle CHECK (
        lifecycle_state IN ('DRAFT', 'BACKTEST', 'SHADOW', 'ACTIVE', 'RETIRED')
    ),
    CONSTRAINT chk_alert_policy_version CHECK (version >= 1)
);

CREATE INDEX IF NOT EXISTS idx_alert_policy_tenant_lifecycle
    ON platform.alert_policy (tenant_id, lifecycle_state);

CREATE TABLE IF NOT EXISTS platform.alert_policy_version (
    policy_id UUID NOT NULL,
    tenant_id UUID NOT NULL,
    version_no INT NOT NULL,
    definition JSONB NOT NULL,
    evidence_contract_ref VARCHAR(128) NOT NULL,
    content_hash BYTEA NOT NULL,
    state_at_creation VARCHAR(12) NOT NULL,
    backtest_ref VARCHAR(256) NULL,
    shadow_ref VARCHAR(256) NULL,
    activated_at TIMESTAMPTZ NULL,
    activated_by VARCHAR(128) NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, policy_id, version_no),
    CONSTRAINT fk_alert_policy_version_policy_same_tenant
        FOREIGN KEY (tenant_id, policy_id)
        REFERENCES platform.alert_policy (tenant_id, policy_id),
    CONSTRAINT chk_alert_policy_version_no CHECK (version_no >= 1),
    CONSTRAINT chk_alert_policy_version_state CHECK (
        state_at_creation IN ('DRAFT', 'BACKTEST', 'SHADOW', 'ACTIVE', 'RETIRED')
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_alert_policy_version_content_hash
    ON platform.alert_policy_version (tenant_id, policy_id, content_hash);

CREATE TABLE IF NOT EXISTS platform.alert_policy_eval_state (
    tenant_id UUID NOT NULL,
    policy_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    consecutive_true_count INT NOT NULL DEFAULT 0,
    consecutive_clear_count INT NOT NULL DEFAULT 0,
    condition_started_at TIMESTAMPTZ NULL,
    last_unknown_at TIMESTAMPTZ NULL,
    last_eval_result VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
    last_observed_at TIMESTAMPTZ NULL,
    last_counter_value VARCHAR(32) NULL,
    last_numeric_value DOUBLE PRECISION NULL,
    flap_transitions INT NOT NULL DEFAULT 0,
    flap_window_started_at TIMESTAMPTZ NULL,
    flapping BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, policy_id, entity_id),
    CONSTRAINT fk_eval_state_policy_same_tenant
        FOREIGN KEY (tenant_id, policy_id)
        REFERENCES platform.alert_policy (tenant_id, policy_id),
    CONSTRAINT fk_eval_state_entity_same_tenant
        FOREIGN KEY (tenant_id, entity_id)
        REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT chk_eval_state_result CHECK (last_eval_result IN ('TRUE', 'FALSE', 'UNKNOWN'))
);

CREATE TABLE IF NOT EXISTS platform.maintenance_window (
    window_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    scope JSONB NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    recurrence VARCHAR(256) NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    effect VARCHAR(28) NOT NULL,
    state VARCHAR(12) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    ticket_ref VARCHAR(128) NULL,
    ended_early_at TIMESTAMPTZ NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    created_by VARCHAR(128) NULL,
    PRIMARY KEY (window_id),
    UNIQUE (tenant_id, window_id),
    CONSTRAINT chk_maintenance_window_bounds CHECK (ends_at > starts_at),
    CONSTRAINT chk_maintenance_window_effect CHECK (
        effect IN ('SUPPRESS_NOTIFICATIONS', 'SUPPRESS_ALERTING', 'EXPECTED_STATE')
    ),
    CONSTRAINT chk_maintenance_window_state CHECK (
        state IN ('SCHEDULED', 'ACTIVE', 'ENDED', 'CANCELLED', 'EXPIRED')
    )
);

CREATE INDEX IF NOT EXISTS idx_maintenance_window_tenant_state
    ON platform.maintenance_window (tenant_id, state, starts_at);

CREATE TABLE IF NOT EXISTS platform.suppression_rule (
    rule_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    name VARCHAR(160) NOT NULL,
    type VARCHAR(16) NOT NULL,
    scope JSONB NOT NULL,
    definition JSONB NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (rule_id),
    UNIQUE (tenant_id, rule_id),
    UNIQUE (tenant_id, name),
    CONSTRAINT chk_suppression_rule_type CHECK (type IN ('DEPENDENCY', 'DEDUP', 'FLAP'))
);

CREATE TABLE IF NOT EXISTS platform.alert_mute (
    mute_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    principal_id VARCHAR(128) NULL,
    team_ref VARCHAR(128) NULL,
    target_type VARCHAR(16) NOT NULL,
    target_ref VARCHAR(256) NOT NULL,
    muted_until TIMESTAMPTZ NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (mute_id),
    UNIQUE (tenant_id, mute_id),
    CONSTRAINT chk_alert_mute_target_type CHECK (target_type IN ('ALERT', 'SCOPE')),
    CONSTRAINT chk_alert_mute_until CHECK (muted_until > created_at)
);

CREATE INDEX IF NOT EXISTS idx_alert_mute_tenant_until
    ON platform.alert_mute (tenant_id, muted_until)
    WHERE active = TRUE;

CREATE TABLE IF NOT EXISTS platform.evidence_ref (
    evidence_id UUID NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    kind VARCHAR(32) NOT NULL,
    source_system VARCHAR(48) NOT NULL,
    source_ref VARCHAR(512) NOT NULL,
    entity_id UUID NULL,
    observed_from TIMESTAMPTZ NULL,
    observed_to TIMESTAMPTZ NULL,
    quality VARCHAR(12) NOT NULL,
    content_hash BYTEA NULL,
    retention_class VARCHAR(16) NOT NULL,
    summary JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (evidence_id),
    UNIQUE (tenant_id, evidence_id),
    CONSTRAINT chk_evidence_ref_quality CHECK (quality IN ('HIGH', 'MEDIUM', 'LOW', 'UNKNOWN', 'DEGRADED'))
);

CREATE INDEX IF NOT EXISTS idx_evidence_ref_tenant_entity
    ON platform.evidence_ref (tenant_id, entity_id, observed_from);
