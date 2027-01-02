#!/usr/bin/env bash
# Stage 1 End-to-End Smoke Runner (POC / NOT_CERTIFIED)
# Sensor desired-state HTTP 204 is a normal state when nothing has been published yet.
# Runs strictly against the isolated poc-lab compose (never amrudai-dev-20261201-lr02).
# No prune, no volume rm, no system-wide Docker commands. Canonical lab lock required for live run.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
COMPOSE_BASE="${REPO_ROOT}/tests/poc_lab_isolated/compose.poc-lab.yaml"
ISOLATION_CHECKER="${REPO_ROOT}/tests/poc_lab_isolated/check_isolation.py"
LOCK_FILE="${HOME:?HOME is required for the canonical lab lock}/amrudai-evidence/runtime/platform-dev-runner.lock"
PROJECT_NAME="poc-lab"
PROTECTED_PROJECT="amrudai-dev-20261201-lr02"

PY_IMAGE="python:3.12-slim@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
ALPINE_IMAGE="alpine:3.20@sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc"
KEYTOOL_IMAGE="eclipse-temurin:21-jre-alpine@sha256:974b08960c5d96694c780e65b2d5705268ab1e1ca1a0dd0caf4ba6c3fe34d699"
CURL_IMAGE="curlimages/curl:8.5.0@sha256:08e466006f0860e54fc299378de998935333e0e130a15f6f98482e9f8dab3058"
SIM_IMAGE="platform-poc-simulator:dev@sha256:4703537edae293ee118eafafd365b7e1768001859efae4fa3a21c307607fe674"
BROWSER_IMAGE="mcr.microsoft.com/playwright:v1.55.0-jammy@sha256:55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d"

UI_PORT=41300
CORE_PORT=41443
FLOW_PORT=41205
DEFAULT_TENANT_ID="018f0e0a-0000-7000-8000-000000000001"
WAIT_HEALTH_SECONDS="${STAGE1_WAIT_HEALTH_SECONDS:-240}"
WAIT_METRICS_SECONDS="${STAGE1_WAIT_METRICS_SECONDS:-90}"
WAIT_ICMP_SECONDS="${STAGE1_WAIT_ICMP_SECONDS:-60}"
WAIT_FLOW_SECONDS="${STAGE1_WAIT_FLOW_SECONDS:-15}"
WAIT_NCM_SECONDS="${STAGE1_WAIT_NCM_SECONDS:-75}"
WAIT_BROWSER_SECONDS="${STAGE1_WAIT_BROWSER_SECONDS:-15}"
KEEP_UP="${STAGE1_KEEP_UP:-0}"
ENABLE_FLOW="${STAGE1_ENABLE_FLOW:-0}"
ENABLE_NCM="${STAGE1_ENABLE_NCM:-1}"
ENABLE_BROWSER="${STAGE1_ENABLE_BROWSER:-0}"
SMOKE_GO_ID="${STAGE1_SMOKE_GO_COMMENT:-}"
STATE_DIR="${STAGE1_STATE_DIR:-${HOME}/.cache/poc-lab-smoke}"
NCM_USER="pocncm"
NCM_PASS=""
MODE="run"
# Owned only once this invocation holds the canonical lock and is starting poc-lab.
STACK_OWNED=0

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
  STAGE1_SMOKE_GO_COMMENT    Lead SMOKE GO comment ID on issue #391 (verified via gh api)
  STAGE1_KEEP_UP=1           Keep poc-lab containers running on exit instead of running project-scoped down
  STAGE1_WAIT_HEALTH_SECONDS Bounded wait for service health (default: 240)
  STAGE1_WAIT_METRICS_SECONDS Bounded wait for polled metrics (default: 90)
  STAGE1_WAIT_NCM_SECONDS     Bounded wait for NCM backup job completion (default: 75)
  STAGE1_ENABLE_FLOW=1       Enable FLOW and step 7 on a separate volume set (default: 0, step 7 skipped)
  STAGE1_ENABLE_NCM=0        Disable NCM config backup smoke steps (default: 1)
  STAGE1_ENABLE_BROWSER=1    Enable Playwright Firefox browser smoke checks across UI screens (default: 0, skipped)

Sensor desired state:
  HTTP 200  Core returned published desired state.
  HTTP 204  Normal state: Core has not published any desired state yet.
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
LOG_DIR="${STAGE1_LOG_DIR:-${HOME}/poc-lab-logs}"
LOG_NAME="smoke-$(date '+%Y%m%d_%H%M').log"
LOG_FILE="${LOG_DIR}/${LOG_NAME}"
TEE_PID=""
SMOKE_DONE_PRINTED=0

mkdir -p "$LOG_DIR"
chmod 0700 "$LOG_DIR"
(umask 077 && : >> "$LOG_FILE")
chmod 0600 "$LOG_FILE"
exec 3>&1 4>&2
exec > >(tee -a "$LOG_FILE") 2>&1
TEE_PID=$!

emit_smoke_done() {
  if (( SMOKE_DONE_PRINTED == 0 )); then
    printf 'SMOKE DONE pass=%s fail=%s log=%s\n' "${PASS_COUNT:-0}" "${FAIL_COUNT:-0}" "${LOG_NAME}"
    SMOKE_DONE_PRINTED=1
  fi
}

record_pass() {
  local step="$1" detail="$2"
  PASS_COUNT=$((PASS_COUNT + 1))
  RESULTS+=("PASS | ${step} | ${detail}")
  printf '[PASS] %s: %s\n' "$step" "$detail"
}

redact_text() {
  # Redact credentials, tokens, private key blocks, private IPs, MACs, and local host/user names before printing logs.
  local host_name user_name
  host_name="$(hostname -s 2>/dev/null || true)"
  user_name="$(id -un 2>/dev/null || true)"
  local extra_exprs=()
  if [[ -n "$host_name" && "$host_name" != "localhost" && "$host_name" != "poc-lab" ]]; then
    extra_exprs+=(-e "s/${host_name//./\\.}/[REDACTED_HOST]/g")
  fi
  if [[ -n "$user_name" && "$user_name" != "root" && "$user_name" != "platform" ]]; then
    extra_exprs+=(-e "s#/home/${user_name}#/home/[REDACTED_USER]#g" -e "s/\b${user_name}\b/[REDACTED_USER]/g")
  fi
  sed -E \
    -e 's/(Authorization:[[:space:]]*(Bearer|Basic)[[:space:]]+)[^[:space:]]+/\1[REDACTED]/Ig' \
    -e 's/eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/[REDACTED_JWT]/g' \
    -e 's/("(password|passwd|secret|token|auth_key|privacy_key|community|secret_b64)"[[:space:]]*:[[:space:]]*")[^"]*(")/\1[REDACTED]\3/Ig' \
    -e 's/((password|passwd|secret|token|auth_key|privacy_key|community|POC_LAB_[A-Z_]*PASSWORD)[[:space:]]*[:=][[:space:]]*["'\'']?)[^[:space:]"'\'',}]+/\1[REDACTED]/Ig' \
    -e '/-----BEGIN [A-Z ]*PRIVATE KEY-----/,/-----END [A-Z ]*PRIVATE KEY-----/c\[REDACTED_PRIVATE_KEY]' \
    -e 's/\b([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}\b/[REDACTED_MAC]/g' \
    -e 's/\b10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\b/[REDACTED_IP]/g' \
    -e 's/\b172\.(1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3}\b/[REDACTED_IP]/g' \
    -e 's/\b192\.168\.[0-9]{1,3}\.[0-9]{1,3}\b/[REDACTED_IP]/g' \
    "${extra_exprs[@]}"
}

emit_step6_diagnostics() {
  local core_diag sensor_diag kafka_topics kafka_offsets ch_tables_diag tbl tbl_cnt
  printf '\n=== DIAGNOSTICS ===\n'

  core_diag="$(
    { docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
        -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --no-color core 2>&1 || true; } \
      | { grep -iE 'ingest|reject|ERR_|WARN|poll' || [[ $? -eq 1 ]]; } \
      | tail -n 60 \
      | redact_text || true
  )"
  printf -- '--- core log (last 60 matching: ingest, reject, ERR_, WARN, poll; redacted) ---\n'
  if [[ -n "$core_diag" ]]; then
    printf '%s\n' "$core_diag"
  else
    printf '(none)\n'
  fi

  sensor_diag="$(
    { docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
        -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --no-color sensor-net 2>&1 || true; } \
      | { grep -iE 'poll.*result|SNMP|upload|spool|ERR_' || [[ $? -eq 1 ]]; } \
      | tail -n 40 \
      | redact_text || true
  )"
  printf -- '--- sensor-net log (last 40 matching: poll result, SNMP, upload, spool, ERR_; redacted) ---\n'
  if [[ -n "$sensor_diag" ]]; then
    printf '%s\n' "$sensor_diag"
  else
    printf '(none)\n'
  fi

  kafka_topics="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
    -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T kafka \
    /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list 2>&1 | redact_text || true)"
  printf -- '--- kafka topics ---\n'
  if [[ -n "$kafka_topics" ]]; then
    printf '%s\n' "$kafka_topics"
  else
    printf '(none)\n'
  fi

  kafka_offsets="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
    -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T kafka \
    /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 --time latest 2>&1 | redact_text || true)"
  printf -- '--- kafka end offsets ---\n'
  if [[ -n "$kafka_offsets" ]]; then
    printf '%s\n' "$kafka_offsets"
  else
    printf '(none)\n'
  fi

  printf -- '--- clickhouse row counts (platform) ---\n'
  if ch_tables_diag="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
    -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
    clickhouse-client --query "SHOW TABLES FROM platform" 2>&1)"; then
    if [[ -z "$ch_tables_diag" ]]; then
      printf '(none)\n'
    else
      while IFS= read -r tbl; do
        [[ -n "$tbl" ]] || continue
        if [[ ! "$tbl" =~ ^[A-Za-z0-9_]+$ ]]; then
          printf '%s\tINVALID_TABLE_NAME\n' "$tbl" | redact_text
          continue
        fi
        tbl_cnt="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
          -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
          clickhouse-client --query "SELECT count() FROM platform.${tbl}" 2>&1 | redact_text || true)"
        printf '%s\t%s\n' "$tbl" "${tbl_cnt:-err}"
      done <<< "$ch_tables_diag"
    fi
  else
    printf '%s\n' "${ch_tables_diag:-(clickhouse query failed)}" | redact_text
  fi

  printf '=== END DIAGNOSTICS ===\n'
}

record_fail() {
  local step="$1" err="$2" log_tail="${3:-}"
  FAIL_COUNT=$((FAIL_COUNT + 1))
  RESULTS+=("FAIL | ${step} | ${err}")
  printf '[FAIL] %s: %s\n' "$step" "$err"
  if [[ -n "$log_tail" ]]; then
    local safe_tail
    safe_tail="$(printf '%s\n' "$log_tail" | redact_text)"
    printf -- '--- log/output tail (redacted: %s) ---\n%s\n-----------------------------\n' "$step" "$safe_tail"
  fi
}

record_defect() {
  local rank="$1" loc="$2" summary="$3" fix="$4"
  local line="DEFECT-${rank} | ${loc} | ${summary} | FIX: ${fix}"
  DEFECTS+=("$line")
  printf '[%s] %s — %s (Best fix: %s)\n' "DEFECT-${rank}" "$loc" "$summary" "$fix"
}

teardown_lab() {
  if [[ "$STACK_OWNED" == "1" && "$KEEP_UP" != "1" && -n "$OVERRIDE_FILE" && -f "$OVERRIDE_FILE" ]]; then
    local attempt remaining
    for attempt in 1 2; do
      if docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
        -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" \
        down --remove-orphans >/dev/null 2>&1 \
        && remaining="$(docker ps -a --filter "label=com.docker.compose.project=${PROJECT_NAME}" --format '{{.ID}}')" \
        && [[ -z "$remaining" ]]; then
        STACK_OWNED=0
        return 0
      fi
    done
    return 1
  fi
  return 0
}

cleanup() {
  local status=$?
  set +e
  if ! teardown_lab; then
    echo "FATAL: poc-lab teardown failed; runtime files retained at ${RUN_DIR}" >&2
    emit_smoke_done
    if [[ -n "$TEE_PID" ]]; then
      exec 1>&3 2>&4 3>&- 4>&-
      wait "$TEE_PID" 2>/dev/null || true
      TEE_PID=""
    fi
    exit 1
  fi
  if [[ "$KEEP_UP" == "1" && "$STACK_OWNED" == "1" ]]; then
    echo "INFO: STAGE1_KEEP_UP=1 preserving runtime dir ${RUN_DIR} for running containers"
    emit_smoke_done
    if [[ -n "$TEE_PID" ]]; then
      exec 1>&3 2>&4 3>&- 4>&-
      wait "$TEE_PID" 2>/dev/null || true
      TEE_PID=""
    fi
    return
  fi
  if [[ -n "$RUN_DIR" && -d "$RUN_DIR" ]]; then
    if [[ -d "${RUN_DIR}/certs/readers" || -d "${RUN_DIR}/sim" || -d "${RUN_DIR}/keycloak" || -d "${RUN_DIR}/ncm-core" || -d "${RUN_DIR}/ncm-sim" ]]; then
      docker run --rm --pull=never --network none \
        -v "${RUN_DIR}:/cleanup" "$ALPINE_IMAGE" \
        sh -c 'rm -rf /cleanup/certs /cleanup/sim /cleanup/keycloak /cleanup/snmp-sensor /cleanup/ncm-core /cleanup/ncm-sim' >/dev/null 2>&1 || true
    fi
    rm -rf "$RUN_DIR" >/dev/null 2>&1 || true
  fi
  emit_smoke_done
  if [[ -n "$TEE_PID" ]]; then
    exec 1>&3 2>&4 3>&- 4>&-
    wait "$TEE_PID" 2>/dev/null || true
    TEE_PID=""
  fi
  return "$status"
}
trap cleanup EXIT

# Unbound flow datagrams are quarantined in the Sensor spool that also carries metrics.
# Core rejects those records and the uploader retries the same head batch forever, so
# step 7 is opt-in and uses its own volume set. The unsuffixed volumes from earlier runs
# already received flow traffic; this runner leaves them in place and does not mount them.
STATE_GENERATION="g3"
STATE_VOLUMES=(pg-data ch-data kafka-data valkey-data sensor-net-spool sensor-infra-spool)

