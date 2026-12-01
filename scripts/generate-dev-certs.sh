#!/usr/bin/env bash
# Generate or preserve Platform development PKI for HTTPS and mTLS.
# Ordinary invocation never rotates identities. Explicit regenerate is opt-in.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CERT_DIR="${PLATFORM_DEV_CERT_DIR:-${REPO_ROOT}/deploy/docker/certs}"
READERS_DIR="${CERT_DIR}/readers"
REGENERATE="${PLATFORM_DEV_CERTS_REGENERATE:-0}"
# Conventional first Alpine system-user ids created by Core/Sensor Dockerfiles'
# `adduser -S platform`. Not a Dockerfile USER pin; override when images differ.
READER_UID="${PLATFORM_DEV_CERT_READER_UID:-100}"
READER_GID="${PLATFORM_DEV_CERT_READER_GID:-101}"

KEYSTORE_PASS="${PLATFORM_DEV_KEYSTORE_PASS:-platform_dev_keystore_pass}"
TRUSTSTORE_PASS="${PLATFORM_DEV_TRUSTSTORE_PASS:-platform_dev_truststore_pass}"

CANONICAL_FILES=(
  ca.crt ca.key
  core.crt core.key
  platform-dev.crt platform-dev.key
  core-keystore.p12 core-truststore.p12
  sensor-net.crt sensor-net.key
  sensor-infra.crt sensor-infra.key
  untrusted-ca.crt untrusted-ca.key
  untrusted-client.crt untrusted-client.key
)

PRIVATE_FILES=(
  ca.key core.key platform-dev.key
  sensor-net.key sensor-infra.key
  untrusted-ca.key untrusted-client.key
  core-keystore.p12 core-truststore.p12
)

PUBLIC_CERTS=(
  ca.crt core.crt platform-dev.crt
  sensor-net.crt sensor-infra.crt
  untrusted-ca.crt untrusted-client.crt
)

log() { printf '%s\n' "$*"; }
err() { printf 'ERROR: %s\n' "$*" >&2; }

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { err "required command not found: $1"; exit 1; }
}

require_cmd openssl
require_cmd docker
require_cmd sha256sum
require_cmd find
require_cmd chmod
require_cmd install

mkdir -p "${CERT_DIR}"

present_count=0
missing=()
for name in "${CANONICAL_FILES[@]}"; do
  if [[ -f "${CERT_DIR}/${name}" && -s "${CERT_DIR}/${name}" ]]; then
    present_count=$((present_count + 1))
  else
    missing+=("${name}")
  fi
done

canonical_hash() {
  (
    cd "${CERT_DIR}"
    printf '%s\n' "${CANONICAL_FILES[@]}" | LC_ALL=C sort | while read -r name; do
      [[ -f "${name}" ]] || continue
      sha256sum "${name}"
    done
  )
}

pubkey_of_cert() { openssl x509 -in "$1" -noout -pubkey 2>/dev/null; }
pubkey_of_key() { openssl pkey -in "$1" -pubout 2>/dev/null; }

