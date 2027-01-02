#!/usr/bin/env bash
# One-node install for a clean Linux machine with Docker.
# POC / NOT_CERTIFIED. Re-running keeps existing data, passwords, certificates and the sealing key.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
INSTALL_ROOT="${PLATFORM_INSTALL_ROOT:-/var/lib/platform-install}"
PREPARE_ONLY="${PLATFORM_INSTALL_PREPARE_ONLY:-0}"
TEST_MODE="${PLATFORM_INSTALL_TEST:-0}"
UI_PORT="${PLATFORM_UI_HOST_PORT:-443}"
UI_HOST=""
UI_KIND=""
UI_BIND=""
UI_ORIGIN=""
SENSOR_PORT="${PLATFORM_SENSOR_HOST_PORT:-9443}"
AGENT_PORT="${PLATFORM_SENSOR_AGENT_PORT:-9444}"
SENSOR_HOST=""
SENSOR_KIND=""
SENSOR_BIND="127.0.0.1"
SENSOR_ORIGIN=""
PROJECT="${PLATFORM_INSTALL_PROJECT:-platform-install}"

log() { printf '%s\n' "$*"; }
err() { printf 'ERROR: %s\n' "$*" >&2; }

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { err "required command not found: $1"; exit 1; }
}

rand_secret() {
  openssl rand -hex 24
}

new_uuid() {
  python3 -c 'import uuid; print(uuid.uuid4())'
}

format_ui_origin() {
  local host="$1"
  local port="$2"
  if [[ "$port" == "443" ]]; then
    printf 'https://%s' "$host"
  else
    printf 'https://%s:%s' "$host" "$port"
  fi
}

assert_not_dev_default() {
  local value="$1"
  case "$value" in
    *platform_dev_*|*change_in_prod*|*poc-lab-override-before-up*)
      err "refusing a development default in the installed configuration"
      exit 1
      ;;
  esac
}

write_private() {
  local path="$1"
  local mode="$2"
  umask 077
  cat > "$path"
  chmod "$mode" "$path"
}

check_prerequisites() {
  if [[ "$(uname -s)" != "Linux" ]]; then
    err "this install slice supports Linux only"
    exit 1
  fi
  require_cmd openssl
  require_cmd python3
  require_cmd install
  if [[ "$PREPARE_ONLY" != "1" ]]; then
    require_cmd docker
    docker compose version >/dev/null
    if [[ "$(id -u)" -ne 0 && "$TEST_MODE" != "1" ]]; then
      err "starting the installed services requires root so the sealing key can be owned by the Core user"
      exit 1
    fi
  fi
}

state_complete() {
  [[ -f "${INSTALL_ROOT}/state" && -f "${INSTALL_ROOT}/install.env" && -f "${INSTALL_ROOT}/secrets/secret.key" && -f "${INSTALL_ROOT}/certs/ca.crt" && -f "${INSTALL_ROOT}/admin/password" ]]
}

refuse_partial() {
  if [[ -e "${INSTALL_ROOT}/secrets/secret.key" || -e "${INSTALL_ROOT}/install.env" || -e "${INSTALL_ROOT}/certs/ca.crt" ]]; then
    if ! state_complete; then
      err "install state is incomplete; refusing to replace passwords, certificates or the sealing key"
      exit 1
    fi
  fi
}

classify_ui_host() {
  python3 - "$1" <<'PY'
import ipaddress
import re
import sys

host = sys.argv[1]
if host != host.strip() or not host or any(ch in host for ch in " /:@?#[]\\"):
    raise SystemExit(2)
if host in ("127.0.0.1", "localhost"):
    print("loopback")
    raise SystemExit(0)
try:
    address = ipaddress.IPv4Address(host)
except ipaddress.AddressValueError:
    address = None
if address is not None:
    if address.is_loopback or address.is_unspecified or address.is_multicast or address.is_link_local or address.is_reserved:
        raise SystemExit(2)
    print("ipv4")
    raise SystemExit(0)
label = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
if (
    len(host) <= 253
    and re.fullmatch(label + r"(?:\." + label + r")*", host)
    and not re.fullmatch(r"[0-9.]+", host)
):
    print("dns")
    raise SystemExit(0)
raise SystemExit(2)
PY
}

ui_bind_for() {
  case "$1" in
    loopback) printf '127.0.0.1' ;;
    ipv4) printf '%s' "$2" ;;
    dns) printf '0.0.0.0' ;;
    *) return 1 ;;
  esac
}

resolve_ui_host() {
  local requested="${PLATFORM_INSTALL_UI_HOST:-127.0.0.1}"
  local kind
  if ! kind="$(classify_ui_host "$requested")"; then
    err "UI address or name is not a usable host"
    exit 1
  fi
  UI_HOST="$requested"
  UI_KIND="$kind"
  UI_BIND="$(ui_bind_for "$kind" "$requested")"
  UI_ORIGIN="$(format_ui_origin "$UI_HOST" "$UI_PORT")"
}

stored_ui_host() {
  awk -F= '$1 == "ui_host" { print $2; exit }' "${INSTALL_ROOT}/state"
}

assert_ui_host_unchanged() {
  local stored
  stored="$(stored_ui_host)"
  if [[ -z "$stored" ]]; then
    err "install state does not record the UI address; refusing to change certificates"
    exit 1
  fi
  if [[ -n "${PLATFORM_INSTALL_UI_HOST:-}" && "$PLATFORM_INSTALL_UI_HOST" != "$stored" ]]; then
    err "this install already uses a different UI address; refusing to replace certificates"
    exit 1
  fi
  UI_HOST="$stored"
  if ! UI_KIND="$(classify_ui_host "$UI_HOST")"; then
    err "stored UI address is not a usable host"
    exit 1
  fi
  UI_BIND="$(ui_bind_for "$UI_KIND" "$UI_HOST")"
  UI_ORIGIN="$(format_ui_origin "$UI_HOST" "$UI_PORT")"
}

ui_certificate_san() {
  local san="DNS:localhost,IP:127.0.0.1"
  if [[ "$UI_KIND" == "dns" && "$UI_HOST" != "localhost" ]]; then
    san="${san},DNS:${UI_HOST}"
  elif [[ "$UI_KIND" == "ipv4" && "$UI_HOST" != "127.0.0.1" ]]; then
    san="${san},IP:${UI_HOST}"
  fi
  printf '%s' "$san"
}