configure_lab_state() {
  case "$ENABLE_FLOW" in
    0)
      STATE_SET="$STATE_GENERATION"
      SENSOR_CAPABILITIES="SNMP,ICMP"
      FLOW_ENV=""
      FLOW_PORTS=""
      ;;
    1)
      STATE_SET="${STATE_GENERATION}-flow"
      SENSOR_CAPABILITIES="SNMP,ICMP,FLOW"
      FLOW_ENV=$'\n      PLATFORM_SENSOR_FLOW_UDP_PORT: "2055"'
      FLOW_PORTS=$'\n    ports:\n      - "127.0.0.1:'"${FLOW_PORT}"':2055/udp"'
      ;;
    *)
      echo "ERROR: STAGE1_ENABLE_FLOW must be 0 or 1" >&2
      return 2
      ;;
  esac
  case "${ENABLE_NCM:-1}" in
    0|1) ;;
    *)
      echo "ERROR: STAGE1_ENABLE_NCM must be 0 or 1" >&2
      return 2
      ;;
  esac
  case "${ENABLE_BROWSER:-0}" in
    0|1) ;;
    *)
      echo "ERROR: STAGE1_ENABLE_BROWSER must be 0 or 1" >&2
      return 2
      ;;
  esac
}

state_volume_name() {
  printf 'poc-lab-%s-%s' "$STATE_SET" "$1"
}

# Move the whole set together: Core binds each Sensor to one spool stream and sequence.
state_volumes_override() {
  local vol
  printf 'volumes:\n'
  for vol in "${STATE_VOLUMES[@]}"; do
    printf '  poc-lab-%s:\n    name: %s\n' "$vol" "$(state_volume_name "$vol")"
  done
}

record_flow_skipped() {
  local detail="flow disabled; Core rejects quarantined flow records, which would block Sensor uploads (STAGE1_ENABLE_FLOW=1 runs it on separate volumes)"
  RESULTS+=("SKIP | step7_flow_pipeline | ${detail}")
  printf '[SKIP] step7_flow_pipeline: %s\n' "$detail"
}

configure_lab_state

ensure_persistent_db_credentials() {
  if [[ "$MODE" != "run" ]]; then
    echo "FATAL: ensure_persistent_db_credentials must not run in ${MODE} mode" >&2
    return 2
  fi
  # Reuse saved DB/Valkey credentials when db-<set>.env exists (never overwrite it, even if volumes do not exist yet).
  # If volumes already exist without a saved db-<set>.env, stop instead of silently rotating passwords.
  local db_env="${STATE_DIR}/db-${STATE_SET}.env"
  local has_existing_vol=0
  local vol
  if [[ -f "$db_env" ]]; then
    # shellcheck disable=SC1090
    source "$db_env"
    [[ -n "${POC_LAB_POSTGRES_PASSWORD:-}" && -n "${POC_LAB_CLICKHOUSE_PASSWORD:-}" && -n "${POC_LAB_VALKEY_PASSWORD:-}" ]] || {
      echo "FATAL: incomplete saved credentials in ${db_env}" >&2
      return 2
    }
    return 0
  fi

  for vol in pg-data ch-data valkey-data; do
    if docker volume inspect "$(state_volume_name "$vol")" >/dev/null 2>&1; then
      has_existing_vol=1
      break
    fi
  done

  if (( has_existing_vol == 1 )); then
    echo "FATAL: existing poc-lab volume found without saved credentials at ${db_env} (cannot safely rotate DB password on initialized volume)" >&2
    return 2
  fi

  mkdir -p "$STATE_DIR"
  chmod 0700 "$STATE_DIR"
  POC_LAB_POSTGRES_PASSWORD="$(openssl rand -hex 16)"
  POC_LAB_CLICKHOUSE_PASSWORD="$(openssl rand -hex 16)"
  POC_LAB_VALKEY_PASSWORD="$(openssl rand -hex 16)"
  umask 077
  cat > "$db_env" <<EOF
POC_LAB_POSTGRES_PASSWORD=${POC_LAB_POSTGRES_PASSWORD}
POC_LAB_CLICKHOUSE_PASSWORD=${POC_LAB_CLICKHOUSE_PASSWORD}
POC_LAB_VALKEY_PASSWORD=${POC_LAB_VALKEY_PASSWORD}
EOF
  chmod 0600 "$db_env"
}

ensure_persistent_ncm_key() {
  if [[ "$MODE" != "run" ]]; then
    echo "FATAL: ensure_persistent_ncm_key must not run in ${MODE} mode" >&2
    return 2
  fi
  # Core refuses to decrypt earlier NCM profiles/configs if the sealing key rotates across runs
  # on the same persistent DB volume set. Keep one base64-encoded 32-byte key per volume set.
  local key_file="${STATE_DIR}/ncm-key-${STATE_SET}.b64"
  local init_marker="${STATE_DIR}/ncm-key-${STATE_SET}.initialized"
  if [[ -f "$key_file" ]]; then
    [[ -s "$key_file" ]] || {
      echo "FATAL: empty saved NCM key at ${key_file}" >&2
      return 2
    }
    NCM_SECRET_KEY_B64="$(tr -d '\r\n' < "$key_file")"
    touch "$init_marker"
    chmod 0600 "$init_marker"
    return 0
  fi
  if [[ -f "$init_marker" ]] && docker volume inspect "$(state_volume_name pg-data)" >/dev/null 2>&1; then
    echo "FATAL: persistent NCM sealing key missing at ${key_file} while DB volume $(state_volume_name pg-data) already exists; restore ${key_file} or reset the poc-lab-${STATE_SET}-* volume set" >&2
    return 2
  fi
  mkdir -p "$STATE_DIR"
  chmod 0700 "$STATE_DIR"
  NCM_SECRET_KEY_B64="$(openssl rand -base64 32 | tr -d '\r\n')"
  umask 077
  printf '%s\n' "$NCM_SECRET_KEY_B64" > "$key_file"
  : > "$init_marker"
  chmod 0600 "$key_file" "$init_marker"
}

write_sim_running_config() {
  local dest="$1" version_tag="$2"
  local dir tmp
  dir="$(dirname "$dest")"
  tmp="${dir}/.$(basename "$dest").tmp.$$"
  cat > "$tmp" <<EOF
!
version 15.9
hostname poc-ncm-sw-01
!
snmp-server community sim-ro-marker-v1 RO
!
interface GigabitEthernet0/1
 description simulated-uplink-${version_tag}
 no shutdown
!
EOF
  if [[ "$version_tag" == "v2" ]]; then
    cat >> "$tmp" <<'EOF'
interface Loopback0
 description simulated-loopback-v2
!
EOF
  fi
  printf 'end\n' >> "$tmp"
  chmod 0644 "$tmp"
  mv -f "$tmp" "$dest"
}

