#!/usr/bin/env bash
# Disposable-fixture controls for development PKI preservation and mount isolation.
# Never touches the laptop's active deploy/docker/certs projection.
# Does not require the shared Docker daemon; Compose JSON oracle uses synthetic fixtures
# plus structured source parsing. Optional live `docker compose config --format json`
# is attempted only when PLATFORM_DEV_PKI_ALLOW_DOCKER=1.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fail() { echo "[FAIL] $*"; exit 1; }
pass() { echo "[OK] $*"; }
note() { echo "[NOTE] $*"; }

command -v openssl >/dev/null || fail "openssl required"
command -v sha256sum >/dev/null || fail "sha256sum required"
command -v python3 >/dev/null || fail "python3 required"
command -v make >/dev/null || fail "make required"

ALLOW_DOCKER="${PLATFORM_DEV_PKI_ALLOW_DOCKER:-0}"
DOCKER_STATUS="NOT_RUN"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/dev-pki-preservation.XXXXXX")"
cleanup() { rm -rf "${WORK}" >/dev/null 2>&1 || true; }
trap cleanup EXIT

FIXTURE="${WORK}/repo"
mkdir -p "${FIXTURE}/scripts" "${FIXTURE}/deploy/docker"
cp "${ROOT_DIR}/scripts/generate-dev-certs.sh" "${FIXTURE}/scripts/"
cp "${ROOT_DIR}/Makefile" "${FIXTURE}/Makefile"
cp "${ROOT_DIR}/compose.yaml" "${FIXTURE}/compose.yaml"
cp "${ROOT_DIR}/.env.example" "${FIXTURE}/.env.example"
chmod +x "${FIXTURE}/scripts/generate-dev-certs.sh"

CERT_DIR="${FIXTURE}/deploy/docker/certs"
# Keep Docker remap off under LOCAL-RUNTIME-02 custody. Fault-injection env must remain intact.
GEN=(env -u PLATFORM_DEV_CERT_ALLOW_DOCKER)

hash_tree() {
  (
    cd "$1"
    find . -type f ! -path './readers/*' ! -name '*.csr' ! -name '*.cnf' ! -name '*.srl' ! -name '*.new' \
      | LC_ALL=C sort | xargs -r sha256sum
  )
}

copy_canonical() {
  local dest="$1"
  mkdir -p "${dest}"
  find "${CERT_DIR}" -maxdepth 1 -type f ! -name '*.new' -exec cp -a {} "${dest}/" \;
}

inventory_snapshot() {
  local root="$1"
  (
    cd "${root}"
    find . -printf '%p %y %m %s\n' 2>/dev/null | LC_ALL=C sort
  )
}

echo "========================================================================"
echo "Platform Dev PKI Preservation Guardrails (disposable fixtures)"
echo "========================================================================"

# ---------------------------------------------------------------------------
# 1) Fresh generation creates a complete, cryptographically coherent PKI
# ---------------------------------------------------------------------------
"${GEN[@]}" bash "${FIXTURE}/scripts/generate-dev-certs.sh" >"${WORK}/gen1.log" 2>&1 \
  || { tail -n 80 "${WORK}/gen1.log"; fail "fresh generation failed"; }
[[ -f "${CERT_DIR}/ca.crt" && -f "${CERT_DIR}/ca.key" ]] || fail "fresh generation missing CA"
openssl verify -CAfile "${CERT_DIR}/ca.crt" "${CERT_DIR}/core.crt" >/dev/null \
  || fail "core.crt does not verify against CA"
[[ "$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -pubkey)" == "$(openssl pkey -in "${CERT_DIR}/ca.key" -pubout)" ]] \
  || fail "CA cert/key mismatch after fresh generation"
