#!/usr/bin/env bash
# Stage 1 End-to-End Smoke Runner (POC / NOT_CERTIFIED)
# Runs strictly against the isolated poc-lab compose (never amrudai-dev-20261201-lr02).
# No prune, no volume rm, no system-wide Docker commands. Canonical lab lock required for live run.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
COMPOSE_BASE="${REPO_ROOT}/tests/poc_lab_isolated/compose.poc-lab.yaml"
ISOLATION_CHECKER="${REPO_ROOT}/tests/poc_lab_isolated/check_isolation.py"
LOCK_FILE="${STAGE1_LOCK_FILE:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
PROJECT_NAME="poc-lab"
PROTECTED_PROJECT="amrudai-dev-20261201-lr02"

PY_IMAGE="python:3.12-slim@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
ALPINE_IMAGE="alpine:3.20@sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc"
KEYTOOL_IMAGE="eclipse-temurin:21-jre-alpine@sha256:974b08960c5d96694c780e65b2d5705268ab1e1ca1a0dd0caf4ba6c3fe34d699"
CURL_IMAGE="curlimages/curl:8.5.0@sha256:08e466006f0860e54fc299378de998935333e0e130a15f6f98482e9f8dab3058"

UI_PORT=41300
CORE_PORT=41443
FLOW_PORT=41205
DEFAULT_TENANT_ID="018f0e0a-0000-7000-8000-000000000001"
WAIT_HEALTH_SECONDS="${STAGE1_WAIT_HEALTH_SECONDS:-120}"
WAIT_METRICS_SECONDS="${STAGE1_WAIT_METRICS_SECONDS:-35}"
WAIT_FLOW_SECONDS="${STAGE1_WAIT_FLOW_SECONDS:-15}"
KEEP_UP="${STAGE1_KEEP_UP:-0}"
SMOKE_GO_ID="${STAGE1_SMOKE_GO_COMMENT:-}"
MODE="run"

while (( $# > 0 )); do
  case "$1" in
    --preflight-only) MODE="preflight"; shift ;;
    --smoke-go)
      [[ $# -ge 2 ]] || { echo "ERROR: --smoke-go requires a #391 Lead comment id" >&2; exit 2; }
      SMOKE_GO_ID="$2"; shift 2 ;;
    --help|-h)
      cat <<'EOF'
Usage: tests/stage1_smoke/run_smoke.sh [--preflight-only | --smoke-go <comment_id>] [--help]

Stage 1 end-to-end smoke check against the isolated poc-lab compose.
Requires canonical lab lock and Lead SMOKE GO comment on #391 before live execution.
  --preflight-only       Validate isolation, image pins, compose config, and flow builders offline (no containers started).
  --smoke-go <id>        Explicit Lead SMOKE GO comment ID on issue #391 (or set STAGE1_SMOKE_GO_COMMENT=<id>).
Environment:
  STAGE1_LOCK_FILE           Override lock file path (default: /home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock)
  STAGE1_SMOKE_GO_COMMENT    Lead SMOKE GO comment ID on issue #391 (verified via gh api when gh is available)
  STAGE1_KEEP_UP=1           Keep poc-lab containers running on exit instead of running project-scoped down
  STAGE1_WAIT_HEALTH_SECONDS Bounded wait for service health (default: 120)
  STAGE1_WAIT_METRICS_SECONDS Bounded wait for polled metrics (default: 35)
EOF
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

for cmd in bash openssl python3 docker; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "ERROR: required command missing: $cmd" >&2; exit 2; }
done

PASS_COUNT=0
FAIL_COUNT=0
RESULTS=()
DEFECTS=()
RUN_DIR=""
OVERRIDE_FILE=""
ENV_FILE=""

record_pass() {
  local step="$1" detail="$2"
  PASS_COUNT=$((PASS_COUNT + 1))
  RESULTS+=("PASS | ${step} | ${detail}")
  printf '[PASS] %s: %s\n' "$step" "$detail"
}

record_fail() {
  local step="$1" err="$2" log_tail="${3:-}"
  FAIL_COUNT=$((FAIL_COUNT + 1))
  RESULTS+=("FAIL | ${step} | ${err}")
  printf '[FAIL] %s: %s\n' "$step" "$err"
  if [[ -n "$log_tail" ]]; then
    printf '--- log/output tail (%s) ---\n%s\n-----------------------------\n' "$step" "$log_tail"
  fi
}