create_runtime_artifacts() {
  RUN_DIR="$(mktemp -d /tmp/poc-lab-stage1-smoke-XXXXXX)"
  chmod 0711 "$RUN_DIR"
  ENV_FILE="${RUN_DIR}/lab.env"
  OVERRIDE_FILE="${RUN_DIR}/compose.smoke-override.yaml"

  local ks_pw ts_pw sim_comm sim_user sim_auth sim_priv
  if [[ "$MODE" == "run" ]]; then
    ensure_persistent_db_credentials
    ensure_persistent_ncm_key
  else
    # Preflight and non-live modes never touch the persistent host state folder.
    STATE_DIR="${RUN_DIR}/preflight-state"
    POC_LAB_POSTGRES_PASSWORD="$(openssl rand -hex 16)"
    POC_LAB_CLICKHOUSE_PASSWORD="$(openssl rand -hex 16)"
    POC_LAB_VALKEY_PASSWORD="$(openssl rand -hex 16)"
    NCM_SECRET_KEY_B64="$(openssl rand -base64 32 | tr -d '\r\n')"
  fi
  ks_pw="$(openssl rand -hex 16)"
  ts_pw="$(openssl rand -hex 16)"
  sim_comm="poccomm$(openssl rand -hex 6)"
  sim_user="pocv3$(openssl rand -hex 4)"
  sim_auth="$(openssl rand -hex 16)"
  sim_priv="$(openssl rand -hex 16)"

  cat > "$ENV_FILE" <<EOF
POC_LAB_POSTGRES_DB=platform
POC_LAB_POSTGRES_USER=platform_app
POC_LAB_POSTGRES_PASSWORD=${POC_LAB_POSTGRES_PASSWORD}
POC_LAB_CLICKHOUSE_DB=platform
POC_LAB_CLICKHOUSE_USER=platform_app
POC_LAB_CLICKHOUSE_PASSWORD=${POC_LAB_CLICKHOUSE_PASSWORD}
POC_LAB_VALKEY_PASSWORD=${POC_LAB_VALKEY_PASSWORD}
POC_LAB_KEYSTORE_PASSWORD=${ks_pw}
POC_LAB_TRUSTSTORE_PASSWORD=${ts_pw}
EOF
  chmod 0600 "$ENV_FILE"

  mkdir -p "${RUN_DIR}/sim"
  chmod 0700 "${RUN_DIR}/sim"
  cat > "${RUN_DIR}/sim/sim-creds.json" <<EOF
{
  "community": "${sim_comm}",
  "username": "${sim_user}",
  "auth_key": "${sim_auth}",
  "privacy_key": "${sim_priv}"
}
EOF
  chmod 0600 "${RUN_DIR}/sim/sim-creds.json"
  if [[ "$MODE" == "run" ]]; then
    # Simulator runs as UID/GID 10001:10001; restrict file ownership strictly to 10001 with 0600.
    docker run --rm --pull=never --network none -v "${RUN_DIR}/sim:/sim" "$ALPINE_IMAGE" \
      sh -c 'chown 10001:10001 /sim /sim/sim-creds.json && chmod 0700 /sim && chmod 0600 /sim/sim-creds.json' >/dev/null
  fi

  mkdir -p "${RUN_DIR}/snmp-sensor"
  chmod 0700 "${RUN_DIR}/snmp-sensor"
  printf '%s\n' "$sim_comm" > "${RUN_DIR}/snmp-sensor/community"
  chmod 0600 "${RUN_DIR}/snmp-sensor/community"
  if [[ "$MODE" == "run" ]]; then
    # The Sensor runs as UID 100. Give it only the SNMP community.
    docker run --rm --pull=never --network none -v "${RUN_DIR}/snmp-sensor:/snmp" "$ALPINE_IMAGE" \
      sh -c 'chown 100:101 /snmp /snmp/community && chmod 0700 /snmp && chmod 0400 /snmp/community' >/dev/null
  fi

  mkdir -p "${RUN_DIR}/ncm-core"
  chmod 0700 "${RUN_DIR}/ncm-core"
  (umask 077 && printf '%s\n' "$NCM_SECRET_KEY_B64" > "${RUN_DIR}/ncm-core/secret.key")
  chmod 0600 "${RUN_DIR}/ncm-core/secret.key"
  if [[ "$MODE" == "run" ]]; then
    # Core runs as UID/GID 100:101 (platform); keep key private to Core and read-only.
    docker run --rm --pull=never --network none -v "${RUN_DIR}/ncm-core:/ncm-core" "$ALPINE_IMAGE" \
      sh -c 'chown 100:101 /ncm-core /ncm-core/secret.key && chmod 0700 /ncm-core && chmod 0400 /ncm-core/secret.key' >/dev/null
  fi

  local ncm_sim_override=""
  if [[ "$ENABLE_NCM" == "1" ]]; then
    NCM_PASS="$(openssl rand -hex 16)"
    mkdir -p "${RUN_DIR}/ncm-sim"
    chmod 0755 "${RUN_DIR}/ncm-sim"
    (umask 077 && cat > "${RUN_DIR}/ncm-sim/credentials.json" <<EOF
{
  "username": "${NCM_USER}",
  "password": "${NCM_PASS}"
}
EOF
)
    chmod 0600 "${RUN_DIR}/ncm-sim/credentials.json"
    if [[ "$MODE" == "run" ]]; then
      docker run --rm --pull=never --network none -v "${RUN_DIR}/ncm-sim:/ncm-sim" "$ALPINE_IMAGE" \
        sh -c 'chown 10001:10001 /ncm-sim/credentials.json && chmod 0600 /ncm-sim/credentials.json' >/dev/null
    fi
    write_sim_running_config "${RUN_DIR}/ncm-sim/running-config.txt" "v1"
    ncm_sim_override=$(cat <<EOF
  sim-ssh-01:
    image: ${SIM_IMAGE}
    entrypoint: ["python", "-B", "/opt/lab/ncm_ssh_sim.py"]
    restart: "no"
    privileged: false
    read_only: true
    security_opt:
      - no-new-privileges:true
    environment:
      PYTHONDONTWRITEBYTECODE: "1"
      NCM_SSH_BIND: 0.0.0.0
      NCM_SSH_PORT: "2222"
      NCM_CREDENTIALS_FILE: /run/poc-ncm/credentials.json
      NCM_RUNNING_CONFIG_FILE: /run/poc-ncm/running-config.txt
    volumes:
      - ${REPO_ROOT}/tests/poc_lab_isolated/ncm_ssh_sim.py:/opt/lab/ncm_ssh_sim.py:ro
      - ${RUN_DIR}/ncm-sim:/run/poc-ncm:ro
    tmpfs:
      - /tmp:rw,nosuid,nodev,size=16m
    networks:
      - poc-lab-net
    healthcheck:
      test: ["CMD", "python", "-B", "-c", "import socket; s=socket.create_connection(('127.0.0.1', 2222), 2); s.close()"]
      interval: 5s
      timeout: 3s
      retries: 10
      start_period: 3s
    deploy:
      resources:
        limits:
          cpus: "0.15"
          memory: 128M
        reservations:
          cpus: "0.05"
          memory: 48M
EOF
)
  fi

  cat > "$OVERRIDE_FILE" <<EOF
services:
  core:
    environment:
      PLATFORM_LAB_POLLING_ENABLED: "true"
      PLATFORM_SECRET_KEY_FILE: /run/poc-ncm/secret.key
      CORE_KEYSTORE_PASSWORD: \${POC_LAB_KEYSTORE_PASSWORD}
      CORE_TRUSTSTORE_PASSWORD: \${POC_LAB_TRUSTSTORE_PASSWORD}
    volumes:
      - ${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro
      - ${RUN_DIR}/certs/readers/core/core-keystore.p12:/certs/core-keystore.p12:ro
      - ${RUN_DIR}/certs/readers/core/core-truststore.p12:/certs/core-truststore.p12:ro
      - ${RUN_DIR}/certs/readers/core/sensor-net.crt:/certs/sensor-net.crt:ro
      - ${RUN_DIR}/certs/readers/core/sensor-infra.crt:/certs/sensor-infra.crt:ro
      - ${RUN_DIR}/ncm-core/secret.key:/run/poc-ncm/secret.key:ro
  ui:
    volumes:
      - ${RUN_DIR}/certs/readers/ui/platform-dev.crt:/etc/nginx/certs/platform-dev.crt:ro
      - ${RUN_DIR}/certs/readers/ui/platform-dev.key:/etc/nginx/certs/platform-dev.key:ro
      - ${RUN_DIR}/certs/readers/ui/ca.crt:/etc/nginx/certs/ca.crt:ro
  sensor-net:
    environment:
      PLATFORM_LAB_POLLING_ENABLED: "true"
      PLATFORM_LAB_SNMP_COMMUNITY_FILE: /run/poc-snmp/community
      PLATFORM_SENSOR_ENABLED_CAPABILITIES: ${SENSOR_CAPABILITIES}${FLOW_ENV}${FLOW_PORTS}
    volumes:
      - ${RUN_DIR}/certs/readers/sensor-net/sensor-net.crt:/certs/sensor-net.crt:ro
      - ${RUN_DIR}/certs/readers/sensor-net/sensor-net.key:/certs/sensor-net.key:ro
      - ${RUN_DIR}/certs/readers/sensor-net/ca.crt:/certs/ca.crt:ro
      - ${RUN_DIR}/snmp-sensor/community:/run/poc-snmp/community:ro
  sensor-infra:
    volumes:
      - ${RUN_DIR}/certs/readers/sensor-infra/sensor-infra.crt:/certs/sensor-infra.crt:ro
      - ${RUN_DIR}/certs/readers/sensor-infra/sensor-infra.key:/certs/sensor-infra.key:ro
      - ${RUN_DIR}/certs/readers/sensor-infra/ca.crt:/certs/ca.crt:ro
  keycloak:
    volumes:
      - ${RUN_DIR}/keycloak/server/poc-lab-realm.json:/opt/keycloak/data/import/poc-lab-realm.json:ro
      - ${RUN_DIR}/keycloak/server/keycloak.crt:/run/poc-keycloak/keycloak.crt:ro
      - ${RUN_DIR}/keycloak/server/keycloak.key:/run/poc-keycloak/keycloak.key:ro
  simulator:
    environment:
      POC_DEVICE_ID: D01
      POC_SNMP_PORT: "1161"
      POC_CREDENTIALS_FILE: /run/poc/credentials.json
    volumes:
      - ${RUN_DIR}/sim/sim-creds.json:/run/poc/credentials.json:ro
EOF
  if [[ -n "${ncm_sim_override:-}" ]]; then
    printf '%s\n' "$ncm_sim_override" >> "$OVERRIDE_FILE"
  fi
  state_volumes_override >> "$OVERRIDE_FILE"
  chmod 0600 "$OVERRIDE_FILE"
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

response_has_observations() {
  local raw_resp="$1" expected_entity="$2" expected_metric="$3"
  docker run -i --rm --pull=never --network none --read-only \
    -e EXPECTED_ENTITY="$expected_entity" -e EXPECTED_METRIC="$expected_metric" \
    "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
if idx >= 0:
    status = raw[idx + len(marker):].strip().splitlines()[0]
    if status != "200":
        sys.exit(1)
    body = raw[:idx]
else:
    body = raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(doc, dict):
    sys.exit(1)
if str(doc.get("observationState") or "").upper() == "NO_DATA":
    sys.exit(1)
if str(doc.get("entityId") or "") != os.environ["EXPECTED_ENTITY"]:
    sys.exit(1)
if str(doc.get("metricId") or "") != os.environ["EXPECTED_METRIC"]:
    sys.exit(1)
obs = doc.get("observations")
if not isinstance(obs, list) or len(obs) == 0:
    sys.exit(1)
print(len(obs))
' <<<"$raw_resp" 2>/dev/null
}

flow_response_has_items() {
  local raw_resp="$1"
  docker run -i --rm --pull=never --network none --read-only \
    "$PY_IMAGE" python3 -B -c '
import json, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
if idx >= 0:
    status = raw[idx + len(marker):].strip().splitlines()[0]
    if status != "200":
        sys.exit(1)
    body = raw[:idx]
else:
    body = raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(doc, dict):
    sys.exit(1)
for key in ("items", "talkers", "rows", "records"):
    val = doc.get(key)
    if isinstance(val, list) and len(val) > 0:
        print(len(val))
        sys.exit(0)
sys.exit(1)
' <<<"$raw_resp" 2>/dev/null
}

response_classify_icmp_observations() {
  local raw_resp="$1" expected_entity="$2" expected_metric="$3"
  EXPECTED_ENTITY="$expected_entity" EXPECTED_METRIC="$expected_metric" \
  docker run -i --rm --pull=never --network none --read-only \
    -e "EXPECTED_ENTITY=${expected_entity}" \
    -e "EXPECTED_METRIC=${expected_metric}" \
    "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
if idx >= 0:
    status = raw[idx + len(marker):].strip().splitlines()[0]
    if status != "200":
        sys.exit(1)
    body = raw[:idx]
else:
    body = raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(doc, dict):
    sys.exit(1)
if str(doc.get("entityId") or "") != os.environ["EXPECTED_ENTITY"]:
    sys.exit(1)
if str(doc.get("metricId") or "") != os.environ["EXPECTED_METRIC"]:
    sys.exit(1)
obs = doc.get("observations")
if not isinstance(obs, list):
    sys.exit(1)
state = str(doc.get("observationState") or "").upper()
if len(obs) == 0:
    print("EMPTY 0")
    sys.exit(0)
if state == "NO_DATA":
    sys.exit(1)
print(f"OK {len(obs)}")
' <<<"$raw_resp" 2>/dev/null
}

response_classify_icmp_packet_loss() {
  local raw_resp="$1" expected_entity="$2"
  docker run -i --rm --pull=never --network none --read-only \
    -e "EXPECTED_ENTITY=${expected_entity}" \
    "$PY_IMAGE" python3 -B -c '
import json, math, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
if idx >= 0:
    status = raw[idx + len(marker):].strip().splitlines()[0]
    if status != "200":
        sys.exit(1)
    body = raw[:idx]
else:
    body = raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(doc, dict):
    sys.exit(1)
if str(doc.get("entityId") or "") != os.environ["EXPECTED_ENTITY"]:
    sys.exit(1)
if str(doc.get("metricId") or "") != "icmp.packet_loss_pct":
    sys.exit(1)
obs = doc.get("observations")
if not isinstance(obs, list):
    sys.exit(1)
state = str(doc.get("observationState") or "").upper()
if len(obs) == 0:
    print("EMPTY 0")
    sys.exit(0)
if state == "NO_DATA":
    sys.exit(1)
has_below_100 = False
for item in obs:
    if not isinstance(item, dict):
        sys.exit(1)
    val = item.get("value")
    if isinstance(val, bool) or not isinstance(val, (int, float)):
        sys.exit(1)
    fval = float(val)
    if not math.isfinite(fval):
        sys.exit(1)
    if 0.0 <= fval < 100.0:
        has_below_100 = True
if not has_below_100:
    print(f"HIGH_LOSS {len(obs)}")
    sys.exit(0)
print(f"OK {len(obs)}")
' <<<"$raw_resp" 2>/dev/null
}

response_is_valid_alert_page() {
  local raw_resp="$1" expected_page="${2:-1}"
  docker run -i --rm --pull=never --network none --read-only \
    -e "EXPECTED_PAGE=${expected_page}" \
    "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
if idx >= 0:
    status = raw[idx + len(marker):].strip().splitlines()[0]
    if status != "200":
        sys.exit(1)
    body = raw[:idx]
else:
    body = raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(doc, dict):
    sys.exit(1)
expected_page = int(os.environ.get("EXPECTED_PAGE", "1"))
items = doc.get("items")
page = doc.get("page")
if not isinstance(items, list):
    sys.exit(1)
if isinstance(page, bool) or not isinstance(page, int) or page != expected_page:
    sys.exit(1)
if "total" not in doc:
    sys.exit(1)
total = doc.get("total")
if isinstance(total, bool) or not isinstance(total, int) or total < len(items):
    sys.exit(1)
print(f"{total} {len(items)}")
' <<<"$raw_resp" 2>/dev/null
}

sanitize_api_error_summary() {
  local raw_resp="$1"
  docker run -i --rm --pull=never --network none --read-only \
    "$PY_IMAGE" python3 -B -c '
import json, re, sys
SAFE_TOKEN = re.compile(r"^[A-Z][A-Z0-9_]{1,47}$")
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
status_raw = raw[idx + len(marker):].strip().splitlines()[0] if idx >= 0 else ""
status = status_raw if re.fullmatch(r"[0-9]{3}", status_raw) else "err"
body = raw[:idx] if idx >= 0 else raw
summary = f"HTTP={status}"
try:
    doc = json.loads(body)
except Exception:
    doc = None
if isinstance(doc, dict):
    parts = [summary]
    for key in ("code", "observationState"):
        val = doc.get(key)
        if isinstance(val, str) and SAFE_TOKEN.fullmatch(val):
            parts.append(f"{key}={val}")
    print(" ".join(parts))
else:
    print(f"{summary} non_json_or_empty")
' <<<"$raw_resp" 2>/dev/null || printf 'HTTP=err\n'
}

check_response_validators_offline() {
  local test_entity="11111111-1111-1111-1111-111111111111"
  local test_metric=".1.3.6.1.2.1.31.1.1.1.6.1"
  local obs_good obs_empty obs_wrong_entity flow_good flow_empty obs_count flow_count
  obs_good="$(printf '{"tenantId":"018f0e0a-0000-7000-8000-000000000001","entityId":"%s","metricId":"%s","valueKind":"COUNTER64","observationState":"OK","observations":[{"observedAt":"2026-12-28T00:00:00Z","value":42}],"truncated":false}\nHTTP_CODE=200\n' "$test_entity" "$test_metric")"
  obs_empty="$(printf '{"tenantId":"018f0e0a-0000-7000-8000-000000000001","entityId":"%s","metricId":"%s","valueKind":"COUNTER64","observationState":"NO_DATA","observations":[],"truncated":false}\nHTTP_CODE=200\n' "$test_entity" "$test_metric")"
  obs_wrong_entity="$(printf '{"tenantId":"018f0e0a-0000-7000-8000-000000000001","entityId":"22222222-2222-2222-2222-222222222222","metricId":"%s","valueKind":"COUNTER64","observationState":"OK","observations":[{"observedAt":"2026-12-28T00:00:00Z","value":42}],"truncated":false}\nHTTP_CODE=200\n' "$test_metric")"
  flow_good="$(printf '{"items":[{"srcIp":"198.51.100.10","bytes":15000}],"truncated":false}\nHTTP_CODE=200\n')"
  flow_empty="$(printf '{"items":[],"truncated":false}\nHTTP_CODE=200\n')"

  obs_count="$(response_has_observations "$obs_good" "$test_entity" "$test_metric" || true)"
  [[ "$obs_count" == "1" ]] || { echo "FAIL: obs_good returned '${obs_count}'"; return 1; }
  if response_has_observations "$obs_empty" "$test_entity" "$test_metric" >/dev/null 2>&1; then
    echo "FAIL: obs_empty unexpectedly passed"; return 1
  fi
  if response_has_observations "$obs_wrong_entity" "$test_entity" "$test_metric" >/dev/null 2>&1; then
    echo "FAIL: obs_wrong_entity unexpectedly passed"; return 1
  fi
  flow_count="$(flow_response_has_items "$flow_good" || true)"
  [[ "$flow_count" == "1" ]] || { echo "FAIL: flow_good returned '${flow_count}'"; return 1; }
  if flow_response_has_items "$flow_empty" >/dev/null 2>&1; then
    echo "FAIL: flow_empty unexpectedly passed"; return 1
  fi
  echo "RESPONSE_VALIDATORS_OK obs=1/0 flow=1/0"
}

verify_ncm_prerequisites() {
  if [[ "${ENABLE_NCM:-1}" == "1" ]]; then
    if [[ ! -f "${REPO_ROOT}/core/src/main/java/com/platform/core/api/NcmController.java" \
       || ! -f "${REPO_ROOT}/core/src/main/resources/db/migrations/V023__ncm_config_backup.sql" ]]; then
      echo "FATAL: STAGE1_ENABLE_NCM=1 requires NCM v1 (#505/#507/#508) in REPO_ROOT; set STAGE1_ENABLE_NCM=0 to skip NCM steps" >&2
      return 2
    fi
  fi
  return 0
}

verify_smoke_go_authorization() {
  verify_ncm_prerequisites || return $?
  if [[ ! "$SMOKE_GO_ID" =~ ^[0-9]{6,15}$ ]]; then
    echo "FATAL: live smoke run refused without explicit Lead SMOKE GO comment id (--smoke-go <id> or STAGE1_SMOKE_GO_COMMENT)" >&2
    return 2
  fi
  command -v gh >/dev/null 2>&1 || {
    echo "FATAL: gh CLI is required to verify Lead SMOKE GO comment and prerequisite branch/merge state" >&2
    return 2
  }
  local comment_json local_head
  comment_json="$(gh api "repos/gagandsm-max/platform/issues/comments/${SMOKE_GO_ID}" 2>/dev/null || true)"
  local_head="$(git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null || true)"
  [[ -n "$comment_json" ]] || {
    echo "FATAL: failed to load GitHub comment ${SMOKE_GO_ID}" >&2
    return 2
  }

  local gate_json
  gate_json="$(gh api graphql -f query='{ repository(owner:"gagandsm-max",name:"platform") { defaultBranchRef{target{oid}} issue(number:391){comments(last:25){nodes{author{login} body}}} p496: pullRequest(number:496){state headRefOid mergedAt} p499: pullRequest(number:499){state headRefOid mergedAt comments(last:25){nodes{author{login} body}} reviews(last:20){nodes{author{login} state body commit{oid}}} commits(last:1){nodes{commit{statusCheckRollup{contexts(first:10){nodes{... on CheckRun{name status conclusion}}}}}}}} } }' 2>/dev/null || true)"
  [[ -n "$gate_json" ]] || {
    echo "FATAL: failed to query PR #496/#499 merge and CI prerequisites from GitHub" >&2
    return 2
  }

  local created_at later_comments
  created_at="$(gh api "repos/gagandsm-max/platform/issues/comments/${SMOKE_GO_ID}" --jq '.created_at' 2>/dev/null || true)"
  [[ "$created_at" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || {
    echo "FATAL: SMOKE GO comment has no valid creation time" >&2
    return 2
  }
  if ! later_comments="$(gh api --paginate "repos/gagandsm-max/platform/issues/391/comments?per_page=100&since=${created_at}" --jq '[.[] | select(.user.login == "gagandsm-max") | select(.body | startswith("# Lead Note")) | [.id, .body]] | .[] | @json' 2>/dev/null)"; then
    echo "FATAL: failed to load later Lead Notes from #391" >&2
    return 2
  fi

  local auth_out
  auth_out="$(docker run -i --rm --pull=never --network none --read-only \
    -e LOCAL_HEAD="$local_head" \
    -e COMMENT_JSON="$comment_json" \
    -e LATER_COMMENTS="$later_comments" \
    -e GATE_JSON="$gate_json" \
    "$PY_IMAGE" python3 -B - <<'PY'
import json, os, re, sys

comment = json.loads(os.environ["COMMENT_JSON"])
gate = json.loads(os.environ["GATE_JSON"])["data"]["repository"]
local_head = os.environ.get("LOCAL_HEAD", "")

issue_url = str(comment.get("issue_url") or "")
author = str((comment.get("user") or {}).get("login") or "")
body = str(comment.get("body") or "")

if not issue_url.endswith("/issues/391"):
    print(f"FATAL: comment is not on issue #391 (got {issue_url!r})", file=sys.stderr)
    sys.exit(2)
if author != "gagandsm-max":
    print(f"FATAL: SMOKE GO comment author {author!r} is not Lead author 'gagandsm-max'", file=sys.stderr)
    sys.exit(2)
if not re.search(r"(?m)^#\s+Lead Note\s+[0-9]+\b", body):
    print("FATAL: authorized comment is not a Lead Note on #391", file=sys.stderr)
    sys.exit(2)
def smoke_revoked(text):
    negative = re.compile(
        r"(?i)\b(?:revok(?:e|ed|es)|withdraw(?:n|s)?|withdrew|cancel(?:led|ed|s)?|"
        r"suspend(?:ed|s)?|supersed(?:e|ed|es)|denied|refused|expired|"
        r"no\s+longer|not\s+(?:yet\s+)?(?:issued|in\s+force|active|valid|approved|authorized)|"
        r"on\s+hold|invalid)\b"
    )
    for line in text.splitlines():
        for sentence in re.split(r"[.;!?]+", line):
            if re.search(r"(?i)\bSMOKE\s+GO\b", sentence) and negative.search(sentence):
                return True
            if re.search(r"(?i)\b(?:do\s+not|don't|must\s+not|stop)\s+(?:start|run|rerun)(?:ing)?\s+(?:the\s+)?(?:isolated\s+)?(?:lab|smoke)\b", sentence):
                return True
    return False

if smoke_revoked(body):
    print("FATAL: Lead Note revokes or withholds SMOKE GO authorization", file=sys.stderr)
    sys.exit(2)

try:
    for raw in os.environ.get("LATER_COMMENTS", "").splitlines():
        if not raw.strip():
            continue
        later_id, later_body = json.loads(raw)
        if int(later_id) > int(comment["id"]) and smoke_revoked(str(later_body)):
            print(f"FATAL: later Lead Note {later_id} revokes or withholds SMOKE GO authorization", file=sys.stderr)
            sys.exit(2)
except (ValueError, TypeError, KeyError):
    print("FATAL: could not verify later Lead Notes", file=sys.stderr)
    sys.exit(2)

has_positive_go = bool(
    re.search(r"(?m)^(?:#+\s*)?(?:R[0-9]+\s+)?SMOKE GO\b(?!.*\bis not issued\b)", body)
    or re.search(r"\bSMOKE GO is in force\b", body)
)
if not has_positive_go:
    print("FATAL: Lead Note does not contain an active SMOKE GO authorization", file=sys.stderr)
    sys.exit(2)

p496 = gate["p496"]
p499 = gate["p499"]
both_merged = bool(p496.get("mergedAt") and p499.get("mergedAt"))
if both_merged:
    main_head = ((gate.get("defaultBranchRef") or {}).get("target") or {}).get("oid") or ""
    head_496 = p496.get("headRefOid") or ""
    head_499 = p499.get("headRefOid") or ""
    print(f"MERGED_MAIN {main_head} {head_496} {head_499}")
    sys.exit(0)

# Lead Note 50 R3 / Note 52 R3: run from the exact #499 head once CI is 4/4 and Claude CLI or Cursor APPROVEs at that exact head.
head_499 = p499.get("headRefOid") or ""
if p499.get("state") != "OPEN" or not local_head or local_head != head_499:
    print(
        f"FATAL: #496/#499 are not both merged and local HEAD {local_head!r} != #499 head {head_499!r} (Note 50 R3)",
        file=sys.stderr,
    )
    sys.exit(2)

contexts = (((p499.get("commits") or {}).get("nodes") or [{}])[0].get("commit") or {}).get("statusCheckRollup", {}).get("contexts", {}).get("nodes", [])
if len(contexts) < 4 or any(c.get("status") != "COMPLETED" or c.get("conclusion") != "SUCCESS" for c in contexts):
    print(f"FATAL: #499 CI is not 4/4 SUCCESS at {head_499}", file=sys.stderr)
    sys.exit(2)

reviewer_tags = ("[claude-cli-authored]", "[cursor-authored]")
verdicts = {}
all_comments = list((p499.get("comments") or {}).get("nodes", [])) + list(((gate.get("issue") or {}).get("comments") or {}).get("nodes", []))
for c in all_comments:
    cauthor = (c.get("author") or {}).get("login")
    cbody = c.get("body") or ""
    if cauthor != "gagandsm-max":
        continue
    tag = next((t for t in reviewer_tags if t in cbody), None)
    if tag is None:
        continue
    if head_499 not in cbody:
        continue
    if re.search(r"\b(?:CHANGES_REQUESTED|REJECT|withdraw(?:n)?|withdrew|cannot\s+APPROVE|not\s+APPROVE)\b", cbody, re.IGNORECASE):
        verdicts[tag] = False
    elif re.search(r"(?m)(?:^|[—:\s*])APPROVE(?:\*\*|\b)", cbody):
        verdicts[tag] = True

for rev in (p499.get("reviews") or {}).get("nodes", []):
    rcommit = ((rev.get("commit") or {}).get("oid")) or ""
    rbody = rev.get("body") or ""
    rtag = next((t for t in reviewer_tags if t in rbody), "github-review")
    if rcommit == head_499:
        if rev.get("state") == "APPROVED":
            verdicts[rtag] = True
        elif rev.get("state") == "CHANGES_REQUESTED":
            verdicts[rtag] = False

approved = any(verdicts.values())
if not approved:
    print(f"FATAL: #499 exact head {head_499} lacks Claude CLI or Cursor APPROVE verdict (Lead Note 52 R3)", file=sys.stderr)
    sys.exit(2)

print(f"PR499_R3_BRANCH {head_499}")
PY
)" || return $?

  if [[ "$auth_out" == MERGED_MAIN* ]]; then
    read -r _ main_sha head_496 head_499 <<<"$auth_out"
    if [[ -z "$local_head" || -z "$main_sha" || "$local_head" != "$main_sha" ]]; then
      echo "FATAL: local HEAD ${local_head:-unset} does not match current main ${main_sha:-unset}" >&2
      return 2
    fi
    echo "SMOKE_AUTH=MERGED_MAIN main=${main_sha} head=${local_head}"
  else
    echo "SMOKE_AUTH=${auth_out}"
  fi
}

# Step 0: Isolation and preflight
echo "== Stage 1 Smoke (${MODE}) :: project=${PROJECT_NAME} (protected=${PROTECTED_PROJECT} untouched) =="

if [[ "${COMPOSE_PROJECT_NAME:-}" == "$PROTECTED_PROJECT" ]]; then
  echo "FATAL: COMPOSE_PROJECT_NAME points at protected stack ${PROTECTED_PROJECT}" >&2
  exit 2
fi

if ! docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=64m \
  -v "${REPO_ROOT}:/work:ro" -w /work "$PY_IMAGE" \
  python3 -B tests/poc_lab_isolated/check_isolation.py --project-name "$PROJECT_NAME"; then
  record_fail "step0_isolation" "check_isolation.py failed on compose.poc-lab.yaml"
  exit 1
fi
record_pass "step0_isolation" "compose.poc-lab.yaml passed all isolation and @sha256 pin checks"

if [[ "$MODE" == "run" ]]; then
  verify_smoke_go_authorization
  mkdir -p "$(dirname "$LOCK_FILE")"
  [ -e "$LOCK_FILE" ] || : >> "$LOCK_FILE"
  exec {poc_lock_fd}<"$LOCK_FILE"
  if ! flock -n "$poc_lock_fd"; then
    echo "FATAL: canonical lab lock busy: ${LOCK_FILE}" >&2
    exit 2
  fi
  if ! existing_lab="$(docker ps -a --filter "label=com.docker.compose.project=${PROJECT_NAME}" --format '{{.ID}}:{{.Names}}')"; then
    echo "FATAL: failed checking existing containers for project ${PROJECT_NAME}" >&2
    exit 2
  fi
  if [[ -n "$existing_lab" ]]; then
    echo "FATAL: pre-existing ${PROJECT_NAME} containers found; refusing to adopt or remove another run's stack" >&2
    exit 2
  fi
fi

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
  if [[ "$ENABLE_BROWSER" == "1" ]]; then
    printf '%s\n' "$BROWSER_IMAGE"
  fi
)
if (( ${#missing_imgs[@]} > 0 )); then
  record_fail "step0_local_images" "missing local pinned images: ${missing_imgs[*]}"
  exit 1
fi
record_pass "step0_local_images" "all 12 service digests + required helper digests present locally"

if [[ "$MODE" == "preflight" ]]; then
  flow_chk="$(check_flow_builders_offline)"
  if [[ "$flow_chk" != FLOW_BUILDERS_OK* ]]; then
    record_fail "step0_flow_builders" "flow builder self-check produced unexpected output: ${flow_chk}"
    exit 1
  fi
  record_pass "step0_flow_builders" "$flow_chk"
  resp_chk="$(check_response_validators_offline)"
  if [[ "$resp_chk" != RESPONSE_VALIDATORS_OK* ]]; then
    record_fail "step0_response_validators" "response validator self-check failed: ${resp_chk}"
    exit 1
  fi
  record_pass "step0_response_validators" "$resp_chk"
  if [[ "$ENABLE_BROWSER" == "1" ]]; then
    if [[ ! -f "${SCRIPT_DIR}/browser_check.mjs" ]] || ! docker run --rm --pull=never --network none --read-only \
      --user "$(id -u):$(id -g)" -v "${SCRIPT_DIR}/browser_check.mjs:/work/browser_check.mjs:ro" \
      "$BROWSER_IMAGE" node --check /work/browser_check.mjs >/dev/null 2>&1; then
      record_fail "step0_browser_harness" "browser_check.mjs missing or failed node --check"
      exit 1
    fi
    record_pass "step0_browser_harness" "browser_check.mjs syntax verified under pinned non-root Playwright image"
  fi
  echo "PREFLIGHT_OK (nothing started)"
  exit 0
fi

# Live execution continues under verified SMOKE GO and held canonical lab lock

# Ensure protected stack containers were not disturbed and remain separate (fail closed on inspect failure)
if ! protected_before="$(docker ps --filter "label=com.docker.compose.project=${PROTECTED_PROJECT}" --format '{{.ID}}:{{.Names}}' | sort)"; then
  echo "FATAL: failed inspecting protected stack ${PROTECTED_PROJECT}" >&2
  exit 2
fi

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

if ! bash "${REPO_ROOT}/tests/poc_lab_isolated/prepare_operator_login.sh" \
     "${RUN_DIR}/certs" "${RUN_DIR}/keycloak" "$ENV_FILE" >"${RUN_DIR}/keycloak-prepare.log" 2>&1; then
  record_fail "step0_operator_prepare" "could not prepare per-run Keycloak realm and certificate" "$(tail -n 20 "${RUN_DIR}/keycloak-prepare.log")"
  exit 1
fi
docker run --rm --pull=never --network none -v "${RUN_DIR}/keycloak/server:/server" "$ALPINE_IMAGE" \
  sh -c 'chown 1000:0 /server/poc-lab-realm.json /server/keycloak.crt /server/keycloak.key' >/dev/null
# Empty files make authenticated requests fail closed if token acquisition fails.
: > "${RUN_DIR}/keycloak/client/operator-auth.conf"
: > "${RUN_DIR}/keycloak/client/denied-auth.conf"
chmod 0600 "${RUN_DIR}/keycloak/client/"*-auth.conf
record_pass "step0_operator_prepare" "per-run Keycloak realm and TLS certificate prepared outside Git"

# STEP 1: Start isolated stack (no build, no pull); mark ownership only now.
STACK_OWNED=1
if ! docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" \
  -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" up -d --no-build >"${RUN_DIR}/up.log" 2>&1; then
  up_tail="$(tail -n 35 "${RUN_DIR}/up.log" 2>&1 || true)"
  svc_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 2>&1 || true)"
  record_fail "step1_stack_up" "docker compose up failed" "${up_tail}"$'\n'"${svc_logs}"
else
  deadline=$(( $(date +%s) + WAIT_HEALTH_SECONDS ))
  all_up=0
  while (( $(date +%s) < deadline )); do
    ps_table="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -a --format '{{.Service}}|{{.State}}|{{.Health}}')"
    bad="$(printf '%s\n' "$ps_table" | grep -Ev '^(clickhouse-migrate\|exited\|)|.*\|running\|healthy$|simulator\|running\|' || true)"
    exited_nonzero="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -a --format '{{.Service}}|{{.State}}|{{.Status}}' | grep -E '\|exited\|' | grep -v 'Exited (0)' || true)"
    actual_services="$(printf '%s\n' "$ps_table" | cut -d'|' -f1 | LC_ALL=C sort)"
    expected_list=(analytics clickhouse clickhouse-migrate core kafka keycloak postgres sensor-infra sensor-net simulator ui valkey)
    if [[ "$ENABLE_NCM" == "1" ]]; then
      expected_list+=(sim-ssh-01)
    fi
    expected_services="$(printf '%s\n' "${expected_list[@]}" | LC_ALL=C sort)"
    if [[ "$actual_services" == "$expected_services" && -z "$bad" && -z "$exited_nonzero" ]]; then
      all_up=1
      break
    fi
    sleep 3
  done

  ps_final="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -a --format '{{.Service}}|{{.State}}|{{.Health}}|{{.Status}}')"
  if (( all_up == 1 )); then
    record_pass "step1_stack_health" "all ${#expected_list[@]} isolated poc-lab services running/healthy"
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
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt "https://core:8443/api/v1/version" 2>&1 || true)"
core_http="$(printf '%s\n' "$core_ver_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
if [[ "$core_http" == "200" ]]; then
  record_pass "step2_core_probe" "Core HTTPS /api/v1/version returned 200 (no runtime licence blocker on main; LicenceController absent in core/src/main)"
else
  core_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 core 2>&1 || true)"
  record_fail "step2_core_probe" "Core /api/v1/version HTTP=${core_http:-err}" "${core_ver_resp}"$'\n'"${core_logs}"
fi

# STEP 3: UI HTTPS & Nginx proxy check (inside poc-lab-net, verified with generated lab CA)
ui_root_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt "https://ui:443/" 2>&1 || true)"
ui_api_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
  "$CURL_IMAGE" \
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt "https://ui:443/api/v1/version" 2>&1 || true)"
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
# Desired state: HTTP 200 means configuration was published; HTTP 204 is normal
# when Core has not published any desired state yet. Other statuses fail.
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
if [[ "$sensor_status_code" == "200" && ( "$sensor_ds_code" == "200" || "$sensor_ds_code" == "204" ) ]]; then
  enrolled_id="$(printf '%s\n' "$sensor_status_resp" | sed -n 's/.*"sensor_identity"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
  if [[ "$enrolled_id" != "sensor-net-01" ]]; then
    record_fail "step4_sensor_enrolment" "mTLS status succeeded (desired-state HTTP=${sensor_ds_code}) but sensor_identity=${enrolled_id:-missing}; expected sensor-net-01" "$sensor_status_resp"$'\n'"$sensor_ds_resp"$'\n'"$sensor_net_logs"
    record_defect "3" "core/src/main/java/com/platform/core/sensorcontrol/DevSensorEnrollmentBootstrap.java vs tests/poc_lab_isolated/compose.poc-lab.yaml" \
      "Core-enrolled Sensor identity does not match the lab network Sensor identity sensor-net-01" \
      "Check the lab Sensor certificate and development enrolment binding"
  elif [[ "$sensor_ds_code" == "204" ]]; then
    record_pass "step4_sensor_enrolment" "sensor-net mTLS status=200 desired-state=204 (normal: no desired state published yet) sensor_identity=${enrolled_id}"
  else
    record_pass "step4_sensor_enrolment" "sensor-net mTLS status=200 desired-state=200 sensor_identity=${enrolled_id}"
  fi