validate_sensor_port() {
  local ui_port="$UI_PORT"
  if [[ -f "${INSTALL_ROOT}/install.env" ]]; then
    ui_port="$(stored_value "${INSTALL_ROOT}/install.env" PLATFORM_UI_HOST_PORT)"
  fi
  if [[ ! "$SENSOR_PORT" =~ ^[1-9][0-9]{0,4}$ ]] || (( SENSOR_PORT > 65535 )) || [[ "$SENSOR_PORT" == "$ui_port" ]]; then
    err "remote Sensor port must be 1-65535 and distinct from the UI port"
    exit 1
  fi
}

validate_agent_port() {
  local ui_port="$UI_PORT"
  if [[ -f "${INSTALL_ROOT}/install.env" ]]; then
    ui_port="$(stored_value "${INSTALL_ROOT}/install.env" PLATFORM_UI_HOST_PORT)"
  fi
  if [[ ! "$AGENT_PORT" =~ ^[1-9][0-9]{0,4}$ ]] || (( AGENT_PORT > 65535 )) \
      || [[ "$AGENT_PORT" == "$ui_port" || "$AGENT_PORT" == "$SENSOR_PORT" ]]; then
    err "Agent port must be 1-65535 and distinct from the UI and remote Sensor ports"
    exit 1
  fi
}

stored_value() {
  awk -v key="$2" 'index($0, key "=") == 1 { print substr($0, length(key) + 2); exit }' "$1"
}

set_sensor_host() {
  SENSOR_HOST="$1"
  if [[ -z "$SENSOR_HOST" ]]; then
    SENSOR_KIND=""
    SENSOR_BIND="127.0.0.1"
    SENSOR_ORIGIN=""
    return 0
  fi
  validate_sensor_port
  validate_agent_port
  if ! SENSOR_KIND="$(classify_ui_host "$SENSOR_HOST")"; then
    err "remote Sensor address or name is not a usable host"
    exit 1
  fi
  SENSOR_BIND="$(ui_bind_for "$SENSOR_KIND" "$SENSOR_HOST")"
  SENSOR_ORIGIN="https://${SENSOR_HOST}:${SENSOR_PORT}"
}

resolve_sensor_host() {
  set_sensor_host "${PLATFORM_INSTALL_SENSOR_HOST:-}"
}

# An install without a remote Sensor host may switch one on. Once chosen, it stays fixed.
assert_sensor_host_unchanged() {
  local stored stored_port
  stored="$(stored_value "${INSTALL_ROOT}/state" sensor_host)"
  if [[ -z "$stored" ]]; then
    set_sensor_host "${PLATFORM_INSTALL_SENSOR_HOST:-}"
    return 0
  fi
  if [[ -n "${PLATFORM_INSTALL_SENSOR_HOST:-}" && "$PLATFORM_INSTALL_SENSOR_HOST" != "$stored" ]]; then
    err "this install already uses a different remote Sensor configuration; refusing to replace certificates"
    exit 1
  fi
  local stored_agent_port
  stored_agent_port="$(stored_value "${INSTALL_ROOT}/install.env" PLATFORM_SENSOR_AGENT_PORT)"
  if [[ -z "${PLATFORM_SENSOR_AGENT_PORT:-}" && -n "$stored_agent_port" ]]; then
    AGENT_PORT="$stored_agent_port"
  fi
  stored_port="$(stored_value "${INSTALL_ROOT}/install.env" PLATFORM_SENSOR_HOST_PORT)"
  if [[ -z "${PLATFORM_SENSOR_HOST_PORT:-}" && -n "$stored_port" ]]; then
    SENSOR_PORT="$stored_port"
  fi
  set_sensor_host "$stored"
}

sensor_connector_san() {
  if [[ "$SENSOR_KIND" == "ipv4" || "$SENSOR_HOST" == "127.0.0.1" ]]; then
    printf 'IP:%s' "$SENSOR_HOST"
  else
    printf 'DNS:%s' "$SENSOR_HOST"
  fi
}

# Replace the given keys in a private key=value file. Other lines are kept byte for byte.
set_stored_values() {
  local file="$1" tmp
  shift
  tmp="$(mktemp "${file}.XXXXXX")"
  chmod 0600 "$tmp"
  awk -v updates="$*" '
    BEGIN { n = split(updates, u, " "); for (i = 1; i <= n; i++) { split(u[i], kv, "="); drop[kv[1]] = 1 } }
    { k = $0; sub(/=.*/, "", k); if (!(k in drop)) print }
    END { for (i = 1; i <= n; i++) print u[i] }
  ' "$file" > "$tmp"
  if cmp -s "$tmp" "$file"; then
    rm -f "$tmp"
  else
    mv -f "$tmp" "$file"
  fi
}