core_pub="$(openssl x509 -in "${CERT_DIR}/core.crt" -noout -pubkey)"
core_key_pub="$(openssl pkey -in "${CERT_DIR}/core.key" -pubout)"
[[ "${core_pub}" == "${core_key_pub}" ]] || fail "core cert/key mismatch"
ks_fp="$(openssl pkcs12 -in "${CERT_DIR}/core-keystore.p12" -passin pass:platform_dev_keystore_pass -nokeys 2>/dev/null | openssl x509 -noout -fingerprint -sha256)"
core_fp="$(openssl x509 -in "${CERT_DIR}/core.crt" -noout -fingerprint -sha256)"
[[ "${ks_fp}" == "${core_fp}" ]] || fail "keystore identity does not match core.crt"
ks_pub="$(openssl pkcs12 -in "${CERT_DIR}/core-keystore.p12" -passin pass:platform_dev_keystore_pass -nocerts -nodes 2>/dev/null | openssl pkey -pubout)"
[[ "${ks_pub}" == "${core_key_pub}" ]] || fail "keystore private key does not match core.key"
ts_fp="$(openssl pkcs12 -in "${CERT_DIR}/core-truststore.p12" -passin pass:platform_dev_truststore_pass -nokeys 2>/dev/null | openssl x509 -noout -fingerprint -sha256)"
ca_fp="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
[[ "${ts_fp}" == "${ca_fp}" ]] || fail "truststore anchor does not match ca.crt"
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
"${GEN[@]}" bash "${FIXTURE}/scripts/generate-dev-certs.sh" >"${WORK}/gen2.log" 2>&1 \
  || { tail -n 80 "${WORK}/gen2.log"; fail "preserve invocation failed"; }
AFTER="$(hash_tree "${CERT_DIR}")"
[[ "${BEFORE}" == "${AFTER}" ]] || fail "canonical PKI bytes changed on repeated startup/certs"
[[ "${CA_FP_BEFORE}" == "$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)" ]] \
  || fail "CA identity changed on preserve"
[[ "${SENSOR_FP_BEFORE}" == "$(openssl x509 -in "${CERT_DIR}/sensor-net.crt" -noout -fingerprint -sha256)" ]] \
  || fail "sensor-net identity changed on preserve"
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
  copy_canonical "${dir}/deploy/docker/certs"
  local cdir="${dir}/deploy/docker/certs"
  "$@" "${cdir}"
  local before after
  before="$(hash_tree "${cdir}")"
  if "${GEN[@]}" bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}.log" 2>&1; then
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
# 4b) Semantic PKCS12 / CA invalid controls (must fail before publication)
# ---------------------------------------------------------------------------
semantic_case() {
  local name="$1"
  shift
  local dir="${WORK}/${name}"
  rm -rf "${dir}"
  mkdir -p "${dir}/scripts" "${dir}/deploy/docker/certs"
  cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${dir}/scripts/"
  copy_canonical "${dir}/deploy/docker/certs"
  local cdir="${dir}/deploy/docker/certs"
  "$@" "${cdir}"
  local before after
  before="$(hash_tree "${cdir}")"
  if "${GEN[@]}" bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}.log" 2>&1; then
    tail -n 40 "${WORK}/${name}.log" || true
    fail "${name}: expected semantic rejection, script succeeded"
  fi
  after="$(hash_tree "${cdir}")"
  [[ "${before}" == "${after}" ]] || fail "${name}: canonical bytes changed after semantic failure"
  # No success claim / no reader publication from invalid set.
  grep -Eqi 'successfully generated|preserved unchanged' "${WORK}/${name}.log" \
    && fail "${name}: logged success on invalid material"
  pass "${name}: semantic invalid rejected without publication"
}

semantic_case "truststore-untrusted-ca" bash -c '
  openssl pkcs12 -export -nokeys -in "$1/untrusted-ca.crt" -out "$1/core-truststore.p12" \
    -name platform-root-ca -passout pass:platform_dev_truststore_pass 2>/dev/null
  chmod 600 "$1/core-truststore.p12"
' _
semantic_case "keystore-untrusted-client" bash -c '
  openssl pkcs12 -export -in "$1/untrusted-client.crt" -inkey "$1/untrusted-client.key" \
    -out "$1/core-keystore.p12" -name core -passout pass:platform_dev_keystore_pass 2>/dev/null
  chmod 600 "$1/core-keystore.p12"
