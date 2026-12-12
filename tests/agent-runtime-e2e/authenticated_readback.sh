#!/usr/bin/env bash
# Identity-enabled authenticated API + UI readback for a genuine Agent observation.
# Invoked from run.sh only when PLATFORM_E2E_IDENTITY=1, before isolated cleanup.
set -euo pipefail

: "${PLATFORM_E2E_PREFIX:?}"
: "${PLATFORM_E2E_ISOLATED_CONFIG:?}"
: "${PLATFORM_E2E_RUN_DIR:?}"
: "${PLATFORM_E2E_IDENTITY:?must be 1}"

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
E2E_DIR="${ROOT}/tests/agent-runtime-e2e"
EVIDENCE_DIR="${PLATFORM_E2E_RUN_DIR}/evidence"
AUTH_DIR="${EVIDENCE_DIR}/authenticated-readback"
mkdir -p "${AUTH_DIR}"

COMPOSE=(docker compose -p "$PLATFORM_E2E_PREFIX" -f "$PLATFORM_E2E_ISOLATED_CONFIG")
TENANT="018f0e0a-0000-7000-8000-000000000001"
ENTITY="018f0e0a-0000-7000-8000-00000000ae01"
PEER_TENANT="018f0e0a-0000-7000-8000-000000000002"
PEER_ENTITY="018f0e0a-0000-7000-8000-00000000be01"
METRIC="system.cpu.utilization"
# Collector authoritative unit (agent/common/collector/collector_linux.go): percent 0..100.
UNIT="%"
ENTITY_NAME="agent-e2e-01"
UI_BASE="https://127.0.0.1:${PLATFORM_UI_HOST_PORT:-23010}"

log() { printf '%s\n' "$*"; }

ch_query() {
  local q="$1"
  docker exec "${PLATFORM_E2E_PREFIX}-clickhouse" sh -c \
    'exec clickhouse-client --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" --query "$1"' sh \
    "$q"
}

capture_kafka_offsets() {
  docker exec "${PLATFORM_E2E_PREFIX}-kafka" /opt/kafka/bin/kafka-get-offsets.sh \
    --bootstrap-server localhost:9092 \
    --topic telemetry.numeric.v1 \
    --time -1
}

consume_kafka_since() {
  # Match run.sh: captured log-end offset is the next record offset (inclusive start).
  local offset_file="$1"
  local idle_ms="${2:-8000}"
  local topic part off
  while IFS=: read -r topic part off; do
    [[ -n "${part}" && -n "${off}" ]] || continue
    [[ "$off" =~ ^[0-9]+$ ]] || continue
    docker exec "${PLATFORM_E2E_PREFIX}-kafka" \
      /opt/kafka/bin/kafka-console-consumer.sh \
      --bootstrap-server localhost:9092 \
      --topic "${topic}" \
      --partition "${part}" \
      --offset "${off}" \
      --timeout-ms "${idle_ms}" \
      --property print.key=true \
      --property key.separator='|' \
      2>/dev/null || true
  done < "${offset_file}"
}

wait_healthy() {
  local name="$1" tries="${2:-90}" state i
  for i in $(seq 1 "$tries"); do
    state=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$name" 2>/dev/null || true)
    [[ "$state" == healthy ]] && return 0
    sleep 2
  done
  return 1
}

log "==> identity profile: ensure Keycloak/UI healthy"
"${COMPOSE[@]}" up -d --no-build keycloak-postgres keycloak keycloak-proxy ui
wait_healthy "${PLATFORM_E2E_PREFIX}-keycloak-proxy" 90
wait_healthy "${PLATFORM_E2E_PREFIX}-core" 60
wait_healthy "${PLATFORM_E2E_PREFIX}-ui" 60

log "==> seed directory grants for Agent tenant + peer tenant (synthetic-operator / synthetic-denied)"
docker exec -i "${PLATFORM_E2E_PREFIX}-postgres" \
  psql -U "${POSTGRES_USER:-platform_app}" -d "${POSTGRES_DB:-platform}" -v ON_ERROR_STOP=1 \
  < "${E2E_DIR}/sql/identity-agent-tenant-grants.sql" \
  | tee "${AUTH_DIR}/grants-apply.txt"