# Create the remote Sensor material once. Existing certificates, stores and passwords are not touched.
ensure_remote_sensor_material() {
  [[ -n "$SENSOR_HOST" ]] || return 0
  local cert_dir="${INSTALL_ROOT}/certs"
  local readers="${cert_dir}/readers/core"
  local staging="${cert_dir}/.sensor-staging"
  local recorded
  recorded="$(stored_value "${INSTALL_ROOT}/state" sensor_host)"
  rm -rf "$staging"
  ( umask 077; mkdir -p "$staging" )

  if [[ ! -f "${cert_dir}/sensor-ca.crt" ]]; then
    if [[ -n "$recorded" ]]; then
      err "the Sensor enrollment CA of this install is missing; refusing to create a replacement"
      exit 1
    fi
    ( umask 077
      openssl req -x509 -newkey rsa:2048 -sha256 -days 825 -nodes \
        -subj "/CN=platform-sensor-enrollment-ca" \
        -keyout "${staging}/sensor-ca.key" -out "${staging}/sensor-ca.crt" >/dev/null 2>&1 )
    chmod 0600 "${staging}/sensor-ca.key"
    chmod 0644 "${staging}/sensor-ca.crt"
    rm -f "${readers}/sensor-ca.key" "${readers}/sensor-ca.crt" "${readers}/sensor-connector-truststore.p12"
    mv -f "${staging}/sensor-ca.key" "${cert_dir}/sensor-ca.key"
    mv -f "${staging}/sensor-ca.crt" "${cert_dir}/sensor-ca.crt"
  fi
  if [[ ! -f "${cert_dir}/sensor-ca.key" ]]; then
    err "the Sensor enrollment CA key of this install is missing; refusing to create a replacement"
    exit 1
  fi

  if [[ -z "$recorded" || ! -f "${cert_dir}/sensor-connector.crt" ]]; then
    ( umask 077
      openssl req -newkey rsa:2048 -nodes -sha256 -subj "/CN=sensor-connector" \
        -keyout "${staging}/sensor-connector.key" -out "${staging}/sensor-connector.csr" >/dev/null 2>&1 )
    openssl x509 -req -in "${staging}/sensor-connector.csr" -CA "${cert_dir}/ca.crt" -CAkey "${cert_dir}/ca.key" \
      -set_serial "0x$(openssl rand -hex 16)" -days 825 -sha256 \
      -extfile <(printf 'subjectAltName=%s\n' "$(sensor_connector_san)") \
      -out "${staging}/sensor-connector.crt" >/dev/null 2>&1
    chmod 0600 "${staging}/sensor-connector.key"
    chmod 0644 "${staging}/sensor-connector.crt"
    rm -f "${readers}/sensor-connector-keystore.p12"
    mv -f "${staging}/sensor-connector.key" "${cert_dir}/sensor-connector.key"
    mv -f "${staging}/sensor-connector.crt" "${cert_dir}/sensor-connector.crt"
  fi

  # The server certificate Agents see on the infrastructure Sensor, for the same address.
  local sensor_readers="${cert_dir}/readers/sensor-infra"
  if [[ ! -f "${sensor_readers}/sensor-agent.crt" ]]; then
    mkdir -p "$sensor_readers"
    ( umask 077
      openssl req -newkey rsa:2048 -nodes -sha256 -subj "/CN=sensor-agent" \
        -keyout "${staging}/sensor-agent.key" -out "${staging}/sensor-agent.csr" >/dev/null 2>&1 )
    openssl x509 -req -in "${staging}/sensor-agent.csr" -CA "${cert_dir}/ca.crt" -CAkey "${cert_dir}/ca.key" \
      -set_serial "0x$(openssl rand -hex 16)" -days 825 -sha256 \
      -extfile <(printf 'subjectAltName=%s\nextendedKeyUsage=serverAuth\n' "$(sensor_connector_san)") \
      -out "${staging}/sensor-agent.crt" >/dev/null 2>&1
    install -m 0400 "${staging}/sensor-agent.key" "${sensor_readers}/sensor-agent.key"
    install -m 0644 "${staging}/sensor-agent.crt" "${sensor_readers}/sensor-agent.crt"
  fi
  [[ -f "${sensor_readers}/sensor-ca.crt" ]] || install -m 0644 "${cert_dir}/sensor-ca.crt" "${sensor_readers}/sensor-ca.crt"
  rm -rf "$staging"

  [[ -f "${readers}/sensor-ca.crt" ]] || install -m 0644 "${cert_dir}/sensor-ca.crt" "${readers}/sensor-ca.crt"
  [[ -f "${readers}/sensor-ca.key" ]] || install -m 0400 "${cert_dir}/sensor-ca.key" "${readers}/sensor-ca.key"

  set_stored_values "${INSTALL_ROOT}/install.env" \
    "PLATFORM_SENSOR_BIND=${SENSOR_BIND}" "PLATFORM_SENSOR_HOST_PORT=${SENSOR_PORT}" \
    "PLATFORM_SENSOR_AGENT_PORT=${AGENT_PORT}" "PLATFORM_SENSOR_AGENT_URL=https://${SENSOR_HOST}:${AGENT_PORT}"
  set_stored_values "${INSTALL_ROOT}/state" \
    "sensor_host=${SENSOR_HOST}" "sensor_origin=${SENSOR_ORIGIN}"
}

# Connector-only stores. The trust store holds the Sensor enrollment CA alone.
ensure_remote_sensor_stores() {
  [[ -n "$SENSOR_HOST" ]] || return 0
  local cert_dir="${INSTALL_ROOT}/certs"
  local readers="${cert_dir}/readers/core"
  set -a
  # shellcheck disable=SC1091
  source "${INSTALL_ROOT}/install.env"
  set +a
  if [[ ! -f "${readers}/sensor-connector-truststore.p12" ]]; then
    rm -f "${cert_dir}/sensor-connector-truststore.tmp"
    docker run --rm --network none \
      -v "${cert_dir}:/certs" \
      -e CORE_TRUSTSTORE_PASSWORD \
      eclipse-temurin:21-jre-alpine \
      keytool -importcert -noprompt -alias platform-sensor-ca -file /certs/sensor-ca.crt \
        -keystore /certs/sensor-connector-truststore.tmp -storetype PKCS12 \
        -storepass:env CORE_TRUSTSTORE_PASSWORD
    mv -f "${cert_dir}/sensor-connector-truststore.tmp" "${readers}/sensor-connector-truststore.p12"
  fi
  if [[ ! -f "${readers}/sensor-connector-keystore.p12" ]]; then
    ( umask 077
      openssl pkcs12 -export -name core -inkey "${cert_dir}/sensor-connector.key" -in "${cert_dir}/sensor-connector.crt" \
        -certfile "${cert_dir}/ca.crt" -out "${cert_dir}/sensor-connector-keystore.tmp" -passout "env:CORE_KEYSTORE_PASSWORD" )
    mv -f "${cert_dir}/sensor-connector-keystore.tmp" "${readers}/sensor-connector-keystore.p12"
  fi
  chmod 0644 "${readers}/sensor-ca.crt"
  chmod 0400 "${readers}/sensor-ca.key"
  chmod 0640 "${readers}/sensor-connector-keystore.p12" "${readers}/sensor-connector-truststore.p12"
  if [[ "$(id -u)" -eq 0 ]]; then
    chown 100:101 "${readers}/sensor-ca.crt" "${readers}/sensor-ca.key" \
      "${readers}/sensor-connector-keystore.p12" "${readers}/sensor-connector-truststore.p12" \
      "${cert_dir}/readers/sensor-infra/sensor-agent.key"
  fi
}