' _
semantic_case "keystore-cert-only" bash -c '
  openssl pkcs12 -export -nokeys -in "$1/core.crt" -out "$1/core-keystore.p12" \
    -name core -passout pass:platform_dev_keystore_pass 2>/dev/null
  chmod 600 "$1/core-keystore.p12"
' _
semantic_case "mismatched-ca-key" bash -c '
  openssl genrsa -out "$1/ca.key" 2048 2>/dev/null
  chmod 600 "$1/ca.key"
' _

# ---------------------------------------------------------------------------
# 5) Inspection Make targets do not create .env or credentials (after actual cmds)
# ---------------------------------------------------------------------------
INSPECT="${WORK}/inspect"
mkdir -p "${INSPECT}/scripts" "${INSPECT}/deploy/docker/certs"
cp "${ROOT_DIR}/Makefile" "${INSPECT}/Makefile"
cp "${ROOT_DIR}/.env.example" "${INSPECT}/.env.example"
cp "${ROOT_DIR}/scripts/generate-dev-certs.sh" "${INSPECT}/scripts/"
chmod +x "${INSPECT}/scripts/generate-dev-certs.sh"
rm -f "${INSPECT}/.env"
BEFORE_INV="$(inventory_snapshot "${INSPECT}")"
(
  cd "${INSPECT}"
  make help >/dev/null
)
AFTER_HELP="$(inventory_snapshot "${INSPECT}")"
[[ "${BEFORE_INV}" == "${AFTER_HELP}" ]] || fail "make help mutated fixture inventory"
[[ ! -e "${INSPECT}/.env" ]] || fail "make help created .env"

# Actual doctor failure path — check inventory AFTER the failure, not only before.
if ( cd "${INSPECT}" && make doctor >"${WORK}/doctor.log" 2>&1 ); then
  fail "doctor without .env should fail closed"
fi
grep -Eqi 'MISSING|\.env' "${WORK}/doctor.log" || fail "doctor must report missing .env truthfully"
AFTER_DOCTOR="$(inventory_snapshot "${INSPECT}")"
[[ "${BEFORE_INV}" == "${AFTER_DOCTOR}" ]] || fail "failed doctor path mutated fixture inventory/bytes"
[[ ! -e "${INSPECT}/.env" ]] || fail "doctor failure path created .env"
[[ -z "$(find "${INSPECT}/deploy/docker/certs" -type f 2>/dev/null | head -n1)" ]] \
  || fail "inspection targets must not generate credentials"

# Negative oracle: a Makefile that creates .env during doctor must be detected by post-checks.
NEG_MAKE="${WORK}/neg-make"
mkdir -p "${NEG_MAKE}"
cp "${ROOT_DIR}/.env.example" "${NEG_MAKE}/.env.example"
cat >"${NEG_MAKE}/Makefile" <<'EOF'
ENV_FILE ?= .env
doctor:
	@cp .env.example $(ENV_FILE)
	@echo "MISSING simulated"; exit 1
help:
	@echo help
EOF
rm -f "${NEG_MAKE}/.env"
BEFORE_NEG="$(inventory_snapshot "${NEG_MAKE}")"
( cd "${NEG_MAKE}" && make doctor >"${WORK}/neg-doctor.log" 2>&1 ) || true
AFTER_NEG="$(inventory_snapshot "${NEG_MAKE}")"
[[ "${BEFORE_NEG}" != "${AFTER_NEG}" ]] || fail "negative makefile mutation did not create detectable inventory change"
[[ -e "${NEG_MAKE}/.env" ]] || fail "negative makefile should create .env"
pass "inspection targets are non-mutating; post-failure inventory oracle works"

# ---------------------------------------------------------------------------
# 6) Compose mount isolation via structured JSON oracle (+ source parse)
# ---------------------------------------------------------------------------
python3 - "${FIXTURE}/compose.yaml" "${WORK}" <<'PY'
import json, pathlib, re, sys, copy