validate_existing() {
  local name cert key

  for name in "${CANONICAL_FILES[@]}"; do
    [[ -f "${CERT_DIR}/${name}" && -s "${CERT_DIR}/${name}" ]] || {
      err "incomplete development PKI: missing ${name}"
      return 1
    }
  done

  openssl x509 -in "${CERT_DIR}/ca.crt" -noout >/dev/null 2>&1 || {
    err "invalid CA certificate"
    return 1
  }
  openssl x509 -in "${CERT_DIR}/ca.crt" -noout -checkend 0 >/dev/null 2>&1 || {
    err "CA certificate is expired"
    return 1
  }

  for name in core platform-dev sensor-net sensor-infra; do
    cert="${CERT_DIR}/${name}.crt"
    key="${CERT_DIR}/${name}.key"
    openssl x509 -in "${cert}" -noout >/dev/null 2>&1 || {
      err "invalid certificate: ${name}.crt"
      return 1
    }
    openssl x509 -in "${cert}" -noout -checkend 0 >/dev/null 2>&1 || {
      err "expired certificate: ${name}.crt"
      return 1
    }
    openssl verify -CAfile "${CERT_DIR}/ca.crt" "${cert}" >/dev/null 2>&1 || {
      err "certificate does not verify against development CA: ${name}.crt"
      return 1
    }
    [[ "$(pubkey_of_cert "${cert}")" == "$(pubkey_of_key "${key}")" ]] || {
      err "certificate/key mismatch: ${name}"
      return 1
    }
  done

  # platform-dev is the UI server identity and must match Core's public cert bytes.
  cmp -s "${CERT_DIR}/platform-dev.crt" "${CERT_DIR}/core.crt" || {
    err "platform-dev.crt must match core.crt"
    return 1
  }
  [[ "$(pubkey_of_key "${CERT_DIR}/platform-dev.key")" == "$(pubkey_of_key "${CERT_DIR}/core.key")" ]] || {
    err "platform-dev.key must match core.key"
    return 1
  }

  openssl pkcs12 -in "${CERT_DIR}/core-keystore.p12" -passin "pass:${KEYSTORE_PASS}" -nokeys >/dev/null 2>&1 || {
    err "core-keystore.p12 is unreadable or password-mismatched"
    return 1
  }
  openssl pkcs12 -in "${CERT_DIR}/core-truststore.p12" -passin "pass:${TRUSTSTORE_PASS}" -nokeys >/dev/null 2>&1 || {
    err "core-truststore.p12 is unreadable or password-mismatched"
    return 1
  }

  openssl verify -CAfile "${CERT_DIR}/untrusted-ca.crt" "${CERT_DIR}/untrusted-client.crt" >/dev/null 2>&1 || {
    err "untrusted-client.crt does not verify against untrusted-ca.crt"
    return 1
  }
  if openssl verify -CAfile "${CERT_DIR}/ca.crt" "${CERT_DIR}/untrusted-client.crt" >/dev/null 2>&1; then
    err "untrusted-client.crt unexpectedly verifies against the development CA"
    return 1
  fi
  [[ "$(pubkey_of_cert "${CERT_DIR}/untrusted-client.crt")" == "$(pubkey_of_key "${CERT_DIR}/untrusted-client.key")" ]] || {
    err "untrusted-client certificate/key mismatch"
    return 1
  }

  return 0
}

apply_canonical_modes() {
  local f
  for f in "${PRIVATE_FILES[@]}"; do
    [[ -f "${CERT_DIR}/${f}" ]] || continue
    chmod 0600 "${CERT_DIR}/${f}"
  done
  for f in "${PUBLIC_CERTS[@]}"; do
    [[ -f "${CERT_DIR}/${f}" ]] || continue
    chmod 0644 "${CERT_DIR}/${f}"
  done
  chmod 0755 "${CERT_DIR}"
}

install_reader_file() {
  local src="$1" dest="$2" mode="$3"
  install -m "${mode}" "${src}" "${dest}"
}

