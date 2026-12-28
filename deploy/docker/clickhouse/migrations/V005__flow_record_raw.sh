#!/usr/bin/env bash
# V005 — Canonical ClickHouse flow_record_raw store and FINAL view (Stage 1 flow lane).
# Forward-only & idempotent after V004; never alters existing metric_* tables.
set -euo pipefail

CH_HOST="${CLICKHOUSE_HOST:-clickhouse}"
CH_PORT="${CLICKHOUSE_NATIVE_PORT:-9000}"
CH_USER="${CLICKHOUSE_USER:-platform_app}"
CH_PASSWORD="${CLICKHOUSE_PASSWORD:-platform_dev_ch_password_change_in_prod}"
CH_DB="${CLICKHOUSE_DB:-platform}"

log() { printf '[ch-migrate-v005] %s\n' "$*"; }
die() { log "ERROR: $*"; exit 1; }

ch_raw() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --query "$1"
}

ch() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --database "$CH_DB" --query "$1"
}

exists() {
  [[ "$(ch "SELECT count() FROM system.tables WHERE database=currentDatabase() AND name='$1'")" == "1" ]]
}

wait_for_clickhouse() {
  for _ in $(seq 1 90); do
    if ch_raw "SELECT 1" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  die "ClickHouse not reachable at ${CH_HOST}:${CH_PORT} as ${CH_USER}"
}

wait_for_clickhouse
ch_raw "CREATE DATABASE IF NOT EXISTS ${CH_DB}"
exists "metric_numeric_raw" || die "pre-V005 state missing ${CH_DB}.metric_numeric_raw"
exists "metric_counter_raw" || die "pre-V005 state missing ${CH_DB}.metric_counter_raw"

ch "CREATE TABLE IF NOT EXISTS ${CH_DB}.flow_record_raw (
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
ORDER BY (tenant_id, exporter_id, observation_domain, event_time, sequence_id, src_ip, dst_ip, src_port, dst_port, proto)"

ch "CREATE VIEW IF NOT EXISTS ${CH_DB}.flow_record AS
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
FROM ${CH_DB}.flow_record_raw FINAL"

exists "flow_record_raw" || die "${CH_DB}.flow_record_raw not created"
exists "flow_record" || die "${CH_DB}.flow_record view not created"
log "PASS: V005 flow_record_raw and flow_record FINAL view verified"