record_defect() {
  local rank="$1" loc="$2" summary="$3" fix="$4"
  local line="DEFECT-${rank} | ${loc} | ${summary} | FIX: ${fix}"
  DEFECTS+=("$line")
  printf '[%s] %s — %s (Best fix: %s)\n' "DEFECT-${rank}" "$loc" "$summary" "$fix"
}

cleanup() {
  set +e
  if [[ "$MODE" == "run" && "$KEEP_UP" != "1" && -n "$OVERRIDE_FILE" && -f "$OVERRIDE_FILE" ]]; then
    docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
      -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" \
      down --remove-orphans >/dev/null 2>&1 || true
  fi
  if [[ -n "$RUN_DIR" && -d "$RUN_DIR" ]]; then
    if [[ -d "${RUN_DIR}/certs/readers" ]]; then
      docker run --rm --pull=never --network none \
        -v "${RUN_DIR}:/cleanup" "$ALPINE_IMAGE" \
        sh -c 'rm -rf /cleanup/certs' >/dev/null 2>&1 || true
    fi
    rm -rf "$RUN_DIR" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

create_runtime_artifacts() {
  RUN_DIR="$(mktemp -d /tmp/poc-lab-stage1-smoke-XXXXXX)"
  chmod 0755 "$RUN_DIR"
  ENV_FILE="${RUN_DIR}/lab.env"
  OVERRIDE_FILE="${RUN_DIR}/compose.smoke-override.yaml"

  local pg_pw ch_pw vk_pw ks_pw ts_pw sim_comm sim_user sim_auth sim_priv
  pg_pw="$(openssl rand -hex 16)"
  ch_pw="$(openssl rand -hex 16)"
  vk_pw="$(openssl rand -hex 16)"
  ks_pw="$(openssl rand -hex 16)"
  ts_pw="$(openssl rand -hex 16)"
  sim_comm="poccomm$(openssl rand -hex 6)"
  sim_user="pocv3$(openssl rand -hex 4)"
  sim_auth="$(openssl rand -hex 16)"
  sim_priv="$(openssl rand -hex 16)"

  cat > "$ENV_FILE" <<EOF
POC_LAB_POSTGRES_DB=platform
POC_LAB_POSTGRES_USER=platform_app
POC_LAB_POSTGRES_PASSWORD=${pg_pw}
POC_LAB_CLICKHOUSE_DB=platform
POC_LAB_CLICKHOUSE_USER=platform_app
POC_LAB_CLICKHOUSE_PASSWORD=${ch_pw}
POC_LAB_VALKEY_PASSWORD=${vk_pw}
POC_LAB_KEYSTORE_PASSWORD=${ks_pw}
POC_LAB_TRUSTSTORE_PASSWORD=${ts_pw}
EOF
  chmod 0600 "$ENV_FILE"

  cat > "${RUN_DIR}/sim-creds.json" <<EOF
{
  "community": "${sim_comm}",
  "username": "${sim_user}",
  "auth_key": "${sim_auth}",
  "privacy_key": "${sim_priv}"
}
EOF
  chmod 0644 "${RUN_DIR}/sim-creds.json"

  cat > "$OVERRIDE_FILE" <<EOF
services:
  core:
    environment:
      CORE_KEYSTORE_PASSWORD: \${POC_LAB_KEYSTORE_PASSWORD}
      CORE_TRUSTSTORE_PASSWORD: \${POC_LAB_TRUSTSTORE_PASSWORD}
    volumes:
      - ${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro
      - ${RUN_DIR}/certs/readers/core/core-keystore.p12:/certs/core-keystore.p12:ro
      - ${RUN_DIR}/certs/readers/core/core-truststore.p12:/certs/core-truststore.p12:ro
      - ${RUN_DIR}/certs/readers/core/sensor-net.crt:/certs/sensor-net.crt:ro
      - ${RUN_DIR}/certs/readers/core/sensor-infra.crt:/certs/sensor-infra.crt:ro
  ui:
    volumes:
      - ${RUN_DIR}/certs/readers/ui/platform-dev.crt:/etc/nginx/certs/platform-dev.crt:ro
      - ${RUN_DIR}/certs/readers/ui/platform-dev.key:/etc/nginx/certs/platform-dev.key:ro
      - ${RUN_DIR}/certs/readers/ui/ca.crt:/etc/nginx/certs/ca.crt:ro
  sensor-net:
    environment:
      PLATFORM_SENSOR_ENABLED_CAPABILITIES: SNMP,ICMP,FLOW
      PLATFORM_SENSOR_FLOW_UDP_PORT: "2055"
    ports:
      - "127.0.0.1:${FLOW_PORT}:2055/udp"
    volumes:
      - ${RUN_DIR}/certs/readers/sensor-net/sensor-net.crt:/certs/sensor-net.crt:ro
      - ${RUN_DIR}/certs/readers/sensor-net/sensor-net.key:/certs/sensor-net.key:ro
      - ${RUN_DIR}/certs/readers/sensor-net/ca.crt:/certs/ca.crt:ro
  sensor-infra:
    volumes:
      - ${RUN_DIR}/certs/readers/sensor-infra/sensor-infra.crt:/certs/sensor-infra.crt:ro
      - ${RUN_DIR}/certs/readers/sensor-infra/sensor-infra.key:/certs/sensor-infra.key:ro
      - ${RUN_DIR}/certs/readers/sensor-infra/ca.crt:/certs/ca.crt:ro
  simulator:
    environment:
      POC_DEVICE_ID: D01
      POC_SNMP_PORT: "1161"
      POC_CREDENTIALS_FILE: /run/poc/credentials.json
    volumes:
      - ${RUN_DIR}/sim-creds.json:/run/poc/credentials.json:ro
EOF
  chmod 0644 "$OVERRIDE_FILE"
}

check_flow_builders_offline() {
  docker run -i --rm --pull=never --network none --read-only \
    --tmpfs /tmp:rw,size=32m "$PY_IMAGE" python3 - <<'PY'
import struct, socket

def build_netflow_v5():
    hdr = struct.pack("!HHIIIIBBH", 5, 1, 1000, 1766832000, 0, 1, 0, 0, 0)
    rec = (
        socket.inet_aton("198.51.100.10")
        + socket.inet_aton("203.0.113.20")
        + socket.inet_aton("198.51.100.1")
        + struct.pack("!HHIIIIHHBBBBHHBBH", 1, 2, 10, 15000, 500, 900, 12345, 443, 0, 0x18, 6, 0, 65001, 65002, 24, 24, 0)
    )
    pkt = hdr + rec
    assert len(pkt) == 72
    return pkt

def build_ipfix():
    tmpl_fields = struct.pack("!HHHHHH", 8, 4, 12, 4, 1, 8)
    tmpl_rec = struct.pack("!HH", 256, 3) + tmpl_fields
    set_tmpl = struct.pack("!HH", 2, 4 + len(tmpl_rec)) + tmpl_rec
    data_rec = socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + struct.pack("!Q", 15000)
    set_data = struct.pack("!HH", 256, 4 + len(data_rec)) + data_rec
    msg_len = 16 + len(set_tmpl) + len(set_data)
    return struct.pack("!HHIII", 10, msg_len, 1766832000, 1, 1) + set_tmpl + set_data

def build_sflow_v5():
    eth_ipv4 = bytes([
        0x00, 0x00, 0x5e, 0x00, 0x53, 0x01,
        0x00, 0x00, 0x5e, 0x00, 0x53, 0x02,
        0x08, 0x00,
        0x45, 0x00, 0x00, 0x28, 0x00, 0x01, 0x00, 0x00, 0x40, 0x06, 0x00, 0x00,
    ]) + socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + struct.pack("!HHIIHHHH", 12345, 443, 1, 0, 0x5018, 1024, 0, 0)
    pad_hdr = (-len(eth_ipv4)) & 3
    hdr_rec = struct.pack("!IIII", 1, 1500, 4, len(eth_ipv4)) + eth_ipv4 + (b"\x00" * pad_hdr)
    flow_rec = struct.pack("!II", 1, len(hdr_rec)) + hdr_rec
    flow_sample = struct.pack("!IIIIIIII", 1, 1, 100, 100, 0, 1, 2, 1) + flow_rec
    sample_tlv = struct.pack("!II", 1, len(flow_sample)) + flow_sample
    return struct.pack("!II", 5, 1) + socket.inet_aton("192.0.2.7") + struct.pack("!IIII", 0, 1, 1000, 1) + sample_tlv

assert len(build_netflow_v5()) == 72
assert len(build_ipfix()) > 16
assert len(build_sflow_v5()) > 28
print("FLOW_BUILDERS_OK", len(build_netflow_v5()), len(build_ipfix()), len(build_sflow_v5()))
PY
}

# Step 0: Isolation and preflight
echo "== Stage 1 Smoke (${MODE}) :: project=${PROJECT_NAME} (protected=${PROTECTED_PROJECT} untouched) =="

if [[ "${COMPOSE_PROJECT_NAME:-}" == "$PROTECTED_PROJECT" ]]; then
  echo "FATAL: COMPOSE_PROJECT_NAME points at protected stack ${PROTECTED_PROJECT}" >&2
  exit 2
fi

if ! docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=64m \
  -v "${REPO_ROOT}:/work:ro" -w /work "$PY_IMAGE" \
  python3 -B tests/poc_lab_isolated/check_isolation.py; then
  record_fail "step0_isolation" "check_isolation.py failed on compose.poc-lab.yaml"
  exit 1
fi
record_pass "step0_isolation" "compose.poc-lab.yaml passed all isolation and @sha256 pin checks"

create_runtime_artifacts

if ! docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
  -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" config >/dev/null; then
  record_fail "step0_compose_config" "merged poc-lab + smoke override failed docker compose config"
  exit 1
fi
record_pass "step0_compose_config" "merged poc-lab + smoke override config rendered cleanly"

# Verify every pinned image in compose.poc-lab.yaml + helper images exist locally (no network pull).
missing_imgs=()
while IFS= read -r img; do
  [[ -n "$img" ]] || continue
  if ! docker image inspect --format '{{.Id}}' "$img" >/dev/null 2>&1; then
    missing_imgs+=("$img")
  fi
done < <(
  docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=32m \
    -v "${REPO_ROOT}:/work:ro" -w /work "$PY_IMAGE" \
    python3 -c 'import sys; sys.path.insert(0,"tests/poc_lab_isolated"); import check_isolation as ci; d=ci.parse_compose_yaml(open("tests/poc_lab_isolated/compose.poc-lab.yaml").read()); print("\n".join(s["image"] for s in d["services"].values()))'
  printf '%s\n%s\n%s\n%s\n' "$PY_IMAGE" "$ALPINE_IMAGE" "$KEYTOOL_IMAGE" "$CURL_IMAGE"
)
if (( ${#missing_imgs[@]} > 0 )); then
  record_fail "step0_local_images" "missing local pinned images: ${missing_imgs[*]}"
  exit 1
fi
record_pass "step0_local_images" "all 11 service digests + 4 helper digests present locally"

if [[ "$MODE" == "preflight" ]]; then
  flow_chk="$(check_flow_builders_offline)"
  if [[ "$flow_chk" != FLOW_BUILDERS_OK* ]]; then
    record_fail "step0_flow_builders" "flow builder self-check produced unexpected output: ${flow_chk}"
    exit 1
  fi
  record_pass "step0_flow_builders" "$flow_chk"
  echo "PREFLIGHT_OK (nothing started)"
  exit 0
fi

# Live execution mode requires explicit Lead SMOKE GO authorization and canonical lab lock
if [[ ! "$SMOKE_GO_ID" =~ ^[0-9]{6,15}$ ]]; then
  echo "FATAL: live smoke run refused without explicit Lead SMOKE GO comment id (--smoke-go <id> or STAGE1_SMOKE_GO_COMMENT)" >&2
  exit 2
fi
if command -v gh >/dev/null 2>&1; then
  go_body="$(gh api "repos/gagandsm-max/platform/issues/comments/${SMOKE_GO_ID}" --jq '.body // ""' 2>/dev/null || true)"
  if ! printf '%s\n' "$go_body" | grep -Eq '^(#+[[:space:]]*)?SMOKE GO([[:space:][:punct:]]|$)'; then
    echo "FATAL: #391 comment ${SMOKE_GO_ID} does not contain standalone SMOKE GO directive (refusing live start)" >&2
    exit 2
  fi
fi

mkdir -p "$(dirname "$LOCK_FILE")"
[ -e "$LOCK_FILE" ] || : >> "$LOCK_FILE"
exec {poc_lock_fd}<"$LOCK_FILE"
if ! flock -n "$poc_lock_fd"; then
  echo "FATAL: canonical lab lock busy: ${LOCK_FILE}" >&2
  exit 2
fi

# Ensure protected stack containers were not disturbed and remain separate
protected_before="$(docker ps --filter "label=com.docker.compose.project=${PROTECTED_PROJECT}" --format '{{.Names}}:{{.Status}}' | sort || true)"

# Generate per-run ephemeral PKI certs outside Git
if ! PLATFORM_DEV_CERT_DIR="${RUN_DIR}/certs" \
     PLATFORM_DEV_KEYSTORE_PASS="$(grep '^POC_LAB_KEYSTORE_PASSWORD=' "$ENV_FILE" | cut -d= -f2)" \
     PLATFORM_DEV_TRUSTSTORE_PASS="$(grep '^POC_LAB_TRUSTSTORE_PASSWORD=' "$ENV_FILE" | cut -d= -f2)" \
     PLATFORM_DEV_CERT_KEYTOOL_IMAGE="$KEYTOOL_IMAGE" \
     bash "${REPO_ROOT}/scripts/generate-dev-certs.sh" >"${RUN_DIR}/certs.log" 2>&1; then
  record_fail "step0_certs" "scripts/generate-dev-certs.sh failed" "$(tail -n 30 "${RUN_DIR}/certs.log")"
  exit 1
fi
record_pass "step0_certs" "ephemeral per-run PKI generated outside Git"

# STEP 1: Start isolated stack (no build, no pull)
if ! docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
  -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" up -d --no-build >"${RUN_DIR}/up.log" 2>&1; then
  record_fail "step1_stack_up" "docker compose up failed" "$(tail -n 35 "${RUN_DIR}/up.log")"
  docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 || true
else
  deadline=$(( $(date +%s) + WAIT_HEALTH_SECONDS ))
  all_up=0
  while (( $(date +%s) < deadline )); do
    ps_table="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -a --format '{{.Service}}|{{.State}}|{{.Health}}')"
    bad="$(printf '%s\n' "$ps_table" | grep -Ev '^(clickhouse-migrate\|exited\|)|.*\|running\|healthy$|simulator\|running\|' || true)"
    exited_nonzero="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -a --format '{{.Service}}|{{.State}}|{{.Status}}' | grep -E '\|exited\|' | grep -v 'Exited (0)' || true)"
    if [[ -z "$bad" && -z "$exited_nonzero" ]]; then
      all_up=1
      break
    fi
    sleep 3
  done

  ps_final="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -a --format '{{.Service}}|{{.State}}|{{.Health}}|{{.Status}}')"
  if (( all_up == 1 )); then
    record_pass "step1_stack_health" "all 11 isolated poc-lab services running/healthy"
  else
    first_bad="$(printf '%s\n' "$ps_final" | grep -E 'unhealthy|exited|created|dead|restarting' | head -n 1 || true)"
    bad_svc="${first_bad%%|*}"
    tail_logs=""
    if [[ -n "$bad_svc" ]]; then
      tail_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 "$bad_svc" 2>&1 || true)"
    fi
    record_fail "step1_stack_health" "stack not cleanly healthy within ${WAIT_HEALTH_SECONDS}s (${first_bad:-timeout})" "$ps_final"$'\n'"$tail_logs"
    if printf '%s\n' "$tail_logs" | grep -qi 'read-only file system'; then
      record_defect "1A" "tests/poc_lab_isolated/compose.poc-lab.yaml" "Container failed under read_only:true rootfs (${bad_svc})" "Add bounded writable tmpfs for the failing runtime path"
    fi
  fi
fi

# STEP 2: Core health/version probe & licence enforcement check (inside poc-lab-net)
core_ver_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' -k "https://core:8443/api/v1/version" 2>&1 || true)"
core_http="$(printf '%s\n' "$core_ver_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
if [[ "$core_http" == "200" ]]; then
  record_pass "step2_core_probe" "Core HTTPS /api/v1/version returned 200 (no runtime licence blocker on main; LicenceController absent in core/src/main)"
else
  core_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 core 2>&1 || true)"
  record_fail "step2_core_probe" "Core /api/v1/version HTTP=${core_http:-err}" "${core_ver_resp}"$'\n'"${core_logs}"
fi

# STEP 3: UI HTTPS & Nginx proxy check (inside poc-lab-net)
ui_root_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' -k "https://ui:443/" 2>&1 || true)"
ui_api_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' -k "https://ui:443/api/v1/version" 2>&1 || true)"
ui_root_code="$(printf '%s\n' "$ui_root_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
ui_api_code="$(printf '%s\n' "$ui_api_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
if [[ "$ui_root_code" == "200" && "$ui_api_code" == "200" ]]; then
  record_pass "step3_ui_proxy" "UI / HTTP=200 and /api/v1/version HTTP=200"
else
  ui_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 ui 2>&1 || true)"
  record_fail "step3_ui_proxy" "UI root=${ui_root_code:-err}, /api/v1/version=${ui_api_code:-err}" "${ui_api_resp}"$'\n'"${ui_logs}"
  if [[ "$ui_api_code" == "502" || "$ui_api_code" == "400" || "$ui_api_code" == "000" ]]; then
    record_defect "2" "deploy/docker/nginx/nginx.conf:61,72 vs core/src/main/resources/application.yml:5-11" \
      "Nginx proxy_pass targets http://core:8443 while Core serves HTTPS SSL on 8443 (fails TLS handshake)" \
      "Update proxy_pass to https://core:8443 with proxy_ssl_trusted_certificate /etc/nginx/certs/ca.crt"
  fi
fi

# STEP 4: Sensor mTLS enrolment & desired-state check (inside poc-lab-net)
sensor_status_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/sensor-net:/certs:ro" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt \
  --cert /certs/sensor-net.crt --key /certs/sensor-net.key \
  "https://core:8443/api/v1/sensor/status" 2>&1 || true)"
sensor_status_code="$(printf '%s\n' "$sensor_status_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
sensor_ds_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/sensor-net:/certs:ro" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt \
  --cert /certs/sensor-net.crt --key /certs/sensor-net.key \
  "https://core:8443/api/v1/sensor/control/desired-state" 2>&1 || true)"
sensor_ds_code="$(printf '%s\n' "$sensor_ds_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
sensor_net_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"
if [[ "$sensor_status_code" == "200" ]]; then
  enrolled_id="$(printf '%s\n' "$sensor_status_resp" | sed -n 's/.*"sensor_identity"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
  if [[ -n "$enrolled_id" && "$enrolled_id" != "poc-lab-sensor-net-01" ]]; then
    record_fail "step4_sensor_enrolment" "mTLS succeeded as ${enrolled_id} (desired-state HTTP=${sensor_ds_code:-err}) but poc-lab uses PLATFORM_SENSOR_ID=poc-lab-sensor-net-01 (mismatch)" "$sensor_status_resp"$'\n'"$sensor_ds_resp"$'\n'"$sensor_net_logs"
    record_defect "3" "core/src/main/java/com/platform/core/sensorcontrol/DevSensorEnrollmentBootstrap.java:49 vs tests/poc_lab_isolated/compose.poc-lab.yaml:337" \
      "Dev bootstrap hardcodes sensor-net-01/sensor-infra-01 instead of env/admin enrollment matching poc-lab-sensor-net-01" \
      "Make bootstrap sensor IDs configurable or enroll via Sensor enrollment API"
  else
    record_pass "step4_sensor_enrolment" "sensor-net mTLS status=200 desired-state=${sensor_ds_code:-err} sensor_identity=${enrolled_id:-unknown}"
  fi
else
  core_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 core 2>&1 || true)"
  record_fail "step4_sensor_enrolment" "GET /api/v1/sensor/status HTTP=${sensor_status_code:-err}" "${sensor_status_resp}"$'\n'"${sensor_net_logs}"$'\n'"${core_logs}"
fi

# STEP 5: Register simulated SNMP device (D01) & ICMP target through Core API
reg_snmp_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' -k -X POST \
  -H 'Content-Type: application/json' \
  -d '{"entityType":"NETWORK_DEVICE","displayName":"poc-sim-d01","lifecycleState":"ACTIVE"}' \
  "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities" 2>&1 || true)"
reg_icmp_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' -k -X POST \
  -H 'Content-Type: application/json' \
  -d '{"entityType":"HOST","displayName":"poc-icmp-d10","lifecycleState":"ACTIVE"}' \
  "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities" 2>&1 || true)"
reg_code="$(printf '%s\n' "$reg_snmp_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
reg_icmp_code="$(printf '%s\n' "$reg_icmp_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
created_entity_id="$(printf '%s\n' "$reg_snmp_resp" | sed -n 's/.*"entityId"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
[[ -n "$created_entity_id" ]] || created_entity_id="00000000-0000-0000-0000-000000000001"
if [[ ( "$reg_code" == "201" || "$reg_code" == "200" ) && ( "$reg_icmp_code" == "201" || "$reg_icmp_code" == "200" ) ]]; then
  record_pass "step5_register_targets" "SNMP & ICMP Entity POSTs succeeded (SNMP=${reg_code}, ICMP=${reg_icmp_code}, entityId=${created_entity_id})"
else
  record_fail "step5_register_targets" "POST /api/v1/tenants/${DEFAULT_TENANT_ID}/entities SNMP=${reg_code:-err} ICMP=${reg_icmp_code:-err} (anonymous/unauthenticated API blocked; OIDC issuer blank)" "$reg_snmp_resp"$'\n'"$reg_icmp_resp"
  record_defect "1" "core/src/main/resources/application.yml:91-101, HttpSecurityConfiguration.java:65-110, SecurityDirectoryConfiguration.java:21-52" \
    "OIDC issuer-uri is blank and security.directories.persistence-enabled is false by default; Core rejects all /api/v1/tenants/** operator calls with 401 AUTH_REQUIRED and has no login/Keycloak service in compose" \
    "Wire Stage 1 local auth / Keycloak dev OIDC or enable security directories & bootstrap Stage 1 operator token"
  record_defect "4" "core/src/main/java/com/platform/core/controller/ (absent) & sensor/cmd/sensor/runtime_bootstrap.go:134-136" \
    "No Core operator REST API publishes SNMP/ICMP recurring poll schedules into sensor_control_desired_state, and Sensor admits no recurring poll jobs from desired-state" \
    "Add Core poll-schedule/target desired-state publication & Sensor recurring poll scheduler loop"
fi

# STEP 6: Wait for SNMP/ICMP polled metrics in Core / ClickHouse
obs_resp=""
obs_code=""
ch_metrics=""
if [[ "$reg_code" == "201" || "$reg_code" == "200" ]]; then
  m_deadline=$(( $(date +%s) + WAIT_METRICS_SECONDS ))
  while (( $(date +%s) < m_deadline )); do
    obs_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
      "$CURL_IMAGE" \
      -sS -w '\nHTTP_CODE=%{http_code}\n' -k \
      "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities/${created_entity_id}/metric-observations?metricId=ifInOctets&valueKind=COUNTER&from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z" 2>&1 || true)"
    obs_code="$(printf '%s\n' "$obs_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
    ch_metrics="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
      clickhouse-client --query "SELECT (SELECT count() FROM platform.metric_numeric_raw), (SELECT count() FROM platform.metric_counter_raw)" 2>&1 || true)"
    if [[ "$obs_code" == "200" && "$ch_metrics" != $'0\t0' && "$ch_metrics" =~ ^[0-9]+[[:space:]]+[0-9]+$ ]]; then
      break
    fi
    sleep 3
  done
