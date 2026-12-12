-- Synthetic ClickHouse metric observations for VERT-023.
-- Metric ids must match AllowedMetricSelector exactly.
-- NUMERIC ordinary: system.cpu.utilization
-- COUNTER64 exact: IF-MIB ifHCInOctets instance 1

INSERT INTO platform.metric_numeric_raw
(
    tenant_id,
    entity_id,
    metric_id,
    sensor_id,
    ts,
    value,
    quality,
    flags,
    sequence_id,
    source_protocol
)
VALUES
(
    '018f0e11-0000-7000-8000-0000000000a1',
    '018f0e11-0000-7000-8000-0000000000e1',
    'system.cpu.utilization',
    'synthetic-sensor-01',
    now64(3),
    42.5,
    0,
    0,
    'synthetic-numeric-0001',
    'AGENT'
);

INSERT INTO platform.metric_counter_raw
(
    tenant_id,
    entity_id,
    metric_id,
    sensor_id,
    ts,
    value,
    quality,
    flags,
    sequence_id,
    source_protocol
)
VALUES
(
    '018f0e11-0000-7000-8000-0000000000a1',
    '018f0e11-0000-7000-8000-0000000000e1',
    '.1.3.6.1.2.1.31.1.1.1.6.1',
    'synthetic-sensor-01',
    now64(3),
    18446744073709551614,
    0,
    0,
    'synthetic-counter64-0001',
    'SNMP'
);
