#!/usr/bin/env bash
# V006 — Configurable TTL on raw flow rows.
# Default 7 days: raw flow is the highest-volume telemetry class, Platform_11 does not
# certify an exact day count, and 7 days keeps a short investigation window until
# rollups exist. This is a POC default, not a certified retention commitment.
# CLICKHOUSE_FLOW_RAW_TTL_DAYS overrides the period (integer 1..3650).
set -euo pipefail

CH_HOST="${CLICKHOUSE_HOST:-clickhouse}"
CH_PORT="${CLICKHOUSE_NATIVE_PORT:-9000}"
CH_USER="${CLICKHOUSE_USER:-platform_app}"
CH_PASSWORD="${CLICKHOUSE_PASSWORD:-platform_dev_ch_password_change_in_prod}"
CH_DB="${CLICKHOUSE_DB:-platform}"
TTL_DAYS="${CLICKHOUSE_FLOW_RAW_TTL_DAYS:-7}"

log() { printf '[ch-migrate-v006] %s\n' "$*"; }
die() { log "ERROR: $*"; exit 1; }

ch() {
  clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --database "$CH_DB" --query "$1"
}

wait_for_clickhouse() {
  for _ in $(seq 1 90); do
    if clickhouse-client --host "$CH_HOST" --port "$CH_PORT" --user "$CH_USER" --password "$CH_PASSWORD" --query "SELECT 1" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  die "ClickHouse not reachable at ${CH_HOST}:${CH_PORT} as ${CH_USER}"
}

main() {
  wait_for_clickhouse
  if [[ ! "$TTL_DAYS" =~ ^[0-9]+$ ]]; then
    die "CLICKHOUSE_FLOW_RAW_TTL_DAYS must be an integer"
  fi
  if (( TTL_DAYS < 1 || TTL_DAYS > 3650 )); then
    die "CLICKHOUSE_FLOW_RAW_TTL_DAYS must be between 1 and 3650"
  fi

  local exists
  exists="$(ch "SELECT count() FROM system.tables WHERE database=currentDatabase() AND name='flow_record_raw'")"
  [[ "$exists" == "1" ]] || die "missing ${CH_DB}.flow_record_raw"

  ch "ALTER TABLE ${CH_DB}.flow_record_raw MODIFY TTL toDateTime(event_time) + INTERVAL ${TTL_DAYS} DAY"

  local ddl
  ddl="$(ch "SELECT create_table_query FROM system.tables WHERE database=currentDatabase() AND name='flow_record_raw'")"
  [[ "$ddl" == *"TTL toDateTime(event_time) + toIntervalDay(${TTL_DAYS})"* || "$ddl" == *"INTERVAL ${TTL_DAYS} DAY"* ]] \
    || die "flow_record_raw TTL was not applied for ${TTL_DAYS} day(s)"

  log "PASS: flow_record_raw TTL ${TTL_DAYS} day(s)"
}

main "$@"