install_volume_names() {
  printf '%s\n' \
    platform_install_pg_data \
    platform_install_ch_data \
    platform_install_kafka_data \
    platform_install_valkey_data \
    platform_install_sensor_net_spool \
    platform_install_sensor_infra_spool \
    platform_install_sensor_agent_spool \
    platform_install_keycloak_build
}

refuse_existing_volumes() {
  local volume
  if ! command -v docker >/dev/null 2>&1; then
    if [[ "$PREPARE_ONLY" == "1" ]]; then
      return 0
    fi
    err "required command not found: docker"
    exit 1
  fi
  for volume in $(install_volume_names); do
    if docker volume inspect "$volume" >/dev/null 2>&1; then
      err "install data volume ${volume} already exists and this install root is missing or incomplete; refusing to replace passwords or the sealing key"
      exit 1
    fi
  done
}

generate_certs() {
  local cert_dir="${INSTALL_ROOT}/certs"
  mkdir -p "${cert_dir}/readers/core" "${cert_dir}/readers/ui" "${cert_dir}/readers/sensor-net" "${cert_dir}/readers/sensor-infra"
  chmod 0700 "${cert_dir}"

  openssl req -x509 -newkey rsa:2048 -sha256 -days 825 -nodes \
    -subj "/CN=platform-install-ca" \
    -keyout "${cert_dir}/ca.key" -out "${cert_dir}/ca.crt" >/dev/null 2>&1

  issue_cert() {
    local name="$1"
    local san="$2"
    openssl req -newkey rsa:2048 -nodes -sha256 -subj "/CN=${name}" \
      -keyout "${cert_dir}/${name}.key" -out "${cert_dir}/${name}.csr" >/dev/null 2>&1
    openssl x509 -req -in "${cert_dir}/${name}.csr" -CA "${cert_dir}/ca.crt" -CAkey "${cert_dir}/ca.key" \
      -CAcreateserial -days 825 -sha256 -extfile <(printf 'subjectAltName=%s\n' "$san") \
      -out "${cert_dir}/${name}.crt" >/dev/null 2>&1
    rm -f "${cert_dir}/${name}.csr"
    chmod 0600 "${cert_dir}/${name}.key"
  }

  issue_cert core "DNS:core,DNS:localhost"
  issue_cert ui "$(ui_certificate_san)"
  issue_cert keycloak "DNS:keycloak"
  issue_cert sensor-net "DNS:sensor-net"
  issue_cert sensor-infra "DNS:sensor-infra"
  chmod 0600 "${cert_dir}/ca.key"
  chmod 0644 "${cert_dir}/ca.crt" "${cert_dir}/core.crt" "${cert_dir}/ui.crt" "${cert_dir}/keycloak.crt" "${cert_dir}/sensor-net.crt" "${cert_dir}/sensor-infra.crt"

  install -m 0644 "${cert_dir}/ca.crt" "${cert_dir}/readers/core/ca.crt"
  install -m 0644 "${cert_dir}/sensor-net.crt" "${cert_dir}/readers/core/sensor-net.crt"
  install -m 0644 "${cert_dir}/sensor-infra.crt" "${cert_dir}/readers/core/sensor-infra.crt"
  install -m 0644 "${cert_dir}/ui.crt" "${cert_dir}/readers/ui/platform-dev.crt"
  install -m 0600 "${cert_dir}/ui.key" "${cert_dir}/readers/ui/platform-dev.key"
  install -m 0644 "${cert_dir}/ca.crt" "${cert_dir}/readers/ui/ca.crt"
  install -m 0644 "${cert_dir}/sensor-net.crt" "${cert_dir}/readers/sensor-net/sensor-net.crt"
  install -m 0600 "${cert_dir}/sensor-net.key" "${cert_dir}/readers/sensor-net/sensor-net.key"
  install -m 0644 "${cert_dir}/ca.crt" "${cert_dir}/readers/sensor-net/ca.crt"
  install -m 0644 "${cert_dir}/sensor-infra.crt" "${cert_dir}/readers/sensor-infra/sensor-infra.crt"
  install -m 0600 "${cert_dir}/sensor-infra.key" "${cert_dir}/readers/sensor-infra/sensor-infra.key"
  install -m 0644 "${cert_dir}/ca.crt" "${cert_dir}/readers/sensor-infra/ca.crt"
}

create_key_once() {
  local key_dir="${INSTALL_ROOT}/secrets"
  local key_file="${key_dir}/secret.key"
  mkdir -p "${key_dir}"
  chmod 0700 "${key_dir}"
  if [[ -f "${key_file}" ]]; then
    return 0
  fi
  umask 077
  openssl rand -base64 32 | tr -d '\r\n' > "${key_file}"
  printf '\n' >> "${key_file}"
  chmod 0400 "${key_file}"
  if [[ "$(id -u)" -eq 0 ]]; then
    chown 100:101 "${key_dir}" "${key_file}"
  elif [[ "$TEST_MODE" != "1" && "$PREPARE_ONLY" != "1" ]]; then
    err "sealing key ownership requires root"
    exit 1
  fi
}

