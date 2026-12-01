#!/usr/bin/env bash
# Generate or preserve Platform development PKI for HTTPS and mTLS.
# Ordinary invocation never rotates identities. Explicit regenerate is opt-in.
#
# Docker is optional (PLATFORM_DEV_CERT_ALLOW_DOCKER=1) for reader uid remapping only.
# Truststore/keystore creation uses OpenSSL so generation does not require a daemon.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CERT_DIR="${PLATFORM_DEV_CERT_DIR:-${REPO_ROOT}/deploy/docker/certs}"
READERS_DIR="${CERT_DIR}/readers"
REGENERATE="${PLATFORM_DEV_CERTS_REGENERATE:-0}"
ALLOW_DOCKER="${PLATFORM_DEV_CERT_ALLOW_DOCKER:-0}"
# Conventional first Alpine system-user ids from Core/Sensor Dockerfiles' adduser -S.
# Not a Dockerfile USER pin; used only when Docker ownership remap is explicitly allowed.
READER_UID="${PLATFORM_DEV_CERT_READER_UID:-100}"
READER_GID="${PLATFORM_DEV_CERT_READER_GID:-101}"
# Test-only fault injection points, e.g. publish:core.key / generate:after-ca / project
FAIL_AT="${PLATFORM_DEV_CERTS_FAIL_AT:-}"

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
require_cmd sha256sum
require_cmd find
require_cmd chmod
require_cmd install
require_cmd mktemp
require_cmd cmp

injected_fail() {
  local point="$1"
  if [[ -n "${FAIL_AT}" && "${FAIL_AT}" == "${point}" ]]; then
    err "injected failure at ${point}"
    return 73
  fi
  return 0
}

run_or_fail() {
  local msg="$1"
  shift
  if ! "$@"; then
    err "${msg}"
    return 1
  fi
  return 0
}

ensure_cert_dir() {
  if [[ -e "${CERT_DIR}" && ! -d "${CERT_DIR}" ]]; then
    err "CERT_DIR exists and is not a directory: ${CERT_DIR}"
    return 1
  fi
  if [[ -L "${CERT_DIR}" ]]; then
    err "CERT_DIR must not be a symlink: ${CERT_DIR}"
    return 1
  fi
  mkdir -p "${CERT_DIR}" || { err "unable to create CERT_DIR ${CERT_DIR}"; return 1; }
}

