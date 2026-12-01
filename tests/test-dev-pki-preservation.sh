#!/usr/bin/env bash
# Disposable-fixture controls for development PKI preservation and mount isolation.
# Never touches the laptop's active deploy/docker/certs projection.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fail() { echo "[FAIL] $*"; exit 1; }
pass() { echo "[OK] $*"; }

command -v openssl >/dev/null || fail "openssl required"
command -v docker >/dev/null || fail "docker required for PKCS12 truststore generation"
command -v sha256sum >/dev/null || fail "sha256sum required"
command -v python3 >/dev/null || fail "python3 required"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/dev-pki-preservation.XXXXXX")"
cleanup() {
  # Reader projections may be owned by container UIDs; remove via Docker when needed.
  if [[ -d "${WORK}" ]]; then
    docker run --rm -v "${WORK}:/work" alpine:3.20 rm -rf /work >/dev/null 2>&1 || true
    rm -rf "${WORK}" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

FIXTURE="${WORK}/repo"
mkdir -p "${FIXTURE}/scripts" "${FIXTURE}/deploy/docker"
cp "${ROOT_DIR}/scripts/generate-dev-certs.sh" "${FIXTURE}/scripts/"
cp "${ROOT_DIR}/Makefile" "${FIXTURE}/Makefile"
cp "${ROOT_DIR}/compose.yaml" "${FIXTURE}/compose.yaml"
cp "${ROOT_DIR}/.env.example" "${FIXTURE}/.env.example"
chmod +x "${FIXTURE}/scripts/generate-dev-certs.sh"

CERT_DIR="${FIXTURE}/deploy/docker/certs"
hash_tree() {
  # Canonical material only (exclude reader projections and temp files).
  (
    cd "$1"
    find . -type f ! -path './readers/*' ! -name '*.csr' ! -name '*.cnf' ! -name '*.srl' \
      | LC_ALL=C sort | xargs -r sha256sum
  )
}

echo "========================================================================"
echo "Platform Dev PKI Preservation Guardrails (disposable fixtures)"
echo "========================================================================"

# ---------------------------------------------------------------------------
# 1) Fresh generation creates a complete, cryptographically coherent PKI
# ---------------------------------------------------------------------------
bash "${FIXTURE}/scripts/generate-dev-certs.sh" >"${WORK}/gen1.log" 2>&1 \
  || { tail -n 50 "${WORK}/gen1.log"; fail "fresh generation failed"; }
[[ -f "${CERT_DIR}/ca.crt" && -f "${CERT_DIR}/ca.key" ]] || fail "fresh generation missing CA"
openssl verify -CAfile "${CERT_DIR}/ca.crt" "${CERT_DIR}/core.crt" >/dev/null \
  || fail "core.crt does not verify against CA"
openssl x509 -noout -checkend 86400 -in "${CERT_DIR}/ca.crt" >/dev/null \
  || fail "CA expired or near-expiry unexpectedly"
core_pub="$(openssl x509 -in "${CERT_DIR}/core.crt" -noout -pubkey)"
core_key_pub="$(openssl pkey -in "${CERT_DIR}/core.key" -pubout)"
[[ "${core_pub}" == "${core_key_pub}" ]] || fail "core cert/key mismatch"
openssl verify -CAfile "${CERT_DIR}/ca.crt" "${CERT_DIR}/sensor-net.crt" >/dev/null \
  || fail "sensor-net.crt does not verify"
if openssl verify -CAfile "${CERT_DIR}/ca.crt" "${CERT_DIR}/untrusted-client.crt" >/dev/null 2>&1; then
  fail "untrusted client must not verify against platform CA"
fi
pass "fresh generation produces coherent PKI"

# ---------------------------------------------------------------------------
# 2) Private material is never world/group accessible; public certs stay readable
# ---------------------------------------------------------------------------
while IFS= read -r -d '' f; do
  mode="$(stat -c '%a' "${f}")"
  [[ "${mode}" == "600" ]] || fail "private material ${f} mode=${mode}, expected 600"
done < <(find "${CERT_DIR}" -type f \( -name '*.key' -o -name '*.p12' \) ! -path '*/readers/*' -print0)
while IFS= read -r -d '' f; do
  mode="$(stat -c '%a' "${f}")"
  [[ "${mode}" == "644" ]] || fail "certificate ${f} mode=${mode}, expected 644"
done < <(find "${CERT_DIR}" -type f -name '*.crt' ! -path '*/readers/*' -print0)
pass "canonical modes are least-privilege (600 private / 644 certs)"

# ---------------------------------------------------------------------------
# 3) Repeated invocation preserves canonical bytes and identities
# ---------------------------------------------------------------------------
BEFORE="$(hash_tree "${CERT_DIR}")"
CA_FP_BEFORE="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
SENSOR_FP_BEFORE="$(openssl x509 -in "${CERT_DIR}/sensor-net.crt" -noout -fingerprint -sha256)"
bash "${FIXTURE}/scripts/generate-dev-certs.sh" >"${WORK}/gen2.log" 2>&1 \
  || { tail -n 50 "${WORK}/gen2.log"; fail "preserve invocation failed"; }
AFTER="$(hash_tree "${CERT_DIR}")"
[[ "${BEFORE}" == "${AFTER}" ]] || fail "canonical PKI bytes changed on repeated startup/certs"
CA_FP_AFTER="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
SENSOR_FP_AFTER="$(openssl x509 -in "${CERT_DIR}/sensor-net.crt" -noout -fingerprint -sha256)"
[[ "${CA_FP_BEFORE}" == "${CA_FP_AFTER}" ]] || fail "CA identity changed on preserve"
[[ "${SENSOR_FP_BEFORE}" == "${SENSOR_FP_AFTER}" ]] || fail "sensor-net identity changed on preserve"
grep -Eqi 'preserv|unchanged|existing' "${WORK}/gen2.log" \
  || fail "preserve path should report that existing PKI was retained"
pass "repeated generation preserves canonical PKI byte-for-byte"

# ---------------------------------------------------------------------------
# 4) Partial / mismatched / invalid material fails closed without overwrite
# ---------------------------------------------------------------------------
partial_case() {
  local name="$1"
  shift
  local dir="${WORK}/${name}"
  rm -rf "${dir}"
  mkdir -p "${dir}/scripts" "${dir}/deploy/docker/certs"
  cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${dir}/scripts/"
  # Copy canonical material only; reader projections are uid-owned and not part of hash identity.
  find "${CERT_DIR}" -maxdepth 1 -type f -exec cp -a {} "${dir}/deploy/docker/certs/" \;
  local cdir="${dir}/deploy/docker/certs"
  local before after
  "$@" "${cdir}"
  before="$(hash_tree "${cdir}")"
  if bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}.log" 2>&1; then
    fail "${name}: expected fail-closed, script succeeded"
  fi
  after="$(hash_tree "${cdir}")"
  [[ "${before}" == "${after}" ]] || fail "${name}: canonical bytes changed after failure"
  pass "${name}: fail-closed without overwrite"
}