# Ensure Agent collectors are producing; unpause if still paused from earlier steps.
docker unpause "${PLATFORM_E2E_PREFIX}-agent-runtime" 2>/dev/null || true
# Prefer a running agent; restart if exited after sigterm test.
if ! docker ps --format '{{.Names}}' | grep -qx "${PLATFORM_E2E_PREFIX}-agent-runtime"; then
  log "==> restarting agent-runtime for fresh observation after durability tests"
  "${COMPOSE[@]}" up -d --no-deps --no-build agent-runtime
  sleep 5
fi

log "==> snapshot Kafka end offsets before selected-observation window"
capture_kafka_offsets | tee "${AUTH_DIR}/kafka-offsets-before-selected.txt"

log "==> CUR21-DEF-004 failing-first: reproduce alias-shadow Code 43 (toString(ts) AS ts)"
set +e
SHADOW_OUT=$(ch_query \
  "SELECT tenant_id, entity_id, metric_id, sensor_id, toString(ts) AS ts, value, sequence_id, source_protocol
   FROM platform.metric_numeric
   WHERE tenant_id='${TENANT}' AND entity_id='${ENTITY}' AND metric_id='${METRIC}'
     AND ts > now64(3, 'UTC') - INTERVAL 15 MINUTE
   ORDER BY ts DESC LIMIT 1 FORMAT JSONEachRow" 2>&1)
SHADOW_RC=$?
set -e
printf '%s\n' "exit=${SHADOW_RC}" "${SHADOW_OUT}" | tee "${AUTH_DIR}/alias-shadow-code43.txt"
if ! grep -q 'ILLEGAL_TYPE_OF_ARGUMENT\|Code: 43' <<<"${SHADOW_OUT}"; then
  log "WARN: expected Code 43 alias-shadow failure not observed (exit=${SHADOW_RC}); continuing with corrected query"
fi

log "==> wait for fresh Agent ${METRIC} (table-qualified ts; DateTime64 freshness retained)"
# Authoritative schema: platform.metric_numeric_raw.ts DateTime64(3,'UTC'); view preserves typed ts.
# Never alias toString(ts) AS ts in the same SELECT that filters on ts.
CH_ROW=""
CORRECT_SQL="SELECT tenant_id, entity_id, metric_id, sensor_id, toString(t.ts) AS ts_str, value, quality, sequence_id, source_protocol, unit
     FROM platform.metric_numeric AS t
     WHERE tenant_id='${TENANT}' AND entity_id='${ENTITY}' AND metric_id='${METRIC}'
       AND t.ts > now64(3, 'UTC') - INTERVAL 15 MINUTE
     ORDER BY t.ts DESC LIMIT 1 FORMAT JSONEachRow"
printf '%s\n' "${CORRECT_SQL}" > "${AUTH_DIR}/ch-fresh-query.sql"
for i in $(seq 1 36); do
  CH_ROW=$(ch_query "${CORRECT_SQL}" 2>/dev/null || true)
  if [[ -n "${CH_ROW}" ]]; then
    break
  fi
  sleep 5
done
[[ -n "${CH_ROW}" ]] || { log "FAIL: no fresh ${METRIC} in ClickHouse for Agent entity within 15m"; exit 1; }
printf '%s\n' "${CH_ROW}" | tee "${AUTH_DIR}/ch-fresh-cpu.jsonl"

log "==> freshness regression: genuine aged + fresh observations (AG021 #9 / harness_freshness / AUD-CUR-017)"
# Insert a controlled aged observation (distinct sequence) so aged evidence is real, not assumed.
AGED_SEQ="aged-$(date -u +%Y%m%d%H%M%S)-$$"
AGED_VALUE="11.125"
FRESH_SEQ=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["sequence_id"])' "${CH_ROW}")
FRESH_VALUE=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["value"])' "${CH_ROW}")
SENSOR_ID=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("sensor_id",""))' "${CH_ROW}")
ch_query "INSERT INTO platform.metric_numeric_raw
  (tenant_id, entity_id, metric_id, sensor_id, ts, value, sequence_id, source_protocol, quality, flags)
  SELECT '${TENANT}', '${ENTITY}', '${METRIC}', '${SENSOR_ID}',
         now64(3, 'UTC') - INTERVAL 45 MINUTE, ${AGED_VALUE}, '${AGED_SEQ}', 'AGENT', toUInt8(1), toUInt64(0)" \
  | tee "${AUTH_DIR}/aged-insert.txt" >/dev/null || {
    log "FAIL: unable to insert controlled aged observation"; exit 1;
  }