# Canonical paths must be regular files inside CERT_DIR (no symlinks / outside targets).
assert_canonical_path() {
  local name="$1"
  local path="${CERT_DIR}/${name}"
  case "${name}" in
    */*|.*)
      err "illegal canonical name: ${name}"
      return 1
      ;;
  esac
  if [[ -L "${path}" ]]; then
    err "refusing symlink canonical path ${name} (outside-target mutation is not permitted)"
    return 1
  fi
  if [[ -e "${path}" && ! -f "${path}" ]]; then
    err "canonical path ${name} is not a regular file"
    return 1
  fi
  return 0
}

assert_all_canonical_paths_safe() {
  local name
  for name in "${CANONICAL_FILES[@]}"; do
    assert_canonical_path "${name}" || return 1
  done
  return 0
}

present_count=0
missing=()

count_present() {
  present_count=0
  missing=()
  local name
  for name in "${CANONICAL_FILES[@]}"; do
    if [[ -f "${CERT_DIR}/${name}" && -s "${CERT_DIR}/${name}" && ! -L "${CERT_DIR}/${name}" ]]; then
      present_count=$((present_count + 1))
    else
      missing+=("${name}")
    fi
  done
}

canonical_hash_in() {
  local dir="$1"
  (
    cd "${dir}"
    printf '%s\n' "${CANONICAL_FILES[@]}" | LC_ALL=C sort | while read -r name; do
      [[ -f "${name}" ]] || continue
      sha256sum "${name}"
    done
  )
}

pubkey_of_cert() { openssl x509 -in "$1" -noout -pubkey 2>/dev/null; }
pubkey_of_key() { openssl pkey -in "$1" -pubout 2>/dev/null; }
fp_of_cert() { openssl x509 -in "$1" -noout -fingerprint -sha256 2>/dev/null; }

p12_leaf_cert_pem() {
  # Emit the leaf/certificate bag(s) from a PKCS12 as PEM.
  openssl pkcs12 -in "$1" -passin "pass:$2" -nokeys 2>/dev/null
}

p12_private_key_pem() {
  openssl pkcs12 -in "$1" -passin "pass:$2" -nocerts -nodes 2>/dev/null
}

pem_cert_fp_from_stream() {
  openssl x509 -noout -fingerprint -sha256 2>/dev/null
}

pem_pubkey_from_key_stream() {
  openssl pkey -pubout 2>/dev/null
}

validate_pki_dir() {
  local dir="$1"
  local name cert key ca_fp leaf_fp store_fp key_pub store_pub leaf_pem key_pem

  for name in "${CANONICAL_FILES[@]}"; do
    if [[ -L "${dir}/${name}" ]]; then
      err "symlink not allowed in PKI set: ${name}"
      return 1
    fi
    if [[ ! -f "${dir}/${name}" || ! -s "${dir}/${name}" ]]; then
      err "incomplete development PKI: missing ${name}"
      return 1
    fi
  done

  openssl x509 -in "${dir}/ca.crt" -noout >/dev/null 2>&1 || {
    err "invalid CA certificate"
    return 1
  }
  openssl x509 -in "${dir}/ca.crt" -noout -checkend 0 >/dev/null 2>&1 || {
    err "CA certificate is expired"
    return 1
  }
  [[ "$(pubkey_of_cert "${dir}/ca.crt")" == "$(pubkey_of_key "${dir}/ca.key")" ]] || {
    err "CA certificate/key mismatch"
    return 1
  }
  ca_fp="$(fp_of_cert "${dir}/ca.crt")"

  for name in core platform-dev sensor-net sensor-infra; do
    cert="${dir}/${name}.crt"
    key="${dir}/${name}.key"
    openssl x509 -in "${cert}" -noout >/dev/null 2>&1 || {
      err "invalid certificate: ${name}.crt"
      return 1
    }
    openssl x509 -in "${cert}" -noout -checkend 0 >/dev/null 2>&1 || {
      err "expired certificate: ${name}.crt"
      return 1
    }
    openssl verify -CAfile "${dir}/ca.crt" "${cert}" >/dev/null 2>&1 || {
      err "certificate does not verify against development CA: ${name}.crt"
      return 1
    }
    [[ "$(pubkey_of_cert "${cert}")" == "$(pubkey_of_key "${key}")" ]] || {
      err "certificate/key mismatch: ${name}"
      return 1
    }
  done

  cmp -s "${dir}/platform-dev.crt" "${dir}/core.crt" || {
    err "platform-dev.crt must match core.crt"
    return 1
  }
  [[ "$(pubkey_of_key "${dir}/platform-dev.key")" == "$(pubkey_of_key "${dir}/core.key")" ]] || {
    err "platform-dev.key must match core.key"
    return 1
  }

  # Keystore must contain the Core leaf AND its private key (not cert-only, not wrong identity).
  leaf_pem="$(p12_leaf_cert_pem "${dir}/core-keystore.p12" "${KEYSTORE_PASS}")" || {
    err "core-keystore.p12 is unreadable or password-mismatched"
    return 1
  }
  [[ -n "${leaf_pem}" ]] || {
    err "core-keystore.p12 contains no certificate"
    return 1
  }
  store_fp="$(printf '%s\n' "${leaf_pem}" | pem_cert_fp_from_stream)" || {
    err "core-keystore.p12 certificate could not be parsed"
    return 1
  }
  leaf_fp="$(fp_of_cert "${dir}/core.crt")"
  [[ "${store_fp}" == "${leaf_fp}" ]] || {
    err "core-keystore.p12 certificate identity does not match core.crt"
    return 1
  }
  key_pem="$(p12_private_key_pem "${dir}/core-keystore.p12" "${KEYSTORE_PASS}")" || true
  [[ -n "${key_pem}" ]] || {
    err "core-keystore.p12 is missing a private key entry"
    return 1
  }
  store_pub="$(printf '%s\n' "${key_pem}" | pem_pubkey_from_key_stream)" || {
    err "core-keystore.p12 private key could not be parsed"
    return 1
  }
  key_pub="$(pubkey_of_key "${dir}/core.key")"
  [[ "${store_pub}" == "${key_pub}" ]] || {
    err "core-keystore.p12 private key does not match core.key"
    return 1
  }

  # Truststore must contain the intended development CA only (not the untrusted CA).
  leaf_pem="$(p12_leaf_cert_pem "${dir}/core-truststore.p12" "${TRUSTSTORE_PASS}")" || {
    err "core-truststore.p12 is unreadable or password-mismatched"
    return 1
  }
  [[ -n "${leaf_pem}" ]] || {
    err "core-truststore.p12 contains no certificate"
    return 1
  }
  store_fp="$(printf '%s\n' "${leaf_pem}" | pem_cert_fp_from_stream)" || {
    err "core-truststore.p12 certificate could not be parsed"
    return 1
  }
  [[ "${store_fp}" == "${ca_fp}" ]] || {
    err "core-truststore.p12 trust anchor does not match ca.crt"
    return 1
  }
  # Negative: extracted trust anchor must verify Sensor leaf and reject untrusted client.
  local tmp_ca
  tmp_ca="$(mktemp)"
  if ! printf '%s\n' "${leaf_pem}" >"${tmp_ca}"; then
    rm -f "${tmp_ca}"
    err "unable to materialize truststore CA for verification"
    return 1
  fi
  if ! openssl verify -CAfile "${tmp_ca}" "${dir}/sensor-net.crt" >/dev/null 2>&1; then
    rm -f "${tmp_ca}"
    err "truststore CA does not verify sensor-net.crt"
    return 1
  fi
  if openssl verify -CAfile "${tmp_ca}" "${dir}/untrusted-client.crt" >/dev/null 2>&1; then
    rm -f "${tmp_ca}"
    err "truststore CA unexpectedly verifies untrusted-client.crt"
    return 1
  fi
  rm -f "${tmp_ca}"

  openssl verify -CAfile "${dir}/untrusted-ca.crt" "${dir}/untrusted-client.crt" >/dev/null 2>&1 || {
    err "untrusted-client.crt does not verify against untrusted-ca.crt"
    return 1
  }
  [[ "$(pubkey_of_cert "${dir}/untrusted-ca.crt")" == "$(pubkey_of_key "${dir}/untrusted-ca.key")" ]] || {
    err "untrusted CA certificate/key mismatch"
    return 1
  }
  if openssl verify -CAfile "${dir}/ca.crt" "${dir}/untrusted-client.crt" >/dev/null 2>&1; then
    err "untrusted-client.crt unexpectedly verifies against the development CA"
    return 1
  fi
  [[ "$(pubkey_of_cert "${dir}/untrusted-client.crt")" == "$(pubkey_of_key "${dir}/untrusted-client.key")" ]] || {
    err "untrusted-client certificate/key mismatch"
    return 1
  }

  return 0
}

mode_for_name() {
  local name="$1"
  case "${name}" in
    *.key|*.p12) printf '0600' ;;
    *.crt) printf '0644' ;;
    *) printf '0600' ;;
  esac
}

apply_canonical_modes() {
  local f path mode
  assert_all_canonical_paths_safe || return 1
  for f in "${PRIVATE_FILES[@]}"; do
    path="${CERT_DIR}/${f}"
    [[ -f "${path}" ]] || continue
    chmod 0600 "${path}" || { err "chmod failed for ${f}"; return 1; }
  done
  for f in "${PUBLIC_CERTS[@]}"; do
    path="${CERT_DIR}/${f}"
    [[ -f "${path}" ]] || continue
    chmod 0644 "${path}" || { err "chmod failed for ${f}"; return 1; }
  done
  chmod 0755 "${CERT_DIR}" || { err "chmod failed for CERT_DIR"; return 1; }
  return 0
}

cleanup_new_intermediates() {
  local name
  for name in "${CANONICAL_FILES[@]}"; do
    rm -f "${CERT_DIR}/${name}.new"
  done
}

snapshot_usable_state() {
  local dest="$1"
  local name
  mkdir -p "${dest}" || return 1
  for name in "${CANONICAL_FILES[@]}"; do
    if [[ -f "${CERT_DIR}/${name}" ]]; then
      cp -a "${CERT_DIR}/${name}" "${dest}/${name}" || return 1
    fi
  done
  if [[ -d "${READERS_DIR}" ]]; then
    rm -rf "${dest}/readers"
    cp -a "${READERS_DIR}" "${dest}/readers" || return 1
  fi
  return 0
}

restore_usable_state() {
  local src="$1"
  local name
  for name in "${CANONICAL_FILES[@]}"; do
    if [[ -f "${src}/${name}" ]]; then
      assert_canonical_path "${name}" || return 1
      cp -a "${src}/${name}" "${CERT_DIR}/${name}" || return 1
    fi
  done
  if [[ -d "${src}/readers" ]]; then
    rm -rf "${READERS_DIR}"
    cp -a "${src}/readers" "${READERS_DIR}" || return 1
  fi
  apply_canonical_modes || return 1
  return 0
}

install_reader_file() {
  local src="$1" dest="$2" mode="$3"
  install -m "${mode}" "${src}" "${dest}"
}

sync_reader_projections() {
  local tmp host_uid host_gid
  injected_fail "project" || return 1

  tmp="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-cert-readers.XXXXXX")" || return 1
  host_uid="$(id -u)"
  host_gid="$(id -g)"

  mkdir -p \
    "${tmp}/core" \
    "${tmp}/ui" \
    "${tmp}/sensor-net" \
    "${tmp}/sensor-infra" || {
    rm -rf "${tmp}"
    return 1
  }

  if ! {
    install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/core/ca.crt" 0644 &&
      install_reader_file "${CERT_DIR}/core-keystore.p12" "${tmp}/core/core-keystore.p12" 0600 &&
      install_reader_file "${CERT_DIR}/core-truststore.p12" "${tmp}/core/core-truststore.p12" 0600 &&
      install_reader_file "${CERT_DIR}/sensor-net.crt" "${tmp}/core/sensor-net.crt" 0644 &&
      install_reader_file "${CERT_DIR}/sensor-infra.crt" "${tmp}/core/sensor-infra.crt" 0644 &&
      install_reader_file "${CERT_DIR}/platform-dev.crt" "${tmp}/ui/platform-dev.crt" 0644 &&
      install_reader_file "${CERT_DIR}/platform-dev.key" "${tmp}/ui/platform-dev.key" 0600 &&
      install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/ui/ca.crt" 0644 &&
      install_reader_file "${CERT_DIR}/sensor-net.crt" "${tmp}/sensor-net/sensor-net.crt" 0644 &&
      install_reader_file "${CERT_DIR}/sensor-net.key" "${tmp}/sensor-net/sensor-net.key" 0600 &&
      install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/sensor-net/ca.crt" 0644 &&
      install_reader_file "${CERT_DIR}/sensor-infra.crt" "${tmp}/sensor-infra/sensor-infra.crt" 0644 &&
      install_reader_file "${CERT_DIR}/sensor-infra.key" "${tmp}/sensor-infra/sensor-infra.key" 0600 &&
      install_reader_file "${CERT_DIR}/ca.crt" "${tmp}/sensor-infra/ca.crt" 0644
  }; then
    rm -rf "${tmp}"
    err "failed to stage reader projections"
    return 1
  fi

  # Default: host-owned projections with least-privilege modes (no daemon required).
  # Optional Docker remap is admitted only when PLATFORM_DEV_CERT_ALLOW_DOCKER=1.
  if [[ "${ALLOW_DOCKER}" == "1" ]]; then
    if ! docker run --rm \
      -v "${tmp}:/stage:ro" \
      -v "${CERT_DIR}:/certs" \
      alpine:3.20 \
      sh -c "rm -rf /certs/readers && mkdir -p /certs/readers && cp -a /stage/. /certs/readers/ && \
        chown -R ${READER_UID}:${READER_GID} /certs/readers/core /certs/readers/sensor-net /certs/readers/sensor-infra && \
        chown -R ${host_uid}:${host_gid} /certs/readers/ui && \
        chmod 0755 /certs/readers /certs/readers/core /certs/readers/sensor-net /certs/readers/sensor-infra /certs/readers/ui && \
        chmod 0644 /certs/readers/core/*.crt /certs/readers/sensor-net/*.crt /certs/readers/sensor-infra/*.crt /certs/readers/ui/*.crt && \
        chmod 0600 /certs/readers/core/*.p12 /certs/readers/sensor-net/*.key /certs/readers/sensor-infra/*.key /certs/readers/ui/*.key"; then
      rm -rf "${tmp}"
      err "failed to publish reader projections via Docker"
      return 1
    fi
  else
    rm -rf "${READERS_DIR}"
    if ! mv "${tmp}" "${READERS_DIR}"; then
      err "failed to publish reader projections"
      rm -rf "${tmp}"
      return 1
    fi
    tmp=""
  fi
  [[ -n "${tmp}" ]] && rm -rf "${tmp}"
  return 0
}

generate_into() {
  local out="$1"

  mkdir -p "${out}" || return 1
  log "==> Generating Platform development PKI for HTTPS and mTLS..."

  log "--> [1/6] Generating Platform Root CA..."
  run_or_fail "failed generating CA" openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "${out}/ca.key" \
    -out "${out}/ca.crt" \
    -days 365 \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Engineering/CN=Platform-Dev-Root-CA" \
    2>/dev/null || return 1
  injected_fail "generate:after-ca" || return 1

  log "--> [2/6] Generating Core Server TLS Certificate..."
  cat <<EOF > "${out}/core_san.cnf" || return 1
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

  run_or_fail "failed creating core CSR" openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/core.key" \
    -out "${out}/core.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Engineering/CN=core" \
    2>/dev/null || return 1

  run_or_fail "failed signing core certificate" openssl x509 -req \
    -in "${out}/core.csr" \
    -CA "${out}/ca.crt" \
    -CAkey "${out}/ca.key" \
    -CAcreateserial \
    -out "${out}/core.crt" \
    -days 365 \
    -extfile "${out}/core_san.cnf" \
    -extensions v3_req \
    2>/dev/null || return 1

  cp "${out}/core.crt" "${out}/platform-dev.crt" || return 1
  cp "${out}/core.key" "${out}/platform-dev.key" || return 1

  log "--> [3/6] Packaging Java PKCS12 Keystore & Truststore for Core..."
  run_or_fail "failed creating core-keystore.p12" openssl pkcs12 -export \
    -in "${out}/core.crt" \
    -inkey "${out}/core.key" \
    -out "${out}/core-keystore.p12" \
    -name core \
    -passout "pass:${KEYSTORE_PASS}" \
    2>/dev/null || return 1

  # OpenSSL-only truststore (no Docker/keytool required). Validated by fingerprint binding.
  run_or_fail "failed creating core-truststore.p12" openssl pkcs12 -export \
    -nokeys \
    -in "${out}/ca.crt" \
    -out "${out}/core-truststore.p12" \
    -name platform-root-ca \
    -passout "pass:${TRUSTSTORE_PASS}" \
    2>/dev/null || return 1

  log "--> [4/6] Generating Network Sensor mTLS Client Certificate..."
  run_or_fail "failed creating sensor-net CSR" openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/sensor-net.key" \
    -out "${out}/sensor-net.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Sensors/CN=sensor-net-01.sensor.platform.local" \
    2>/dev/null || return 1
  run_or_fail "failed signing sensor-net certificate" openssl x509 -req \
    -in "${out}/sensor-net.csr" \
    -CA "${out}/ca.crt" \
    -CAkey "${out}/ca.key" \
    -CAcreateserial \
    -out "${out}/sensor-net.crt" \
    -days 365 \
    2>/dev/null || return 1

  log "--> [5/6] Generating Infrastructure Sensor mTLS Client Certificate..."
  run_or_fail "failed creating sensor-infra CSR" openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/sensor-infra.key" \
    -out "${out}/sensor-infra.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Platform/OU=Sensors/CN=sensor-infra-01.sensor.platform.local" \
    2>/dev/null || return 1
  run_or_fail "failed signing sensor-infra certificate" openssl x509 -req \
    -in "${out}/sensor-infra.csr" \
    -CA "${out}/ca.crt" \
    -CAkey "${out}/ca.key" \
    -CAcreateserial \
    -out "${out}/sensor-infra.crt" \
    -days 365 \
    2>/dev/null || return 1

  log "--> [6/6] Generating Untrusted Test Certificate for Negative Verification..."
  run_or_fail "failed generating untrusted CA" openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "${out}/untrusted-ca.key" \
    -out "${out}/untrusted-ca.crt" \
    -days 365 \
    -subj "/C=US/ST=Dev/L=Dev/O=Untrusted/OU=Rogue/CN=Untrusted-Rogue-CA" \
    2>/dev/null || return 1
  run_or_fail "failed creating untrusted-client CSR" openssl req -new -newkey rsa:2048 -nodes \
    -keyout "${out}/untrusted-client.key" \
    -out "${out}/untrusted-client.csr" \
    -subj "/C=US/ST=Dev/L=Dev/O=Untrusted/OU=Rogue/CN=untrusted-rogue-sensor.local" \
    2>/dev/null || return 1
  run_or_fail "failed signing untrusted-client certificate" openssl x509 -req \
    -in "${out}/untrusted-client.csr" \
    -CA "${out}/untrusted-ca.crt" \
    -CAkey "${out}/untrusted-ca.key" \
    -CAcreateserial \
    -out "${out}/untrusted-client.crt" \
    -days 365 \
    2>/dev/null || return 1

  rm -f "${out}"/*.csr "${out}"/*.cnf "${out}"/*.srl
  return 0
}

publish_from_stage() {
  local stage="$1"
  local had_existing=0
  local bak="" pub="" name mode rc=0

  # Validate staged material BEFORE any canonical mutation.
  if ! validate_pki_dir "${stage}"; then
    err "staged generation failed semantic validation; leaving existing material untouched"
    return 1
  fi

  count_present
  if (( present_count > 0 )); then
    had_existing=1
    bak="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-pki-backup.XXXXXX")" || return 1
    if ! snapshot_usable_state "${bak}"; then
      err "unable to snapshot existing PKI before replacement"
      rm -rf "${bak}"
      return 1
    fi
  fi

  pub="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-pki-publish.XXXXXX")" || {
    [[ -n "${bak}" ]] && rm -rf "${bak}"
    return 1
  }

  for name in "${CANONICAL_FILES[@]}"; do
    mode="$(mode_for_name "${name}")"
    if ! install -m "${mode}" "${stage}/${name}" "${pub}/${name}"; then
      err "failed preparing publish bundle for ${name}"
      rm -rf "${pub}" "${bak}"
      return 1
    fi
  done

  cleanup_new_intermediates
  for name in "${CANONICAL_FILES[@]}"; do
    assert_canonical_path "${name}" || {
      rc=1
      break
    }
    mode="$(mode_for_name "${name}")"
    injected_fail "publish:${name}" || {
      rc=73
      break
    }
    # Write via ignored intermediate then promote, with explicit status checks.
    if ! install -m "${mode}" "${pub}/${name}" "${CERT_DIR}/${name}.new"; then
      err "failed installing intermediate ${name}.new"
      rc=1
      break
    fi
    if ! mv -f "${CERT_DIR}/${name}.new" "${CERT_DIR}/${name}"; then
      err "failed promoting ${name}"
      rc=1
      break
    fi
  done

  if (( rc != 0 )); then
    cleanup_new_intermediates
    if (( had_existing == 1 )); then
      if ! restore_usable_state "${bak}"; then
        err "CRITICAL: replacement failed and restore from backup also failed"
      else
        err "replacement failed; previous usable PKI restored"
      fi
    else
      err "replacement failed; no prior usable PKI existed"
    fi
    rm -rf "${pub}" "${bak}"
    return "${rc}"
  fi

  if ! apply_canonical_modes; then
    cleanup_new_intermediates
    if (( had_existing == 1 )); then
      restore_usable_state "${bak}" || true
    fi
    rm -rf "${pub}" "${bak}"
    return 1
  fi

  if ! validate_pki_dir "${CERT_DIR}"; then
    err "post-publish validation failed"
    if (( had_existing == 1 )); then
      restore_usable_state "${bak}" || true
    fi
    rm -rf "${pub}" "${bak}"
    return 1
  fi

  if ! sync_reader_projections; then
    err "reader projection publish failed"
    if (( had_existing == 1 )); then
      restore_usable_state "${bak}" || true
    fi
    rm -rf "${pub}" "${bak}"
    return 1
  fi

  rm -rf "${pub}" "${bak}"
  cleanup_new_intermediates
  return 0
}

preserve_existing() {
  local before after

  assert_all_canonical_paths_safe || return 1
  before="$(canonical_hash_in "${CERT_DIR}")"

  if ! validate_pki_dir "${CERT_DIR}"; then
    err "existing development PKI is partial, mismatched, expired, or invalid"
    err "refusing to overwrite identities; fix or remove the incomplete material, or set PLATFORM_DEV_CERTS_REGENERATE=1 for explicit replacement"
    return 1
  fi
  apply_canonical_modes || return 1
  sync_reader_projections || return 1

  after="$(canonical_hash_in "${CERT_DIR}")"
  if [[ "${before}" != "${after}" ]]; then
    err "internal error: preserve path mutated canonical PKI bytes"
    return 1
  fi
  # Reader projections are refreshed from canonical bytes; content must match sources.
  cmp -s "${CERT_DIR}/ca.crt" "${READERS_DIR}/ui/ca.crt" || {
    err "reader projection ui/ca.crt drifted from canonical"
    return 1
  }
  cmp -s "${CERT_DIR}/core-keystore.p12" "${READERS_DIR}/core/core-keystore.p12" || {
    err "reader projection core-keystore.p12 drifted from canonical"
    return 1
  }
  log "==> Existing development PKI preserved unchanged in ${CERT_DIR}."
  log "    Reader projections refreshed under ${READERS_DIR} for Compose mounts."
  return 0
}

generate_fresh_or_replace() {
  local stage rc

  stage="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-pki-generate.XXXXXX")" || return 1

  rc=0
  generate_into "${stage}" || rc=$?
  if (( rc != 0 )); then
    err "generation failed; existing secret material was not modified"
    rm -rf "${stage}"
    return "${rc}"
  fi

  rc=0
  publish_from_stage "${stage}" || rc=$?
  rm -rf "${stage}"
  if (( rc != 0 )); then
    err "publish failed; previous usable secret material was preserved or restored"
    return "${rc}"
  fi

  log "==> Development PKI and mTLS credentials successfully generated in ${CERT_DIR}."
  log "    Reader projections published under ${READERS_DIR}."
  return 0
}

ensure_cert_dir || exit 1
assert_all_canonical_paths_safe || exit 1
count_present

if [[ "${REGENERATE}" == "1" ]]; then
  log "==> Explicit PLATFORM_DEV_CERTS_REGENERATE=1: replacing development PKI..."
  generate_fresh_or_replace
  exit $?
fi

if (( present_count == 0 )); then
  generate_fresh_or_replace
  exit $?
fi

if (( present_count == ${#CANONICAL_FILES[@]} )); then
  preserve_existing
  exit $?
fi

err "incomplete development PKI in ${CERT_DIR} (missing: ${missing[*]})"
err "refusing to overwrite or mint a replacement CA; remove the partial set or set PLATFORM_DEV_CERTS_REGENERATE=1"
exit 1
