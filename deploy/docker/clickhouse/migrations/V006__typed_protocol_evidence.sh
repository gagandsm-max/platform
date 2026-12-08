#!/usr/bin/env bash
# Additive typed evidence stores. Historical numeric/Counter64 schemas remain unchanged.
set -euo pipefail
CH_DB="${CLICKHOUSE_DB:-platform}"
[[ "$CH_DB" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || { echo '[ch-v006] Invalid database identifier' >&2; exit 1; }
ch() {
 clickhouse-client --host "${CLICKHOUSE_HOST:-clickhouse}" --port "${CLICKHOUSE_NATIVE_PORT:-9000}" \
 --user "${CLICKHOUSE_USER:-platform_app}" --password "${CLICKHOUSE_PASSWORD:-platform_dev_ch_password_change_in_prod}" --query "$1"
}
for family in icmp_observation flow_evidence syslog_event; do
 ch "CREATE TABLE IF NOT EXISTS ${CH_DB}.${family}_raw (
 tenant_id UUID, entity_id UUID, sensor_id String, sequence_id String,
 ts DateTime64(9,'UTC'), record_type LowCardinality(String), source_protocol LowCardinality(String),
 quality LowCardinality(String), status LowCardinality(String), payload_json String
 ) ENGINE=ReplacingMergeTree ORDER BY (tenant_id,entity_id,sensor_id,ts,sequence_id)"
 ch "CREATE VIEW IF NOT EXISTS ${CH_DB}.${family} AS SELECT tenant_id,entity_id,sensor_id,sequence_id,ts,record_type,source_protocol,quality,status,payload_json FROM ${CH_DB}.${family}_raw FINAL"
 # Verify persisted schema instead of treating IF NOT EXISTS as compatibility proof.
 actual="$(ch "SELECT count() FROM system.columns WHERE database='${CH_DB}' AND table='${family}_raw' AND ((name='tenant_id' AND type='UUID') OR (name='entity_id' AND type='UUID') OR (name='sensor_id' AND type='String') OR (name='sequence_id' AND type='String') OR (name='ts' AND type=concat('DateTime64(9, ',char(39),'UTC',char(39),')')) OR (name='record_type' AND type='LowCardinality(String)') OR (name='source_protocol' AND type='LowCardinality(String)') OR (name='quality' AND type='LowCardinality(String)') OR (name='status' AND type='LowCardinality(String)') OR (name='payload_json' AND type='String'))")"
 [[ "$actual" == 10 ]] || { echo "[ch-v006] Incompatible ${family} schema" >&2; exit 1; }
 engine="$(ch "SELECT engine FROM system.tables WHERE database='${CH_DB}' AND name='${family}_raw'")"
 [[ "$engine" == ReplacingMergeTree ]] || { echo "[ch-v006] Incompatible replay engine for ${family}" >&2; exit 1; }
 key="$(ch "SELECT sorting_key FROM system.tables WHERE database='${CH_DB}' AND name='${family}_raw'")"
 [[ "$key" == 'tenant_id, entity_id, sensor_id, ts, sequence_id' ]] || { echo "[ch-v006] Incompatible replay identity for ${family}" >&2; exit 1; }
 ddl="$(ch "SELECT create_table_query FROM system.tables WHERE database='${CH_DB}' AND name='${family}' FORMAT TSV")"
 [[ "$ddl" == *"${family}_raw FINAL"* ]] || { echo "[ch-v006] Missing canonical replay view for ${family}" >&2; exit 1; }
done
echo '[ch-v006] Typed ICMP, Flow and Syslog schema verified'