sync_reader_projections() {
  local tmp host_uid host_gid
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-cert-readers.XXXXXX")"
  host_uid="$(id -u)"
  host_gid="$(id -g)"

  mkdir -p \
    "${tmp}/core" \
    "${tmp}/ui" \
    "${tmp}/sensor-net" \
    "${tmp}/sensor-infra"

  # Core: stores + public enrollment certs + public CA. No CA/private Sensor keys.
  install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/core/ca.crt" 0644
  install_reader_file "${CERT_DIR}/core-keystore.p12" "${tmp}/core/core-keystore.p12" 0600
  install_reader_file "${CERT_DIR}/core-truststore.p12" "${tmp}/core/core-truststore.p12" 0600
  install_reader_file "${CERT_DIR}/sensor-net.crt" "${tmp}/core/sensor-net.crt" 0644
  install_reader_file "${CERT_DIR}/sensor-infra.crt" "${tmp}/core/sensor-infra.crt" 0644

  # UI: server identity + public CA only.
  install_reader_file "${CERT_DIR}/platform-dev.crt" "${tmp}/ui/platform-dev.crt" 0644
  install_reader_file "${CERT_DIR}/platform-dev.key" "${tmp}/ui/platform-dev.key" 0600
  install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/ui/ca.crt" 0644

  # Sensors: per-identity isolation.
  install_reader_file "${CERT_DIR}/sensor-net.crt" "${tmp}/sensor-net/sensor-net.crt" 0644
  install_reader_file "${CERT_DIR}/sensor-net.key" "${tmp}/sensor-net/sensor-net.key" 0600
  install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/sensor-net/ca.crt" 0644

  install_reader_file "${CERT_DIR}/sensor-infra.crt" "${tmp}/sensor-infra/sensor-infra.crt" 0644
  install_reader_file "${CERT_DIR}/sensor-infra.key" "${tmp}/sensor-infra/sensor-infra.key" 0600
  install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/sensor-infra/ca.crt" 0644

  # Publish via container root so prior uid/gid-owned projections can be replaced
  # without host permission failures, then apply least-privilege ownership/modes.
  if ! docker run --rm \
    -v "${tmp}:/stage:ro" \
    -v "${CERT_DIR}:/certs" \
    alpine:3.20 \
    sh -c "rm -rf /certs/readers /certs/.readers-stage.* /certs/.generate-stage.* && \
      mkdir -p /certs/readers && \
      cp -a /stage/. /certs/readers/ && \
      chown -R ${READER_UID}:${READER_GID} /certs/readers/core /certs/readers/sensor-net /certs/readers/sensor-infra && \
      chown -R ${host_uid}:${host_gid} /certs/readers/ui && \
      chmod 0755 /certs/readers /certs/readers/core /certs/readers/sensor-net /certs/readers/sensor-infra /certs/readers/ui && \
      chmod 0644 /certs/readers/core/*.crt /certs/readers/sensor-net/*.crt /certs/readers/sensor-infra/*.crt /certs/readers/ui/*.crt && \
      chmod 0600 /certs/readers/core/*.p12 /certs/readers/sensor-net/*.key /certs/readers/sensor-infra/*.key /certs/readers/ui/*.key"; then
    rm -rf "${tmp}"
    err "failed to publish reader projections"
    return 1
  fi

  rm -rf "${tmp}"
}