else
  core_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 core 2>&1 || true)"
  record_fail "step4_sensor_enrolment" "status HTTP=${sensor_status_code:-err}, desired-state HTTP=${sensor_ds_code:-err}" "${sensor_status_resp}"$'\n'"${sensor_ds_resp}"$'\n'"${sensor_net_logs}"$'\n'"${core_logs}"
fi

# STEP 4a: Operator login through the lab OpenID Connect provider
obtain_lab_token() {
  local who="$1"
  docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
    --user "$(id -u):$(id -g)" \
    -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
    -v "${RUN_DIR}/keycloak/client/${who}.conf:/client/token.conf:ro" \
    "$CURL_IMAGE" \
    -sS --fail --max-time 15 --cacert /certs/ca.crt -K /client/token.conf \
    "https://keycloak:8443/realms/poc-lab/protocol/openid-connect/token" 2>/dev/null \
  | python3 -B -c '
import json, os, re, sys
dest = sys.argv[1]
try:
    data = json.load(sys.stdin)
    token = data["access_token"]
    if data.get("token_type", "").lower() != "bearer" or not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token):
        raise ValueError("invalid token response")
    fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write("header = \"Authorization: Bearer %s\"\n" % token)
except Exception:
    sys.exit(1)
' "${RUN_DIR}/keycloak/client/${who}-auth.conf"
}