AGED_COUNT=$(ch_query "SELECT count() FROM platform.metric_numeric AS t
  WHERE tenant_id='${TENANT}' AND entity_id='${ENTITY}' AND metric_id='${METRIC}'
    AND sequence_id='${AGED_SEQ}'
    AND t.ts <= now64(3, 'UTC') - INTERVAL 15 MINUTE" 2>/dev/null || echo "0")
FRESH_HAS_AGED=$(ch_query "SELECT count() FROM platform.metric_numeric AS t
  WHERE tenant_id='${TENANT}' AND entity_id='${ENTITY}' AND metric_id='${METRIC}'
    AND t.ts > now64(3, 'UTC') - INTERVAL 15 MINUTE
    AND sequence_id='${AGED_SEQ}'" 2>/dev/null || echo "1")
FRESH_SELECTED=$(ch_query "SELECT sequence_id FROM platform.metric_numeric AS t
  WHERE tenant_id='${TENANT}' AND entity_id='${ENTITY}' AND metric_id='${METRIC}'
    AND t.ts > now64(3, 'UTC') - INTERVAL 15 MINUTE
  ORDER BY t.ts DESC LIMIT 1" 2>/dev/null || true)
AGED_ROWS=$(ch_query \
  "SELECT toString(t.ts) AS ts_str, value, quality, sequence_id
   FROM platform.metric_numeric AS t
   WHERE tenant_id='${TENANT}' AND entity_id='${ENTITY}' AND metric_id='${METRIC}'
     AND sequence_id='${AGED_SEQ}'
   FORMAT JSONEachRow" 2>/dev/null || true)
printf '%s\n' "${AGED_ROWS}" | tee "${AUTH_DIR}/ch-aged-cpu.jsonl" >/dev/null

FRESH_OK=$(E2E_DIR="${E2E_DIR}" AGED_SEQ="${AGED_SEQ}" AGED_COUNT="${AGED_COUNT}" FRESH_HAS_AGED="${FRESH_HAS_AGED}" FRESH_SELECTED="${FRESH_SELECTED}" FRESH_SEQ="${FRESH_SEQ}" python3 - "${CH_ROW}" "${AGED_ROWS}" "${AUTH_DIR}/freshness-regression.json" <<'PY'
import json, os, sys
from datetime import datetime, timezone, timedelta
from pathlib import Path

sys.path.insert(0, os.environ["E2E_DIR"])
import harness_freshness as hf

fresh_row = json.loads(sys.argv[1])
aged_raw = sys.argv[2].strip()
out_path = Path(sys.argv[3])
now = datetime.now(timezone.utc)

def parse_ts(s: str) -> datetime:
    return datetime.fromisoformat(s.replace(" ", "T") + "+00:00")

fresh_ts = parse_ts(fresh_row["ts_str"])
fresh_ok = (now - timedelta(minutes=15)) < fresh_ts <= (now + timedelta(minutes=2))
fresh_rows = [hf.Row(
    sequence_id=str(fresh_row.get("sequence_id", "fresh")),
    ts=fresh_ts,
    value=float(fresh_row.get("value", 0)),
    quality=int(fresh_row.get("quality", 1)),
)]
fresh_state, fresh_class = hf.classify_core(
    fresh_rows, evaluated_at=now, to_exclusive=now + timedelta(seconds=1))

aged_rows = []
for line in aged_raw.splitlines():
    if not line.strip():
        continue
    r = json.loads(line)
    aged_rows.append(hf.Row(
        sequence_id=str(r.get("sequence_id", "aged")),
        ts=parse_ts(r["ts_str"]),
        value=float(r.get("value", 0)),
        quality=int(r.get("quality", 1)),
    ))
mixed_state = mixed_class = None
hist_state = hist_class = None
if aged_rows:
    mixed_state, mixed_class = hf.classify_core(
        aged_rows + fresh_rows, evaluated_at=now, to_exclusive=now + timedelta(seconds=1))
    hist_state, hist_class = hf.classify_core(
        aged_rows, evaluated_at=now, to_exclusive=now - timedelta(hours=1))

aged_seq = os.environ.get("AGED_SEQ", "")
fresh_has_aged = int(os.environ.get("FRESH_HAS_AGED", "1") or 0)
aged_count = int(os.environ.get("AGED_COUNT", "0") or 0)
fresh_selected = (os.environ.get("FRESH_SELECTED") or "").strip()
report = {
    "aged_sequence_id": aged_seq,
    "aged_count_outside_15m": aged_count,
    "fresh_window_contains_aged": fresh_has_aged,
    "fresh_selected_sequence_id": fresh_selected,
    "original_fresh_sequence_id": os.environ.get("FRESH_SEQ"),
    "original_fresh_within_15m": fresh_ok,
    "fresh_observation_state": fresh_state,
    "fresh_freshness_class": fresh_class,
    "mixed_live_observation_state": mixed_state,
    "mixed_live_freshness_class": mixed_class,
    "aged_historical_observation_state": hist_state,
    "aged_historical_freshness_class": hist_class,
    "semantics": {
        "aged_rows_remain_queryable": True,
        "fresh_predicate_excludes_aged": True,
        "core_historical_vs_stale": "Core classifies by window end vs freshness threshold; aged rows in a historical window are HISTORICAL, not evidence disappearance",
    },
}
out_path.write_text(json.dumps(report, indent=2) + "\n")
assert aged_count >= 1, report
assert fresh_has_aged == 0, report
assert fresh_selected != aged_seq, report
assert fresh_ok and fresh_class == "FRESH", report
if aged_rows:
    assert mixed_class == "FRESH", report
    assert hist_class == "HISTORICAL", report
print("1")
PY
)
printf 'aged_count=%s\nfresh_window_contains_aged=%s\nfresh_selected=%s\nselected_within_15m=%s\n' \
  "${AGED_COUNT}" "${FRESH_HAS_AGED}" "${FRESH_SELECTED}" "${FRESH_OK}" \
  | tee "${AUTH_DIR}/freshness-regression.txt"
[[ "${FRESH_OK}" == "1" ]] || { log "FAIL: genuine aged/fresh freshness verification failed"; exit 1; }

python3 - "${CH_ROW}" "${AUTH_DIR}/expected-observation.json" "${UNIT}" <<'PY'
import json, sys
from datetime import datetime, timezone, timedelta
row = json.loads(sys.argv[1])
unit = sys.argv[3]
ts = row["ts_str"].replace(" ", "T") + "Z"
dt = datetime.fromisoformat(ts.replace("Z", "+00:00"))
value = float(row["value"])
# Percent scale: collector emits 0..100, not 0..1 ratio.
if not (0.0 < value <= 100.0):
    raise SystemExit(f"value {value} outside percent scale (0,100]")
expected = {
  "tenant_id": row["tenant_id"],
  "entity_id": row["entity_id"],
  "metric_id": row["metric_id"],
  "sensor_id": row["sensor_id"],
  "value": value,
  "unit": unit,
  "unit_authority": "agent/common/collector/collector_linux.go Unit:%",
  "sequence_id": row["sequence_id"],
  "source_protocol": row["source_protocol"],
  "ts": row["ts_str"],
  "ts_iso": ts,
  "from_iso": (dt - timedelta(minutes=15)).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z",
  "to_iso": (dt + timedelta(minutes=5)).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z",
  "contract_gap_unit_in_observation_api": (
      "MetricObservationRow/MetricObservationItem have no unit field; "
      "operator % presentation uses UI selector label only until Auditor authorizes contract extension"
  ),
}
open(sys.argv[2], "w").write(json.dumps(expected, indent=2) + "\n")
print(json.dumps({"expected_value": expected["value"], "unit": unit, "ts_iso": expected["ts_iso"],
                  "sequence_id": expected["sequence_id"]}))
PY

SEQ_ID=$(python3 -c 'import json;print(json.load(open("'"${AUTH_DIR}/expected-observation.json"'"))["sequence_id"])')
FROM=$(python3 -c 'import json;print(json.load(open("'"${AUTH_DIR}/expected-observation.json"'"))["from_iso"])')
TO=$(python3 -c 'import json;print(json.load(open("'"${AUTH_DIR}/expected-observation.json"'"))["to_iso"])')

log "==> CUR21-DEF-003: Kafka dump for selected observation identity ${SEQ_ID}"
consume_kafka_since "${AUTH_DIR}/kafka-offsets-before-selected.txt" 12000 \
  | tee "${AUTH_DIR}/kafka-for-selected-observation.txt" >/dev/null
# Also append a short from-beginning tail if sequence not yet drained into prior dump window.
if ! grep -F "${SEQ_ID}" "${AUTH_DIR}/kafka-for-selected-observation.txt" >/dev/null 2>&1; then
  log "==> sequence not in offset window; capturing additional short partition tails"
  capture_kafka_offsets | tee "${AUTH_DIR}/kafka-offsets-after-selected.txt" >/dev/null
  # Walk back a few offsets per partition for direct proof.
  python3 - "${AUTH_DIR}/kafka-offsets-after-selected.txt" "${AUTH_DIR}/kafka-offsets-rewind.txt" <<'PY'
from pathlib import Path
import sys
src, dst = Path(sys.argv[1]), Path(sys.argv[2])
out=[]
for line in src.read_text().splitlines():
    topic, part, off = line.split(":")
    start = max(0, int(off) - 200)
    out.append(f"{topic}:{part}:{start}")
dst.write_text("\n".join(out)+"\n")
PY
  consume_kafka_since "${AUTH_DIR}/kafka-offsets-rewind.txt" 15000 \
    | tee -a "${AUTH_DIR}/kafka-for-selected-observation.txt" >/dev/null
fi
if ! grep -F "${SEQ_ID}" "${AUTH_DIR}/kafka-for-selected-observation.txt" >/dev/null 2>&1; then
  log "FAIL: selected sequence_id absent from Kafka dump — refusing adjacent substitution"
  exit 1
fi
# Record direct vs inferred classification for the selected identity.
python3 - "${AUTH_DIR}/kafka-for-selected-observation.txt" "${SEQ_ID}" "${AUTH_DIR}/observation-continuity.json" \
  "${AUTH_DIR}/ch-fresh-cpu.jsonl" "${UNIT}" <<'PY'
import json, sys, re
from pathlib import Path
dump = Path(sys.argv[1]).read_text()
seq = sys.argv[2]
ch = json.loads(Path(sys.argv[4]).read_text().splitlines()[0])
unit = sys.argv[5]
# Prefer JSON fragments containing the sequence id.
direct_kafka = seq in dump
hit_lines = [ln for ln in dump.splitlines() if seq in ln]
value_in_kafka = None
for ln in hit_lines:
    m = re.search(r'"value"\s*:\s*([0-9.eE+-]+)', ln)
    if m:
        value_in_kafka = float(m.group(1))
        break
out = {
  "selected_sequence_id": seq,
  "unit": unit,
  "clickhouse": {
    "evidence": "DIRECT",
    "value": ch["value"],
    "ts": ch["ts_str"],
    "sequence_id": ch["sequence_id"],
  },
  "kafka": {
    "evidence": "DIRECT" if direct_kafka else "MISSING",
    "lines_matching_sequence": len(hit_lines),
    "value_parsed": value_in_kafka,
  },
  "adjacent_substitution": False,
}
Path(sys.argv[3]).write_text(json.dumps(out, indent=2)+"\n")
assert direct_kafka, "kafka direct evidence required"
print(json.dumps({"kafka_direct": True, "kafka_value": value_in_kafka}))
PY

# Playwright resolution (AUD-CUR-017 DEF-016-005 + AUD-CUR-019 lockfile): portable only; fail closed.
PW_DECLARED_VERSION="1.55.0"
PW_IMAGE_TAG="mcr.microsoft.com/playwright:v1.55.0-jammy"
PW_IMAGE_DIGEST_REF="mcr.microsoft.com/playwright@sha256:55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d"
# AG021 #8: execution must use the verified digest identity, not merely record it.
PW_IMAGE="${PW_IMAGE_DIGEST_REF}"
BROWSER_DECL_DIR="${E2E_DIR}/browser"
PW_NM=""

playwright_version_ok() {
  local nm="$1"
  [[ -f "${nm}/playwright/package.json" ]] || return 1
  python3 - "${nm}/playwright/package.json" "${PW_DECLARED_VERSION}" <<'PY'
import json, sys
pkg = json.load(open(sys.argv[1]))
raise SystemExit(0 if pkg.get("version") == sys.argv[2] else 1)
PY
}

assert_playwright_image_digest() {
  # Prefer local RepoDigest match; otherwise pull by digest so runtime uses verified identity.
  local digests
  digests="$(docker image inspect "${PW_IMAGE_DIGEST_REF}" --format '{{json .RepoDigests}}' 2>/dev/null || true)"
  if [[ -z "${digests}" || "${digests}" == "[]" || "${digests}" == "<no value>" ]]; then
    log "pulling verified Playwright image by digest"
    docker pull "${PW_IMAGE_DIGEST_REF}"
    digests="$(docker image inspect "${PW_IMAGE_DIGEST_REF}" --format '{{json .RepoDigests}}')"
  fi
  python3 - "${digests}" "${PW_IMAGE_DIGEST_REF}" <<'PY'
import json, sys
digests = json.loads(sys.argv[1] or "[]")
want = sys.argv[2]
if want not in digests:
    # digest-ref inspect may omit self; accept matching sha256 suffix
    suffix = want.split("@", 1)[-1]
    if not any(suffix in d for d in digests):
        raise SystemExit(f"Playwright image RepoDigests {digests!r} do not include {want}")
PY
  printf 'playwright_image_runtime=%s\ntag_alias=%s\nrepo_digests=%s\n' \
    "${PW_IMAGE_DIGEST_REF}" "${PW_IMAGE_TAG}" "${digests}" \
    | tee "${AUTH_DIR}/playwright-image-identity.txt"
}

if [[ -n "${PLATFORM_E2E_PLAYWRIGHT_NODE_MODULES:-}" ]]; then
  if playwright_version_ok "${PLATFORM_E2E_PLAYWRIGHT_NODE_MODULES}"; then
    PW_NM="${PLATFORM_E2E_PLAYWRIGHT_NODE_MODULES}"
  else
    log "FAIL: PLATFORM_E2E_PLAYWRIGHT_NODE_MODULES must provide playwright@${PW_DECLARED_VERSION}"
    exit 1
  fi
elif playwright_version_ok "${BROWSER_DECL_DIR}/node_modules"; then
  PW_NM="${BROWSER_DECL_DIR}/node_modules"
fi

cp -a "${E2E_DIR}/authenticated_ui_readback.executable.mjs" "${AUTH_DIR}/"
cp -a "${BROWSER_DECL_DIR}/package.json" "${AUTH_DIR}/package.json"
if [[ -f "${BROWSER_DECL_DIR}/package-lock.json" ]]; then
  cp -a "${BROWSER_DECL_DIR}/package-lock.json" "${AUTH_DIR}/package-lock.json"
fi

if [[ -n "${PW_NM}" ]]; then
  PW_MOUNT=(-v "${PW_NM}:/evidence/browser/node_modules:ro")
  printf 'playwright_resolution=preprovisioned\npath=%s\nversion=%s\n' "${PW_NM}" "${PW_DECLARED_VERSION}" \
    | tee "${AUTH_DIR}/playwright-resolution.txt"
else
  # Authorized runtime provisioning: verified digest image + declared package.json/lock (pin 1.55.0).
  assert_playwright_image_digest
  if [[ -f "${AUTH_DIR}/package-lock.json" ]]; then
    INSTALL_CMD='npm ci --omit=dev --no-audit --no-fund'
    RESOLVE_MODE=image_declared_package_lock
  else
    INSTALL_CMD='npm install --omit=dev --no-audit --no-fund'
    RESOLVE_MODE=image_declared_package_json
  fi
  docker run --rm --network host \
    -v "${AUTH_DIR}:/evidence/browser" \
    "${PW_IMAGE_DIGEST_REF}" \
    bash -lc "cd /evidence/browser && ${INSTALL_CMD}" \
    | tee "${AUTH_DIR}/pw-install.txt"
  playwright_version_ok "${AUTH_DIR}/node_modules" || {
    log "FAIL: Playwright ${PW_DECLARED_VERSION} not available after declared dependency install"
    exit 1
  }
  PW_MOUNT=(-v "${AUTH_DIR}/node_modules:/evidence/browser/node_modules")
  printf 'playwright_resolution=%s\nimage_runtime=%s\ntag_alias=%s\nversion=%s\n' \
    "${RESOLVE_MODE}" "${PW_IMAGE_DIGEST_REF}" "${PW_IMAGE_TAG}" "${PW_DECLARED_VERSION}" \
    | tee "${AUTH_DIR}/playwright-resolution.txt"
fi

# Always bind execution to the verified digest identity (AG021 #8).
assert_playwright_image_digest

log "==> browser authenticated API + UI readback (+ peer-tenant / missing-permission denials)"
docker run --rm --network host \
  -v "${AUTH_DIR}:/evidence/browser" \
  "${PW_MOUNT[@]}" \
  -e EVIDENCE_DIR=/evidence/browser \
  -e UI_BASE="${UI_BASE}" \
  -e AGENT_E2E_TENANT="${TENANT}" \
  -e AGENT_E2E_ENTITY="${ENTITY}" \
  -e AGENT_E2E_ENTITY_NAME="${ENTITY_NAME}" \
  -e AGENT_E2E_METRIC="${METRIC}" \
  -e AGENT_E2E_UNIT="${UNIT}" \
  -e PEER_TENANT="${PEER_TENANT}" \
  -e PEER_ENTITY="${PEER_ENTITY}" \
  -e EXPECTED_OBSERVATION_JSON=/evidence/browser/expected-observation.json \
  -e OBSERVATION_FROM="${FROM}" \
  -e OBSERVATION_TO="${TO}" \
  -e DENIED_USER=synthetic-denied \
  -e DENIED_PASS=synthetic-denied-password-change-in-prod \
  "${PW_IMAGE}" \
  bash -lc 'cd /evidence/browser && node authenticated_ui_readback.executable.mjs' \
  | tee "${AUTH_DIR}/playwright-out.txt"

test -f "${AUTH_DIR}/AUTHENTICATED-READBACK-SUMMARY.json"
python3 -c 'import json,sys; s=json.load(open(sys.argv[1])); assert s.get("ok") is True, s' \
  "${AUTH_DIR}/AUTHENTICATED-READBACK-SUMMARY.json"

log "PASS authenticated producer-to-UI readback"
exit 0
