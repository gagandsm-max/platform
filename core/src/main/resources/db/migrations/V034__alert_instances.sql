-- One device can have several disks or services. Each is evaluated and alerted on by itself.

ALTER TABLE platform.threshold_eval_state ADD COLUMN IF NOT EXISTS instance VARCHAR(256) NOT NULL DEFAULT '';
ALTER TABLE platform.threshold_eval_state DROP CONSTRAINT IF EXISTS threshold_eval_state_pkey;
ALTER TABLE platform.threshold_eval_state
    ADD CONSTRAINT threshold_eval_state_pkey PRIMARY KEY (tenant_id, entity_id, rule_id, instance);

INSERT INTO platform.threshold_rule (
    rule_id, title, metric_id, operator, limit_value, consecutive_samples, severity, unknown_behavior
) VALUES
    ('018f0e12-0000-7000-8000-000000000303', 'Disk almost full', 'system.filesystem.utilization',
     'GE', 90, 2, 'WARNING', 'SKIP'),
    ('018f0e12-0000-7000-8000-000000000304', 'Service not running', 'system.service.state',
     'LT', 1, 2, 'CRITICAL', 'SKIP')
ON CONFLICT (rule_id) DO NOTHING;
