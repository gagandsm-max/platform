-- A server watched over SSH that cannot be connected to raises an alert, ping or no ping.

INSERT INTO platform.threshold_rule (
    rule_id, title, metric_id, operator, limit_value, consecutive_samples, severity, unknown_behavior
) VALUES
    ('018f0e12-0000-7000-8000-000000000305', 'Server not reachable over SSH', 'system.ssh.reachable',
     'LT', 1, 2, 'CRITICAL', 'SKIP')
ON CONFLICT (rule_id) DO NOTHING;