lab_auth_probe() {
  local who="$1" tenant="$2"
  local mounts=() curl_args=()
  if [[ "$who" != "anonymous" ]]; then
    mounts=(--user "$(id -u):$(id -g)" -v "${RUN_DIR}/keycloak/client/${who}-auth.conf:/client/auth.conf:ro")
    curl_args=(-K /client/auth.conf)
  fi
  docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
    -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" "${mounts[@]}" \
    "$CURL_IMAGE" -sS -o /dev/null -w '%{http_code}' --max-time 15 \
    --cacert /certs/ca.crt "${curl_args[@]}" \
    "https://core:8443/api/v1/tenants/${tenant}/entities" 2>/dev/null || true
}

if docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" \
    exec -T postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
    < "${REPO_ROOT}/tests/poc_lab_isolated/operator-directory.sql" >"${RUN_DIR}/operator-seed.log" 2>&1; then
  record_pass "step4a_operator_directory" "lab operator and denied identity provisioned in poc-lab Core directory"
else
  record_fail "step4a_operator_directory" "could not provision lab identity directory" "$(tail -n 20 "${RUN_DIR}/operator-seed.log")"
fi

if obtain_lab_token operator && obtain_lab_token denied; then
  operator_code="$(lab_auth_probe operator "$DEFAULT_TENANT_ID")"
  denied_code="$(lab_auth_probe denied "$DEFAULT_TENANT_ID")"
  anonymous_code="$(lab_auth_probe anonymous "$DEFAULT_TENANT_ID")"
  other_tenant_code="$(lab_auth_probe operator "018f0e0a-0000-7000-8000-0000000000ff")"
  if [[ "$operator_code" == "200" && "$denied_code" == "404" && "$anonymous_code" == "401" && "$other_tenant_code" == "404" ]]; then
    record_pass "step4a_operator_login" "operator=200, denied=404, anonymous=401, other tenant=404"
  else
    record_fail "step4a_operator_login" "operator=${operator_code}, denied=${denied_code}, anonymous=${anonymous_code}, other tenant=${other_tenant_code}"
  fi
else
  record_fail "step4a_operator_login" "Keycloak did not issue the expected lab tokens"
fi

# STEP 5: Register simulated SNMP device (D01) & ICMP target through Core API
reg_snmp_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
  -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
  --user "$(id -u):$(id -g)" \
  "$CURL_IMAGE" \
  -K /client/auth.conf \
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt -X POST \
  -H 'Content-Type: application/json' \
  -d '{"entityType":"NETWORK_DEVICE","displayName":"poc-sim-d01","lifecycleState":"ACTIVE"}' \
  "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities" 2>&1 || true)"
reg_icmp_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
  -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
  -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
  --user "$(id -u):$(id -g)" \
  "$CURL_IMAGE" \
  -K /client/auth.conf \
  -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt -X POST \
  -H 'Content-Type: application/json' \
  -d '{"entityType":"HOST","displayName":"poc-icmp-d10","lifecycleState":"ACTIVE"}' \
  "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities" 2>&1 || true)"
