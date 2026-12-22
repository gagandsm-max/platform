#!/usr/bin/env bash
# Generate or preserve Platform development PKI for HTTPS and mTLS.
# Ordinary invocation never rotates identities. Explicit regenerate is opt-in.
#
# Core truststore is created with the approved eclipse-temurin:21-jre-alpine keytool
# image so Java trustedCertEntry semantics match Core. Reader projections for
# Core/Sensor are owned as uid/gid 100:101 (Alpine adduser -S platform). UI remains
# host-owned (nginx image runs as root). Docker is required for generation/full
# validation; PLATFORM_DEV_PKI_PREPARATION_ONLY=1 is an explicit offline partial mode.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CERT_DIR="${PLATFORM_DEV_CERT_DIR:-${REPO_ROOT}/deploy/docker/certs}"
READERS_DIR="${CERT_DIR}/readers"
REGENERATE="${PLATFORM_DEV_CERTS_REGENERATE:-0}"
PREPARATION_ONLY="${PLATFORM_DEV_PKI_PREPARATION_ONLY:-0}"
# Admitted Core/Sensor image reader mapping from `adduser -S platform` (id 100:101).
READER_UID="${PLATFORM_DEV_CERT_READER_UID:-100}"
READER_GID="${PLATFORM_DEV_CERT_READER_GID:-101}"
KEYTOOL_IMAGE="${PLATFORM_DEV_CERT_KEYTOOL_IMAGE:-eclipse-temurin:21-jre-alpine}"
# Test-only fault injection: publish:NAME / generate:after-ca / project /
# project:after-retire / restore / readers-restore / readers-verify-corrupt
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