compose_path = pathlib.Path(sys.argv[1])
work = pathlib.Path(sys.argv[2])
text = compose_path.read_text(encoding="utf-8")

SERVICES = ("core", "core-standby", "ui", "sensor-net", "sensor-infra", "sensor-net-02")

def parse_short_volumes(src: str):
    """Structured extract of short-form bind mounts from compose source."""
    services = {}
    current = None
    in_volumes = False
    for line in src.splitlines():
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if m:
            current = m.group(1)
            in_volumes = False
            services.setdefault(current, [])
            continue
        if current is None:
            continue
        if re.match(r"^    volumes:\s*$", line):
            in_volumes = True
            continue
        if in_volumes and re.match(r"^    [A-Za-z0-9_]+:\s*", line) and not line.startswith("    -"):
            in_volumes = False
            continue
        if in_volumes:
            vm = re.match(r"^      - (\./deploy/docker/certs[^:]*):([^:]+):(ro|rw)\s*$", line)
            if vm:
                services[current].append({
                    "type": "bind",
                    "source": vm.group(1),
                    "target": vm.group(2),
                    "read_only": vm.group(3) == "ro",
                })
                continue
            if line.strip().startswith("- ") and "deploy/docker/certs" in line:
                raise SystemExit(f"unparsed certs mount in {current}: {line}")
    return services

def assert_mount_policy(services, label):
    for svc in SERVICES:
        if svc not in services:
            raise SystemExit(f"{label}: missing service {svc}")
        mounts = services[svc]
        if not mounts:
            raise SystemExit(f"{label}: {svc} has no cert mounts")
        for m in mounts:
            src = m["source"]
            tgt = m["target"]
            if not m.get("read_only", False):
                raise SystemExit(f"{label}: {svc} mount not read-only: {src} -> {tgt}")
            if src.rstrip("/").endswith("deploy/docker/certs") or src.rstrip("/").endswith("certs/readers"):
                raise SystemExit(f"{label}: {svc} broad cert/readers root mount: {src}")
            if "ca.key" in src or src.endswith("/ca.key"):
                raise SystemExit(f"{label}: {svc} mounts ca.key")
            # source must be a specific file under readers/
            if "/readers/" not in src:
                raise SystemExit(f"{label}: {svc} mount outside readers projections: {src}")
            if src.count("/") < 4:
                raise SystemExit(f"{label}: {svc} mount too shallow: {src}")

        joined_src = " ".join(m["source"] for m in mounts)
        if svc == "ui":
            for req in ("platform-dev.crt", "platform-dev.key", "ca.crt"):
                if req not in joined_src:
                    raise SystemExit(f"{label}: ui missing {req}")
            for bad in ("ca.key", "core-keystore.p12", "sensor-net.key", "sensor-infra.key"):
                if bad in joined_src:
                    raise SystemExit(f"{label}: ui must not receive {bad}")
        if svc in ("core", "core-standby"):
            for req in ("core-keystore.p12", "core-truststore.p12", "sensor-net.crt", "sensor-infra.crt", "ca.crt"):
                if req not in joined_src:
                    raise SystemExit(f"{label}: {svc} missing {req}")
            for bad in ("ca.key", "sensor-net.key", "sensor-infra.key", "platform-dev.key", "untrusted-client.key"):
                if bad in joined_src:
                    raise SystemExit(f"{label}: {svc} must not receive {bad}")
        if svc == "sensor-net":
            for req in ("sensor-net.crt", "sensor-net.key", "ca.crt"):
                if req not in joined_src:
                    raise SystemExit(f"{label}: sensor-net missing {req}")
            if "sensor-infra.key" in joined_src:
                raise SystemExit(f"{label}: sensor-net isolation broken")

# Positive: structured source parse
parsed = parse_short_volumes(text)
assert_mount_policy(parsed, "compose-source")