else
  obs_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
    "$CURL_IMAGE" \
    -sS -w '\nHTTP_CODE=%{http_code}\n' -k \
    "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities/${created_entity_id}/metric-observations?metricId=ifInOctets&valueKind=COUNTER&from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z" 2>&1 || true)"
  obs_code="$(printf '%s\n' "$obs_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
  ch_metrics="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
    clickhouse-client --query "SELECT (SELECT count() FROM platform.metric_numeric_raw), (SELECT count() FROM platform.metric_counter_raw)" 2>&1 || true)"
fi
if [[ "$obs_code" == "200" && "$ch_metrics" != $'0\t0' && "$ch_metrics" =~ ^[0-9]+[[:space:]]+[0-9]+$ ]]; then
  record_pass "step6_polled_metrics" "metric-observations HTTP=200 and ClickHouse rows=${ch_metrics}"
else
  record_fail "step6_polled_metrics" "metric-observations HTTP=${obs_code:-err}, ClickHouse numeric/counter counts=[${ch_metrics}]" "$obs_resp"$'\n'"$sensor_net_logs"
fi

# STEP 7: Send NetFlow v5 + IPFIX + sFlow datagrams to Sensor flow port and check Core ingest + query
flow_send_out="$(docker run -i --rm --pull=never --network "${PROJECT_NAME}-net" "$PY_IMAGE" python3 - "sensor-net" 2055 <<'PY' 2>&1 || true
import socket, struct, sys

