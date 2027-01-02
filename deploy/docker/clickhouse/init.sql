-- Platform Database Bootstrap - ClickHouse
-- High-Volume Analytical / Telemetry Store
-- Matches Platform_05_LLD.md and Platform_17_API_Event_and_Data_Model_Contracts.md

CREATE DATABASE IF NOT EXISTS platform;

-- Health verification table
CREATE TABLE IF NOT EXISTS platform.health_verification (
    check_id UUID DEFAULT generateUUIDv4(),
    node_id LowCardinality(String),
    checked_at DateTime64(3, 'UTC') DEFAULT now64(3),
    status LowCardinality(String)
) ENGINE = MergeTree()
ORDER BY (status, checked_at);

-- Physical telemetry storage. Replays may create duplicate physical rows after
-- Kafka/Core crash windows, so durable logical identity (sequence_id) is part of the
-- replacement key. Readers use the canonical FINAL view below, never the raw table.
CREATE TABLE IF NOT EXISTS platform.metric_numeric_raw (
    tenant_id String,
    entity_id String,
    metric_id String,
    sensor_id String,
    ts DateTime64(3, 'UTC'),
    value Float64,
    quality UInt8,
    flags UInt32,
    sequence_id String,
    source_protocol LowCardinality(String),
    labels Map(String, String) DEFAULT map()
) ENGINE = ReplacingMergeTree()
ORDER BY (tenant_id, entity_id, metric_id, ts, sensor_id, sequence_id);

-- Canonical read surface: duplicate replays are collapsed immediately at query time,
-- independent of merge timing or finite insert-deduplication windows.
CREATE VIEW IF NOT EXISTS platform.metric_numeric AS
SELECT
    tenant_id,
    entity_id,
    metric_id,
    sensor_id,
    ts,
    value,
    quality,
    flags,
    sequence_id,
    source_protocol,
    labels
FROM platform.metric_numeric_raw FINAL;

-- Exact raw Counter64 storage. Replays may create duplicate physical rows; readers use
-- the canonical FINAL view below. value is UInt64 — never Float64.
CREATE TABLE IF NOT EXISTS platform.metric_counter_raw (
    tenant_id String,
    entity_id String,
    metric_id String,
    sensor_id String,
    ts DateTime64(3, 'UTC'),
    value UInt64,
    quality UInt8,
    flags UInt32,
    sequence_id String,
    source_protocol LowCardinality(String),
    labels Map(String, String) DEFAULT map()
) ENGINE = ReplacingMergeTree()
ORDER BY (tenant_id, entity_id, metric_id, ts, sensor_id, sequence_id);

CREATE VIEW IF NOT EXISTS platform.metric_counter AS
SELECT
    tenant_id,
    entity_id,
    metric_id,
    sensor_id,
    ts,
    value,
    quality,
    flags,
    sequence_id,
    source_protocol,
    labels
FROM platform.metric_counter_raw FINAL;

-- Initial health verification record
INSERT INTO platform.health_verification (node_id, status) 
VALUES ('bootstrap-node', 'HEALTHY');

-- Canonical Stage 1 Flow Storage (Platform_17 §13.9 / MIG-PLAN-013)
-- Observed metrics and estimated (sampling-scaled) metrics are stored in separate columns;
-- quarantined/unbound records MUST NEVER be inserted here.
CREATE TABLE IF NOT EXISTS platform.flow_record_raw (
    tenant_id String,
    exporter_id String,
    observation_domain UInt32,
    ingress_context_id String,
    sensor_id String,
    sequence_id String,
    protocol LowCardinality(String),
    event_time DateTime64(3, 'UTC'),
    ingest_time DateTime64(3, 'UTC'),
    src_ip String,
    dst_ip String,
    src_port UInt16,
    dst_port UInt16,
    proto UInt8,
    in_if UInt32,
    out_if UInt32,
    observed_bytes UInt64,
    observed_packets UInt64,
    flow_count UInt32,
    tcp_flags UInt16,
    sampling_state LowCardinality(String),
    sampling_rate UInt32,
    sampling_cohort_id String,
    direction LowCardinality(String),
    estimated_bytes Nullable(UInt64),
    estimated_packets Nullable(UInt64),
    template_id UInt16,
    quality UInt8
) ENGINE = ReplacingMergeTree()
PARTITION BY toYYYYMMDD(event_time)
ORDER BY (tenant_id, exporter_id, observation_domain, event_time, sequence_id, src_ip, dst_ip, src_port, dst_port, proto)
TTL toDateTime(event_time) + INTERVAL 7 DAY;

CREATE VIEW IF NOT EXISTS platform.flow_record AS
SELECT
    tenant_id,
    exporter_id,
    observation_domain,
    ingress_context_id,
    sensor_id,
    sequence_id,
    protocol,
    event_time,
    ingest_time,
    src_ip,
    dst_ip,
    src_port,
    dst_port,
    proto,
    in_if,
    out_if,
    observed_bytes,
    observed_packets,
    flow_count,
    tcp_flags,
    sampling_state,
    sampling_rate,
    sampling_cohort_id,
    direction,
    estimated_bytes,
    estimated_packets,
    template_id,
    quality
FROM platform.flow_record_raw FINAL;
