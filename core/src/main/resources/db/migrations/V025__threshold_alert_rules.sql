-- V025: smallest threshold-alert rules and per-tenant evaluation state.
-- Default rules are platform defaults. Evaluation state and alerts stay tenant-scoped.
-- This migration does not edit earlier migrations.

CREATE TABLE platform.threshold_rule (
    rule_id UUID PRIMARY KEY,
    title VARCHAR(128) NOT NULL,
    metric_id VARCHAR(128) NOT NULL,
    operator VARCHAR(8) NOT NULL,
    limit_value DOUBLE PRECISION NOT NULL,
    consecutive_samples INT NOT NULL,
    severity VARCHAR(12) NOT NULL,
    unknown_behavior VARCHAR(8) NOT NULL,
    CONSTRAINT chk_threshold_rule_operator
        CHECK (operator IN ('GT', 'GE', 'LT', 'LE', 'EQ', 'NE')),
    CONSTRAINT chk_threshold_rule_samples
        CHECK (consecutive_samples >= 1),
    CONSTRAINT chk_threshold_rule_severity
        CHECK (char_length(severity) BETWEEN 1 AND 12),
    CONSTRAINT chk_threshold_rule_unknown
        CHECK (unknown_behavior IN ('SKIP', 'RESET')),
    CONSTRAINT chk_threshold_rule_title
        CHECK (char_length(title) BETWEEN 1 AND 128),
    CONSTRAINT chk_threshold_rule_metric
        CHECK (char_length(metric_id) BETWEEN 1 AND 128)
);

CREATE TABLE platform.threshold_eval_state (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    rule_id UUID NOT NULL,
    consecutive_count INT NOT NULL,
    last_sample_at TIMESTAMPTZ,
    last_sequence_id VARCHAR(256),
    open_alert_id UUID,
    PRIMARY KEY (tenant_id, entity_id, rule_id),
    CONSTRAINT fk_threshold_eval_entity_same_tenant
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_threshold_eval_rule
        FOREIGN KEY (rule_id) REFERENCES platform.threshold_rule (rule_id),
    CONSTRAINT chk_threshold_eval_count
        CHECK (consecutive_count >= 0)
);

CREATE INDEX idx_threshold_rule_metric
    ON platform.threshold_rule (metric_id);

INSERT INTO platform.threshold_rule (
    rule_id, title, metric_id, operator, limit_value, consecutive_samples, severity, unknown_behavior
) VALUES
    (
        '018f0e12-0000-7000-8000-000000000301',
        'Not responding to ping',
        'icmp.packet_loss_pct',
        'GE',
        100,
        1,
        'CRITICAL',
        'SKIP'
    ),
    (
        '018f0e12-0000-7000-8000-000000000302',
        'CPU utilization high',
        'system.cpu.utilization',
        'GE',
        90,
        2,
        'WARNING',
        'SKIP'
    );

COMMENT ON TABLE platform.threshold_rule IS
    'POC default threshold rules. Not a rule-editing surface.';
COMMENT ON TABLE platform.threshold_eval_state IS
    'Tenant-scoped consecutive threshold state. Missing or old samples do not advance or clear it.';