# Build synthetic Compose JSON equivalent for oracle unit controls
def to_json_doc(services):
    return {"services": {k: {"volumes": v} for k, v in services.items()}}

pos_json = to_json_doc(parsed)
(work / "compose-positive.json").write_text(json.dumps(pos_json, indent=2), encoding="utf-8")
assert_mount_policy({k: v["volumes"] for k, v in pos_json["services"].items()}, "compose-json-positive")

# Negative: long-form broad directory bind
neg = copy.deepcopy(pos_json)
neg["services"]["core"]["volumes"] = [{
    "type": "bind",
    "source": "./deploy/docker/certs",
    "target": "/certs",
    "read_only": True,
}]
try:
    assert_mount_policy({k: v["volumes"] for k, v in neg["services"].items()}, "neg-broad")
except SystemExit:
    pass
else:
    raise SystemExit("oracle failed to reject broad cert directory bind")

# Negative: writable credential mount
neg2 = copy.deepcopy(pos_json)
neg2["services"]["ui"]["volumes"][1]["read_only"] = False
try:
    assert_mount_policy({k: v["volumes"] for k, v in neg2["services"].items()}, "neg-writable")
except SystemExit:
    pass
else:
    raise SystemExit("oracle failed to reject writable credential mount")

# Negative: unrelated identity on UI
neg3 = copy.deepcopy(pos_json)
neg3["services"]["ui"]["volumes"].append({
    "type": "bind",
    "source": "./deploy/docker/certs/readers/ui/ca.key",
    "target": "/etc/nginx/certs/ca.key",
    "read_only": True,
})
try:
    assert_mount_policy({k: v["volumes"] for k, v in neg3["services"].items()}, "neg-ca-key")
except SystemExit:
    pass
else:
    raise SystemExit("oracle failed to reject unrelated ca.key mount")

print("compose structured mount oracle ok")
PY
pass "compose mount oracle rejects broad/writable/unrelated mounts"

if [[ "${ALLOW_DOCKER}" == "1" ]]; then
  if docker compose version >/dev/null 2>&1; then
    if docker compose --env-file /dev/null -f "${FIXTURE}/compose.yaml" \
      --profile dev --profile test --profile ha --profile scale --profile security --profile dr \
      config --format json >"${WORK}/compose-live.json" 2>"${WORK}/compose-live.err"; then
      DOCKER_STATUS="PASS_LIVE_COMPOSE_JSON"
      python3 - "${WORK}/compose-live.json" <<'PY'
import json, sys
doc = json.load(open(sys.argv[1], encoding="utf-8"))
# Minimal live check: core volumes are bind/file/ro under readers
vols = doc["services"]["core"].get("volumes") or []
if not vols:
    raise SystemExit("live json: core has no volumes")
for v in vols:
    src = v.get("source") or ""
    if "readers/core/" not in src.replace("\\", "/"):
        # compose may absolutize; require readers/core segment and filename
        if "/readers/core/" not in src.replace("\\", "/"):
            raise SystemExit(f"live json unexpected core source {src}")
    if v.get("read_only") is not True:
        raise SystemExit(f"live json core mount not read-only: {src}")
print("live compose json core mounts ok")
PY
    else
      DOCKER_STATUS="BLOCKED_LIVE_COMPOSE_JSON"
      note "live docker compose config BLOCKED/failed; synthetic+source oracle still enforced"
    fi
  else
    DOCKER_STATUS="BLOCKED_NO_COMPOSE_CLI"
    note "docker compose CLI unavailable; synthetic+source oracle still enforced"
  fi
else
  DOCKER_STATUS="NOT_RUN_DOCKER_DISALLOWED"
  note "live docker compose JSON NOT_RUN (PLATFORM_DEV_PKI_ALLOW_DOCKER!=1); custody-safe oracle used"
fi