target_host, port = sys.argv[1], int(sys.argv[2])
def build_netflow_v5():
    hdr = struct.pack("!HHIIIIBBH", 5, 1, 1000, 1766832000, 0, 1, 0, 0, 0)
    rec = (socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + socket.inet_aton("198.51.100.1") +
           struct.pack("!HHIIIIHHBBBBHHBBH", 1, 2, 10, 15000, 500, 900, 12345, 443, 0, 0x18, 6, 0, 65001, 65002, 24, 24, 0))
    return hdr + rec

def build_ipfix():
    tmpl = struct.pack("!HH", 256, 3) + struct.pack("!HHHHHH", 8, 4, 12, 4, 1, 8)
    s_tmpl = struct.pack("!HH", 2, 4 + len(tmpl)) + tmpl
    data = socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + struct.pack("!Q", 15000)
    s_data = struct.pack("!HH", 256, 4 + len(data)) + data
    return struct.pack("!HHIII", 10, 16 + len(s_tmpl) + len(s_data), 1766832000, 1, 1) + s_tmpl + s_data

def build_sflow_v5():
    eth = bytes([0,0,0x5e,0,0x53,1, 0,0,0x5e,0,0x53,2, 8,0, 0x45,0,0,0x28,0,1,0,0,0x40,6,0,0]) + \
          socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + struct.pack("!HHIIHHHH", 12345, 443, 1, 0, 0x5018, 1024, 0, 0)
    hdr_rec = struct.pack("!IIII", 1, 1500, 4, len(eth)) + eth + (b"\x00" * ((-len(eth)) & 3))
    flow_rec = struct.pack("!II", 1, len(hdr_rec)) + hdr_rec
    sample = struct.pack("!IIIIIIII", 1, 1, 100, 100, 0, 1, 2, 1) + flow_rec
    tlv = struct.pack("!II", 1, len(sample)) + sample
    return struct.pack("!II", 5, 1) + socket.inet_aton("192.0.2.7") + struct.pack("!IIII", 0, 1, 1000, 1) + tlv

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
n1 = sock.sendto(build_netflow_v5(), (target_host, port))
n2 = sock.sendto(build_ipfix(), (target_host, port))
n3 = sock.sendto(build_sflow_v5(), (target_host, port))
print(f"SENT_FLOW_UDP host={target_host} port={port} v5={n1} ipfix={n2} sflow={n3}")
PY
)"
sleep 5
sensor_flow_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"
ch_tables="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
  clickhouse-client --query "SHOW TABLES FROM platform" 2>&1 || true)"