write_configuration() {
  local pg ch vk ks ts admin_password keycloak_db subject_id keycloak_user_id
  pg="$(rand_secret)"
  ch="$(rand_secret)"
  vk="$(rand_secret)"
  ks="$(rand_secret)"
  ts="$(rand_secret)"
  admin_password="$(rand_secret)"
  keycloak_db="$(rand_secret)"
  subject_id="$(new_uuid)"
  keycloak_user_id="$(new_uuid)"
  for value in "$pg" "$ch" "$vk" "$ks" "$ts" "$admin_password" "$keycloak_db"; do
    assert_not_dev_default "$value"
  done

  mkdir -p "${INSTALL_ROOT}/admin" "${INSTALL_ROOT}/ui" "${INSTALL_ROOT}/secrets" "${INSTALL_ROOT}/core" "${INSTALL_ROOT}/postgres"
  chmod 0700 "${INSTALL_ROOT}" "${INSTALL_ROOT}/admin" "${INSTALL_ROOT}/ui" "${INSTALL_ROOT}/secrets" "${INSTALL_ROOT}/core" "${INSTALL_ROOT}/postgres"
  printf '%s\n' "$admin_password" | write_private "${INSTALL_ROOT}/admin/password" 0400
  printf '%s\n' "$vk" | write_private "${INSTALL_ROOT}/secrets/valkey.password" 0444
  printf '%s\n' "$keycloak_db" | write_private "${INSTALL_ROOT}/secrets/keycloak-db.password" 0400

  local origin="${UI_ORIGIN}"
  cat > "${INSTALL_ROOT}/ui/oidc-config.json" <<EOF
{
  "issuer": "https://keycloak:8443/realms/platform",
  "audience": "platform-core-api",
  "clientId": "platform-ui",
  "redirectUri": "${origin}/oidc/callback",
  "postLogoutRedirectUri": "${origin}/",
  "authorizationEndpoint": "${origin}/idp/realms/platform/protocol/openid-connect/auth",
  "tokenEndpoint": "${origin}/idp/realms/platform/protocol/openid-connect/token",
  "endSessionEndpoint": "${origin}/idp/realms/platform/protocol/openid-connect/logout"
}
EOF
  chmod 0644 "${INSTALL_ROOT}/ui/oidc-config.json"
  sed -e "s|__UI_ORIGIN__|${origin}|g" -e "s|__UI_HOST__|${UI_HOST}|g" "${REPO_ROOT}/deploy/install/nginx.conf.template" > "${INSTALL_ROOT}/ui/nginx.conf"
  chmod 0644 "${INSTALL_ROOT}/ui/nginx.conf"

  PLATFORM_INSTALL_ADMIN_PASSWORD_FILE="${INSTALL_ROOT}/admin/password" \
  python3 - "${INSTALL_ROOT}/keycloak-realm.json" "$keycloak_user_id" "$origin" <<'PY'
import json, os, sys
path, user_id, origin = sys.argv[1:4]
password = open(os.environ["PLATFORM_INSTALL_ADMIN_PASSWORD_FILE"], encoding="utf-8").read().strip()
realm = {
  "realm": "platform",
  "enabled": True,
  "registrationAllowed": False,
  "resetPasswordAllowed": False,
  "bruteForceProtected": True,
  "sslRequired": "all",
  "accessTokenLifespan": 300,
  "clients": [{
    "clientId": "platform-ui",
    "enabled": True,
    "protocol": "openid-connect",
    "publicClient": True,
    "standardFlowEnabled": True,
    "implicitFlowEnabled": False,
    "directAccessGrantsEnabled": False,
    "fullScopeAllowed": False,
    "redirectUris": [origin + "/oidc/callback"],
    "webOrigins": [origin],
    "attributes": {
      "pkce.code.challenge.method": "S256",
      "post.logout.redirect.uris": origin + "/"
    },
    "protocolMappers": [{
      "name": "platform-core-api-audience",
      "protocol": "openid-connect",
      "protocolMapper": "oidc-audience-mapper",
      "consentRequired": False,
      "config": {
        "included.custom.audience": "platform-core-api",
        "id.token.claim": "false",
        "access.token.claim": "true",
        "introspection.token.claim": "true"
      }
    }]
  }],
  "users": [{
    "id": user_id,
    "username": "administrator",
    "enabled": True,
    "emailVerified": True,
    "firstName": "Platform",
    "lastName": "Administrator",
    "email": "administrator@example.invalid",
    "credentials": [{"type": "password", "temporary": False, "value": password}]
  }]
}
with open(path, "w", encoding="utf-8") as fh:
    json.dump(realm, fh)
    fh.write("\n")
PY
  chmod 0600 "${INSTALL_ROOT}/keycloak-realm.json"

  cat > "${INSTALL_ROOT}/admin/directory.sql" <<EOF
BEGIN;
INSERT INTO platform.identity_provider_instance
    (provider_instance_id, provider_type, issuer_uri, audience, status)
VALUES
    ('platform-keycloak', 'OIDC', 'https://keycloak:8443/realms/platform', 'platform-core-api', 'ACTIVE')
ON CONFLICT DO NOTHING;
INSERT INTO platform.platform_subject (subject_id, status)
VALUES ('${subject_id}', 'ACTIVE')
ON CONFLICT DO NOTHING;
INSERT INTO platform.identity_mapping
    (provider_type, provider_instance_id, external_subject, subject_id, disabled)
VALUES
    ('OIDC', 'platform-keycloak', '${keycloak_user_id}', '${subject_id}', FALSE)
ON CONFLICT DO NOTHING;
INSERT INTO platform.subject_tenant_scope (subject_id, tenant_id, status)
VALUES ('${subject_id}', '018f0e0a-0000-7000-8000-000000000001', 'ACTIVE')
ON CONFLICT DO NOTHING;
INSERT INTO platform.permission_grant
    (grant_id, subject_id, tenant_id, permission, resource_type, scope_kind)
SELECT gen_random_uuid(), '${subject_id}'::uuid, '018f0e0a-0000-7000-8000-000000000001'::uuid, g.permission, g.resource_type, 'TENANT_WIDE'
FROM (VALUES
    ('tenant.read', 'TENANT'),
    ('tenant.update', 'TENANT'),
    ('site.read', 'SITE'),
    ('site.create', 'SITE'),
    ('site.update', 'SITE'),
    ('group.read', 'GROUP'),
    ('group.create', 'GROUP'),
    ('group.update', 'GROUP'),
    ('tag.read', 'TAG'),
    ('tag.create', 'TAG'),
    ('entity.read', 'ENTITY'),
    ('entity.create', 'ENTITY'),
    ('entity.update', 'ENTITY'),
    ('entity.identifier.read', 'ENTITY'),
    ('entity.identifier.create', 'ENTITY'),
    ('entity.identifier.remove', 'ENTITY_IDENTIFIER'),
    ('entity.group.read', 'ENTITY'),
    ('entity.group.assign', 'ENTITY'),
    ('entity.group.remove', 'ENTITY'),
    ('entity.tag.read', 'ENTITY'),
    ('entity.tag.assign', 'ENTITY'),
    ('entity.tag.remove', 'ENTITY'),
    ('credential.use', 'CREDENTIAL'),
    ('credential.edit', 'CREDENTIAL'),
    ('alerts.read', 'TENANT'),
    ('flow.read', 'TENANT'),
    ('ncm.read', 'TENANT'),
    ('ncm.backup', 'TENANT'),
    ('capability_pack.read', 'TENANT'),
    ('capability_pack.manage', 'TENANT')
) AS g(permission, resource_type)
WHERE NOT EXISTS (
    SELECT 1 FROM platform.permission_grant existing
    WHERE existing.subject_id = '${subject_id}'::uuid
      AND existing.permission = g.permission
);
COMMIT;
EOF
  chmod 0600 "${INSTALL_ROOT}/admin/directory.sql"

  cat > "${INSTALL_ROOT}/install.env" <<EOF
COMPOSE_PROJECT_NAME=${PROJECT}
COMPOSE_PROFILES=dev
PLATFORM_ENV=production
VITE_DEMO_MODE=true
PLATFORM_UI_HOST_PORT=${UI_PORT}
PLATFORM_INSTALL_UI_HOST=${UI_HOST}
PLATFORM_UI_BIND=${UI_BIND}
POSTGRES_DB=platform
POSTGRES_USER=platform_app
POSTGRES_PASSWORD=${pg}
CLICKHOUSE_DB=platform
CLICKHOUSE_USER=platform_app
CLICKHOUSE_PASSWORD=${ch}
VALKEY_PASSWORD=${vk}
CORE_KEYSTORE_PASSWORD=${ks}
CORE_TRUSTSTORE_PASSWORD=${ts}
KEYCLOAK_DB_PASSWORD=${keycloak_db}
PLATFORM_PG_DATA_VOLUME=platform_install_pg_data
PLATFORM_CH_DATA_VOLUME=platform_install_ch_data
PLATFORM_KAFKA_DATA_VOLUME=platform_install_kafka_data
PLATFORM_VALKEY_DATA_VOLUME=platform_install_valkey_data
PLATFORM_SENSOR_NET_SPOOL_VOLUME=platform_install_sensor_net_spool
PLATFORM_SENSOR_INFRA_SPOOL_VOLUME=platform_install_sensor_infra_spool
PLATFORM_INSTALL_CERT_DIR=${INSTALL_ROOT}/certs
PLATFORM_INSTALL_SECRET_KEY=${INSTALL_ROOT}/secrets/secret.key
PLATFORM_INSTALL_UI_DIR=${INSTALL_ROOT}/ui
PLATFORM_INSTALL_REALM=${INSTALL_ROOT}/keycloak-realm.json
PLATFORM_INSTALL_KEYCLOAK_BUILD_VOLUME=platform_install_keycloak_build
PLATFORM_INSTALL_VALKEY_PASSWORD_FILE=${INSTALL_ROOT}/secrets/valkey.password
PLATFORM_INSTALL_KEYCLOAK_DB_PASSWORD_FILE=${INSTALL_ROOT}/secrets/keycloak-db.password
PLATFORM_INSTALL_KEYCLOAK_INIT=${INSTALL_ROOT}/postgres/create-keycloak-db.sh
PLATFORM_INSTALL_CORE_JAVA_ARGS=${INSTALL_ROOT}/core/java.args
PLATFORM_INSTALL_VALKEY_START=${REPO_ROOT}/deploy/install/valkey-start.sh
PLATFORM_SECRET_KEY_FILE=/run/platform/secret.key
EOF

  cat > "${INSTALL_ROOT}/core/java.args" <<EOF
-XX:+UseContainerSupport
-XX:MaxRAMPercentage=75.0
-Djavax.net.ssl.trustStore=/certs/core-truststore.jks
-Djavax.net.ssl.trustStoreType=JKS
EOF
  chmod 0400 "${INSTALL_ROOT}/core/java.args"

  cat > "${INSTALL_ROOT}/postgres/create-keycloak-db.sh" <<'EOF'
#!/bin/sh
set -eu
password="$(tr -d '\r\n' < /run/platform/keycloak-db.password)"
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE USER keycloak WITH PASSWORD '${password}';
CREATE DATABASE keycloak OWNER keycloak;
SQL
EOF
  chmod 0700 "${INSTALL_ROOT}/postgres/create-keycloak-db.sh"
  chmod 0600 "${INSTALL_ROOT}/install.env"
  if grep -E 'platform_dev_|change_in_prod|poc-lab-override-before-up' "${INSTALL_ROOT}/install.env" >/dev/null; then
    err "installed configuration still contains a development default"
    exit 1
  fi

  cat > "${INSTALL_ROOT}/state" <<EOF
prepared=1
admin_subject=${subject_id}
admin_external_subject=${keycloak_user_id}
ui_host=${UI_HOST}
ui_origin=${UI_ORIGIN}
EOF
  chmod 0600 "${INSTALL_ROOT}/state"
}