# ---------------------------------------------------------------------------
# 7) Reader projections exist with intended files; CA private key excluded
# ---------------------------------------------------------------------------
[[ -d "${CERT_DIR}/readers/core" ]] || fail "missing readers/core projection"
[[ -d "${CERT_DIR}/readers/ui" ]] || fail "missing readers/ui projection"
[[ -d "${CERT_DIR}/readers/sensor-net" ]] || fail "missing readers/sensor-net projection"
[[ ! -e "${CERT_DIR}/readers/core/ca.key" ]] || fail "readers/core must not contain ca.key"
[[ ! -e "${CERT_DIR}/readers/ui/ca.key" ]] || fail "readers/ui must not contain ca.key"
cmp -s "${CERT_DIR}/ca.crt" "${CERT_DIR}/readers/ui/ca.crt" || fail "ui reader ca.crt mismatch"
cmp -s "${CERT_DIR}/core-keystore.p12" "${CERT_DIR}/readers/core/core-keystore.p12" || fail "core reader keystore mismatch"
[[ "$(stat -c '%a' "${CERT_DIR}/readers/sensor-net/sensor-net.key")" == "600" ]] \
  || fail "sensor-net reader key mode"
[[ "$(stat -c '%a' "${CERT_DIR}/ca.key")" == "600" ]] || fail "canonical ca.key mode"
# Supporting readability evidence without Docker: host can read host-owned projections.
head -c 1 "${CERT_DIR}/readers/core/core-keystore.p12" >/dev/null \
  || fail "core reader keystore unreadable to publisher"
pass "reader projections enforce intended contents and CA-key exclusion"

# ---------------------------------------------------------------------------
# 8) Explicit regenerate success is opt-in and distinct
# ---------------------------------------------------------------------------
BEFORE="$(hash_tree "${CERT_DIR}")"
CA_FP_BEFORE="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
PLATFORM_DEV_CERTS_REGENERATE=1 "${GEN[@]}" bash "${FIXTURE}/scripts/generate-dev-certs.sh" >"${WORK}/regen.log" 2>&1 \
  || { tail -n 80 "${WORK}/regen.log"; fail "explicit regenerate failed"; }
AFTER="$(hash_tree "${CERT_DIR}")"
[[ "${BEFORE}" != "${AFTER}" ]] || fail "explicit regenerate should replace canonical material"
CA_FP_AFTER="$(openssl x509 -in "${CERT_DIR}/ca.crt" -noout -fingerprint -sha256)"
[[ "${CA_FP_BEFORE}" != "${CA_FP_AFTER}" ]] || fail "explicit regenerate should mint a new CA identity"
pass "explicit regenerate is distinct from ordinary preserve"

# ---------------------------------------------------------------------------
# 9) Mid-flight publication / generation / projection failures preserve prior state
# ---------------------------------------------------------------------------
fault_case() {
  local name="$1" fail_at="$2"
  local dir="${WORK}/${name}"
  rm -rf "${dir}"
  mkdir -p "${dir}/scripts" "${dir}/deploy/docker/certs"
  cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${dir}/scripts/"
  copy_canonical "${dir}/deploy/docker/certs"
  # Materialize readers for the copied set
  PLATFORM_DEV_CERT_DIR="${dir}/deploy/docker/certs" "${GEN[@]}" \
    bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}-seed.log" 2>&1 \
    || { tail -n 40 "${WORK}/${name}-seed.log"; fail "${name}: seed preserve failed"; }
  local cdir="${dir}/deploy/docker/certs"
  local before after before_core_fp before_key_pub
  before="$(hash_tree "${cdir}")"
  before_core_fp="$(openssl x509 -in "${cdir}/core.crt" -noout -fingerprint -sha256)"
  before_key_pub="$(openssl pkey -in "${cdir}/core.key" -pubout)"
  if PLATFORM_DEV_CERTS_REGENERATE=1 PLATFORM_DEV_CERTS_FAIL_AT="${fail_at}" \
    "${GEN[@]}" bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}.log" 2>&1; then
    tail -n 60 "${WORK}/${name}.log" || true
    fail "${name}: expected nonzero failure for ${fail_at}"
  fi
  grep -Eqi 'successfully generated' "${WORK}/${name}.log" \
    && fail "${name}: false success log for ${fail_at}"
  after="$(hash_tree "${cdir}")"
  [[ "${before}" == "${after}" ]] || fail "${name}: canonical bytes not fully restored after ${fail_at}"
  [[ "${before_core_fp}" == "$(openssl x509 -in "${cdir}/core.crt" -noout -fingerprint -sha256)" ]] \
    || fail "${name}: core identity changed after failed ${fail_at}"
  [[ "${before_key_pub}" == "$(openssl pkey -in "${cdir}/core.key" -pubout)" ]] \
    || fail "${name}: core key changed after failed ${fail_at}"
  [[ "$(openssl x509 -in "${cdir}/core.crt" -noout -pubkey)" == "$(openssl pkey -in "${cdir}/core.key" -pubout)" ]] \
    || fail "${name}: core cert/key incoherent after failed ${fail_at}"
  # Intermediates cleaned
  [[ -z "$(find "${cdir}" -maxdepth 1 -name '*.new' -print -quit)" ]] \
    || fail "${name}: leftover .new intermediates after ${fail_at}"
  # Safe repeat preserve after failure
  PLATFORM_DEV_CERT_DIR="${cdir}" "${GEN[@]}" bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}-retry.log" 2>&1 \
    || { tail -n 40 "${WORK}/${name}-retry.log"; fail "${name}: repeat preserve after failure failed"; }
  pass "${name}: failure ${fail_at} preserves prior usable state"
}