reg_code="$(printf '%s\n' "$reg_snmp_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
reg_icmp_code="$(printf '%s\n' "$reg_icmp_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
created_entity_id="$(printf '%s\n' "$reg_snmp_resp" | sed -n 's/.*"entityId"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
created_icmp_entity_id="$(printf '%s\n' "$reg_icmp_resp" | sed -n 's/.*"entityId"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
entity_registered=0
if [[ ( "$reg_code" == "201" || "$reg_code" == "200" ) && ( "$reg_icmp_code" == "201" || "$reg_icmp_code" == "200" ) && "$created_entity_id" =~ ^[0-9a-fA-F-]{36}$ && "$created_icmp_entity_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
  entity_registered=1
  record_pass "step5_register_targets" "SNMP & ICMP Entity POSTs succeeded (SNMP=${reg_code}, ICMP=${reg_icmp_code}, snmpEntityId=${created_entity_id}, icmpEntityId=${created_icmp_entity_id})"
else
  record_fail "step5_register_targets" "POST /api/v1/tenants/${DEFAULT_TENANT_ID}/entities SNMP=${reg_code:-err} ICMP=${reg_icmp_code:-err}" "$reg_snmp_resp"$'\n'"$reg_icmp_resp"
  if [[ "$reg_code" == "401" || "$reg_code" == "403" || "$reg_icmp_code" == "401" || "$reg_icmp_code" == "403" ]] \
    && printf '%s\n' "$reg_snmp_resp$reg_icmp_resp" | grep -qiE 'AUTH_REQUIRED|AUTH_TOKEN_INVALID|UNAUTHORIZED'; then
    record_defect "1" "core/src/main/resources/application.yml:91-101, HttpSecurityConfiguration.java:65-110, SecurityDirectoryConfiguration.java:21-52" \
      "Core rejected /api/v1/tenants/**/entities with 401 AUTH_REQUIRED (OIDC issuer-uri blank / no operator token flow in poc-lab)" \
      "Wire Stage 1 local auth / Keycloak dev OIDC or enable security directories & bootstrap Stage 1 operator token"
  fi
fi

# STEP 5a: Register the simulated SNMP and ICMP endpoints and publish bounded polling assignments.
poll_published=0
icmp_poll_published=0
if (( entity_registered == 1 )); then
  poll_operator_request() {
    local subpath="$1" method="$2" body="${3:-}"
    local body_args=()
    if [[ -n "$body" ]]; then
      body_args=(-H 'Content-Type: application/json' -d "$body")
    fi
    docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
      -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
      -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
      --user "$(id -u):$(id -g)" \
      "$CURL_IMAGE" -K /client/auth.conf \
      -sS -w '\nHTTP_CODE=%{http_code}\n' --max-time 15 --cacert /certs/ca.crt \
      -X "$method" "${body_args[@]}" \
      "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/${subpath}" 2>/dev/null || true
  }
  revoke_earlier_lab_poll_assignments() {
    local revoked_file="" revoked_seen=""
    if [[ "$MODE" == "run" && -n "${STATE_DIR:-}" ]]; then
      mkdir -p "$STATE_DIR"
      chmod 0700 "$STATE_DIR"
      revoked_file="${STATE_DIR}/lab-revoked-${STATE_SET:-g3}.ids"
      if [[ -f "$revoked_file" ]]; then
        revoked_seen="$(tr '\r' '\n' < "$revoked_file")"
      fi
    fi
    local ent_page=1 has_more=1 ent_resp ent_code ent_parsed old_id del_resp del_code
    while (( has_more == 1 && ent_page <= 50 )); do
      ent_resp="$(poll_operator_request "entities?page=${ent_page}&limit=200" GET)"
      ent_code="$(printf '%s\n' "$ent_resp" | awk -F= '/^HTTP_CODE=/{print $2}' | tail -n 1)"
      [[ "$ent_code" == "200" ]] || break
      ent_parsed="$(docker run -i --rm --pull=never --network none --read-only \
        -e "CURR_SNMP=${created_entity_id:-}" \
        -e "CURR_ICMP=${created_icmp_entity_id:-}" \
        -e "REVOKED_SEEN=${revoked_seen}" \
        "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
body = raw[:idx] if idx >= 0 else raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(doc, dict) or not isinstance(doc.get("items"), list):
    sys.exit(1)
skip = {os.environ.get("CURR_SNMP", ""), os.environ.get("CURR_ICMP", "")}
skip.update(x.strip() for x in os.environ.get("REVOKED_SEEN", "").splitlines() if x.strip())
print("MORE=" + ("1" if doc.get("hasMore") is True else "0"))
for item in doc["items"]:
    if not isinstance(item, dict):
        continue
    name = item.get("displayName")
    eid = str(item.get("entityId") or "")
    if name in ("poc-sim-d01", "poc-icmp-d10") and eid and eid not in skip:
        print(eid)
' <<<"$ent_resp" 2>/dev/null || true)"
      [[ -n "$ent_parsed" ]] || break
      has_more=0
      while IFS= read -r line; do
        if [[ "$line" == MORE=1 ]]; then
          has_more=1
        elif [[ "$line" == MORE=0 ]]; then
          has_more=0
        elif [[ "$line" =~ ^[0-9a-fA-F-]{36}$ ]]; then
          old_id="$line"
          del_resp="$(poll_operator_request "entities/${old_id}/poll-assignments" DELETE)"
          del_code="$(printf '%s\n' "$del_resp" | awk -F= '/^HTTP_CODE=/{print $2}' | tail -n 1)"
          if [[ -n "$revoked_file" && ( "$del_code" == "204" || "$del_code" == "200" || "$del_code" == "404" ) ]]; then
            umask 077
            printf '%s\n' "$old_id" >> "$revoked_file"
            chmod 0600 "$revoked_file"
          fi
        fi
      done <<< "$ent_parsed"
      ent_page=$((ent_page + 1))
    done
  }
  sim_cid="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -q simulator 2>/dev/null || true)"
  sim_ip=""
  if [[ -n "$sim_cid" ]]; then
    sim_ip="$(docker inspect -f '{{(index .NetworkSettings.Networks "poc-lab-net").IPAddress}}' "$sim_cid" 2>/dev/null || true)"
  fi
  if [[ "$sim_ip" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    revoke_earlier_lab_poll_assignments
    endpoint_resp="$(poll_operator_request "entities/${created_entity_id}/management-endpoints" POST "{\"addressType\":\"IPV4\",\"address\":\"${sim_ip}\",\"primary\":true}")"
    endpoint_code="$(printf '%s\n' "$endpoint_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
    poll_endpoint_id="$(printf '%s\n' "$endpoint_resp" | sed -n 's/.*"endpointId"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
    if [[ "$endpoint_code" == "201" && "$poll_endpoint_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
      poll_resp="$(poll_operator_request "entities/${created_entity_id}/poll-assignments" PUT "{\"sensorId\":\"sensor-net-01\",\"endpointId\":\"${poll_endpoint_id}\",\"protocol\":\"SNMP\",\"port\":1161}")"
      poll_code="$(printf '%s\n' "$poll_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
      if [[ "$poll_code" == "200" ]]; then
        poll_published=1
      fi
    fi

    icmp_endpoint_resp="$(poll_operator_request "entities/${created_icmp_entity_id}/management-endpoints" POST "{\"addressType\":\"IPV4\",\"address\":\"${sim_ip}\",\"primary\":true}")"
    icmp_endpoint_code="$(printf '%s\n' "$icmp_endpoint_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
    icmp_poll_endpoint_id="$(printf '%s\n' "$icmp_endpoint_resp" | sed -n 's/.*"endpointId"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1)"
    if [[ "$icmp_endpoint_code" == "201" && "$icmp_poll_endpoint_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
      icmp_poll_resp="$(poll_operator_request "entities/${created_icmp_entity_id}/poll-assignments" PUT "{\"sensorId\":\"sensor-net-01\",\"endpointId\":\"${icmp_poll_endpoint_id}\",\"protocol\":\"ICMP\",\"port\":0}")"
      icmp_poll_code="$(printf '%s\n' "$icmp_poll_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
      if [[ "$icmp_poll_code" == "200" ]]; then
        icmp_poll_published=1
      fi
    fi

    if (( poll_published == 1 && icmp_poll_published == 1 )); then
      record_pass "step5a_poll_assignment" "SNMP & ICMP endpoints registered and polling assignments published to sensor-net-01"
    else
      record_fail "step5a_poll_assignment" "SNMP endpoint=${endpoint_code:-err} poll=${poll_code:-err}; ICMP endpoint=${icmp_endpoint_code:-err} poll=${icmp_poll_code:-err}"
    fi
  else
    record_fail "step5a_poll_assignment" "simulator address on the isolated lab network is unavailable"
  fi
else
  record_fail "step5a_poll_assignment" "SNMP/ICMP entities were not registered"
fi

# STEP 6: Wait for entity-specific SNMP/ICMP polled metrics in Core / ClickHouse (rolling time window)
if ! obtain_lab_token operator; then
  record_fail "step6_operator_token" "could not renew the lab operator token"
fi
# AllowedMetricSelector & labPollOIDs permit IF-MIB ifOperStatus (.1.3.6.1.2.1.2.2.1.8.<ifIndex>, NUMERIC); simulator D01 exposes ifIndex=1.
METRIC_SELECTOR_OID=".1.3.6.1.2.1.2.2.1.8.1"
METRIC_VALUE_KIND="NUMERIC"
obs_from="$(date -u -d '1 hour ago' '+%Y-%m-%dT%H:%M:%SZ')"
obs_to="$(date -u -d '+1 hour' '+%Y-%m-%dT%H:%M:%SZ')"
query_entity_id="${created_entity_id:-00000000-0000-0000-0000-000000000001}"
obs_resp=""
obs_code=""
ch_metrics=""
obs_has_data=0

query_obs_once() {
  obs_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
    -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
    -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
    --user "$(id -u):$(id -g)" \
    "$CURL_IMAGE" \
    -K /client/auth.conf \
    -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt \
    "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/entities/${query_entity_id}/metric-observations?metricId=${METRIC_SELECTOR_OID}&valueKind=${METRIC_VALUE_KIND}&from=${obs_from}&to=${obs_to}" 2>&1 || true)"
  obs_code="$(printf '%s\n' "$obs_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
  if (( entity_registered == 1 )); then
    ch_metrics="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
      clickhouse-client --query "SELECT (SELECT count() FROM platform.metric_numeric_raw WHERE entity_id='${query_entity_id}' AND metric_id='${METRIC_SELECTOR_OID}'), (SELECT count() FROM platform.metric_counter_raw WHERE entity_id='${query_entity_id}' AND metric_id='${METRIC_SELECTOR_OID}')" 2>&1 || true)"
  else
    ch_metrics="entity_not_registered"
  fi
  if (( poll_published == 1 )) && [[ "$obs_code" == "200" && "$ch_metrics" =~ ^[0-9]+[[:space:]]+[0-9]+$ && "$ch_metrics" != $'0\t0' ]] \
    && response_has_observations "$obs_resp" "$query_entity_id" "$METRIC_SELECTOR_OID" >/dev/null; then
    obs_has_data=1
  fi
}

if (( entity_registered == 1 )); then
  m_deadline=$(( $(date +%s) + WAIT_METRICS_SECONDS ))
  while (( $(date +%s) < m_deadline )); do
    query_obs_once
    if (( obs_has_data == 1 )); then
      break
    fi
    sleep 3
  done
else
  query_obs_once
fi
if (( entity_registered == 1 && obs_has_data == 1 )); then
  record_pass "step6_polled_metrics" "entity=${query_entity_id} metric=${METRIC_SELECTOR_OID} (${METRIC_VALUE_KIND}) HTTP=200 with observations and ClickHouse entity rows=[${ch_metrics}]"
else
  record_fail "step6_polled_metrics" "entity=${query_entity_id} metric=${METRIC_SELECTOR_OID} (${METRIC_VALUE_KIND}) HTTP=${obs_code:-err}, ClickHouse entity counts=[${ch_metrics}]" "$obs_resp"$'\n'"$sensor_net_logs"
  if (( entity_registered == 1 )) && [[ "$obs_code" == "200" ]] \
    && ! response_has_observations "$obs_resp" "$query_entity_id" "$METRIC_SELECTOR_OID" >/dev/null; then
    record_defect "4" "core/src/main/java/com/platform/core/sensorcontrol/pollgrant/LabPollAssignmentService.java & sensor/cmd/sensor/lab_polling.go" \
      "Registered target returned HTTP 200 with zero entity-scoped observations within ${WAIT_METRICS_SECONDS}s" \
      "Check rebuilt Core and Sensor images, polling assignment, Sensor polling logs, and telemetry ingestion"
  fi
  emit_step6_diagnostics
fi

stage1_tenant_get() {
  local path_and_query="$1"
  docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
    -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
    -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
    --user "$(id -u):$(id -g)" \
    "$CURL_IMAGE" \
    -K /client/auth.conf \
    -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt \
    "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}${path_and_query}" 2>&1 || true
}

# STEP 6a: Read ICMP metric observations (icmp.evidence / NUMERIC) for a registered ping target
icmp_target_name="poc-icmp-d10"
for sim_ping_svc in sim-icmp-01 sim-icmp-02 sim-icmp-03; do
  if [[ -n "$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -q "$sim_ping_svc" 2>/dev/null || true)" ]]; then
    icmp_target_name="$sim_ping_svc"
    break
  fi
done
icmp_query_entity="${created_icmp_entity_id:-00000000-0000-0000-0000-000000000000}"
icmp_obs_resp=""
icmp_obs_code="000"
icmp_obs_state="INVALID"
icmp_obs_count="0"
icmp_loss_resp=""
icmp_loss_code="000"
icmp_loss_state="INVALID"
icmp_loss_count="0"
ch_icmp="0"
icmp_has_data=0
query_icmp_obs_once() {
  icmp_obs_resp="$(stage1_tenant_get "/entities/${icmp_query_entity}/metric-observations?metricId=icmp.evidence&valueKind=NUMERIC&from=${obs_from}&to=${obs_to}&limit=10")"
  icmp_obs_code="$(printf '%s\n' "$icmp_obs_resp" | awk -F= '/^HTTP_CODE=/{print $2}' | tail -n 1)"
  icmp_loss_resp="$(stage1_tenant_get "/entities/${icmp_query_entity}/metric-observations?metricId=icmp.packet_loss_pct&valueKind=NUMERIC&from=${obs_from}&to=${obs_to}&limit=10")"
  icmp_loss_code="$(printf '%s\n' "$icmp_loss_resp" | awk -F= '/^HTTP_CODE=/{print $2}' | tail -n 1)"
  if [[ "$icmp_query_entity" =~ ^[0-9a-fA-F-]{36}$ ]]; then
    ch_icmp="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
      clickhouse-client --query "SELECT count() FROM platform.metric_numeric_raw WHERE entity_id = '${icmp_query_entity}' AND metric_id = 'icmp.evidence'" 2>&1 | tr '\r\n' ' ' | sed 's/[[:space:]]*$//' || echo 'err')"
  fi
  local cls loss_cls
  cls="$(response_classify_icmp_observations "$icmp_obs_resp" "$icmp_query_entity" "icmp.evidence" || true)"
  if [[ "$icmp_obs_code" == "200" && "$cls" =~ ^(OK|EMPTY)[[:space:]]+([0-9]+)$ ]]; then
    icmp_obs_state="${BASH_REMATCH[1]}"
    icmp_obs_count="${BASH_REMATCH[2]}"
  else
    icmp_obs_state="INVALID"
    icmp_obs_count="0"
  fi
  loss_cls="$(response_classify_icmp_packet_loss "$icmp_loss_resp" "$icmp_query_entity" || true)"
  if [[ "$icmp_loss_code" == "200" && "$loss_cls" =~ ^(OK|EMPTY|HIGH_LOSS)[[:space:]]+([0-9]+)$ ]]; then
    icmp_loss_state="${BASH_REMATCH[1]}"
    icmp_loss_count="${BASH_REMATCH[2]}"
  else
    icmp_loss_state="INVALID"
    icmp_loss_count="0"
  fi
  if [[ "$icmp_obs_state" == "OK" && "$icmp_obs_count" -gt 0 && "$icmp_loss_state" == "OK" && "$icmp_loss_count" -gt 0 && "$ch_icmp" =~ ^[1-9][0-9]*$ ]]; then
    icmp_has_data=1
  fi
}
if (( entity_registered == 1 )) && [[ "$icmp_query_entity" =~ ^[0-9a-fA-F-]{36}$ ]]; then
  icmp_deadline=$(( $(date +%s) + WAIT_ICMP_SECONDS ))
  while true; do
    query_icmp_obs_once
    if (( icmp_has_data == 1 )) || (( $(date +%s) >= icmp_deadline )); then
      break
    fi
    sleep 1
  done
else
  query_icmp_obs_once
fi
if (( entity_registered == 1 && icmp_has_data == 1 )); then
  record_pass "step6a_icmp_metrics" "target=${icmp_target_name} entity=${icmp_query_entity} metric=icmp.evidence (NUMERIC) HTTP=200 observations=${icmp_obs_count} packet_loss_pct<100 (${icmp_loss_count}) ClickHouse=[${ch_icmp}]"
else
  icmp_err_summary="$(sanitize_api_error_summary "$icmp_obs_resp") loss=$(sanitize_api_error_summary "$icmp_loss_resp")"
  record_fail "step6a_icmp_metrics" "target=${icmp_target_name} entity=${icmp_query_entity} metric=icmp.evidence (NUMERIC) HTTP=${icmp_obs_code:-err} state=${icmp_obs_state} obs=${icmp_obs_count} loss_http=${icmp_loss_code:-err} loss_state=${icmp_loss_state} ClickHouse=[${ch_icmp}]" "$icmp_err_summary"
fi

# STEP 6b: Read tenant alert list endpoint (GET /api/v1/tenants/{id}/alerts; 200 empty or non-empty = PASS, 401/5xx = FAIL)
alert_resp="$(stage1_tenant_get "/alerts?page=1&limit=50")"
alert_code="$(printf '%s\n' "$alert_resp" | awk -F= '/^HTTP_CODE=/{print $2}' | tail -n 1)"
alert_counts="$(response_is_valid_alert_page "$alert_resp" || true)"
if [[ "$alert_code" == "200" && "$alert_counts" =~ ^([0-9]+)[[:space:]]+([0-9]+)$ ]]; then
  record_pass "step6b_alert_list" "HTTP=200 page=1 total=${BASH_REMATCH[1]} items=${BASH_REMATCH[2]}"
else
  alert_err_summary="$(sanitize_api_error_summary "$alert_resp")"
  record_fail "step6b_alert_list" "GET /api/v1/tenants/${DEFAULT_TENANT_ID}/alerts HTTP=${alert_code:-err}" "$alert_err_summary"
fi

# STEP 7: Send NetFlow v5 + IPFIX + sFlow datagrams to Sensor flow port and verify row count increase + Core query
if [[ "$ENABLE_FLOW" != "1" ]]; then
  record_flow_skipped
else
pre_flow_rows=0
pre_flow_count_ok=1
pre_flow_count_err=""
pre_ch_tables=""
if ! pre_ch_tables="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
  clickhouse-client --query "SHOW TABLES FROM platform" 2>&1)"; then
  pre_flow_count_ok=0
  pre_flow_count_err="ClickHouse SHOW TABLES failed before flow send"
else
  pre_flow_table="$(printf '%s\n' "$pre_ch_tables" | grep -E '^flow_record_raw$|^flow_record$' | head -n 1 || true)"
  if [[ -z "$pre_flow_table" ]]; then
    pre_flow_table="$(printf '%s\n' "$pre_ch_tables" | grep -iE 'flow' | head -n 1 || true)"
  fi
  if [[ -n "$pre_flow_table" ]]; then
    if [[ ! "$pre_flow_table" =~ ^[A-Za-z0-9_]+$ ]]; then
      pre_flow_count_ok=0
      pre_flow_count_err="Invalid ClickHouse pre-flow table name: ${pre_flow_table}"
    elif ! pre_cnt="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
      clickhouse-client --query "SELECT count() FROM platform.${pre_flow_table}" 2>&1)"; then
      pre_flow_count_ok=0
      pre_flow_count_err="ClickHouse pre-flow row count failed on ${pre_flow_table}"
    elif [[ ! "$pre_cnt" =~ ^[0-9]+$ ]]; then
      pre_flow_count_ok=0
      pre_flow_count_err="Non-numeric ClickHouse pre-flow count on ${pre_flow_table}: ${pre_cnt}"
    else
      pre_flow_rows="$pre_cnt"
    fi
  fi
fi

if (( pre_flow_count_ok == 0 )); then
  sensor_flow_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"
  record_fail "step7_flow_pipeline" "${pre_flow_count_err}" "${pre_ch_tables}"$'\n'"${sensor_flow_logs}"
else
flow_from="$(date -u -d '10 minutes ago' '+%Y-%m-%dT%H:%M:%SZ')"
flow_send_out="$(docker run -i --rm --pull=never --network "${PROJECT_NAME}-net" "$PY_IMAGE" python3 - "sensor-net" 2055 <<'PY' 2>&1 || true
import socket, struct, sys, time

target_host, port = sys.argv[1], int(sys.argv[2])
def build_netflow_v5():
    hdr = struct.pack("!HHIIIIBBH", 5, 1, 1000, int(time.time()), 0, 1, 0, 0, 0)
    rec = (socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + socket.inet_aton("198.51.100.1") +
           struct.pack("!HHIIIIHHBBBBHHBBH", 1, 2, 10, 15000, 500, 900, 12345, 443, 0, 0x18, 6, 0, 65001, 65002, 24, 24, 0))
    return hdr + rec

def build_ipfix():
    tmpl = struct.pack("!HH", 256, 3) + struct.pack("!HHHHHH", 8, 4, 12, 4, 1, 8)
    s_tmpl = struct.pack("!HH", 2, 4 + len(tmpl)) + tmpl
    data = socket.inet_aton("198.51.100.10") + socket.inet_aton("203.0.113.20") + struct.pack("!Q", 15000)
    s_data = struct.pack("!HH", 256, 4 + len(data)) + data
    return struct.pack("!HHIII", 10, 16 + len(s_tmpl) + len(s_data), int(time.time()), 1, 1) + s_tmpl + s_data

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

flow_to=""
ch_tables=""
flow_table=""
ch_flow_rows=""
flow_query_resp=""
flow_query_code=""
flow_passed=0
f_deadline=$(( $(date +%s) + WAIT_FLOW_SECONDS ))
while (( $(date +%s) < f_deadline )); do
  flow_to="$(date -u -d '+1 minute' '+%Y-%m-%dT%H:%M:%SZ')"
  ch_tables="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
    clickhouse-client --query "SHOW TABLES FROM platform" 2>&1 || true)"
  flow_table="$(printf '%s\n' "$ch_tables" | grep -E '^flow_record_raw$|^flow_record$' | head -n 1 || true)"
  if [[ -z "$flow_table" ]]; then
    flow_table="$(printf '%s\n' "$ch_tables" | grep -iE 'flow' | head -n 1 || true)"
  fi
  ch_flow_rows=""
  if [[ -n "$flow_table" && "$flow_table" =~ ^[A-Za-z0-9_]+$ ]]; then
    ch_flow_rows="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" exec -T clickhouse \
      clickhouse-client --query "SELECT count() FROM platform.${flow_table}" 2>&1 || true)"
  fi
  flow_query_resp="$(docker run --rm --pull=never --network "${PROJECT_NAME}-net" \
    -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
    -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
    --user "$(id -u):$(id -g)" \
    "$CURL_IMAGE" \
    -K /client/auth.conf \
    -sS -w '\nHTTP_CODE=%{http_code}\n' --cacert /certs/ca.crt \
    "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/flows/top-talkers?from=${flow_from}&to=${flow_to}" 2>&1 || true)"
  flow_query_code="$(printf '%s\n' "$flow_query_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
  if [[ "$flow_send_out" == SENT_FLOW_UDP* ]] \
    && [[ -n "$flow_table" && "$ch_flow_rows" =~ ^[0-9]+$ ]] \
    && (( ch_flow_rows > pre_flow_rows )) \
    && [[ "$flow_query_code" == "200" ]] \
    && flow_response_has_items "$flow_query_resp" >/dev/null; then
    flow_passed=1
    break
  fi
  sleep 3