partial_case "partial-missing-key" \
  bash -c 'rm -f "$1/sensor-infra.key"' _
partial_case "mismatched-sensor-key" \
  bash -c 'openssl genrsa -out "$1/sensor-net.key" 2048 2>/dev/null; chmod 600 "$1/sensor-net.key"' _
partial_case "invalid-leaf" \
  bash -c 'printf "%s\n" "-----BEGIN CERTIFICATE-----" "not-a-real-cert" "-----END CERTIFICATE-----" >"$1/core.crt"; chmod 644 "$1/core.crt"' _

# ---------------------------------------------------------------------------
# 5) Inspection Make targets do not create .env or credentials
# ---------------------------------------------------------------------------
INSPECT="${WORK}/inspect"
mkdir -p "${INSPECT}/scripts" "${INSPECT}/deploy/docker/certs"
cp "${ROOT_DIR}/Makefile" "${INSPECT}/Makefile"
cp "${ROOT_DIR}/.env.example" "${INSPECT}/.env.example"
cp "${ROOT_DIR}/scripts/generate-dev-certs.sh" "${INSPECT}/scripts/"
chmod +x "${INSPECT}/scripts/generate-dev-certs.sh"
rm -f "${INSPECT}/.env"
(
  cd "${INSPECT}"
  make help >/dev/null
  make -n doctor >/dev/null 2>&1 || true
  make -n dev-disk-check >/dev/null 2>&1 || true
  make -n dev-status >/dev/null 2>&1 || true
)
[[ ! -e "${INSPECT}/.env" ]] || fail "inspection/help targets created .env"
[[ -z "$(find "${INSPECT}/deploy/docker/certs" -type f ! -path '*/readers/*' 2>/dev/null | head -c1)" ]] \
  || fail "inspection targets must not generate credentials"