# Intended reader projection inventory (must match sync_reader_projections staging).
EXPECTED_READER_REL_PATHS=(
  core/ca.crt
  core/core-keystore.p12
  core/core-truststore.p12
  core/sensor-net.crt
  core/sensor-infra.crt
  ui/platform-dev.crt
  ui/platform-dev.key
  ui/ca.crt
  sensor-net/sensor-net.crt
  sensor-net/sensor-net.key
  sensor-net/ca.crt
  sensor-infra/sensor-infra.crt
  sensor-infra/sensor-infra.key
  sensor-infra/ca.crt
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
require_cmd python3

if [[ "${PREPARATION_ONLY}" != "1" ]]; then
  require_cmd docker
fi

# runtime_owner cleanup only accounts for resources labelled with the admitted project,
# so supervised direct helpers carry that label from creation; legacy runs are unchanged.
DOCKER_OWNER_LABELS=()
if [[ -n "${PLATFORM_RUNTIME_CONTEXT+set}" ]]; then
  RUNTIME_PROJECT="$(python3 -c '
import json, os, re, sys
context = json.loads(os.environ["PLATFORM_RUNTIME_CONTEXT"])
project = context.get("project") if isinstance(context, dict) else None
if not isinstance(project, str) or not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", project) or project != os.environ.get("COMPOSE_PROJECT_NAME"):
    sys.exit(1)
print(project)
' 2>/dev/null)" || { err "inherited runtime context is invalid or does not match COMPOSE_PROJECT_NAME"; exit 1; }
  DOCKER_OWNER_LABELS=(--label "com.docker.compose.project=${RUNTIME_PROJECT}")
fi


injected_fail() {
  local point="$1"
  # Comma-separated failpoints supported (e.g. publish:core.key,restore).
  if [[ -n "${FAIL_AT}" && ",${FAIL_AT}," == *",${point},"* ]]; then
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
existing_path_count=0
missing=()
residue=()

count_present() {
  present_count=0
  existing_path_count=0
  missing=()
  residue=()
  local name path
  for name in "${CANONICAL_FILES[@]}"; do
    path="${CERT_DIR}/${name}"
    if [[ -e "${path}" || -L "${path}" ]]; then
      existing_path_count=$((existing_path_count + 1))
    fi
    if [[ -f "${path}" && -s "${path}" && ! -L "${path}" ]]; then
      present_count=$((present_count + 1))
    else
      missing+=("${name}")
      if [[ -e "${path}" || -L "${path}" ]]; then
        residue+=("${name}")
      fi
    fi
  done
}

canonical_hash_in() {
  local dir="$1"
  local name
  for name in "${CANONICAL_FILES[@]}"; do
    if [[ ! -f "${dir}/${name}" ]]; then
      err "canonical inventory incomplete in ${dir}: missing ${name}"
      return 1
    fi
  done
  (
    cd "${dir}"
    printf '%s\n' "${CANONICAL_FILES[@]}" | LC_ALL=C sort | while read -r name; do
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

normalize_fp() {
  # Strip labels/spaces/colons; lowercase hex only.
  printf '%s' "$1" | tr '[:upper:]' '[:lower:]' | tr -d '[:space:]:' | sed 's/.*fingerprint=//;s/.*sha256//'
}

openssl_cert_fp_norm() {
  normalize_fp "$(openssl x509 -in "$1" -noout -fingerprint -sha256 2>/dev/null)"
}

run_keytool() {
  local workdir="$1"
  shift
  docker run --rm "${DOCKER_OWNER_LABELS[@]}" \
    -u "$(id -u):$(id -g)" \
    -v "${workdir}:/certs" \
    -w /certs \
    "${KEYTOOL_IMAGE}" \
    keytool "$@"
}

# Emit sorted normalized SHA-256 fingerprints for every trustedCertEntry in a PKCS12 truststore.
java_truststore_trusted_fps() {
  local store="$1" pass="$2" work list_out
  work="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-pki-kt.XXXXXX")" || return 1
  cp -a "${store}" "${work}/store.p12" || { rm -rf "${work}"; return 1; }
  list_out="${work}/list.out"
  if ! run_keytool "${work}" -list -v -storetype PKCS12 -keystore store.p12 -storepass "${pass}" >"${list_out}" 2>&1; then
    err "Java keytool cannot read truststore ${store}"
    cat "${list_out}" >&2 || true
    rm -rf "${work}"
    return 1
  fi
  if ! grep -Eq 'Your keystore contains [1-9][0-9]* entr(y|ies)' "${list_out}"; then
    err "Java truststore reports zero usable entries"
    rm -rf "${work}"
    return 1
  fi
  python3 - "${list_out}" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
blocks = re.split(r"(?m)^Alias name:\s*", text)[1:]
fps = []
for block in blocks:
    if not re.search(r"(?mi)^Entry type:\s*trustedCertEntry\s*$", block):
        continue
    m = re.search(r"(?i)SHA256:\s*([0-9A-F:]+)", block)
    if not m:
        m = re.search(r"(?i)Certificate fingerprint \(SHA-256\):\s*([0-9A-F:]+)", block)
    if not m:
        sys.stderr.write("trustedCertEntry missing SHA-256 fingerprint\n")
        sys.exit(2)
    fps.append(re.sub(r"[^0-9a-f]", "", m.group(1).lower()))
if not fps:
    sys.stderr.write("no trustedCertEntry fingerprints found\n")
    sys.exit(3)
for fp in sorted(set(fps)):
    print(fp)
PY
  local rc=$?
  rm -rf "${work}"
  return "${rc}"
}

create_java_truststore() {
  local dir="$1"
  rm -f "${dir}/core-truststore.p12"
  if [[ "${PREPARATION_ONLY}" == "1" ]]; then
    # Offline scaffolding only — OpenSSL bags are NOT Java trustedCertEntry proof.
    if ! openssl pkcs12 -export -nokeys -in "${dir}/ca.crt" -out "${dir}/core-truststore.p12" \
      -name platform-root-ca -passout "pass:${TRUSTSTORE_PASS}" 2>/dev/null; then
      err "failed creating preparation-only OpenSSL truststore scaffold"
      return 1
    fi
    log "PREPARATION_ONLY: core-truststore.p12 is OpenSSL scaffold; Java allowlist NOT certified"
    return 0
  fi
  if ! run_keytool "${dir}" -importcert -noprompt \
      -alias platform-root-ca \
      -file ca.crt \
      -keystore core-truststore.p12 \
      -storepass "${TRUSTSTORE_PASS}" \
      -storetype PKCS12 >/dev/null 2>&1; then
    err "failed creating Java-readable core-truststore.p12 via keytool"
    return 1
  fi
  local fps count want
  fps="$(java_truststore_trusted_fps "${dir}/core-truststore.p12" "${TRUSTSTORE_PASS}")" || return 1
  count="$(printf '%s\n' "${fps}" | grep -c . || true)"
  if [[ "${count}" != "1" ]]; then
    err "expected exactly one Java trustedCertEntry after truststore creation, found ${count}"
    return 1
  fi
  want="$(openssl_cert_fp_norm "${dir}/ca.crt")"
  if [[ "${fps}" != "${want}" ]]; then
    err "created truststore fingerprint does not match ca.crt"
    return 1
  fi
  return 0
}

validate_truststore_allowlist() {
  local dir="$1"
  local fps want count bad leaf_pem store_fp ca_fp
  if [[ "${PREPARATION_ONLY}" == "1" ]]; then
    # Explicit offline partial: OpenSSL fingerprint only. NOT Java trustedCertEntry acceptance.
    leaf_pem="$(p12_leaf_cert_pem "${dir}/core-truststore.p12" "${TRUSTSTORE_PASS}")" || {
      err "PREPARATION_ONLY: core-truststore.p12 unreadable"
      return 1
    }
    store_fp="$(printf '%s\n' "${leaf_pem}" | pem_cert_fp_from_stream)" || return 1
    ca_fp="$(fp_of_cert "${dir}/ca.crt")"
    [[ "${store_fp}" == "${ca_fp}" ]] || {
      err "PREPARATION_ONLY: truststore fingerprint does not match ca.crt"
      return 1
    }
    log "PREPARATION_ONLY_PARTIAL: skipped Java truststore allowlist certification"
    return 0
  fi
  fps="$(java_truststore_trusted_fps "${dir}/core-truststore.p12" "${TRUSTSTORE_PASS}")" || return 1
  count="$(printf '%s\n' "${fps}" | grep -c . || true)"
  want="$(openssl_cert_fp_norm "${dir}/ca.crt")"
  if [[ "${count}" != "1" ]]; then
    err "truststore allowlist size ${count} != 1 (unauthorized or missing roots)"
    return 1
  fi
  if [[ "${fps}" != "${want}" ]]; then
    err "truststore allowlist fingerprint does not match intended ca.crt"
    return 1
  fi
  bad="$(openssl_cert_fp_norm "${dir}/untrusted-ca.crt")"
  if [[ -n "${bad}" && "${fps}" == "${bad}" ]]; then
    err "truststore allowlist unexpectedly equals untrusted CA"
    return 1
  fi
  return 0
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

  # Truststore must be Java-readable with exact intended allowlist (single trustedCertEntry).
  validate_truststore_allowlist "${dir}" || return 1
  # OpenSSL corroboration: development CA verifies Sensor and rejects untrusted client.
  if ! openssl verify -CAfile "${dir}/ca.crt" "${dir}/sensor-net.crt" >/dev/null 2>&1; then
    err "development CA does not verify sensor-net.crt"
    return 1
  fi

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
    mkdir -p "${dest}/readers" || return 1
    docker_copy_tree "${READERS_DIR}" "${dest}/readers" 1 || return 1
  fi
  return 0
}

verify_canonical_matches_backup() {
  local bak="$1"
  local before after
  # Fail closed when inventory or hashing cannot be established.
  before="$(canonical_hash_in "${bak}")" || return 1
  after="$(canonical_hash_in "${CERT_DIR}")" || return 1
  if [[ -z "${before}" || -z "${after}" ]]; then
    err "restored canonical verification unavailable"
    return 1
  fi
  if [[ "${before}" != "${after}" ]]; then
    err "restored canonical PKI bytes do not match recovery backup"
    return 1
  fi
  validate_pki_dir "${CERT_DIR}" || {
    err "restored PKI failed semantic validation"
    return 1
  }
  return 0
}

verify_readers_match_backup() {
  local bak="$1"
  local rel expected live_count=0 bak_count=0
  if [[ ! -d "${bak}" ]]; then
    err "reader recovery backup missing for verification"
    return 1
  fi
  if [[ ! -d "${READERS_DIR}" ]]; then
    err "restored readers tree missing for verification"
    return 1
  fi

  # Intended inventory must exist in both bak and live (rejects empty/partial bak).
  for expected in "${EXPECTED_READER_REL_PATHS[@]}"; do
    if [[ ! -f "${bak}/${expected}" ]]; then
      err "reader recovery backup incomplete: missing ${expected}"
      return 1
    fi
    if [[ ! -f "${READERS_DIR}/${expected}" ]]; then
      err "restored readers missing intended ${expected}"
      return 1
    fi
    if [[ "${PREPARATION_ONLY}" == "1" ]]; then
      cmp -s "${bak}/${expected}" "${READERS_DIR}/${expected}" || {
        err "restored reader bytes mismatch for ${expected}"
        return 1
      }
    else
      docker run --rm "${DOCKER_OWNER_LABELS[@]}" \
        -v "${bak}/${expected}:/a:ro" \
        -v "${READERS_DIR}/${expected}:/b:ro" \
        alpine:3.20 \
        cmp -s /a /b || {
          err "restored reader bytes mismatch for ${expected}"
          return 1
        }
    fi
  done

  # Reject unexpected live files and require bak inventory to match intended set.
  while IFS= read -r -d '' rel; do
    rel="${rel#./}"
    [[ -n "${rel}" ]] || continue
    bak_count=$((bak_count + 1))
    local found=0
    for expected in "${EXPECTED_READER_REL_PATHS[@]}"; do
      if [[ "${rel}" == "${expected}" ]]; then
        found=1
        break
      fi
    done
    if (( found == 0 )); then
      err "reader recovery backup contains unexpected ${rel}"
      return 1
    fi
  done < <(cd "${bak}" && find . -type f -print0 | LC_ALL=C sort -z)

  while IFS= read -r -d '' rel; do
    rel="${rel#./}"
    [[ -n "${rel}" ]] || continue
    live_count=$((live_count + 1))
    local found=0
    for expected in "${EXPECTED_READER_REL_PATHS[@]}"; do
      if [[ "${rel}" == "${expected}" ]]; then
        found=1
        break
      fi
    done
    if (( found == 0 )); then
      err "restored readers contain unexpected ${rel}"
      return 1
    fi
    if [[ ! -f "${bak}/${rel}" ]]; then
      err "restored readers have ${rel} absent from recovery backup"
      return 1
    fi
  done < <(cd "${READERS_DIR}" && find . -type f -print0 | LC_ALL=C sort -z)

  if (( bak_count != ${#EXPECTED_READER_REL_PATHS[@]} || live_count != ${#EXPECTED_READER_REL_PATHS[@]} )); then
    err "restored reader inventory count mismatch (bak=${bak_count} live=${live_count} expected=${#EXPECTED_READER_REL_PATHS[@]})"
    return 1
  fi
  return 0
}

restore_readers_from_backup() {
  local bak="$1"
  injected_fail "readers-restore" || return 1
  docker_publish_readers_from "${bak}" || return 1
  # Test-only negative controls exercised after publish and before integrity verify.
  if [[ -n "${FAIL_AT}" && ",${FAIL_AT}," == *",readers-verify-corrupt,"* ]]; then
    err "injected failure at readers-verify-corrupt"
    if [[ "${PREPARATION_ONLY}" == "1" ]]; then
      printf 'x' >> "${READERS_DIR}/core/ca.crt" || true
    else
      docker run --rm "${DOCKER_OWNER_LABELS[@]}" -v "${READERS_DIR}:/r" alpine:3.20 \
        sh -c 'printf x >> /r/core/ca.crt' >/dev/null 2>&1 || true
    fi
  fi
  if [[ -n "${FAIL_AT}" && ",${FAIL_AT}," == *",readers-live-strip,"* ]]; then
    err "injected failure at readers-live-strip"
    if [[ "${PREPARATION_ONLY}" == "1" ]]; then
      rm -f "${READERS_DIR}/core/core-truststore.p12" || true
    else
      docker run --rm "${DOCKER_OWNER_LABELS[@]}" -v "${READERS_DIR}:/r" alpine:3.20 \
        rm -f /r/core/core-truststore.p12 >/dev/null 2>&1 || true
    fi
  fi
  verify_readers_match_backup "${bak}" || return 1
  return 0
}

restore_usable_state() {
  local src="$1"
  local name
  injected_fail "restore" || return 1
  for name in "${CANONICAL_FILES[@]}"; do
    if [[ -f "${src}/${name}" ]]; then
      assert_canonical_path "${name}" || return 1
      cp -a "${src}/${name}" "${CERT_DIR}/${name}" || return 1
    fi
  done
  if [[ -d "${src}/readers" ]]; then
    restore_readers_from_backup "${src}/readers" || return 1
  fi
  apply_canonical_modes || return 1
  # Complete restored-state integrity: hashes + semantic validation.
  verify_canonical_matches_backup "${src}" || return 1
  return 0
}


# publish_from_stage restore accounting: none|restored|failed
RESTORE_STATUS="none"
RESTORE_BACKUP_PATH=""

discard_backup_if_restored() {
  local pub="$1" bak="$2"
  [[ -n "${pub}" ]] && rm -rf "${pub}"
  if [[ "${RESTORE_STATUS}" == "restored" || "${RESTORE_STATUS}" == "none" ]]; then
    [[ -n "${bak}" ]] && rm -rf "${bak}"
    return 0
  fi
  # Keep recovery material when restore failed or was not verified.
  if [[ -n "${bak}" && -d "${bak}" ]]; then
    RESTORE_BACKUP_PATH="${bak}"
    err "recovery backup retained at ${bak}"
  fi
  return 0
}

attempt_restore_from_backup() {
  local bak="$1"
  if [[ -z "${bak}" || ! -d "${bak}" ]]; then
    RESTORE_STATUS="failed"
    err "no recovery backup available"
    return 1
  fi
  if restore_usable_state "${bak}"; then
    RESTORE_STATUS="restored"
    return 0
  fi
  RESTORE_STATUS="failed"
  return 1
}

install_reader_file() {
  local src="$1" dest="$2" mode="$3"
  install -m "${mode}" "${src}" "${dest}"
}


# Copy a directory tree that may be unreadable to the host publisher (mode 0600, uid 100:101).

cmp_reader_to_canonical() {
  local canonical="$1" reader="$2"
  if [[ "${PREPARATION_ONLY}" == "1" ]]; then
    cmp -s "${canonical}" "${reader}"
    return $?
  fi
  docker run --rm "${DOCKER_OWNER_LABELS[@]}"     -v "${canonical}:/canonical:ro"     -v "${reader}:/reader:ro"     alpine:3.20     cmp -s /canonical /reader
}

docker_copy_tree() {
  local src="$1" dest="$2" as_host="${3:-0}"
  mkdir -p "${dest}" || return 1
  if [[ "${PREPARATION_ONLY}" == "1" ]]; then
    cp -a "${src}/." "${dest}/" || return 1
    return 0
  fi
  if [[ "${as_host}" == "1" ]]; then
    docker run --rm "${DOCKER_OWNER_LABELS[@]}" \
      -v "${src}:/src:ro" \
      -v "${dest}:/dest" \
      alpine:3.20 \
      sh -c "cp -a /src/. /dest/ && chown -R $(id -u):$(id -g) /dest" || return 1
  else
    docker run --rm "${DOCKER_OWNER_LABELS[@]}" \
      -v "${src}:/src:ro" \
      -v "${dest}:/dest" \
      alpine:3.20 \
      sh -c "cp -a /src/. /dest/" || return 1
  fi
  return 0
}

docker_publish_readers_from() {
  local src="$1" host_uid host_gid
  host_uid="$(id -u)"
  host_gid="$(id -g)"
  if [[ "${PREPARATION_ONLY}" == "1" ]]; then
    rm -rf "${READERS_DIR}"
    mkdir -p "${READERS_DIR}" || return 1
    cp -a "${src}/." "${READERS_DIR}/" || return 1
    return 0
  fi
  docker run --rm "${DOCKER_OWNER_LABELS[@]}" \
    -v "${src}:/stage:ro" \
    -v "${CERT_DIR}:/certs" \
    alpine:3.20 \
    sh -c "rm -rf /certs/readers && mkdir -p /certs/readers && cp -a /stage/. /certs/readers/ && \
      chown -R ${READER_UID}:${READER_GID} /certs/readers/core /certs/readers/sensor-net /certs/readers/sensor-infra && \
      chown -R ${host_uid}:${host_gid} /certs/readers/ui && \
      chmod 0755 /certs/readers /certs/readers/core /certs/readers/sensor-net /certs/readers/sensor-infra /certs/readers/ui && \
      chmod 0644 /certs/readers/core/*.crt /certs/readers/sensor-net/*.crt /certs/readers/sensor-infra/*.crt /certs/readers/ui/*.crt && \
      chmod 0600 /certs/readers/core/*.p12 /certs/readers/sensor-net/*.key /certs/readers/sensor-infra/*.key /certs/readers/ui/*.key"
}


sync_reader_projections() {
  local tmp host_uid host_gid bak retired rc=0
  injected_fail "project" || return 1

  tmp="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-cert-readers.XXXXXX")" || return 1
  bak=""
  retired=""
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

  # Snapshot prior projections before any destructive swap.
  if [[ -d "${READERS_DIR}" ]]; then
    bak="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-cert-readers-bak.XXXXXX")" || {
      rm -rf "${tmp}"
      return 1
    }
    if ! docker_copy_tree "${READERS_DIR}" "${bak}" 1; then
      err "unable to snapshot existing reader projections before refresh"
      rm -rf "${tmp}" "${bak}"
      return 1
    fi
  fi

  # Retire previous tree aside (restorable) before promoting the replacement.
  if [[ -d "${READERS_DIR}" ]]; then
    retired="${READERS_DIR}.retiring.$$"
    rm -rf "${retired}"
    if ! mv "${READERS_DIR}" "${retired}"; then
      err "failed to retire previous reader projections"
      rm -rf "${tmp}" "${bak}"
      return 1
    fi
  fi

  # Command-boundary fault after previous implementation would have removed the old set.
  if ! injected_fail "project:after-retire"; then
    rc=73
  fi

  if (( rc == 0 )); then
    if ! docker_publish_readers_from "${tmp}"; then
      err "failed to publish reader projections"
      rc=1
    else
      rm -rf "${tmp}"
      tmp=""
    fi
  fi

  if (( rc != 0 )); then
    [[ -n "${tmp}" ]] && rm -rf "${tmp}"
    local readers_restore_ok=0
    # Restore prior usable projections when promotion fails after retire.
    if [[ -n "${bak}" && -d "${bak}" ]]; then
      if restore_readers_from_backup "${bak}"; then
        err "reader projection refresh failed; previous usable projections restored"
        readers_restore_ok=1
      else
        err "CRITICAL: reader projection refresh failed and restore from backup also failed"
        if [[ -n "${retired}" && -d "${retired}" ]]; then
          restore_readers_from_backup "${retired}" || true
          retired=""
        fi
      fi
    elif [[ -n "${retired}" && -d "${retired}" ]]; then
      rm -rf "${READERS_DIR}"
      if mv "${retired}" "${READERS_DIR}"; then
        err "reader projection refresh failed; previous usable projections restored"
        readers_restore_ok=1
        retired=""
      else
        err "CRITICAL: reader projection refresh failed and retire-restore also failed"
      fi
    else
      err "reader projection refresh failed; no prior usable projections existed"
    fi
    if [[ -n "${retired}" && -d "${retired}" ]]; then
      docker run --rm "${DOCKER_OWNER_LABELS[@]}" -v "$(dirname "${retired}"):/parent" alpine:3.20 rm -rf "/parent/$(basename "${retired}")" >/dev/null 2>&1 || rm -rf "${retired}" || true
    fi
    if (( readers_restore_ok == 1 )); then
      [[ -n "${bak}" ]] && rm -rf "${bak}"
    elif [[ -n "${bak}" && -d "${bak}" ]]; then
      err "recovery backup retained at ${bak}"
    fi
    return "${rc}"
  fi

  if [[ -n "${retired}" && -d "${retired}" ]]; then
    docker run --rm "${DOCKER_OWNER_LABELS[@]}" -v "$(dirname "${retired}"):/parent" alpine:3.20 rm -rf "/parent/$(basename "${retired}")" >/dev/null 2>&1 || rm -rf "${retired}" || true
  fi
  [[ -n "${bak}" ]] && rm -rf "${bak}"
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
DNS.6 = auth.localhost
DNS.7 = auth.platform.test
DNS.8 = keycloak
DNS.9 = keycloak-proxy
DNS.10 = platform-keycloak
DNS.11 = platform-keycloak-proxy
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

  create_java_truststore "${out}" || return 1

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

  RESTORE_STATUS="none"
  RESTORE_BACKUP_PATH=""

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
      if attempt_restore_from_backup "${bak}"; then
        err "replacement failed; previous usable PKI restored"
      else
        err "CRITICAL: replacement failed and restore from backup also failed"
        discard_backup_if_restored "${pub}" "${bak}"
        return 74
      fi
    else
      err "replacement failed; no prior usable PKI existed"
    fi
    discard_backup_if_restored "${pub}" "${bak}"
    return "${rc}"
  fi

  if ! apply_canonical_modes; then
    cleanup_new_intermediates
    if (( had_existing == 1 )); then
      if ! attempt_restore_from_backup "${bak}"; then
        err "CRITICAL: mode apply failed and restore from backup also failed"
        discard_backup_if_restored "${pub}" "${bak}"
        return 74
      fi
      err "mode apply failed; previous usable PKI restored"
    fi
    discard_backup_if_restored "${pub}" "${bak}"
    return 1
  fi

  if ! validate_pki_dir "${CERT_DIR}"; then
    err "post-publish validation failed"
    if (( had_existing == 1 )); then
      if ! attempt_restore_from_backup "${bak}"; then
        err "CRITICAL: post-publish validation failed and restore from backup also failed"
        discard_backup_if_restored "${pub}" "${bak}"
        return 74
      fi
      err "post-publish validation failed; previous usable PKI restored"
    fi
    discard_backup_if_restored "${pub}" "${bak}"
    return 1
  fi

  if ! sync_reader_projections; then
    err "reader projection publish failed"
    if (( had_existing == 1 )); then
      if ! attempt_restore_from_backup "${bak}"; then
        err "CRITICAL: reader projection publish failed and restore from backup also failed"
        discard_backup_if_restored "${pub}" "${bak}"
        return 74
      fi
      err "reader projection publish failed; previous usable PKI restored"
    fi
    discard_backup_if_restored "${pub}" "${bak}"
    return 1
  fi

  RESTORE_STATUS="none"
  discard_backup_if_restored "${pub}" "${bak}"
  cleanup_new_intermediates
  return 0
}

preserve_existing() {
  local before after readers_bak=""

  assert_all_canonical_paths_safe || return 1
  before="$(canonical_hash_in "${CERT_DIR}")" || return 1

  if ! validate_pki_dir "${CERT_DIR}"; then
    err "existing development PKI is partial, mismatched, expired, or invalid"
    err "refusing to overwrite identities; fix or remove the incomplete material, or set PLATFORM_DEV_CERTS_REGENERATE=1 for explicit replacement"
    return 1
  fi
  apply_canonical_modes || return 1
  # Ordinary refresh must retain prior usable projections if promotion fails.
  if [[ -d "${READERS_DIR}" ]]; then
    readers_bak="$(mktemp -d "${TMPDIR:-/tmp}/platform-dev-pki-readers-preserve.XXXXXX")" || return 1
    if ! docker_copy_tree "${READERS_DIR}" "${readers_bak}" 1; then
      err "unable to snapshot reader projections before ordinary refresh"
      rm -rf "${readers_bak}"
      return 1
    fi
  fi
  if ! sync_reader_projections; then
    if [[ -n "${readers_bak}" ]]; then
      if restore_readers_from_backup "${readers_bak}"; then
        err "ordinary reader refresh failed; previous usable projections restored"
        rm -rf "${readers_bak}"
      else
        err "CRITICAL: ordinary reader refresh failed and restore also failed"
        err "recovery backup retained at ${readers_bak}"
        # Do not discard protected recovery material after unsuccessful restoration.
      fi
    fi
    return 1
  fi
  [[ -n "${readers_bak}" ]] && rm -rf "${readers_bak}"

  after="$(canonical_hash_in "${CERT_DIR}")" || return 1
  if [[ "${before}" != "${after}" ]]; then
    err "internal error: preserve path mutated canonical PKI bytes"
    return 1
  fi
  # Reader projections are refreshed from canonical bytes; content must match sources.
  cmp_reader_to_canonical "${CERT_DIR}/ca.crt" "${READERS_DIR}/ui/ca.crt" || {
    err "reader projection ui/ca.crt drifted from canonical"
    return 1
  }
  cmp_reader_to_canonical "${CERT_DIR}/core-keystore.p12" "${READERS_DIR}/core/core-keystore.p12" || {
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
    case "${RESTORE_STATUS}" in
      restored)
        err "publish failed; previous usable secret material was restored"
        ;;
      failed)
        err "publish failed; recovery restore unsuccessful"
        [[ -n "${RESTORE_BACKUP_PATH}" ]] && err "recovery backup retained at ${RESTORE_BACKUP_PATH}"
        ;;
      *)
        err "publish failed; no prior usable secret material was restored"
        ;;
    esac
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

# Genuinely empty install only: no canonical paths exist (including empty placeholders).
if (( present_count == 0 && existing_path_count == 0 )); then
  generate_fresh_or_replace
  exit $?
fi

if (( present_count == ${#CANONICAL_FILES[@]} )); then
  preserve_existing
  exit $?
fi

if (( ${#residue[@]} > 0 )); then
  err "invalid or empty existing development PKI residue in ${CERT_DIR}: ${residue[*]}"
else
  err "incomplete development PKI in ${CERT_DIR} (missing: ${missing[*]})"
fi
err "refusing to overwrite or mint a replacement CA; remove the incomplete/invalid material, or set PLATFORM_DEV_CERTS_REGENERATE=1"
exit 1