# Private mail relays and webhook targets are refused unless their range is listed.
# Set PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS on any run to store or change the list.
store_notify_internal_cidrs() {
  local cidrs="${PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS:-}"
  local env_file="${INSTALL_ROOT}/install.env" tmp
  if [[ -z "$cidrs" ]]; then
    return 0
  fi
  if [[ ! "$cidrs" =~ ^[0-9a-fA-F.:,/]+$ ]]; then
    err "PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS must be comma-separated IP ranges without spaces"
    exit 1
  fi
  tmp="$(mktemp "${env_file}.XXXXXX")"
  grep -v '^PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS=' "$env_file" > "$tmp" || true
  printf 'PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS=%s\n' "$cidrs" >> "$tmp"
  chmod 0600 "$tmp"
  mv -f "$tmp" "$env_file"
}

# directory.sql is written once, so installs made before flow.read existed need the grant added.
# Any existing flow.read row, including a revoked one, is left alone.
ensure_flow_read_grant() {
  local directory="${INSTALL_ROOT}/admin/directory.sql"
  local subject_id tmp
  if [[ ! -f "$directory" ]]; then
    err "administrator directory seed is missing"
    exit 1
  fi
  if grep -q "'flow.read'" "$directory"; then
    return 0
  fi
  subject_id="$(awk -F= '$1 == "admin_subject" { print $2; exit }' "${INSTALL_ROOT}/state")"
  if [[ ! "$subject_id" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]; then
    err "install state does not record a valid administrator subject"
    exit 1
  fi
  tmp="$(mktemp "${directory}.XXXXXX")"
  cat "$directory" > "$tmp"
  cat >> "$tmp" <<EOF

BEGIN;
INSERT INTO platform.permission_grant
    (grant_id, subject_id, tenant_id, permission, resource_type, scope_kind)
SELECT gen_random_uuid(), scope.subject_id, scope.tenant_id, 'flow.read', 'TENANT', 'TENANT_WIDE'
FROM platform.subject_tenant_scope scope
JOIN platform.platform_subject subject ON subject.subject_id = scope.subject_id
WHERE scope.subject_id = '${subject_id}'::uuid
  AND scope.tenant_id = '018f0e0a-0000-7000-8000-000000000001'::uuid
  AND scope.status = 'ACTIVE'
  AND subject.status = 'ACTIVE'
  AND NOT EXISTS (
    SELECT 1 FROM platform.permission_grant existing
    WHERE existing.subject_id = scope.subject_id
      AND existing.tenant_id = scope.tenant_id
      AND existing.permission = 'flow.read'
);
COMMIT;
EOF
  chmod 0600 "$tmp"
  mv -f "$tmp" "$directory"
  log "Added the flow read permission for the installed administrator."
}

prepare_runtime_ownership() {
  if [[ "$(id -u)" -ne 0 ]]; then
    return 0
  fi
  # Keycloak runs as UID 1000 and must read its TLS key and the imported realm.
  chown 1000:0 "${INSTALL_ROOT}/certs/keycloak.key" "${INSTALL_ROOT}/keycloak-realm.json"
  chmod 0400 "${INSTALL_ROOT}/certs/keycloak.key" "${INSTALL_ROOT}/keycloak-realm.json"
  chmod 0644 "${INSTALL_ROOT}/certs/keycloak.crt"
  chown 100:101 "${INSTALL_ROOT}/core/java.args"
  chmod 0400 "${INSTALL_ROOT}/core/java.args"
  # PostgreSQL runs init scripts and reads its bootstrap password as UID 70 (postgres on Alpine).
  chown 70:70 "${INSTALL_ROOT}/postgres/create-keycloak-db.sh" "${INSTALL_ROOT}/secrets/keycloak-db.password"
  chmod 0500 "${INSTALL_ROOT}/postgres/create-keycloak-db.sh"
  chmod 0400 "${INSTALL_ROOT}/secrets/keycloak-db.password"
  # The install root stays mode 0700. The cache container must read its password file.
  chmod 0444 "${INSTALL_ROOT}/secrets/valkey.password"
}

ensure_pkcs12() {
  local cert_dir="${INSTALL_ROOT}/certs"
  if [[ -f "${cert_dir}/readers/core/core-keystore.p12" && -f "${cert_dir}/readers/core/core-truststore.p12" && -f "${cert_dir}/readers/core/core-truststore.jks" ]]; then
    return 0
  fi
  # Java trust stores need trusted certificate entries. keytool runs in the Core JRE image.
  set -a
  # shellcheck disable=SC1091
  source "${INSTALL_ROOT}/install.env"
  set +a
  if [[ ! -f "${cert_dir}/readers/core/core-truststore.p12" ]]; then
    docker run --rm --network none \
      -v "${cert_dir}:/certs" \
      -e CORE_TRUSTSTORE_PASSWORD \
      eclipse-temurin:21-jre-alpine \
      keytool -importcert -noprompt -alias platform-ca -file /certs/ca.crt \
        -keystore /certs/readers/core/core-truststore.p12 -storetype PKCS12 \
        -storepass:env CORE_TRUSTSTORE_PASSWORD
  fi
  if [[ ! -f "${cert_dir}/readers/core/core-truststore.jks" ]]; then
    docker run --rm --network none \
      -v "${cert_dir}:/certs" \
      -e CORE_TRUSTSTORE_PASSWORD \
      eclipse-temurin:21-jre-alpine \
      keytool -importcert -noprompt -alias platform-ca -file /certs/ca.crt \
        -keystore /certs/readers/core/core-truststore.jks -storetype JKS \
        -storepass:env CORE_TRUSTSTORE_PASSWORD
  fi
  if [[ ! -f "${cert_dir}/readers/core/core-keystore.p12" ]]; then
    openssl pkcs12 -export -name core -inkey "${cert_dir}/core.key" -in "${cert_dir}/core.crt" -certfile "${cert_dir}/ca.crt" \
      -out "${cert_dir}/readers/core/core-keystore.p12" -passout "env:CORE_KEYSTORE_PASSWORD"
  fi
  chmod 0640 "${cert_dir}/readers/core/core-keystore.p12" "${cert_dir}/readers/core/core-truststore.p12" "${cert_dir}/readers/core/core-truststore.jks"
  if [[ "$(id -u)" -eq 0 ]]; then
    chown 100:101 "${cert_dir}/readers/core/core-keystore.p12" "${cert_dir}/readers/core/core-truststore.p12" "${cert_dir}/readers/core/core-truststore.jks" \
      "${cert_dir}/readers/core/ca.crt" "${cert_dir}/readers/core/sensor-net.crt" "${cert_dir}/readers/core/sensor-infra.crt" \
      "${cert_dir}/readers/sensor-net/sensor-net.key" "${cert_dir}/readers/sensor-infra/sensor-infra.key"
  fi
}

# Installs made before the Sensor route block keep their old proxy file. Add only that block.
stage_proxy_sensor_block() {
  local conf="${INSTALL_ROOT}/ui/nginx.conf"
  local staged="${conf}.staged"
  rm -f "$staged"
  if [[ ! -f "$conf" ]]; then
    err "the UI proxy configuration is missing from the install root"
    exit 1
  fi
  if ! python3 - "${REPO_ROOT}/deploy/install/nginx.conf.template" "$conf" "$staged" <<'PY'
import re, sys

template_path, conf_path, staged_path = sys.argv[1:4]
block = re.compile(r"(?:[ \t]*#[^\n]*\n)*[ \t]*location[ \t]+\^~[ \t]+/api/v1/sensor/[ \t]*\{[ \t\n]*return[ \t]+404;[ \t\n]*\}\n")
anchor = re.compile(r"^[ \t]*location[ \t]+/api/[ \t]*\{", re.M)
with open(template_path, encoding="utf-8", newline="") as fh:
    template = fh.read()
with open(conf_path, encoding="utf-8", newline="") as fh:
    conf = fh.read()
wanted = block.search(template)
if not wanted:
    sys.exit("ERROR: the UI proxy template has no Sensor route block")
active = re.sub(r"#[^\n]*", "", conf)
if block.search(active):
    sys.exit(0)
if re.search(r"location[^{]*/api/v1/sensor", active) or len(anchor.findall(active)) != 1:
    sys.exit("ERROR: the installed UI proxy configuration was changed by hand; add 'location ^~ /api/v1/sensor/ { return 404; }' to it")
at = anchor.search(conf).start()
with open(staged_path, "w", encoding="utf-8", newline="") as fh:
    fh.write(conf[:at] + wanted.group(0) + "\n" + conf[at:])
PY
  then
    rm -f "$staged"
    exit 1
  fi
  if [[ -f "$staged" ]]; then
    chmod 0644 "$staged"
  fi
}

# Swap in the staged file. The marker survives a crash until the proxy container has been replaced.
apply_proxy_sensor_block() {
  local conf="${INSTALL_ROOT}/ui/nginx.conf"
  if [[ ! -f "${conf}.staged" ]]; then
    return 0
  fi
  cp -p "$conf" "${conf}.before-sensor-block"
  : > "${conf}.reload-pending"
  mv -f "${conf}.staged" "$conf"
  log "Added the Sensor route block to the UI proxy configuration."
}

start_services() {
  set -a
  # shellcheck disable=SC1091
  source "${INSTALL_ROOT}/install.env"
  set +a
  export PLATFORM_INSTALL_CERT_DIR PLATFORM_INSTALL_SECRET_KEY PLATFORM_INSTALL_UI_DIR PLATFORM_INSTALL_REALM
  local compose_files=(-f "${REPO_ROOT}/compose.yaml" -f "${REPO_ROOT}/deploy/install/compose.install.yaml")
  if [[ -n "$SENSOR_HOST" ]]; then
    compose_files+=(-f "${REPO_ROOT}/deploy/install/compose.remote-sensor.yaml")
  fi
  docker compose -p "$PROJECT" --env-file "${INSTALL_ROOT}/install.env" \
    "${compose_files[@]}" \
    build
  local proxy_conf="${INSTALL_ROOT}/ui/nginx.conf"
  if [[ -f "${proxy_conf}.staged" ]]; then
    if ! docker compose -p "$PROJECT" --env-file "${INSTALL_ROOT}/install.env" \
        -f "${REPO_ROOT}/compose.yaml" -f "${REPO_ROOT}/deploy/install/compose.install.yaml" \
        run --rm --no-deps -T -v "${proxy_conf}.staged:/etc/nginx/nginx.conf:ro" ui nginx -t; then
      rm -f "${proxy_conf}.staged"
      err "the updated UI proxy configuration failed validation; the installed one was kept"
      exit 1
    fi
    apply_proxy_sensor_block
  fi
  docker compose -p "$PROJECT" --env-file "${INSTALL_ROOT}/install.env" \
    "${compose_files[@]}" \
    up -d
  if [[ -f "${proxy_conf}.reload-pending" ]]; then
    # A single-file bind mount keeps the replaced file until the container is created again.
    docker compose -p "$PROJECT" --env-file "${INSTALL_ROOT}/install.env" \
      -f "${REPO_ROOT}/compose.yaml" -f "${REPO_ROOT}/deploy/install/compose.install.yaml" \
      up -d --no-deps --force-recreate ui
    rm -f "${proxy_conf}.reload-pending"
  fi
  local attempt=0
  until docker compose -p "$PROJECT" --env-file "${INSTALL_ROOT}/install.env" \
      "${compose_files[@]}" \
      exec -T core curl -k -f https://127.0.0.1:8443/actuator/health >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    if [[ "$attempt" -ge 60 ]]; then
      err "Core did not become healthy"
      exit 1
    fi
    sleep 5
  done
  docker compose -p "$PROJECT" --env-file "${INSTALL_ROOT}/install.env" \
    "${compose_files[@]}" \
    exec -T postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
    < "${INSTALL_ROOT}/admin/directory.sql"
  log "UI: ${UI_ORIGIN}/"
  if [[ -n "$SENSOR_ORIGIN" ]]; then
    log "Remote Sensor endpoint: ${SENSOR_ORIGIN}"
    log "Agent telemetry endpoint: https://${SENSOR_HOST}:${AGENT_PORT}"
  fi
  log "Administrator username: administrator"
  log "Administrator password file: ${INSTALL_ROOT}/admin/password"
}

main() {
  check_prerequisites
  resolve_ui_host
  resolve_sensor_host
  if ! state_complete; then
    refuse_existing_volumes
  fi
  mkdir -p "${INSTALL_ROOT}"
  chmod 0700 "${INSTALL_ROOT}"
  refuse_partial
  if state_complete; then
    assert_ui_host_unchanged
    assert_sensor_host_unchanged
    ensure_flow_read_grant
    log "Existing install state found. Keeping passwords, certificates and the sealing key."
    stage_proxy_sensor_block
  else
    generate_certs
    create_key_once
    write_configuration
    log "Created install configuration under the install root. Secrets were not printed."
  fi
  store_notify_internal_cidrs
  ensure_remote_sensor_material
  if [[ "$PREPARE_ONLY" == "1" ]]; then
    apply_proxy_sensor_block
    log "Prepare-only finished. Services were not started."
    exit 0
  fi
  prepare_runtime_ownership
  ensure_pkcs12
  ensure_remote_sensor_stores
  start_services
}

main "$@"
