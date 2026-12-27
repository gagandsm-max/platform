#!/usr/bin/env bash
# V005 — additive producer unit column on metric_numeric_raw + canonical view (AUD-CUR-021 / A1).
# V004 remains labels Map. Forward-only. Does not rewrite historical rows; unit remains NULL when unknown.
# Never overwrites admitted V004.
set -euo pipefail

CH_HOST="${CLICKHOUSE_HOST:-clickhouse}"
CH_PORT="${CLICKHOUSE_NATIVE_PORT:-9000}"
CH_USER="${CLICKHOUSE_USER:-platform_app}"
CH_PASSWORD="${CLICKHOUSE_PASSWORD:-platform_dev_ch_password_change_in_prod}"
CH_DB="${CLICKHOUSE_DB:-platform}"

RAW="metric_numeric_raw"
VIEW="metric_numeric"

log() { printf '[ch-migrate-v005] %s\n' "$*"; }
die() { log "ERROR: $*"; exit 1; }

ch() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --database "$CH_DB" --query "$1"
}

ch_raw() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --query "$1"
}

wait_for_clickhouse() {
  for _ in $(seq 1 90); do
    if ch_raw "SELECT 1" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  die "ClickHouse not reachable at ${CH_HOST}:${CH_PORT}"
}

has_col() {
  local table="$1" col="$2"
  [[ "$(ch "SELECT count() FROM system.columns WHERE database=currentDatabase() AND table='${table}' AND name='${col}'")" == "1" ]]
}

create_view() {
  ch "DROP VIEW IF EXISTS ${VIEW}"
  ch "CREATE VIEW ${VIEW} AS
      SELECT tenant_id, entity_id, metric_id, sensor_id, ts, value, quality, flags, sequence_id, source_protocol, labels, unit
      FROM ${RAW} FINAL"
}

main() {
  wait_for_clickhouse
  ch_raw "CREATE DATABASE IF NOT EXISTS ${CH_DB}"
  [[ "$(ch "SELECT count() FROM system.tables WHERE database=currentDatabase() AND name='${RAW}'")" == "1" ]] \
    || die "missing ${CH_DB}.${RAW}; run V002/V004 first"
  has_col "${RAW}" "labels" || die "missing labels column; run V004 first (do not overwrite)"

  if has_col "${RAW}" "unit"; then
    log "unit column already present"
  else
    ch "ALTER TABLE ${RAW} ADD COLUMN unit LowCardinality(Nullable(String))"
    log "added unit column"
  fi
  create_view
  has_col "${RAW}" "unit" || die "unit column missing after migration"
  local ddl
  ddl="$(ch "SELECT create_table_query FROM system.tables WHERE database=currentDatabase() AND name='${VIEW}' FORMAT TSV")"
  [[ "$ddl" == *"labels"* ]] || die "${VIEW} does not project labels"
  [[ "$ddl" == *"unit"* ]] || die "${VIEW} does not project unit"
  log "PASS: metric_numeric unit column + view (labels preserved)"
}

main "$@"