generate_into() {
  local out="$1"
  mkdir -p "${out}"

  log "==> Generating Platform development PKI for HTTPS and mTLS..."

  log "--> [1/6] Generating Platform Root CA..."
  openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "${out}/ca.key" \
    -out "${out}/ca.crt" \
    -days 365 \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Engineering/CN=Platform-Dev-Root-CA" \
    2>/dev/null

  log "--> [2/6] Generating Core Server TLS Certificate..."
  cat <<EOF > "${out}/core_san.cnf"
[v3_req]
keyUsage = critical, digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth, clientAuth
subjectAltName = @alt_names

[alt_names]
DNS.1 = localhost
DNS.2 = core
DNS.3 = platform-core
DNS.4 = ui
DNS.5 = platform-ui
IP.1 = 127.0.0.1
EOF

  openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/core.key" \
    -out "${out}/core.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Engineering/CN=core" \
    2>/dev/null

  openssl x509 -req \
    -in "${out}/core.csr" \
    -CA "${out}/ca.crt" \
    -CAkey "${out}/ca.key" \
    -CAcreateserial \
    -out "${out}/core.crt" \
    -days 365 \
    -extfile "${out}/core_san.cnf" \
    -extensions v3_req \
    2>/dev/null

  cp "${out}/core.crt" "${out}/platform-dev.crt"
  cp "${out}/core.key" "${out}/platform-dev.key"

  log "--> [3/6] Packaging Java PKCS12 Keystore & Truststore for Core..."
  openssl pkcs12 -export \
    -in "${out}/core.crt" \
    -inkey "${out}/core.key" \
    -out "${out}/core-keystore.p12" \
    -name core \
    -passout "pass:${KEYSTORE_PASS}" \
    2>/dev/null

  rm -f "${out}/core-truststore.p12"
  docker run --rm \
    -u "$(id -u):$(id -g)" \
    -v "${out}:/certs" \
    -w /certs \
    eclipse-temurin:21-jre-alpine \
    keytool -importcert -noprompt \
    -alias platform-root-ca \
    -file /certs/ca.crt \
    -keystore /certs/core-truststore.p12 \
    -storepass "${TRUSTSTORE_PASS}" \
    -storetype PKCS12 >/dev/null 2>&1

  log "--> [4/6] Generating Network Sensor mTLS Client Certificate..."
  openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/sensor-net.key" \
    -out "${out}/sensor-net.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Sensors/CN=sensor-net-01.sensor.platform.local" \
    2>/dev/null

  openssl x509 -req \
    -in "${out}/sensor-net.csr" \
    -CA "${out}/ca.crt" \
    -CAkey "${out}/ca.key" \
    -CAcreateserial \
    -out "${out}/sensor-net.crt" \
    -days 365 \
    2>/dev/null

  log "--> [5/6] Generating Infrastructure Sensor mTLS Client Certificate..."
  openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/sensor-infra.key" \
    -out "${out}/sensor-infra.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Sensors/CN=sensor-infra-01.sensor.platform.local" \
    2>/dev/null

  openssl x509 -req \
    -in "${out}/sensor-infra.csr" \
    -CA "${out}/ca.crt" \
    -CAkey "${out}/ca.key" \
    -CAcreateserial \
    -out "${out}/sensor-infra.crt" \
    -days 365 \
    2>/dev/null

  log "--> [6/6] Generating Untrusted Test Certificate for Negative Verification..."
  openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "${out}/untrusted-ca.key" \
    -out "${out}/untrusted-ca.crt" \
    -days 365 \
    -subj "/C=US/ST=Dev/L=Dev/O=Untrusted/OU=Rogue/CN=Untrusted-Rogue-CA" \
    2>/dev/null

  openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/untrusted-client.key" \
    -out "${out}/untrusted-client.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Untrusted/OU=Rogue/CN=untrusted-rogue-sensor.local" \
    2>/dev/null

  openssl x509 -req \
    -in "${out}/untrusted-client.csr" \
    -CA "${out}/untrusted-ca.crt" \
    -CAkey "${out}/untrusted-ca.key" \
    -CAcreateserial \
    -out "${out}/untrusted-client.crt" \
    -days 365 \
    2>/dev/null

  rm -f "${out}"/*.csr "${out}"/*.cnf "${out}"/*.srl
}

publish_from_stage() {
  local stage="$1"
  local name
  for name in "${CANONICAL_FILES[@]}"; do
    [[ -f "${stage}/${name}" && -s "${stage}/${name}" ]] || {
      err "staged generation missing ${name}; leaving existing material untouched"
      return 1
    }
  done
  for name in "${CANONICAL_FILES[@]}"; do
    install -m 0600 "${stage}/${name}" "${CERT_DIR}/${name}.new"
  done
  for name in "${CANONICAL_FILES[@]}"; do
    mv -f "${CERT_DIR}/${name}.new" "${CERT_DIR}/${name}"
  done
}

preserve_existing() {
  local before after
  before="$(canonical_hash)"
  if ! validate_existing; then
    err "existing development PKI is partial, mismatched, expired, or invalid"
    err "refusing to overwrite identities; fix or remove the incomplete material, or set PLATFORM_DEV_CERTS_REGENERATE=1 for explicit replacement"
    return 1
  fi
  apply_canonical_modes
  sync_reader_projections
  after="$(canonical_hash)"
  if [[ "${before}" != "${after}" ]]; then
    err "internal error: preserve path mutated canonical PKI bytes"
    return 1
  fi
  log "==> Existing development PKI preserved unchanged in ${CERT_DIR}."
  log "    Reader projections refreshed under ${READERS_DIR} for Compose mounts."
}

generate_fresh_or_replace() {
  local stage
  stage="$(mktemp -d "${CERT_DIR}/.generate-stage.XXXXXX")"
  # shellcheck disable=SC2064
  trap "rm -rf '${stage}'" RETURN

  if ! generate_into "${stage}"; then
    err "generation failed; existing secret material was not modified"
    return 1
  fi
  if ! publish_from_stage "${stage}"; then
    err "publish failed; existing secret material was not modified"
    return 1
  fi
  apply_canonical_modes
  sync_reader_projections
  log "==> Development PKI and mTLS credentials successfully generated in ${CERT_DIR}."
  log "    Reader projections published under ${READERS_DIR}."
}

if [[ "${REGENERATE}" == "1" ]]; then
  log "==> Explicit PLATFORM_DEV_CERTS_REGENERATE=1: replacing development PKI..."
  generate_fresh_or_replace
elif (( present_count == 0 )); then
  generate_fresh_or_replace
elif (( present_count == ${#CANONICAL_FILES[@]} )); then
  preserve_existing
else
  err "incomplete development PKI in ${CERT_DIR} (missing: ${missing[*]})"
  err "refusing to overwrite or mint a replacement CA; remove the partial set or set PLATFORM_DEV_CERTS_REGENERATE=1"
  exit 1
fi
