#!/usr/bin/env bash
# V005 — Canonical ClickHouse flow_record_raw store (daily partitioned) and FINAL view (Stage 1 flow lane).
# Forward-only & idempotent after V004; upgrades an existing unpartitioned flow_record_raw without row loss.
set -euo pipefail

CH_HOST="${CLICKHOUSE_HOST:-clickhouse}"
CH_PORT="${CLICKHOUSE_NATIVE_PORT:-9000}"
CH_USER="${CLICKHOUSE_USER:-platform_app}"
CH_PASSWORD="${CLICKHOUSE_PASSWORD:-platform_dev_ch_password_change_in_prod}"
CH_DB="${CLICKHOUSE_DB:-platform}"

RAW="flow_record_raw"
VIEW="flow_record"
STAGING="flow_record_raw_v005_new"
LEGACY="flow_record_v005_legacy"
EXPECTED_SORT="tenant_id, exporter_id, observation_domain, event_time, sequence_id, src_ip, dst_ip, src_port, dst_port, proto"
EXPECTED_PARTITION="toYYYYMMDD(event_time)"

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

table_attr() {
  ch "SELECT ${2} FROM system.tables WHERE database=currentDatabase() AND name='${1}' FORMAT TSV"
}

wait_for_clickhouse() {
  for _ in $(seq 1 90); do
    if ch_raw "SELECT 1" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  die "ClickHouse not reachable at ${CH_HOST}:${CH_PORT} as ${CH_USER}"
}

create_raw() {
  local name="$1"
  ch "CREATE TABLE IF NOT EXISTS ${CH_DB}.${name} (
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
PARTITION BY ${EXPECTED_PARTITION}
ORDER BY (${EXPECTED_SORT})
TTL toDateTime(event_time) + INTERVAL 7 DAY"
}

create_view() {
  ch "CREATE VIEW IF NOT EXISTS ${CH_DB}.${VIEW} AS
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
FROM ${CH_DB}.${RAW} FINAL"
}

validate_raw_shape() {
  local tbl="$1" require_partition="${2:-1}"
  exists "$tbl" || die "missing ${CH_DB}.${tbl}"
  [[ "$(table_attr "$tbl" engine)" == "ReplacingMergeTree" ]] || die "${tbl} is not ReplacingMergeTree"
  local sorting part
  sorting="$(table_attr "$tbl" sorting_key)"
  [[ "$sorting" == "$EXPECTED_SORT" ]] || die "unexpected ${tbl} sorting key: ${sorting}"
  if [[ "$require_partition" == "1" ]]; then
    part="$(table_attr "$tbl" partition_key)"
    [[ "$part" == "$EXPECTED_PARTITION" ]] || die "unexpected ${tbl} partition key: '${part}' (expected ${EXPECTED_PARTITION})"
  fi
}

validate_view() {
  exists "$VIEW" || die "missing ${CH_DB}.${VIEW} view"
  [[ "$(table_attr "$VIEW" engine)" == "View" ]] || die "${VIEW} is not a View"
  local ddl
  ddl="$(table_attr "$VIEW" create_table_query)"
  [[ "$ddl" == *"FROM ${CH_DB}.${RAW} FINAL"* || "$ddl" == *"FROM ${RAW} FINAL"* ]] \
    || die "${VIEW} does not enforce FINAL replay collapse"
}

recover_legacy_copy() {
  validate_raw_shape "$RAW" 1
  local legacy_count raw_count
  legacy_count="$(ch "SELECT count() FROM ${CH_DB}.${LEGACY} FINAL")"
  raw_count="$(ch "SELECT count() FROM ${CH_DB}.${RAW} FINAL")"
  if [[ "$legacy_count" != "$raw_count" ]]; then
    log "partial V005 migration detected (legacy=${legacy_count} raw=${raw_count}); rebuilding partitioned table"
    exists "$VIEW" && ch "DROP VIEW IF EXISTS ${CH_DB}.${VIEW}"
    ch "TRUNCATE TABLE ${CH_DB}.${RAW}"
    ch "INSERT INTO ${CH_DB}.${RAW} SELECT * FROM ${CH_DB}.${LEGACY}"
    raw_count="$(ch "SELECT count() FROM ${CH_DB}.${RAW} FINAL")"
    [[ "$legacy_count" == "$raw_count" ]] || die "legacy/raw rebuild count mismatch (${legacy_count} vs ${raw_count}); preserving ${LEGACY}"
  fi
  create_view
  validate_view
  ch "DROP TABLE ${CH_DB}.${LEGACY}"
}

migrate_unpartitioned_raw() {
  validate_raw_shape "$RAW" 0
  exists "$STAGING" && ch "DROP TABLE ${CH_DB}.${STAGING}"
  create_raw "$STAGING"
  validate_raw_shape "$STAGING" 1

  exists "$VIEW" && ch "DROP VIEW IF EXISTS ${CH_DB}.${VIEW}"
  ch "RENAME TABLE ${CH_DB}.${RAW} TO ${CH_DB}.${LEGACY}, ${CH_DB}.${STAGING} TO ${CH_DB}.${RAW}"

  local before after
  before="$(ch "SELECT count() FROM ${CH_DB}.${LEGACY} FINAL")"
  ch "INSERT INTO ${CH_DB}.${RAW} SELECT * FROM ${CH_DB}.${LEGACY}"
  after="$(ch "SELECT count() FROM ${CH_DB}.${RAW} FINAL")"
  [[ "$before" == "$after" ]] || die "unpartitioned->partitioned copy mismatch (${before} vs ${after}); preserving ${LEGACY}"

  create_view
  validate_raw_shape "$RAW" 1
  validate_view
  ch "DROP TABLE ${CH_DB}.${LEGACY}"
  log "migrated pre-existing unpartitioned ${CH_DB}.${RAW} to PARTITION BY ${EXPECTED_PARTITION} (rows=${after})"
}

main() {
  wait_for_clickhouse
  ch_raw "CREATE DATABASE IF NOT EXISTS ${CH_DB}"
  exists "metric_numeric_raw" || die "pre-V005 state missing ${CH_DB}.metric_numeric_raw"
  exists "metric_counter_raw" || die "pre-V005 state missing ${CH_DB}.metric_counter_raw"

  if exists "$LEGACY"; then
    exists "$RAW" || die "${LEGACY} exists without ${RAW}; refusing ambiguous V005 recovery state"
    recover_legacy_copy
  elif exists "$RAW"; then
    local current_part
    current_part="$(table_attr "$RAW" partition_key)"
    if [[ "$current_part" != "$EXPECTED_PARTITION" ]]; then
      migrate_unpartitioned_raw
    else
      validate_raw_shape "$RAW" 1
      create_view
      validate_view
    fi
  else
    create_raw "$RAW"
    create_view
    validate_raw_shape "$RAW" 1
    validate_view
  fi

  log "PASS: V005 flow_record_raw (${EXPECTED_PARTITION}) and flow_record FINAL view verified"
}

main "$@"