done
sensor_flow_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"

if (( flow_passed == 1 )); then
  record_pass "step7_flow_pipeline" "${flow_send_out}; ClickHouse ${flow_table} rows=${pre_flow_rows}->${ch_flow_rows}; Core top-talkers HTTP=200"
else
  record_fail "step7_flow_pipeline" "${flow_send_out}; flow_table=${flow_table:-none} ch_rows=${pre_flow_rows}->${ch_flow_rows:-0}; Core top-talkers HTTP=${flow_query_code:-err}" \
    "ClickHouse tables=[${ch_tables//$'\n'/, }] | flow_query=[${flow_query_resp}]"$'\n'"${sensor_flow_logs}"
  if [[ -z "$flow_table" || "$flow_query_code" == "404" || "$flow_query_code" == "401" ]] \
    || [[ "$flow_send_out" == SENT_FLOW_UDP* && ( ! "$ch_flow_rows" =~ ^[0-9]+$ || "$ch_flow_rows" -le "$pre_flow_rows" ) ]]; then
    record_defect "5" "sensor/cmd/sensor/runtime_bootstrap.go:231 & core/src/main/java/com/platform/core/ingestion/IngestionValidator.java:367-379 & deploy/docker/clickhouse/init.sql" \
      "Flow pipeline incomplete (Sensor empty flowBindings / Core IngestionValidator rejects ClassFlow / ClickHouse flow row count did not increase after send / top-talkers API missing or unauthorized)" \
      "Wire exporter bindings into Sensor desired-state, add Core flow ingestion + ClickHouse flow table, and add bounded top-talkers/conversations query API"
  fi
fi
fi
fi

# STEP 7a: Register simulated SSH device, backup v1, mutate config, backup v2, and read diff (SMOKE 4; requires #505, #507, #508)
ncm_operator_request() {
  local method="$1" path="$2" body="${3:-}"
  local docker_flags=(--rm --pull=never) curl_args=(-X "$method")
  if [[ -n "$body" ]]; then
    docker_flags=(-i --rm --pull=never)
    curl_args+=(-H 'Content-Type: application/json' --data-binary @-)
  fi
  docker run "${docker_flags[@]}" --network "${PROJECT_NAME}-net" \
    -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
    -v "${RUN_DIR}/keycloak/client/operator-auth.conf:/client/auth.conf:ro" \
    --user "$(id -u):$(id -g)" \
    "$CURL_IMAGE" -K /client/auth.conf \
    -sS -w '\nHTTP_CODE=%{http_code}\n' --max-time 15 --cacert /certs/ca.crt \
    "${curl_args[@]}" \
    "https://core:8443/api/v1/tenants/${DEFAULT_TENANT_ID}/${path}" <<<"$body" 2>&1 || true
}

ncm_json_field() {
  local raw_resp="$1" field="$2"
  docker run -i --rm --pull=never --network none --read-only \
    -e FIELD_NAME="$field" "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
body = raw[:idx] if idx >= 0 else raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(1)
val = doc.get(os.environ["FIELD_NAME"])
if val is None or val == "":
    sys.exit(1)
print(val)
' <<<"$raw_resp" 2>/dev/null
}

ncm_wait_job() {
  local job_id="$1" prev_version_id="${2:-}"
  local deadline=$(( $(date +%s) + WAIT_NCM_SECONDS ))
  ncm_job_status=""
  ncm_job_version_id=""
  ncm_job_error=""
  ncm_jobs_resp=""
  while (( $(date +%s) < deadline )); do
    ncm_jobs_resp="$(ncm_operator_request GET "ncm/jobs")"
    local jobs_code parsed
    jobs_code="$(printf '%s\n' "$ncm_jobs_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
    if [[ "$jobs_code" == "200" ]]; then
      parsed="$(docker run -i --rm --pull=never --network none --read-only \
        -e JOB_ID="$job_id" "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
body = raw[:idx] if idx >= 0 else raw
try:
    items = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(items, list):
    sys.exit(1)
target = os.environ["JOB_ID"]
for row in items:
    if isinstance(row, dict) and str(row.get("jobId") or "") == target:
        print("|".join([
            str(row.get("state") or ""),
            str(row.get("targetState") or ""),
            str(row.get("resultConfigVersionId") or ""),
            str(row.get("errorCode") or ""),
        ]))
        sys.exit(0)
sys.exit(1)
' <<<"$ncm_jobs_resp" 2>/dev/null || true)"
      if [[ -n "$parsed" ]]; then
        IFS='|' read -r ncm_job_status ncm_target_state ncm_job_version_id ncm_job_error <<<"$parsed"
        if [[ "$ncm_job_status" == "SUCCEEDED" ]]; then
          if [[ "$ncm_job_version_id" =~ ^[0-9a-fA-F-]{36}$ ]] \
            && { { [[ -z "$prev_version_id" ]] && [[ "$ncm_target_state" == "STORED" || "$ncm_target_state" == "UNCHANGED" ]]; } \
                 || { [[ -n "$prev_version_id" && "$ncm_target_state" == "STORED" && "$ncm_job_version_id" != "$prev_version_id" ]]; }; }; then
            return 0
          fi
          return 1
        fi
        if [[ "$ncm_job_status" == "FAILED" || "$ncm_job_status" == "CANCELLED" || "$ncm_job_status" == "TIMED_OUT" || "$ncm_target_state" == "FAILED" ]]; then
          return 1
        fi
      fi
    fi
    sleep 3
  done
  return 1
}

ncm_find_open_job() {
  local entity_id="$1" jobs_resp jobs_code
  jobs_resp="$(ncm_operator_request GET "ncm/jobs")"
  jobs_code="$(printf '%s\n' "$jobs_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
  [[ "$jobs_code" == "200" ]] || return 1
  docker run -i --rm --pull=never --network none --read-only \
    -e ENTITY_ID="$entity_id" "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
body = raw[:idx] if idx >= 0 else raw
try:
    items = json.loads(body)
except Exception:
    sys.exit(1)
if not isinstance(items, list):
    sys.exit(1)
target = os.environ["ENTITY_ID"]
for row in items:
    if not isinstance(row, dict) or str(row.get("entityId") or "") != target:
        continue
    if str(row.get("targetState") or "") in ("PENDING", "CAPTURING"):
        print("|".join([
            str(row.get("jobId") or ""),
            str(row.get("mode") or ""),
            str(row.get("targetState") or ""),
        ]))
        sys.exit(0)
' <<<"$jobs_resp" 2>/dev/null
}

ncm_wait_entity_idle() {
  local entity_id="$1" deadline open_info=""
  deadline=$(( $(date +%s) + WAIT_NCM_SECONDS ))
  while (( $(date +%s) < deadline )); do
    open_info="$(ncm_find_open_job "$entity_id" || true)"
    if [[ -z "$open_info" ]]; then
      return 0
    fi
    sleep 3
  done
  return 1
}

ncm_trigger_or_adopt_job() {
  local entity_id="$1" reason="$2" prev_version_id="${3:-}"
  local attempt open_info open_id open_mode open_state
  ncm_active_job_id=""
  ncm_active_post_code=""
  ncm_active_post_resp=""
  for attempt in 1 2 3; do
    ncm_active_post_resp="$(ncm_operator_request POST "ncm/jobs" "{\"entityId\":\"${entity_id}\",\"reason\":\"${reason}\"}")"
    ncm_active_post_code="$(printf '%s\n' "$ncm_active_post_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
    ncm_active_job_id="$(ncm_json_field "$ncm_active_post_resp" "jobId" || true)"
    if [[ "$ncm_active_post_code" == "202" && "$ncm_active_job_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
      ncm_wait_job "$ncm_active_job_id" "$prev_version_id"
      return $?
    fi
    if [[ "$ncm_active_post_code" == "409" ]]; then
      open_info="$(ncm_find_open_job "$entity_id" || true)"
      IFS='|' read -r open_id open_mode open_state <<<"$open_info"
      if [[ "$open_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
        ncm_active_job_id="$open_id"
        if ncm_wait_job "$open_id" "$prev_version_id"; then
          return 0
        fi
        # An in-flight scheduled job may have finished with a failure or with prev_version_id
        # before v2 was captured; fail closed on non-transient job failure, otherwise retry once idle.
        if [[ "$ncm_job_status" == "FAILED" || "$ncm_job_status" == "CANCELLED" || "$ncm_job_status" == "TIMED_OUT" || "$ncm_target_state" == "FAILED" ]]; then
          return 1
        fi
        continue
      fi
      # No open job found by the time GET ran: wait briefly if needed and retry POST.
      ncm_wait_entity_idle "$entity_id" || return 1
      continue
    fi
    return 1
  done
  return 1
}

ncm_key_id_hex() {
  docker run -i --rm --pull=never --network none --read-only \
    "$PY_IMAGE" python3 -B -c '
import base64, hashlib, sys
raw = base64.b64decode(sys.stdin.read().strip(), validate=True)
assert len(raw) == 32
print(hashlib.sha256(raw).hexdigest()[:16])
' <<<"$NCM_SECRET_KEY_B64" 2>/dev/null
}

ncm_psql_scalar() {
  docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" \
    exec -T postgres sh -c 'psql -t -A -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' 2>/dev/null || echo "ERR"
}

ncm_verify_sealing_key_matches_db() {
  local expected_key_id table_flags has_prof has_cfg pair tbl mismatched
  expected_key_id="$(ncm_key_id_hex || true)"
  [[ "$expected_key_id" =~ ^[0-9a-f]{16}$ ]] || return 1
  # Check table existence in a separate to_regclass query before referencing NCM tables in FROM clauses.
  table_flags="$(ncm_psql_scalar <<'SQL'
SELECT (to_regclass('platform.credential_profile') IS NOT NULL)::int
    || '|' ||
       (to_regclass('platform.ncm_config_content') IS NOT NULL)::int;
SQL
)"
  table_flags="$(printf '%s\n' "$table_flags" | tr -d '[:space:]')"
  [[ "$table_flags" =~ ^[01]\|[01]$ ]] || return 1
  IFS='|' read -r has_prof has_cfg <<<"$table_flags"
  for pair in "credential_profile:${has_prof}" "ncm_config_content:${has_cfg}"; do
    tbl="${pair%%:*}"
    [[ "${pair#*:}" == "1" ]] || continue
    mismatched="$(ncm_psql_scalar <<SQL
SELECT count(*) FROM platform.${tbl} WHERE key_id <> '${expected_key_id}';
SQL
)"
    mismatched="$(printf '%s\n' "$mismatched" | tr -d '[:space:]')"
    [[ "$mismatched" == "0" ]] || return 1
  done
  return 0
}

ncm_device_is_current() {
  local target_entity="$1" page=1 status_chk=""
  ncm_dev_status_resp=""
  ncm_dev_code=""
  while (( page <= 20 )); do
    ncm_dev_status_resp="$(ncm_operator_request GET "ncm/devices?page=${page}&limit=100")"
    ncm_dev_code="$(printf '%s\n' "$ncm_dev_status_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
    [[ "$ncm_dev_code" == "200" ]] || return 1
    status_chk="$(docker run -i --rm --pull=never --network none --read-only \
      -e TARGET_ENTITY="$target_entity" "$PY_IMAGE" python3 -B -c '
import json, os, sys
raw = sys.stdin.read()
marker = "\nHTTP_CODE="
idx = raw.rfind(marker)
body = raw[:idx] if idx >= 0 else raw
try:
    doc = json.loads(body)
except Exception:
    sys.exit(2)
items = doc.get("items")
if not isinstance(items, list):
    sys.exit(2)
target = os.environ["TARGET_ENTITY"]
for item in items:
    if isinstance(item, dict) and str(item.get("entityId") or "") == target:
        ok = (str(item.get("status") or "") == "CURRENT" and int(item.get("versionCount") or 0) >= 2)
        print("MATCH" if ok else "MISMATCH")
        sys.exit(0)
print("MORE" if doc.get("hasMore") else "NOT_FOUND")
' <<<"$ncm_dev_status_resp" 2>/dev/null || echo "ERR")"
    case "$status_chk" in
      MATCH) return 0 ;;
      MORE) page=$((page + 1)) ;;
      *) return 1 ;;
    esac
  done
  return 1
}

ncm_assert_cfg1_response() {
  local cfg_code="$1" cfg_body="$2"
  ncm_assert_reason=""
  if [[ "$cfg_code" != "200" ]]; then
    ncm_assert_reason="config read failed (HTTP=${cfg_code:-err}, expected 200)"
    return 1
  fi
  if [[ "$cfg_body" != *"simulated-uplink-v1"* ]]; then
    ncm_assert_reason="missing simulated-uplink-v1 marker (HTTP=${cfg_code})"
    return 1
  fi
  if [[ "$cfg_body" != *"<redacted:"* ]]; then
    ncm_assert_reason="missing <redacted: placeholder (HTTP=${cfg_code})"
    return 1
  fi
  if [[ "$cfg_body" == *"sim-ro-marker-v1"* ]]; then
    ncm_assert_reason="unredacted SNMP community marker in config reply (HTTP=${cfg_code})"
    return 1
  fi
  if [[ "$cfg_body" == *"$NCM_PASS"* ]]; then
    ncm_assert_reason="unredacted NCM password in config reply (HTTP=${cfg_code})"
    return 1
  fi
  if [[ "$cfg_body" == *'"contentDigest"'* ]]; then
    ncm_assert_reason="unexpected contentDigest field in config reply (HTTP=${cfg_code})"
    return 1
  fi
  return 0
}

ncm_assert_diff_response() {
  local diff_code="$1" diff_body="$2"
  ncm_assert_reason=""
  if [[ "$diff_code" != "200" ]]; then
    ncm_assert_reason="diff read failed (HTTP=${diff_code:-err}, expected 200)"
    return 1
  fi
  if [[ "$diff_body" != *"- description simulated-uplink-v1"* ]]; then
    ncm_assert_reason="diff missing removed simulated-uplink-v1 line (HTTP=${diff_code})"
    return 1
  fi
  if [[ "$diff_body" != *"+ description simulated-uplink-v2"* ]]; then
    ncm_assert_reason="diff missing added simulated-uplink-v2 line (HTTP=${diff_code})"
    return 1
  fi
  if [[ "$diff_body" != *"+interface Loopback0"* ]]; then
    ncm_assert_reason="diff missing added Loopback0 line (HTTP=${diff_code})"
    return 1
  fi
  if [[ "$diff_body" == *"sim-ro-marker-v1"* ]]; then
    ncm_assert_reason="unredacted SNMP community marker in diff reply (HTTP=${diff_code})"
    return 1
  fi
  if [[ "$diff_body" == *"$NCM_PASS"* ]]; then
    ncm_assert_reason="unredacted NCM password in diff reply (HTTP=${diff_code})"
    return 1
  fi
  if [[ "$diff_body" == *'"contentDigest"'* ]]; then
    ncm_assert_reason="unexpected contentDigest field in diff reply (HTTP=${diff_code})"
    return 1
  fi
  return 0
}

