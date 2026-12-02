#!/usr/bin/env bash
# V004 — DEF-LNX-016 approved dimension labels on metric raw tables + views.
# Additive / idempotent. Does not rewrite historical ORDER BY identity keys
# (sequence_id remains unique per observation). Label-scoped query selectors
# remain CORE-X-024 HOLD.
# Connection configuration matches V002/V003 (authorized host/user/db).
set -euo pipefail

CH_HOST="${CLICKHOUSE_HOST:-clickhouse}"
CH_PORT="${CLICKHOUSE_NATIVE_PORT:-9000}"
CH_USER="${CLICKHOUSE_USER:-platform_app}"
CH_PASSWORD="${CLICKHOUSE_PASSWORD:-platform_dev_ch_password_change_in_prod}"
CH_DB="${CLICKHOUSE_DB:-platform}"

RAW_NUMERIC="metric_numeric_raw"
VIEW_NUMERIC="metric_numeric"
RAW_COUNTER="metric_counter_raw"
VIEW_COUNTER="metric_counter"

log() { printf '[ch-migrate-v004] %s\n' "$*"; }
die() { log "ERROR: $*"; exit 1; }

# Never echo password. Status logs use host/port/user/db only.
ch_raw() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --query "$1"
}

ch() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --database "$CH_DB" --query "$1"
}

wait_for_clickhouse() {
  for _ in $(seq 1 90); do
    if ch_raw "SELECT 1" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  die "ClickHouse not reachable at ${CH_HOST}:${CH_PORT} as ${CH_USER}"
}

exists() {
  [[ "$(ch "SELECT count() FROM system.tables WHERE database=currentDatabase() AND name='$1'")" == "1" ]]
}

engine() {
  ch "SELECT engine FROM system.tables WHERE database=currentDatabase() AND name='$1' FORMAT TSV"
}

ensure_labels_column() {
  local table="$1"
  exists "$table" || die "missing ${CH_DB}.${table} (V004 upgrades existing pre-V004 tables; refuse clean-init as migration success)"
  local ddl
  ddl="$(ch "SHOW CREATE TABLE ${CH_DB}.${table}")"
  if [[ "$ddl" == *"labels Map(String, String)"* ]] || [[ "$ddl" == *"\`labels\` Map(String, String)"* ]]; then
    log "PASS: ${CH_DB}.${table} already has labels Map"
    return 0
  fi
  ch "ALTER TABLE ${CH_DB}.${table} ADD COLUMN IF NOT EXISTS labels Map(String, String) DEFAULT map()"
  ddl="$(ch "SHOW CREATE TABLE ${CH_DB}.${table}")"
  [[ "$ddl" == *"labels Map(String, String)"* ]] || [[ "$ddl" == *"\`labels\` Map(String, String)"* ]] \
    || die "${CH_DB}.${table} labels Map not present after ALTER"
  log "PASS: added labels Map to ${CH_DB}.${table}"
}

recreate_view() {
  local view="$1"
  local raw="$2"
  exists "$raw" || die "missing ${CH_DB}.${raw} before view recreate"
  ch "DROP VIEW IF EXISTS ${CH_DB}.${view}"
  ch "CREATE VIEW ${CH_DB}.${view} AS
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
FROM ${CH_DB}.${raw} FINAL"
  [[ "$(engine "$view")" == "View" ]] || die "${view} is not a View after recreate"
  local ddl
  ddl="$(ch "SELECT create_table_query FROM system.tables WHERE database=currentDatabase() AND name='${view}' FORMAT TSV")"
  [[ "$ddl" == *"labels"* ]] || die "${view} does not project labels"
  [[ "$ddl" == *"FINAL"* ]] || die "${view} does not enforce FINAL replay collapse"
  log "PASS: recreated ${CH_DB}.${view} with labels"
}

wait_for_clickhouse
ch_raw "CREATE DATABASE IF NOT EXISTS ${CH_DB}"

# Pre-V004 contract: numeric + counter raw tables must already exist (V002/V003).
exists "$RAW_NUMERIC" || die "pre-V004 state missing ${CH_DB}.${RAW_NUMERIC}"
exists "$RAW_COUNTER" || die "pre-V004 state missing ${CH_DB}.${RAW_COUNTER}"

PRE_NUMERIC_COUNT="$(ch "SELECT count() FROM ${CH_DB}.${RAW_NUMERIC}")"
PRE_COUNTER_COUNT="$(ch "SELECT count() FROM ${CH_DB}.${RAW_COUNTER}")"
log "pre-upgrade row counts numeric=${PRE_NUMERIC_COUNT} counter=${PRE_COUNTER_COUNT}"

ensure_labels_column "${RAW_NUMERIC}"
ensure_labels_column "${RAW_COUNTER}"
recreate_view "${VIEW_NUMERIC}" "${RAW_NUMERIC}"
recreate_view "${VIEW_COUNTER}" "${RAW_COUNTER}"

POST_NUMERIC_COUNT="$(ch "SELECT count() FROM ${CH_DB}.${RAW_NUMERIC}")"
POST_COUNTER_COUNT="$(ch "SELECT count() FROM ${CH_DB}.${RAW_COUNTER}")"
[[ "$PRE_NUMERIC_COUNT" == "$POST_NUMERIC_COUNT" ]] \
  || die "numeric row count changed during V004 (${PRE_NUMERIC_COUNT} -> ${POST_NUMERIC_COUNT})"
[[ "$PRE_COUNTER_COUNT" == "$POST_COUNTER_COUNT" ]] \
  || die "counter row count changed during V004 (${PRE_COUNTER_COUNT} -> ${POST_COUNTER_COUNT})"

log "PASS: V004 labels Map on raw tables + canonical views (rows preserved)"
