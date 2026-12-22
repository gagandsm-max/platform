#!/usr/bin/env bash
# Run ClickHouse forward-only migrations in order.
#
# Sequencing contract (do not reorder):
# 1) Supported clean install applies deploy/docker/clickhouse/init.sql via the
#    ClickHouse entrypoint on first boot (current schema, including labels), then
#    this migrator verifies / upgrades idempotently.
# 2) Migrator-only empty databases: V002/V003 create pre-label raw stores + views;
#    V004 then adds labels Map and recreates canonical views.
# 3) V004 alone against an empty database MUST fail closed (missing mandatory
#    tables). That refusal is intentional — never treat it as clean-init success.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
printf '[ch-migrate] running V002 → V003 → V004 → V005 → V006 (forward-only)\n'
bash "${SCRIPT_DIR}/V002__metric_numeric_replay_identity.sh"
bash "${SCRIPT_DIR}/V003__metric_counter_exact_uint64.sh"
bash "${SCRIPT_DIR}/V004__metric_labels_map.sh"
bash "${SCRIPT_DIR}/V005__metric_numeric_unit.sh"
bash "${SCRIPT_DIR}/V006__typed_protocol_evidence.sh"
printf '[ch-migrate] PASS: migration sequence complete\n'