if [[ "$ENABLE_NCM" != "1" ]]; then
  local_ncm_skip="NCM disabled (STAGE1_ENABLE_NCM=0)"
  RESULTS+=("SKIP | step7a_ncm_backup | ${local_ncm_skip}")
  printf '[SKIP] step7a_ncm_backup: %s\n' "$local_ncm_skip"
else
  if ! obtain_lab_token operator; then
    record_fail "step7a_ncm_register" "could not renew the lab operator token for NCM"
  elif ! ncm_verify_sealing_key_matches_db; then
    record_fail "step7a_ncm_register" "NCM sealing key missing or mismatched against persisted NCM rows in postgres; restore ${STATE_DIR}/ncm-key-${STATE_SET}.b64 or reset poc-lab-${STATE_SET}-* volumes"
    record_fail "step7b_ncm_backup_one" "skipped because NCM sealing key verification failed"
    record_fail "step7c_ncm_backup_two_and_diff" "skipped because NCM sealing key verification failed"
  else
    ncm_registered=0
    ncm_entity_id=""
    ncm_profile_id=""
    sim_ssh_cid="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" ps -q sim-ssh-01 2>/dev/null || true)"
    sim_ssh_ip=""
    if [[ -n "$sim_ssh_cid" ]]; then
      sim_ssh_ip="$(docker inspect -f '{{(index .NetworkSettings.Networks "poc-lab-net").IPAddress}}' "$sim_ssh_cid" 2>/dev/null || true)"
    fi
    if [[ ! "$sim_ssh_ip" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
      record_fail "step7a_ncm_register" "sim-ssh-01 address on poc-lab-net is unavailable"
    else
      ncm_ent_resp="$(ncm_operator_request POST "entities" '{"entityType":"NETWORK_DEVICE","displayName":"poc-sim-ssh-01","lifecycleState":"ACTIVE"}')"
      ncm_ent_code="$(printf '%s\n' "$ncm_ent_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
      ncm_entity_id="$(ncm_json_field "$ncm_ent_resp" "entityId" || true)"
      ncm_ep_code=""
      ncm_allow_ok=0
      if [[ ( "$ncm_ent_code" == "201" || "$ncm_ent_code" == "200" ) && "$ncm_entity_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
        ncm_ep_resp="$(ncm_operator_request POST "entities/${ncm_entity_id}/management-endpoints" "{\"addressType\":\"IPV4\",\"address\":\"${sim_ssh_ip}\",\"primary\":true}")"
        ncm_ep_code="$(printf '%s\n' "$ncm_ep_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
        if [[ "$ncm_ep_code" == "201" || "$ncm_ep_code" == "200" ]] && docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" \
            exec -T postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' >/dev/null 2>&1 <<SQL
INSERT INTO platform.sensor_allowed_entity (tenant_id, sensor_id, entity_id, created_at)
SELECT tenant_id, sensor_id, '${ncm_entity_id}'::uuid, NOW()
  FROM platform.sensor
 WHERE tenant_id = '${DEFAULT_TENANT_ID}'::uuid AND sensor_id = 'sensor-net-01'
ON CONFLICT DO NOTHING;
SQL
        then
          ncm_allow_ok=1
        fi
      fi
      ncm_prof_code=""
      ncm_dev_code=""
      ncm_prof_resp=""
      ncm_dev_resp=""
      ncm_secret_echoed=0
      if (( ncm_allow_ok == 1 )); then
        ncm_prof_name="poc-ssh-sim-$(date -u +%s)-$$"
        ncm_prof_resp="$(ncm_operator_request POST "credential-profiles" "{\"displayName\":\"${ncm_prof_name}\",\"username\":\"${NCM_USER}\",\"authKind\":\"PASSWORD\",\"secret\":\"${NCM_PASS}\"}")"
        ncm_prof_code="$(printf '%s\n' "$ncm_prof_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
        ncm_profile_id="$(ncm_json_field "$ncm_prof_resp" "profileId" || true)"
        if [[ "$ncm_prof_resp" == *"$NCM_PASS"* ]]; then
          ncm_secret_echoed=1
        elif [[ "$ncm_prof_code" == "201" && "$ncm_profile_id" =~ ^[0-9a-fA-F-]{36}$ ]]; then
          ncm_dev_resp="$(ncm_operator_request PUT "entities/${ncm_entity_id}/ncm" "{\"vendor\":\"cisco_ios\",\"sshPort\":2222,\"credentialProfileId\":\"${ncm_profile_id}\",\"sensorId\":\"sensor-net-01\",\"intervalSeconds\":300,\"hostKeyPolicy\":\"ACCEPT_NEW\",\"enabled\":true}")"
          ncm_dev_code="$(printf '%s\n' "$ncm_dev_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
          if [[ "$ncm_dev_code" == "200" ]]; then
            ncm_registered=1
          fi
        fi
      fi
      if (( ncm_registered == 1 )); then
        record_pass "step7a_ncm_register" "SSH entity=${ncm_entity_id}, profile=${ncm_profile_id}, policy=ACCEPT_NEW"
      elif (( ncm_secret_echoed == 1 )); then
        record_fail "step7a_ncm_register" "credential-profiles response echoed secret (body omitted)"
      else
        record_fail "step7a_ncm_register" "entity=${ncm_ent_code:-err} ep=${ncm_ep_code:-err} allow=${ncm_allow_ok} prof=${ncm_prof_code:-err} dev=${ncm_dev_code:-err}" "${ncm_prof_resp}"$'\n'"${ncm_dev_resp}"
      fi
    fi

    ncm_v1_id=""
    if (( ncm_registered == 1 )); then
      if ncm_trigger_or_adopt_job "$ncm_entity_id" "stage1 smoke4 backup 1"; then
        job1_id="$ncm_active_job_id"
        ncm_v1_id="$ncm_job_version_id"
        cfg1_resp="$(ncm_operator_request GET "entities/${ncm_entity_id}/configs/${ncm_v1_id}")"
        cfg1_code="$(printf '%s\n' "$cfg1_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
        if ncm_assert_cfg1_response "$cfg1_code" "$cfg1_resp"; then
          record_pass "step7b_ncm_backup_one" "job1=${job1_id} stored version=${ncm_v1_id} (redacted, contentDigest absent)"
        else
          # Never pass config content to record_fail or any log; report HTTP code and assertion failure only.
          record_fail "step7b_ncm_backup_one" "$ncm_assert_reason"
          ncm_v1_id=""
        fi
      else
        ncm_sensor_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"
        record_fail "step7b_ncm_backup_one" "job1=${ncm_active_job_id:-err} post=${ncm_active_post_code:-err} state=${ncm_job_status:-timeout} err=${ncm_job_error:-none}" "${ncm_active_post_resp}"$'\n'"${ncm_jobs_resp}"$'\n'"${ncm_sensor_logs}"
      fi
    else
      record_fail "step7b_ncm_backup_one" "skipped because step7a_ncm_register failed"
    fi

    if [[ -n "$ncm_v1_id" ]]; then
      if ! ncm_wait_entity_idle "$ncm_entity_id"; then
        ncm_sensor_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"
        record_fail "step7c_ncm_backup_two_and_diff" "timed out waiting for open NCM job to drain before mutating config" "${ncm_sensor_logs}"
      else
        write_sim_running_config "${RUN_DIR}/ncm-sim/running-config.txt" "v2"
        if ncm_trigger_or_adopt_job "$ncm_entity_id" "stage1 smoke4 backup 2" "$ncm_v1_id"; then
          job2_id="$ncm_active_job_id"
          ncm_v2_id="$ncm_job_version_id"
          diff_resp="$(ncm_operator_request GET "ncm/diffs?from=${ncm_v1_id}&to=${ncm_v2_id}")"
          diff_code="$(printf '%s\n' "$diff_resp" | awk -F= '/^HTTP_CODE=/{print $2}')"
          if ! ncm_assert_diff_response "$diff_code" "$diff_resp"; then
            # Never pass diff content to record_fail or any log; report HTTP code and assertion failure only.
            record_fail "step7c_ncm_backup_two_and_diff" "$ncm_assert_reason"
          elif ! ncm_device_is_current "$ncm_entity_id"; then
            record_fail "step7c_ncm_backup_two_and_diff" "device status not CURRENT or versionCount < 2 (diff_http=${diff_code:-err}, devices_http=${ncm_dev_code:-err})"
          else
            record_pass "step7c_ncm_backup_two_and_diff" "job2=${job2_id} version=${ncm_v2_id} diff verified and status=CURRENT"
          fi
        else
          ncm_sensor_logs="$(docker compose -p "$PROJECT_NAME" --env-file "$ENV_FILE" -f "$COMPOSE_BASE" -f "$OVERRIDE_FILE" logs --tail=30 sensor-net 2>&1 || true)"
          record_fail "step7c_ncm_backup_two_and_diff" "job2=${ncm_active_job_id:-err} post=${ncm_active_post_code:-err} state=${ncm_job_status:-timeout} err=${ncm_job_error:-none}" "${ncm_active_post_resp}"$'\n'"${ncm_jobs_resp}"$'\n'"${ncm_sensor_logs}"
        fi
      fi
    else
      record_fail "step7c_ncm_backup_two_and_diff" "skipped because step7b_ncm_backup_one failed"
    fi
  fi
fi

# STEP 9: Headless browser verification across operator screens (gated behind STAGE1_ENABLE_BROWSER=1)
if [[ "${ENABLE_BROWSER:-0}" != "1" ]]; then
  RESULTS+=("SKIP | step9_browser | STAGE1_ENABLE_BROWSER!=1 (set STAGE1_ENABLE_BROWSER=1 to enable)")
  printf '[SKIP] step9_browser: STAGE1_ENABLE_BROWSER!=1 (set STAGE1_ENABLE_BROWSER=1 to enable)\n'
else
  if [[ ! -f "${SCRIPT_DIR}/browser_check.mjs" ]]; then
    record_fail "step9_browser_harness" "missing ${SCRIPT_DIR}/browser_check.mjs"
  else
    browser_shot_prefix="${LOG_NAME%.log}"
    browser_shot_prefix="smoke-browser-${browser_shot_prefix#smoke-}"
    browser_op_pass="$(grep '^POC_LAB_OIDC_OPERATOR_PASSWORD=' "$ENV_FILE" | cut -d= -f2- || true)"
    browser_cfg="$(STAGE1_OP_PASS="$browser_op_pass" STAGE1_NCM_PASS="${NCM_PASS:-}" STAGE1_SHOT_PREFIX="$browser_shot_prefix" STAGE1_TIMEOUT_MS="$((WAIT_BROWSER_SECONDS * 1000))" python3 -B -c '
import json, os
print(json.dumps({
    "uiUrl": "https://ui:443",
    "username": "poc-lab-operator",
    "password": os.environ.get("STAGE1_OP_PASS", ""),
    "deviceName": "poc-sim-d01",
    "ncmDeviceName": "poc-sim-ssh-01",
    "caPath": "/certs/ca.crt",
    "outDir": "/out",
    "shotPrefix": os.environ["STAGE1_SHOT_PREFIX"],
    "timeoutMs": int(os.environ.get("STAGE1_TIMEOUT_MS", "15000")),
    "forbiddenTokens": [t for t in (os.environ.get("STAGE1_NCM_PASS", ""), "sim-ro-marker-v1") if t],
}))
')"
    unset browser_op_pass
    browser_err_file="$(mktemp "${RUN_DIR}/browser-stderr.XXXXXX")"
    chmod 0600 "$browser_err_file"
    browser_out=""
    browser_rc=0
    browser_out="$(docker run -i --rm --pull=never --network "${PROJECT_NAME}-net" \
      --user "$(id -u):$(id -g)" \
      --read-only \
      --tmpfs /tmp:rw,nosuid,nodev,size=192m \
      --tmpfs /dev/shm:rw,nosuid,nodev,size=256m \
      --cap-drop=ALL \
      --security-opt=no-new-privileges:true \
      -e HOME=/tmp/pw-home \
      -v "${RUN_DIR}/certs/readers/core/ca.crt:/certs/ca.crt:ro" \
      -v "${SCRIPT_DIR}/browser_check.mjs:/work/browser_check.mjs:ro" \
      -v "${LOG_DIR}:/out:rw" \
      "$BROWSER_IMAGE" \
      node /work/browser_check.mjs <<<"$browser_cfg" 2>"$browser_err_file")" || browser_rc=$?
    unset browser_cfg

    browser_step_count=0
    while IFS= read -r b_line; do
      [[ "$b_line" == STEP_RESULT$'\t'* ]] || continue
      browser_step_count=$((browser_step_count + 1))
      b_json="${b_line#STEP_RESULT$'\t'}"
      parsed_step="$(printf '%s' "$b_json" | python3 -B -c 'import json,sys; d=json.load(sys.stdin); print(d.get("step",""), d.get("status","FAIL"), d.get("screenshot") or "", sep="\t")')"
      IFS=$'\t' read -r b_step b_status b_shot <<<"$parsed_step"
      b_detail="$(printf '%s' "$b_json" | python3 -B -c 'import json,sys; print(json.load(sys.stdin).get("detail",""))')"
      if [[ "$b_status" == "PASS" ]]; then
        record_pass "$b_step" "${b_detail}${b_shot:+ (screenshot=${b_shot})}"
      else
        record_fail "$b_step" "${b_detail}${b_shot:+ (screenshot=${b_shot})}"
      fi
    done <<<"$browser_out"

    if (( browser_step_count == 0 )); then
      b_err_tail="$(tail -n 20 "$browser_err_file" 2>/dev/null || true)"
      record_fail "step9_browser_harness" "browser harness exited rc=${browser_rc} with zero step results" "$b_err_tail"
    fi
    rm -f "$browser_err_file"
  fi
fi

# Tear down the owned isolated lab before final protected-stack verification (unless KEEP_UP=1).
if ! teardown_lab; then
  record_fail "step8_teardown" "poc-lab teardown failed or project containers remain"
fi

# Verify protected stack unchanged across startup, smoke, and teardown (fail closed on inspect failure)
if ! protected_after="$(docker ps --filter "label=com.docker.compose.project=${PROTECTED_PROJECT}" --format '{{.ID}}:{{.Names}}' | sort)"; then
  record_fail "step8_protected_stack_untouched" "failed inspecting ${PROTECTED_PROJECT} after run/teardown"
elif [[ "$protected_before" == "$protected_after" ]]; then
  record_pass "step8_protected_stack_untouched" "${PROTECTED_PROJECT} state unchanged (including teardown)"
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
  emit_smoke_done
  exit 1
fi
emit_smoke_done
exit 0