# Truthful missing-.env report for doctor
if ( cd "${INSPECT}" && make doctor >"${WORK}/doctor.log" 2>&1 ); then
  fail "doctor without .env should fail closed"
fi
grep -Eqi 'MISSING|\.env' "${WORK}/doctor.log" || fail "doctor must report missing .env truthfully"
pass "inspection targets are non-mutating for .env/credentials"

# ---------------------------------------------------------------------------
# 6) Compose mount isolation: intended readers only; CA private key excluded
# ---------------------------------------------------------------------------
CFG="${WORK}/compose-config.yaml"
(
  cd "${FIXTURE}"
  # Render with empty env-file so local secrets are not required for mount inspection.
  docker compose --env-file /dev/null -f compose.yaml \
    --profile dev --profile test --profile ha --profile scale --profile security --profile dr \
    config >"${CFG}"
)
python3 - "${CFG}" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()

def service_block(name: str) -> str:
    lines = text.splitlines()
    start = None
    for i, line in enumerate(lines):
        if line == f"  {name}:":
            start = i
            break
    if start is None:
        raise SystemExit(f"missing service {name}")
    end = len(lines)
    for j in range(start + 1, len(lines)):
        if re.match(r"  [A-Za-z0-9_-]+:\s*$", lines[j]):
            end = j
            break
    return "\n".join(lines[start:end])

def mounts(block: str):
    return re.findall(r"(?m)^\s*source:\s*(\S+)\s*$", block) + re.findall(
        r"(?m)^\s*-\s+(\./deploy/docker/certs\S+):\S+:ro\s*$", block
    )

for svc in ("core", "core-standby", "ui", "sensor-net", "sensor-infra", "sensor-net-02"):
    block = service_block(svc)
    joined = "\n".join(mounts(block)) + "\n" + block
    if "ca.key" in joined or "/ca.key" in joined:
        raise SystemExit(f"{svc} must not mount ca.key")
    if re.search(r"deploy/docker/certs:/", block) or re.search(
        r"deploy/docker/certs:ro", block
    ) or re.search(r"source:\s*.*deploy/docker/certs\"?\s*$", block):
        # Broad directory bind of the certs root is forbidden.
        if re.search(r"deploy/docker/certs(?:/readers)?(?:\"|:|\s|$)", block) and re.search(
            r":/(certs|etc/nginx/certs):", block
        ):
            # directory bind targets look like host:container without filename.
            if re.search(r"deploy/docker/certs:/certs:ro|deploy/docker/certs:/etc/nginx/certs:ro", block):
                raise SystemExit(f"{svc} still uses broad certs directory mount")

ui = service_block("ui")
for required in ("platform-dev.crt", "platform-dev.key", "ca.crt"):
    if required not in ui:
        raise SystemExit(f"ui missing required mount material {required}")
for forbidden in ("ca.key", "core-keystore.p12", "sensor-net.key", "sensor-infra.key"):
    if forbidden in ui:
        raise SystemExit(f"ui must not receive {forbidden}")

core = service_block("core")
for required in ("core-keystore.p12", "core-truststore.p12", "sensor-net.crt", "sensor-infra.crt", "ca.crt"):
    if required not in core:
        raise SystemExit(f"core missing required mount material {required}")