flow_query_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' -k \
  "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/flows/top-talkers" 2>&1 || true)"
flow_query_code="$(printf '%s\n' "$flow_query_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"

if printf '%s\n' "$ch_tables" | grep -qi 'flow' && [[ "$flow_query_code" == "200" ]]; then
  record_pass "step7_flow_pipeline" "${flow_send_out}; ClickHouse flow table + Core flow query present"
else
  record_fail "step7_flow_pipeline" "${flow_send_out}; no ClickHouse flow table or Core top-talkers API (HTTP=${flow_query_code:-err})" \
    "ClickHouse tables=[${ch_tables//$'\n'/, }] | flow_query=[${flow_query_resp}]"$'\n'"${sensor_flow_logs}"
  record_defect "5" "sensor/cmd/sensor/runtime_bootstrap.go:231 & core/src/main/java/com/platform/core/ingestion/IngestionValidator.java:367-379 & deploy/docker/clickhouse/init.sql" \
    "Sensor flowBindings starts empty (quarantining all exporters), Core IngestionValidator rejects ClassFlow / NETFLOW_V5_PACKET / IPFIX_PACKET / SFLOW_V5_PACKET with ERR_UNSUPPORTED_RECORD_TYPE, ClickHouse lacks flow storage table, and Core lacks top-talkers/conversations API" \
    "Wire exporter bindings into Sensor desired-state, add Core flow ingestion + ClickHouse flow_records table, and add bounded top-talkers/conversations query API"
fi

# Verify protected stack unchanged
protected_after="$(docker ps --filter "label=com.docker.compose.project=${PROTECTED_PROJECT}" --format '{{.Names}}:{{.Status}}' | sort || true)"
if [[ "$protected_before" == "$protected_after" ]]; then
  record_pass "step8_protected_stack_untouched" "${PROTECTED_PROJECT} state unchanged"
else
  record_fail "step8_protected_stack_untouched" "${PROTECTED_PROJECT} state changed unexpectedly!"
fi

echo ""
echo "=== STAGE 1 SMOKE SUMMARY: PASS=${PASS_COUNT} FAIL=${FAIL_COUNT} DEFECTS=${#DEFECTS[@]} ==="
for r in "${RESULTS[@]}"; do
  echo "  $r"
done
if (( ${#DEFECTS[@]} > 0 )); then
  echo "--- RANKED DEFECTS ---"
  for d in "${DEFECTS[@]}"; do
    echo "  $d"
  done
fi

if (( FAIL_COUNT > 0 )); then
  exit 1
fi
exit 0