fault_case "fail-publish-core-key" "publish:core.key"
fault_case "fail-generate-after-ca" "generate:after-ca"
fault_case "fail-project" "project"

# ---------------------------------------------------------------------------
# 10) Symlink canonical path rejected without outside chmod
# ---------------------------------------------------------------------------
SYM="${WORK}/symlink-case"
OUTSIDE="${WORK}/outside-ca.key"
mkdir -p "${SYM}/scripts" "${SYM}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${SYM}/scripts/"
copy_canonical "${SYM}/deploy/docker/certs"
printf 'outside-secret\n' >"${OUTSIDE}"
chmod 644 "${OUTSIDE}"
rm -f "${SYM}/deploy/docker/certs/ca.key"
ln -s "${OUTSIDE}" "${SYM}/deploy/docker/certs/ca.key"
BEFORE_OUT_MODE="$(stat -c '%a' "${OUTSIDE}")"
if PLATFORM_DEV_CERT_DIR="${SYM}/deploy/docker/certs" "${GEN[@]}" \
  bash "${SYM}/scripts/generate-dev-certs.sh" >"${WORK}/symlink.log" 2>&1; then
  fail "symlink ca.key should be rejected"
fi
AFTER_OUT_MODE="$(stat -c '%a' "${OUTSIDE}")"
[[ "${BEFORE_OUT_MODE}" == "${AFTER_OUT_MODE}" ]] || fail "symlink rejection mutated outside target mode"
[[ "${AFTER_OUT_MODE}" == "644" ]] || fail "outside target mode unexpectedly changed"
pass "symlink canonical path rejected without outside writes"

# ---------------------------------------------------------------------------
# 11) Secret intermediates are gitignored
# ---------------------------------------------------------------------------
grep -q 'deploy/docker/certs/\*\.new' "${ROOT_DIR}/.gitignore" \
  || grep -q 'certs/\*\.new' "${ROOT_DIR}/.gitignore" \
  || grep -q '*.new' "${ROOT_DIR}/.gitignore" \
  || fail ".gitignore must ignore cert publish intermediates (*.new)"
grep -q 'deploy/docker/certs/readers/' "${ROOT_DIR}/.gitignore" \
  || fail ".gitignore must ignore readers projections"
pass "private intermediate/reader paths are ignored"

echo "========================================================================"
echo "DEV PKI PRESERVATION GUARDRAILS PASSED"
echo "DOCKER_STATUS=${DOCKER_STATUS}"
echo "========================================================================"