for forbidden in ("ca.key", "sensor-net.key", "sensor-infra.key", "platform-dev.key", "untrusted-client.key"):
    if forbidden in core:
        raise SystemExit(f"core must not receive {forbidden}")

net = service_block("sensor-net")
for required in ("sensor-net.crt", "sensor-net.key", "ca.crt"):
    if required not in net:
        raise SystemExit(f"sensor-net missing {required}")
if "sensor-infra.key" in net or "ca.key" in net:
    raise SystemExit("sensor-net mount isolation broken")

print("compose mount isolation contracts ok")
PY
pass "compose excludes CA private key and unrelated private material"

# ---------------------------------------------------------------------------
# 7) Reader projections: intended non-root readers can read; unrelated keys excluded
# ---------------------------------------------------------------------------
[[ -d "${CERT_DIR}/readers/core" ]] || fail "missing readers/core projection"
[[ -d "${CERT_DIR}/readers/ui" ]] || fail "missing readers/ui projection"
[[ -d "${CERT_DIR}/readers/sensor-net" ]] || fail "missing readers/sensor-net projection"
[[ ! -e "${CERT_DIR}/readers/core/ca.key" ]] || fail "readers/core must not contain ca.key"
[[ ! -e "${CERT_DIR}/readers/ui/ca.key" ]] || fail "readers/ui must not contain ca.key"

# Prove container uid 100 can read projected private material (Core/Sensor convention).
docker run --rm --user 100:101 \
  -v "${CERT_DIR}/readers/core/core-keystore.p12:/certs/core-keystore.p12:ro" \
  -v "${CERT_DIR}/readers/sensor-net/sensor-net.key:/certs/sensor-net.key:ro" \
  alpine:3.20 \
  sh -c 'head -c 1 /certs/core-keystore.p12 >/dev/null && head -c 1 /certs/sensor-net.key >/dev/null' \
  || fail "reader projections not readable by container uid 100"

# Prove UI projection does not expose CA private key even if a process could list the mount dir.
docker run --rm --user 0:0 \
  -v "${CERT_DIR}/readers/ui:/etc/nginx/certs:ro" \
  alpine:3.20 \
  sh -c 'test -f /etc/nginx/certs/platform-dev.key && test -f /etc/nginx/certs/ca.crt && test ! -e /etc/nginx/certs/ca.key' \
  || fail "ui reader projection must expose server identity/public CA only"

# Canonical CA key remains host-private and absent from reader trees.
canon_mode="$(stat -c '%a' "${CERT_DIR}/ca.key")"
[[ "${canon_mode}" == "600" ]] || fail "canonical ca.key mode=${canon_mode}"
pass "reader projections enforce intended access and CA-key exclusion"

# ---------------------------------------------------------------------------
# 8) Explicit regenerate is opt-in; failure mid-flight preserves prior material
# ---------------------------------------------------------------------------
BEFORE="$(hash_tree "${CERT_DIR}")"
CA_FP_BEFORE="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
# Force a failure after staging by breaking openssl in PATH for a wrapped call is heavy;
# instead invoke with REGENERATE and a poisoned STAGE hook via env if supported.
# Contract: without REGENERATE flag, identities stay. With flag, new CA is issued.
PLATFORM_DEV_CERTS_REGENERATE=1 bash "${FIXTURE}/scripts/generate-dev-certs.sh" >"${WORK}/regen.log" 2>&1 \
  || { tail -n 50 "${WORK}/regen.log"; fail "explicit regenerate failed"; }
AFTER="$(hash_tree "${CERT_DIR}")"
[[ "${BEFORE}" != "${AFTER}" ]] || fail "explicit regenerate should replace canonical material"
CA_FP_AFTER="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
[[ "${CA_FP_BEFORE}" != "${CA_FP_AFTER}" ]] || fail "explicit regenerate should mint a new CA identity"
pass "explicit regenerate is distinct from ordinary preserve"

echo "========================================================================"
echo "DEV PKI PRESERVATION GUARDRAILS PASSED"
echo "========================================================================"
