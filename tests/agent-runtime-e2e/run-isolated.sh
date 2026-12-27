#!/usr/bin/env bash
# Invoke only after Issue #211 runtime admission. Never reuse a prior run namespace.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
# AUD-CUR-028 ownership overlay: verify inherited runtime context (no second acquisition).
python3 "$ROOT/scripts/runtime_owner.py" --check-context --root "$ROOT"
: "${PLATFORM_E2E_RUN_DIR:?Set a new durable evidence directory for this run}"
[[ $PLATFORM_E2E_RUN_DIR == /* && ! -e $PLATFORM_E2E_RUN_DIR ]] || { echo 'Run directory must be absolute and new' >&2; exit 1; }
[[ ${COMPOSE_FILE:-} == "$PLATFORM_E2E_RUN_DIR/compose.json" ]] || { echo 'Admitted Compose path must equal the new run compose.json' >&2; exit 1; }
mkdir -m 0700 "$PLATFORM_E2E_RUN_DIR"
if [[ ${PLATFORM_E2E_REAL_SENSOR_GAP:-0} == 1 ]]; then
    : > "$PLATFORM_E2E_RUN_DIR/timesync-marker"
fi
if [[ -n ${COMPOSE_PROJECT_NAME:-} ]]; then
    export PLATFORM_E2E_PREFIX="$COMPOSE_PROJECT_NAME"
else
    export PLATFORM_E2E_PREFIX="agent-e2e-$(date -u +%Y%m%d%H%M%S)-$$"
fi
export PLATFORM_E2E_CA_DIR="$PLATFORM_E2E_RUN_DIR/pki/deploy/docker/certs"
export PLATFORM_E2E_CERT_DIR="$PLATFORM_E2E_RUN_DIR/agent-certs"
export PLATFORM_E2E_ISOLATED_CONFIG="$PLATFORM_E2E_RUN_DIR/compose.json"
export PLATFORM_KAFKA_DATA_VOLUME="$PLATFORM_E2E_PREFIX-platform_kafka_data"
export PLATFORM_KAFKA_STORAGE_ID="$PLATFORM_E2E_PREFIX"
export PLATFORM_KAFKA_NEW_VOLUME_CONFIRM="$PLATFORM_KAFKA_STORAGE_ID"
export PLATFORM_KAFKA_CLUSTER_ID
while :; do
    PLATFORM_KAFKA_CLUSTER_ID=$(openssl rand -base64 16 | tr '+/' '-_' | tr -d '=\n')
    [[ $PLATFORM_KAFKA_CLUSTER_ID != -* ]] && break
done
export COMPOSE_PARALLEL_LIMIT=1
# Default Agent E2E: profiles=dev only. Identity profile adds Keycloak/browser-session.
# Provenance: CUR23 1db4202c identity overlay on CI f8a46ddd run-isolated (owned-session safeguards preserved).
if [[ ${PLATFORM_E2E_IDENTITY:-0} == 1 ]]; then
    export PLATFORM_E2E_IDENTITY=1
    export COMPOSE_PROFILES=dev,identity
    # Exclusive-lease ports (do not collide with retained amrudai-dev 23000/28443).
    export PLATFORM_UI_HOST_PORT="${PLATFORM_UI_HOST_PORT:-23010}"
    export PLATFORM_CORE_HOST_PORT="${PLATFORM_CORE_HOST_PORT:-28453}"
    export PLATFORM_KEYCLOAK_HTTPS_HOST_PORT="${PLATFORM_KEYCLOAK_HTTPS_HOST_PORT:-28445}"
    export PLATFORM_KEYCLOAK_POSTGRES_HOST_PORT="${PLATFORM_KEYCLOAK_POSTGRES_HOST_PORT:-25433}"
    export PLATFORM_OIDC_ISSUER_URI="${PLATFORM_OIDC_ISSUER_URI:-https://auth.platform.test:28445/realms/platform}"
    export PLATFORM_OIDC_AUDIENCE="${PLATFORM_OIDC_AUDIENCE:-platform-core-api}"
    export PLATFORM_OIDC_PROVIDER_INSTANCE_ID="${PLATFORM_OIDC_PROVIDER_INSTANCE_ID:-platform-keycloak-synthetic}"
    export PLATFORM_BROWSER_SESSION_ENABLED=true
    export PLATFORM_BROWSER_OIDC_CLIENT_ID="${PLATFORM_BROWSER_OIDC_CLIENT_ID:-platform-ui}"
    export PLATFORM_BROWSER_OIDC_CLIENT_SECRET="${PLATFORM_BROWSER_OIDC_CLIENT_SECRET:-synthetic-platform-ui-client-secret}"
    export PLATFORM_BROWSER_COOKIE_SECURE=true
    export PLATFORM_BROWSER_SESSION_TIMEOUT_MINUTES=30
    export PLATFORM_SECURITY_DIRECTORIES_PERSISTENCE_ENABLED=true
    COMPOSE_FILES=(-f compose.yaml -f compose.kafka-guarded.yaml -f compose.keycloak.yaml -f tests/agent-runtime-e2e/compose.override.yaml)
else
    export PLATFORM_E2E_IDENTITY=0
    export COMPOSE_PROFILES=dev
    COMPOSE_FILES=(-f compose.yaml -f compose.kafka-guarded.yaml -f tests/agent-runtime-e2e/compose.override.yaml)
fi
cd "$ROOT"
git rev-parse HEAD 'HEAD^{tree}' > "$PLATFORM_E2E_RUN_DIR/source-head.txt"
git status --porcelain=v1 > "$PLATFORM_E2E_RUN_DIR/source-status.txt"
git diff --binary > "$PLATFORM_E2E_RUN_DIR/source.diff"
git ls-files -co --exclude-standard -z | xargs -0 sha256sum > "$PLATFORM_E2E_RUN_DIR/source-files.sha256"
date -u +%FT%TZ > "$PLATFORM_E2E_RUN_DIR/start.utc"
# Record exclusive-lease ports + OIDC endpoints with the identity profile (AUD-CUR-023).
if [[ ${PLATFORM_E2E_IDENTITY:-0} == 1 ]]; then
    export PLATFORM_OIDC_JWK_SET_URI="${PLATFORM_OIDC_JWK_SET_URI:-https://keycloak-proxy:8443/realms/platform/protocol/openid-connect/certs}"
    export PLATFORM_OIDC_INTERNAL_BASE_URI="${PLATFORM_OIDC_INTERNAL_BASE_URI:-https://keycloak-proxy:8443/realms/platform}"
    {
      printf 'PLATFORM_E2E_IDENTITY=%s\n' "$PLATFORM_E2E_IDENTITY"
      printf 'COMPOSE_PROFILES=%s\n' "$COMPOSE_PROFILES"
      printf 'PLATFORM_UI_HOST_PORT=%s\n' "$PLATFORM_UI_HOST_PORT"
      printf 'PLATFORM_CORE_HOST_PORT=%s\n' "$PLATFORM_CORE_HOST_PORT"
      printf 'PLATFORM_KEYCLOAK_HTTPS_HOST_PORT=%s\n' "$PLATFORM_KEYCLOAK_HTTPS_HOST_PORT"
      printf 'PLATFORM_OIDC_ISSUER_URI=%s\n' "$PLATFORM_OIDC_ISSUER_URI"
      printf 'PLATFORM_OIDC_JWK_SET_URI=%s\n' "$PLATFORM_OIDC_JWK_SET_URI"
      printf 'PLATFORM_OIDC_INTERNAL_BASE_URI=%s\n' "$PLATFORM_OIDC_INTERNAL_BASE_URI"
    } > "$PLATFORM_E2E_RUN_DIR/identity-profile.txt"
else
    printf 'PLATFORM_E2E_IDENTITY=%s\nCOMPOSE_PROFILES=%s\n' "$PLATFORM_E2E_IDENTITY" "$COMPOSE_PROFILES" > "$PLATFORM_E2E_RUN_DIR/identity-profile.txt"
fi
docker compose --env-file .env.example "${COMPOSE_FILES[@]}" config --format json > "$PLATFORM_E2E_RUN_DIR/rendered-original.json"
python3 tests/agent-runtime-e2e/isolation.py render "$PLATFORM_E2E_RUN_DIR/rendered-original.json" "$PLATFORM_E2E_PREFIX" "$ROOT" "$PLATFORM_E2E_RUN_DIR" > "$PLATFORM_E2E_ISOLATED_CONFIG"
python3 tests/agent-runtime-e2e/isolation.py verify "$PLATFORM_E2E_ISOLATED_CONFIG" "$PLATFORM_E2E_PREFIX"
DC=(docker compose -p "$PLATFORM_E2E_PREFIX" -f "$PLATFORM_E2E_ISOLATED_CONFIG")
"${DC[@]}" config --quiet
# Fresh-name checks precede cleanup registration and every runtime mutation.
[[ -z $(docker ps -aq --filter "label=com.docker.compose.project=$PLATFORM_E2E_PREFIX") ]]
[[ -z $(docker volume ls -q --filter "name=^$PLATFORM_E2E_PREFIX-") ]]
[[ -z $(docker network ls -q --filter "name=^$PLATFORM_E2E_PREFIX-") ]]
[[ -z $(docker ps -aq --filter "name=^/$PLATFORM_E2E_PREFIX-") ]]
# Each admitted setup/workload command owns a separate session. The wrapper's
# session and all foreign sessions are excluded from group termination.
owned_pid= phase=setup workload_exit=NOT_STARTED cancellation=NONE
stop_owned() {
    [[ -n $owned_pid ]] || return 0
    local pid=$owned_pid i
    if kill -0 -- "-$pid" 2>/dev/null; then
        kill -TERM -- "-$pid" 2>/dev/null || :
        for ((i=0; i<50; i++)); do
            kill -0 -- "-$pid" 2>/dev/null || break
            sleep 0.1
        done
        if kill -0 -- "-$pid" 2>/dev/null; then kill -KILL -- "-$pid" 2>/dev/null || :; fi
    fi
    wait "$pid" 2>/dev/null || :
    owned_pid=
}
cancel() {
    local code=$1
    cancellation=$2
    # Preserve the first cancellation and finish owned cleanup once.
    trap '' INT TERM
    if [[ $phase == workload ]]; then workload_exit=$code; fi
    stop_owned
    exit "$code"
}
run_owned() {
    local rc
    setsid "$@" &
    owned_pid=$!
    printf 'phase=%s owned_group=%s\n' "$phase" "$owned_pid" >> "$PLATFORM_E2E_RUN_DIR/workload-processes.log"
    if wait "$owned_pid"; then rc=0; else rc=$?; fi
    # A returned leader does not license surviving descendants.
    if kill -0 -- "-$owned_pid" 2>/dev/null; then
        stop_owned
        [[ $rc != 0 ]] || rc=1
    else
        owned_pid=
    fi
    return "$rc"
}
cleanup() {
    local rc=$? cleanup_rc=0
    trap - EXIT
    trap '' INT TERM
    stop_owned
    "${DC[@]}" logs --no-color > "$PLATFORM_E2E_RUN_DIR/stack.log" 2>&1 || cleanup_rc=1
    mkdir -p "$PLATFORM_E2E_RUN_DIR/container-state"
    for cid in $(docker ps -aq --filter "label=com.docker.compose.project=$PLATFORM_E2E_PREFIX"); do
        docker inspect "$cid" > "$PLATFORM_E2E_RUN_DIR/container-state/$cid.json" || cleanup_rc=1
    done
    if docker container inspect "$PLATFORM_E2E_PREFIX-clickhouse" >/dev/null 2>&1; then
        docker cp "$PLATFORM_E2E_PREFIX-clickhouse:/var/log/clickhouse-server" "$PLATFORM_E2E_RUN_DIR/container-state/clickhouse-logs" >> "$PLATFORM_E2E_RUN_DIR/cleanup.log" 2>&1 || cleanup_rc=1
    fi
    for cid in $(docker ps -q --filter "label=com.docker.compose.project=$PLATFORM_E2E_PREFIX" --filter status=paused); do docker unpause "$cid" || cleanup_rc=1; done
    "${DC[@]}" down --volumes --timeout 20 >> "$PLATFORM_E2E_RUN_DIR/cleanup.log" 2>&1 || cleanup_rc=1
    if docker volume inspect "$PLATFORM_KAFKA_DATA_VOLUME" >/dev/null 2>&1; then
        if [[ $(docker volume inspect -f '{{index .Labels "platform.kafka.project"}}' "$PLATFORM_KAFKA_DATA_VOLUME") == "$PLATFORM_E2E_PREFIX" ]]; then
            docker volume rm "$PLATFORM_KAFKA_DATA_VOLUME" >> "$PLATFORM_E2E_RUN_DIR/cleanup.log" 2>&1 || cleanup_rc=1
        else cleanup_rc=1; fi
    fi
    # A successful down command alone is not cleanup evidence.
    docker ps -a --filter "label=com.docker.compose.project=$PLATFORM_E2E_PREFIX" --format '{{.ID}} {{.Names}} {{.Status}}' > "$PLATFORM_E2E_RUN_DIR/remaining-containers.txt" || cleanup_rc=1
    docker volume ls -q --filter "name=^$PLATFORM_E2E_PREFIX-" > "$PLATFORM_E2E_RUN_DIR/remaining-volumes.txt" || cleanup_rc=1
    docker network ls -q --filter "name=^$PLATFORM_E2E_PREFIX-" > "$PLATFORM_E2E_RUN_DIR/remaining-networks.txt" || cleanup_rc=1
    for kind in containers volumes networks; do
        [[ ! -s "$PLATFORM_E2E_RUN_DIR/remaining-$kind.txt" ]] || cleanup_rc=1
    done
    printf 'workload_exit=%s\ncleanup_exit=%s\ninvocation_exit=%s\nphase=%s\nsignal=%s\n' "$workload_exit" "$cleanup_rc" "$rc" "$phase" "$cancellation" > "$PLATFORM_E2E_RUN_DIR/exits.txt"
    date -u +%FT%TZ > "$PLATFORM_E2E_RUN_DIR/end.utc"
    if [[ $cleanup_rc != 0 ]]; then exit 1; fi
    exit "$rc"
}
trap cleanup EXIT
trap 'cancel 143 SIGTERM' TERM
trap 'cancel 130 SIGINT' INT
# Use the existing PKI generator in a private projection; no shared cert mutation.
mkdir -p "$PLATFORM_E2E_RUN_DIR/pki/scripts"
cp scripts/generate-dev-certs.sh "$PLATFORM_E2E_RUN_DIR/pki/scripts/"
run_owned bash "$PLATFORM_E2E_RUN_DIR/pki/scripts/generate-dev-certs.sh" > "$PLATFORM_E2E_RUN_DIR/pki.log" 2>&1
run_owned bash tests/agent-runtime-e2e/generate-certs.sh >> "$PLATFORM_E2E_RUN_DIR/pki.log" 2>&1
run_owned bash deploy/docker/kafka/deployment-preflight.sh provision -p "$PLATFORM_E2E_PREFIX" -f "$PLATFORM_E2E_ISOLATED_CONFIG" > "$PLATFORM_E2E_RUN_DIR/kafka-provision.log" 2>&1
# Buildx may parallelize a multi-service build even with COMPOSE_PARALLEL_LIMIT.
BUILD_SERVICES=(core sensor-infra agent-runtime)
if [[ ${PLATFORM_E2E_IDENTITY:-0} == 1 ]]; then
    BUILD_SERVICES+=(ui)
fi
for service in "${BUILD_SERVICES[@]}"; do
    run_owned "${DC[@]}" build "$service" > "$PLATFORM_E2E_RUN_DIR/build-$service.log" 2>&1
done
phase=workload
if run_owned bash tests/agent-runtime-e2e/run.sh; then workload_exit=0; else workload_exit=$?; fi
phase=complete
exit "$workload_exit"
