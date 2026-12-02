#!/usr/bin/env bash
# Disposable-fixture controls for development PKI preservation and mount isolation.
# Never touches the laptop's active deploy/docker/certs projection.
#
# Modes:
#   PLATFORM_DEV_PKI_FULL_GATE=1 (default) — mandatory full acceptance; requires Docker.
#   PLATFORM_DEV_PKI_PREPARATION_ONLY=1 — explicit offline partial; cannot claim full PASS.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fail() { echo "[FAIL] $*"; exit 1; }
pass() { echo "[OK] $*"; }
note() { echo "[NOTE] $*"; }

command -v openssl >/dev/null || fail "openssl required"
command -v sha256sum >/dev/null || fail "sha256sum required"
command -v python3 >/dev/null || fail "python3 required"
command -v make >/dev/null || fail "make required"

PREPARATION_ONLY="${PLATFORM_DEV_PKI_PREPARATION_ONLY:-0}"
if [[ "${PREPARATION_ONLY}" == "1" ]]; then
  FULL_GATE=0
else
  FULL_GATE="${PLATFORM_DEV_PKI_FULL_GATE:-1}"
fi

GATE_STATUS="PENDING"
DOCKER_STATUS="NOT_RUN"
COMPOSE_STATUS="NOT_RUN"
JAVA_TRUST_STATUS="NOT_RUN"
READER_UID_STATUS="NOT_RUN"
KEYTOOL_IMAGE="${PLATFORM_DEV_CERT_KEYTOOL_IMAGE:-eclipse-temurin:21-jre-alpine}"

if [[ "${FULL_GATE}" == "1" ]]; then
  command -v docker >/dev/null || fail "full gate requires docker"
  docker compose version >/dev/null 2>&1 || fail "full gate requires docker compose"
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/dev-pki-preservation.XXXXXX")"
cleanup() {
  if [[ -d "${WORK}" ]]; then
    # Reader projections may be owned by admitted uid 100:101; reclaim then delete.
    docker run --rm -v "${WORK}:/work" alpine:3.20       chown -R "$(id -u):$(id -g)" /work >/dev/null 2>&1 || true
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
# Full gate uses normal generation (Docker keytool + reader remap). Preparation-only opts out.
if [[ "${PREPARATION_ONLY}" == "1" ]]; then
  GEN=(env PLATFORM_DEV_PKI_PREPARATION_ONLY=1)
else
  GEN=(env -u PLATFORM_DEV_PKI_PREPARATION_ONLY)
fi


reclaim_tree() {
  local path="$1"
  [[ -e "${path}" ]] || return 0
  docker run --rm -v "${path}:/tree" alpine:3.20     chown -R "$(id -u):$(id -g)" /tree >/dev/null 2>&1 || true
}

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

# Inventory includes path/type/mode/size AND content hashes for existing files.
inventory_snapshot() {
  local root="$1"
  python3 - "$root" <<'PY'
import hashlib, os, sys
root = sys.argv[1]
rows = []
for dirpath, dirnames, filenames in os.walk(root):
    dirnames.sort()
    rel_dir = os.path.relpath(dirpath, root)
    for name in sorted(dirnames + filenames):
        path = os.path.join(dirpath, name)
        rel = os.path.relpath(path, root)
        if os.path.islink(path):
            rows.append(f"{rel} link {oct(os.lstat(path).st_mode & 0o777)[2:]} -> {os.readlink(path)}")
            continue
        st = os.lstat(path)
        mode = oct(st.st_mode & 0o777)[2:]
        if os.path.isdir(path):
            rows.append(f"{rel} dir {mode} {st.st_size}")
        elif os.path.isfile(path):
            h = hashlib.sha256()
            with open(path, "rb") as fh:
                for chunk in iter(lambda: fh.read(1024 * 1024), b""):
                    h.update(chunk)
            rows.append(f"{rel} file {mode} {st.st_size} sha256={h.hexdigest()}")
        else:
            rows.append(f"{rel} other {mode} {st.st_size}")
print("\n".join(sorted(rows)))
PY
}

readers_inventory() {
  local root="$1"
  if [[ ! -d "${root}" ]]; then
    echo "MISSING"
    return 0
  fi
  # Projections may be mode 0600 under uid 100:101; hash via Docker.
  docker run --rm -v "${root}:/readers:ro" alpine:3.20     sh -c "cd /readers && find . -type f -print | LC_ALL=C sort | while IFS= read -r f; do
      mode=\$(stat -c '%a' "\$f")
      size=\$(stat -c '%s' "\$f")
      sum=\$(sha256sum "\$f" | awk '{print \$1}')
      printf '%s %s %s %s\n' "\$f" "\$mode" "\$size" "\$sum"
    done"
}

java_truststore_fps() {
  local store="$1" pass="$2"
  local work list_out
  work="$(mktemp -d "${WORK}/kt.XXXXXX")"
  cp -a "${store}" "${work}/store.p12"
  list_out="${work}/list.out"
  if ! docker run --rm -u "$(id -u):$(id -g)" -v "${work}:/certs" -w /certs \
    "${KEYTOOL_IMAGE}" keytool -list -v -storetype PKCS12 -keystore store.p12 -storepass "${pass}" \
    >"${list_out}" 2>&1; then
    cat "${list_out}" >&2 || true
    rm -rf "${work}"
    return 1
  fi
  python3 - "${list_out}" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
m = re.search(r"Your keystore contains (\d+) entr", text)
if not m or int(m.group(1)) < 1:
    sys.stderr.write("zero java truststore entries\n")
    sys.exit(2)
blocks = re.split(r"(?m)^Alias name:\s*", text)[1:]
fps = []
types = []
for block in blocks:
    tm = re.search(r"(?mi)^Entry type:\s*(\S+)\s*$", block)
    if not tm:
        continue
    et = tm.group(1)
    types.append(et)
    if et != "trustedCertEntry":
        continue
    fm = re.search(r"(?i)SHA256:\s*([0-9A-F:]+)", block) or re.search(
        r"(?i)Certificate fingerprint \(SHA-256\):\s*([0-9A-F:]+)", block
    )
    if not fm:
        sys.stderr.write("missing sha256 for trustedCertEntry\n")
        sys.exit(3)
    fps.append(re.sub(r"[^0-9a-f]", "", fm.group(1).lower()))
print("COUNT=%d" % len(fps))
print("TYPES=%s" % ",".join(types))
for fp in sorted(set(fps)):
    print(fp)
PY
  local rc=$?
  rm -rf "${work}"
  return "${rc}"
}

norm_fp() {
  openssl x509 -in "$1" -noout -fingerprint -sha256 2>/dev/null \
    | tr '[:upper:]' '[:lower:]' | tr -d '[:space:]:' | sed 's/.*fingerprint=//'
}

echo "========================================================================"
echo "Platform Dev PKI Preservation Guardrails (disposable fixtures)"
echo "FULL_GATE=${FULL_GATE} PREPARATION_ONLY=${PREPARATION_ONLY}"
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
if openssl verify -CAfile "${CERT_DIR}/ca.crt" "${CERT_DIR}/untrusted-client.crt" >/dev/null 2>&1; then
  fail "untrusted client must not verify against platform CA"
fi

if [[ "${FULL_GATE}" == "1" ]]; then
  ts_info="$(java_truststore_fps "${CERT_DIR}/core-truststore.p12" platform_dev_truststore_pass)" \
    || { JAVA_TRUST_STATUS=FAIL; fail "Java cannot read generated truststore"; }
  echo "${ts_info}" | grep -q '^COUNT=1$' || { JAVA_TRUST_STATUS=FAIL; fail "expected exactly one Java trustedCertEntry"; }
  echo "${ts_info}" | grep -q 'TYPES=trustedCertEntry' || { JAVA_TRUST_STATUS=FAIL; fail "expected trustedCertEntry type"; }
  want_fp="$(norm_fp "${CERT_DIR}/ca.crt")"
  echo "${ts_info}" | grep -qx "${want_fp}" || { JAVA_TRUST_STATUS=FAIL; fail "Java truststore fingerprint mismatch"; }
  JAVA_TRUST_STATUS=PASS
  pass "fresh generation produces Java-usable single-root truststore"
else
  note "PREPARATION_ONLY: skipped Java truststore entry certification"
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
  reclaim_tree "${dir}"; rm -rf "${dir}"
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
  reclaim_tree "${dir}"; rm -rf "${dir}"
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

if [[ "${FULL_GATE}" == "1" ]]; then
  # OpenSSL-only truststore must be rejected by Java allowlist validation.
  semantic_case "truststore-openssl-only-zero-java-entries" bash -c '
    openssl pkcs12 -export -nokeys -in "$1/ca.crt" -out "$1/core-truststore.p12" \
      -name platform-root-ca -passout pass:platform_dev_truststore_pass 2>/dev/null
    chmod 600 "$1/core-truststore.p12"
  ' _

  # Intended CA + independent third CA (both trustedCertEntry) must be rejected.
  semantic_case "truststore-extra-third-ca" bash -c '
    set -euo pipefail
    work=$(mktemp -d)
    cp "$1/ca.crt" "$work/ca.crt"
    openssl req -x509 -newkey rsa:2048 -nodes -keyout "$work/third.key" -out "$work/third.crt" \
      -days 365 -subj "/CN=Independent-Third-CA" 2>/dev/null
    docker run --rm -u "$(id -u):$(id -g)" -v "$work:/certs" -w /certs '"${KEYTOOL_IMAGE}"' \
      keytool -importcert -noprompt -alias platform-root-ca -file ca.crt \
      -keystore core-truststore.p12 -storepass platform_dev_truststore_pass -storetype PKCS12 >/dev/null
    docker run --rm -u "$(id -u):$(id -g)" -v "$work:/certs" -w /certs '"${KEYTOOL_IMAGE}"' \
      keytool -importcert -noprompt -alias independent-third-ca -file third.crt \
      -keystore core-truststore.p12 -storepass platform_dev_truststore_pass -storetype PKCS12 >/dev/null
    cp "$work/core-truststore.p12" "$1/core-truststore.p12"
    chmod 600 "$1/core-truststore.p12"
    rm -rf "$work"
  ' _
fi

# ---------------------------------------------------------------------------
# 5) Inspection Make targets do not create .env or credentials (byte hashes)
# ---------------------------------------------------------------------------
INSPECT="${WORK}/inspect"
mkdir -p "${INSPECT}/scripts" "${INSPECT}/deploy/docker/certs"
cp "${ROOT_DIR}/Makefile" "${INSPECT}/Makefile"
cp "${ROOT_DIR}/.env.example" "${INSPECT}/.env.example"
cp "${ROOT_DIR}/scripts/generate-dev-certs.sh" "${INSPECT}/scripts/"
chmod +x "${INSPECT}/scripts/generate-dev-certs.sh"
# Existing file that must keep exact bytes through inspection failures.
printf 'fixture-sentinel-v1\n' >"${INSPECT}/sentinel.txt"
chmod 644 "${INSPECT}/sentinel.txt"
rm -f "${INSPECT}/.env"
BEFORE_INV="$(inventory_snapshot "${INSPECT}")"
(
  cd "${INSPECT}"
  make help >/dev/null
)
AFTER_HELP="$(inventory_snapshot "${INSPECT}")"
[[ "${BEFORE_INV}" == "${AFTER_HELP}" ]] || fail "make help mutated fixture inventory/hashes"
[[ ! -e "${INSPECT}/.env" ]] || fail "make help created .env"

if ( cd "${INSPECT}" && make doctor >"${WORK}/doctor.log" 2>&1 ); then
  fail "doctor without .env should fail closed"
fi
grep -Eqi 'MISSING|\.env' "${WORK}/doctor.log" || fail "doctor must report missing .env truthfully"
AFTER_DOCTOR="$(inventory_snapshot "${INSPECT}")"
[[ "${BEFORE_INV}" == "${AFTER_DOCTOR}" ]] || fail "failed doctor path mutated fixture inventory/bytes/hashes"
[[ ! -e "${INSPECT}/.env" ]] || fail "doctor failure path created .env"
[[ -z "$(find "${INSPECT}/deploy/docker/certs" -type f 2>/dev/null | head -n1)" ]] \
  || fail "inspection targets must not generate credentials"

# Equal-length content mutation must be detected by hash oracle.
NEG_HASH="${WORK}/neg-hash"
mkdir -p "${NEG_HASH}"
printf 'fixture-sentinel-v1\n' >"${NEG_HASH}/sentinel.txt"
BEFORE_HASH="$(inventory_snapshot "${NEG_HASH}")"
printf 'fixture-sentinel-v2\n' >"${NEG_HASH}/sentinel.txt"
AFTER_HASH="$(inventory_snapshot "${NEG_HASH}")"
[[ "${BEFORE_HASH}" != "${AFTER_HASH}" ]] || fail "hash oracle failed to detect equal-length mutation"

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
pass "inspection targets are non-mutating; hash+inventory oracle works"

# ---------------------------------------------------------------------------
# 6) Compose mount isolation — effective model for full gate; source assist only offline
# ---------------------------------------------------------------------------
EXPECTED_MOUNTS_JSON="${WORK}/expected-mounts.json"
python3 - "${FIXTURE}/compose.yaml" "${EXPECTED_MOUNTS_JSON}" <<'PY'
import json, pathlib, re, sys
text = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
out = pathlib.Path(sys.argv[2])
SERVICES = ("core", "core-standby", "ui", "sensor-net", "sensor-infra", "sensor-net-02")

def parse_short_volumes(src: str):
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
    for svc in SERVICES:
        if svc not in services or not services[svc]:
            raise SystemExit(f"source parse missing mounts for {svc}")
    return services

services = parse_short_volumes(text)
out.write_text(json.dumps({"services": services}, indent=2), encoding="utf-8")
print("source-assist expected mounts captured")
PY

assert_effective_mount_policy() {
  local json_path="$1" label="$2"
  python3 - "${json_path}" "${label}" "${EXPECTED_MOUNTS_JSON}" <<'PY'
import json, os, sys
doc = json.load(open(sys.argv[1], encoding="utf-8"))
label = sys.argv[2]
expected = json.load(open(sys.argv[3], encoding="utf-8"))["services"]
SERVICES = ("core", "core-standby", "ui", "sensor-net", "sensor-infra", "sensor-net-02")

def norm_src(src: str) -> str:
    s = src.replace("\\", "/")
    idx = s.find("deploy/docker/certs/")
    if idx >= 0:
        return "./" + s[idx:]
    return s

services = doc.get("services") or {}
for svc in SERVICES:
    if svc not in services:
        raise SystemExit(f"{label}: missing service {svc}")
    vols = services[svc].get("volumes") or []
    cert_vols = []
    for v in vols:
        if isinstance(v, str):
            raise SystemExit(f"{label}: {svc} short-string volume leaked into effective model: {v}")
        src = norm_src(v.get("source") or "")
        tgt = v.get("target") or ""
        if "deploy/docker/certs" not in src and "/certs" not in tgt and "nginx/certs" not in tgt:
            continue
        cert_vols.append({
            "type": v.get("type") or "bind",
            "source": src,
            "target": tgt,
            "read_only": bool(v.get("read_only")),
        })
    if not cert_vols:
        raise SystemExit(f"{label}: {svc} has no cert mounts in effective model")

    for m in cert_vols:
        src, tgt = m["source"], m["target"]
        if not m["read_only"]:
            raise SystemExit(f"{label}: {svc} mount not read-only: {src} -> {tgt}")
        if src.rstrip("/").endswith("deploy/docker/certs") or src.rstrip("/").endswith("certs/readers"):
            raise SystemExit(f"{label}: {svc} broad cert/readers root mount: {src}")
        if "ca.key" in src or src.endswith("/ca.key"):
            raise SystemExit(f"{label}: {svc} mounts ca.key")
        if "/readers/" not in src:
            raise SystemExit(f"{label}: {svc} mount outside readers projections: {src}")
        if m["type"] not in ("bind",):
            raise SystemExit(f"{label}: {svc} unexpected mount type {m['type']}")

    # Exact allowlist vs source-assist expected targets/sources (basename-level).
    exp = expected[svc]
    exp_pairs = {(os.path.basename(m["source"]), m["target"]) for m in exp}
    got_pairs = {(os.path.basename(m["source"]), m["target"]) for m in cert_vols}
    if exp_pairs != got_pairs:
        raise SystemExit(f"{label}: {svc} mount set mismatch expected={sorted(exp_pairs)} got={sorted(got_pairs)}")

    joined_src = " ".join(m["source"] for m in cert_vols)
    if svc == "ui":
        for bad in ("ca.key", "core-keystore.p12", "sensor-net.key", "sensor-infra.key"):
            if bad in joined_src:
                raise SystemExit(f"{label}: ui must not receive {bad}")
    if svc in ("core", "core-standby"):
        for bad in ("ca.key", "sensor-net.key", "sensor-infra.key", "platform-dev.key", "untrusted-client.key"):
            if bad in joined_src:
                raise SystemExit(f"{label}: {svc} must not receive {bad}")
    if svc == "sensor-net" and "sensor-infra.key" in joined_src:
        raise SystemExit(f"{label}: sensor-net isolation broken (infra key)")
    if svc == "sensor-infra" and "sensor-net.key" in joined_src:
        raise SystemExit(f"{label}: sensor-infra isolation broken (net key)")
    if svc == "sensor-net-02" and "sensor-infra.key" in joined_src:
        raise SystemExit(f"{label}: sensor-net-02 isolation broken")
print(f"{label}: effective mount policy ok")
PY
}

if [[ "${FULL_GATE}" == "1" ]]; then
  # Disposable project name; config-only (no up). Provide stub env to satisfy interpolation.
  PROJECT="devpki03-$(date +%s)-$$"
  cp "${FIXTURE}/.env.example" "${FIXTURE}/.env"
  if ! docker compose -p "${PROJECT}" --env-file "${FIXTURE}/.env" -f "${FIXTURE}/compose.yaml" \
    --profile dev --profile test --profile ha --profile scale --profile security --profile dr \
    config --format json >"${WORK}/compose-effective.json" 2>"${WORK}/compose-effective.err"; then
    COMPOSE_STATUS=FAIL
    DOCKER_STATUS=FAIL_LIVE_COMPOSE_JSON
    cat "${WORK}/compose-effective.err" >&2 || true
    fail "mandatory live docker compose config failed"
  fi
  assert_effective_mount_policy "${WORK}/compose-effective.json" "compose-effective" \
    || { COMPOSE_STATUS=FAIL; fail "effective compose mount policy rejected"; }

  # Negative effective-model controls (synthetic JSON mutations of the real effective model).
  python3 - "${WORK}/compose-effective.json" "${WORK}" <<'PY'
import copy, json, pathlib, sys
src = pathlib.Path(sys.argv[1])
work = pathlib.Path(sys.argv[2])
doc = json.loads(src.read_text(encoding="utf-8"))

def write(name, d):
    p = work / name
    p.write_text(json.dumps(d), encoding="utf-8")
    return p

# Broad long-form root bind
neg = copy.deepcopy(doc)
neg["services"]["core"]["volumes"] = [{
    "type": "bind", "source": str(work / "repo" / "deploy" / "docker" / "certs"),
    "target": "/certs", "read_only": True,
}]
write("neg-broad.json", neg)

# Wrong keystore target
neg2 = copy.deepcopy(doc)
vols = neg2["services"]["core"]["volumes"]
for v in vols:
    src = (v.get("source") or "").replace("\\", "/")
    if src.endswith("core-keystore.p12"):
        v["target"] = "/certs/wrong-keystore.p12"
write("neg-wrong-target.json", neg2)

# Infra receives Network Sensor private key
neg3 = copy.deepcopy(doc)
neg3["services"]["sensor-infra"]["volumes"].append({
    "type": "bind",
    "source": str(work / "repo" / "deploy" / "docker" / "certs" / "readers" / "sensor-net" / "sensor-net.key"),
    "target": "/certs/sensor-net.key",
    "read_only": True,
})
write("neg-cross-reader.json", neg3)
print("negative effective fixtures written")
PY

  if assert_effective_mount_policy "${WORK}/neg-broad.json" "neg-broad" 2>"${WORK}/neg-broad.err"; then
    fail "oracle failed to reject broad cert directory bind"
  fi
  if assert_effective_mount_policy "${WORK}/neg-wrong-target.json" "neg-wrong-target" 2>"${WORK}/neg-wrong-target.err"; then
    fail "oracle failed to reject wrong keystore target"
  fi
  if assert_effective_mount_policy "${WORK}/neg-cross-reader.json" "neg-cross-reader" 2>"${WORK}/neg-cross.err"; then
    fail "oracle failed to reject cross-reader private key mount"
  fi
  COMPOSE_STATUS=PASS
  DOCKER_STATUS=PASS_LIVE_COMPOSE_JSON
  pass "effective Compose model mount oracle enforced"
else
  COMPOSE_STATUS=SKIPPED_PREPARATION_ONLY
  DOCKER_STATUS=NOT_RUN_PREPARATION_ONLY
  note "PREPARATION_ONLY: source-assist mounts captured; effective Compose model NOT accepted"
fi

# ---------------------------------------------------------------------------
# 7) Reader projections + admitted reader UID remapping
# ---------------------------------------------------------------------------
[[ -d "${CERT_DIR}/readers/core" ]] || fail "missing readers/core projection"
[[ -d "${CERT_DIR}/readers/ui" ]] || fail "missing readers/ui projection"
[[ -d "${CERT_DIR}/readers/sensor-net" ]] || fail "missing readers/sensor-net projection"
[[ -d "${CERT_DIR}/readers/sensor-infra" ]] || fail "missing readers/sensor-infra projection"
READER_COUNT="$(find "${CERT_DIR}/readers" -type f | wc -l | tr -d ' ')"
[[ "${READER_COUNT}" == "14" ]] || fail "expected 14 reader projection files, found ${READER_COUNT}"
[[ ! -e "${CERT_DIR}/readers/core/ca.key" ]] || fail "readers/core must not contain ca.key"
[[ ! -e "${CERT_DIR}/readers/ui/ca.key" ]] || fail "readers/ui must not contain ca.key"
docker run --rm -v "${CERT_DIR}/ca.crt:/a:ro" -v "${CERT_DIR}/readers/ui/ca.crt:/b:ro" alpine:3.20 cmp -s /a /b   || fail "ui reader ca.crt mismatch"
docker run --rm -v "${CERT_DIR}/core-keystore.p12:/a:ro" -v "${CERT_DIR}/readers/core/core-keystore.p12:/b:ro" alpine:3.20 cmp -s /a /b   || fail "core reader keystore mismatch"
[[ "$(stat -c '%a' "${CERT_DIR}/readers/sensor-net/sensor-net.key")" == "600" ]] \
  || fail "sensor-net reader key mode"
[[ "$(stat -c '%a' "${CERT_DIR}/ca.key")" == "600" ]] || fail "canonical ca.key mode"

if [[ "${FULL_GATE}" == "1" ]]; then
  core_uid="$(stat -c '%u' "${CERT_DIR}/readers/core/core-truststore.p12")"
  core_gid="$(stat -c '%g' "${CERT_DIR}/readers/core/core-truststore.p12")"
  [[ "${core_uid}:${core_gid}" == "100:101" ]] \
    || fail "core reader projection ownership ${core_uid}:${core_gid}, expected 100:101"
  net_uid="$(stat -c '%u' "${CERT_DIR}/readers/sensor-net/sensor-net.key")"
  net_gid="$(stat -c '%g' "${CERT_DIR}/readers/sensor-net/sensor-net.key")"
  [[ "${net_uid}:${net_gid}" == "100:101" ]] \
    || fail "sensor-net reader ownership ${net_uid}:${net_gid}, expected 100:101"
  # Actual reader identity can open projections (not publisher-host proof alone).
  if ! docker run --rm -u 100:101 \
    -v "${CERT_DIR}/readers/core:/certs:ro" \
    alpine:3.20 \
    sh -c 'cat /certs/core-truststore.p12 >/dev/null && cat /certs/core-keystore.p12 >/dev/null'; then
    READER_UID_STATUS=FAIL
    fail "admitted reader uid 100:101 cannot read core projections"
  fi
  if ! docker run --rm -u 100:101 \
    -v "${CERT_DIR}/readers/sensor-net:/certs:ro" \
    alpine:3.20 \
    sh -c 'cat /certs/sensor-net.key >/dev/null && cat /certs/ca.crt >/dev/null'; then
    READER_UID_STATUS=FAIL
    fail "admitted reader uid 100:101 cannot read sensor-net projections"
  fi
  # Java consumer can initialize trust material from the projection.
  if ! docker run --rm -u 100:101 \
    -v "${CERT_DIR}/readers/core:/certs:ro" \
    "${KEYTOOL_IMAGE}" \
    keytool -list -storetype PKCS12 -keystore /certs/core-truststore.p12 \
    -storepass platform_dev_truststore_pass >/dev/null 2>&1; then
    READER_UID_STATUS=FAIL
    fail "Java keytool as uid 100:101 cannot use core-truststore projection"
  fi
  READER_UID_STATUS=PASS
  pass "reader projections remapped to admitted 100:101 and readable by that identity"
else
  READER_UID_STATUS=SKIPPED_PREPARATION_ONLY
  note "PREPARATION_ONLY: host-owned reader projections only; UID remap not certified"
fi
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
  reclaim_tree "${dir}"; rm -rf "${dir}"
  mkdir -p "${dir}/scripts" "${dir}/deploy/docker/certs"
  cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${dir}/scripts/"
  copy_canonical "${dir}/deploy/docker/certs"
  PLATFORM_DEV_CERT_DIR="${dir}/deploy/docker/certs" "${GEN[@]}" \
    bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}-seed.log" 2>&1 \
    || { tail -n 40 "${WORK}/${name}-seed.log"; fail "${name}: seed preserve failed"; }
  local cdir="${dir}/deploy/docker/certs"
  local before after before_core_fp before_key_pub before_readers after_readers
  before="$(hash_tree "${cdir}")"
  before_readers="$(readers_inventory "${cdir}/readers")"
  before_core_fp="$(openssl x509 -in "${cdir}/core.crt" -noout -fingerprint -sha256)"
  before_key_pub="$(openssl pkey -in "${cdir}/core.key" -pubout)"
  if PLATFORM_DEV_CERTS_REGENERATE=1 PLATFORM_DEV_CERTS_FAIL_AT="${fail_at}" \
    "${GEN[@]}" bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}.log" 2>&1; then
    tail -n 60 "${WORK}/${name}.log" || true
    fail "${name}: expected nonzero failure for ${fail_at}"
  fi
  grep -Eqi 'successfully generated' "${WORK}/${name}.log" \
    && fail "${name}: false success log for ${fail_at}"
  grep -F "injected failure at ${fail_at}" "${WORK}/${name}.log" \
    || fail "${name}: intended failpoint ${fail_at} was not reached (unrelated failure would false-green)"
  after="$(hash_tree "${cdir}")"
  [[ "${before}" == "${after}" ]] || fail "${name}: canonical bytes not fully restored after ${fail_at}"
  [[ "${before_core_fp}" == "$(openssl x509 -in "${cdir}/core.crt" -noout -fingerprint -sha256)" ]] \
    || fail "${name}: core identity changed after failed ${fail_at}"
  [[ "${before_key_pub}" == "$(openssl pkey -in "${cdir}/core.key" -pubout)" ]] \
    || fail "${name}: core key changed after failed ${fail_at}"
  [[ "$(openssl x509 -in "${cdir}/core.crt" -noout -pubkey)" == "$(openssl pkey -in "${cdir}/core.key" -pubout)" ]] \
    || fail "${name}: core cert/key incoherent after failed ${fail_at}"
  [[ -z "$(find "${cdir}" -maxdepth 1 -name '*.new' -print -quit)" ]] \
    || fail "${name}: leftover .new intermediates after ${fail_at}"
  after_readers="$(readers_inventory "${cdir}/readers")"
  [[ "${before_readers}" == "${after_readers}" ]] \
    || fail "${name}: reader projections not restored after ${fail_at}"
  local rc_count
  rc_count="$(find "${cdir}/readers" -type f 2>/dev/null | wc -l | tr -d ' ')"
  [[ "${rc_count}" == "14" ]] || fail "${name}: expected 14 restored reader files, found ${rc_count}"
  PLATFORM_DEV_CERT_DIR="${cdir}" "${GEN[@]}" bash "${dir}/scripts/generate-dev-certs.sh" >"${WORK}/${name}-retry.log" 2>&1 \
    || { tail -n 40 "${WORK}/${name}-retry.log"; fail "${name}: repeat preserve after failure failed"; }
  pass "${name}: failure ${fail_at} preserves prior usable state"
}

fault_case "fail-publish-core-key" "publish:core.key"
fault_case "fail-generate-after-ca" "generate:after-ca"
fault_case "fail-project" "project"
fault_case "fail-project-after-retire" "project:after-retire"

# Ordinary refresh (non-regenerate) must also restore readers on promotion fault.
ORD="${WORK}/ordinary-refresh-fault"
reclaim_tree "${ORD}"; rm -rf "${ORD}"
mkdir -p "${ORD}/scripts" "${ORD}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${ORD}/scripts/"
copy_canonical "${ORD}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${ORD}/deploy/docker/certs" "${GEN[@]}" \
  bash "${ORD}/scripts/generate-dev-certs.sh" >"${WORK}/ord-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/ord-seed.log"; fail "ordinary-refresh seed failed"; }
ORD_CERT="${ORD}/deploy/docker/certs"
BEFORE_ORD_READERS="$(readers_inventory "${ORD_CERT}/readers")"
BEFORE_ORD_CANON="$(hash_tree "${ORD_CERT}")"
if PLATFORM_DEV_CERTS_FAIL_AT="project:after-retire" \
  PLATFORM_DEV_CERT_DIR="${ORD_CERT}" "${GEN[@]}" \
  bash "${ORD}/scripts/generate-dev-certs.sh" >"${WORK}/ord-fail.log" 2>&1; then
  fail "ordinary refresh should fail at project:after-retire"
fi
grep -F "injected failure at project:after-retire" "${WORK}/ord-fail.log" \
  || fail "ordinary refresh: intended failpoint project:after-retire was not reached"
AFTER_ORD_READERS="$(readers_inventory "${ORD_CERT}/readers")"
AFTER_ORD_CANON="$(hash_tree "${ORD_CERT}")"
[[ "${BEFORE_ORD_CANON}" == "${AFTER_ORD_CANON}" ]] || fail "ordinary refresh fault mutated canonical bytes"
[[ "${BEFORE_ORD_READERS}" == "${AFTER_ORD_READERS}" ]] || fail "ordinary refresh fault lost reader projections"
[[ "$(find "${ORD_CERT}/readers" -type f | wc -l | tr -d ' ')" == "14" ]] \
  || fail "ordinary refresh fault did not restore 14 reader files"
pass "ordinary refresh restores prior reader projections after promotion fault"

# ---------------------------------------------------------------------------
# 9b) PKI-R01/R02/R03 closure controls
# ---------------------------------------------------------------------------
# R01: unsuccessful restore retains recovery backup; no false restore success.
R01="${WORK}/r01-restore-fail"
reclaim_tree "${R01}"; rm -rf "${R01}"
mkdir -p "${R01}/scripts" "${R01}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R01}/scripts/"
copy_canonical "${R01}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R01}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R01}/scripts/generate-dev-certs.sh" >"${WORK}/r01-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r01-seed.log"; fail "r01 seed failed"; }
R01_CERT="${R01}/deploy/docker/certs"
BEFORE_R01="$(hash_tree "${R01_CERT}")"
if PLATFORM_DEV_CERTS_REGENERATE=1 PLATFORM_DEV_CERTS_FAIL_AT="publish:core.key,restore" \
  "${GEN[@]}" bash "${R01}/scripts/generate-dev-certs.sh" >"${WORK}/r01.log" 2>&1; then
  fail "r01: expected failure when restore is injected to fail"
fi
grep -F "injected failure at publish:core.key" "${WORK}/r01.log" \
  || fail "r01: publish failpoint not reached"
grep -F "injected failure at restore" "${WORK}/r01.log" \
  || fail "r01: restore failpoint not reached"
grep -Eqi 'CRITICAL:.*restore from backup also failed' "${WORK}/r01.log" \
  || fail "r01: CRITICAL unsuccessful-restore outcome missing"
grep -Eqi 'previous usable PKI restored' "${WORK}/r01.log" \
  && fail "r01: false restore-success message on unsuccessful restore"
grep -Eqi 'recovery backup retained at ' "${WORK}/r01.log" \
  || fail "r01: recovery backup retention message missing"
BAK_PATH="$(sed -n 's/.*recovery backup retained at //p' "${WORK}/r01.log" | awk '{print $1}' | tail -n1)"
[[ -n "${BAK_PATH}" && -d "${BAK_PATH}" ]] || fail "r01: recovery backup directory not retained"
[[ -f "${BAK_PATH}/ca.crt" && -s "${BAK_PATH}/ca.crt" ]] || fail "r01: recovery backup missing ca.crt"
# Cleanup retained backup after evidence check (task-owned).
rm -rf "${BAK_PATH}"
pass "r01: unsuccessful restore retains recovery material and fails closed"

# R02: empty existing placeholders must not mint a new CA on ordinary invocation.
R02="${WORK}/r02-empty-residue"
reclaim_tree "${R02}"; rm -rf "${R02}"
mkdir -p "${R02}/scripts" "${R02}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R02}/scripts/"
# Create zero-byte placeholders for every canonical name from a known-good set.
copy_canonical "${R02}/deploy/docker/certs"
while IFS= read -r -d '' f; do
  : >"${f}"
done < <(find "${R02}/deploy/docker/certs" -maxdepth 1 -type f ! -name '*.new' -print0)
R02_CERT="${R02}/deploy/docker/certs"
if PLATFORM_DEV_CERT_DIR="${R02_CERT}" "${GEN[@]}" \
  bash "${R02}/scripts/generate-dev-certs.sh" >"${WORK}/r02.log" 2>&1; then
  fail "r02: ordinary invocation must refuse empty existing residue"
fi
grep -Eqi 'successfully generated' "${WORK}/r02.log" \
  && fail "r02: false success on empty residue"
grep -Eqi 'invalid or empty existing|refusing to overwrite' "${WORK}/r02.log" \
  || fail "r02: must report empty/invalid residue refusal"
# Still empty / not a minted CA
if openssl x509 -in "${R02_CERT}/ca.crt" -noout >/dev/null 2>&1; then
  fail "r02: empty residue was replaced with a minted certificate"
fi
pass "r02: empty existing residue refuses ordinary mint"

# R02b: expired complete set refuses overwrite (preserve fail-closed).
R02B="${WORK}/r02-expired"
reclaim_tree "${R02B}"; rm -rf "${R02B}"
mkdir -p "${R02B}/scripts" "${R02B}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R02B}/scripts/"
copy_canonical "${R02B}/deploy/docker/certs"
R02B_CERT="${R02B}/deploy/docker/certs"
# Re-issue CA cert from the existing key with negative validity window (already expired).
openssl req -new -key "${R02B_CERT}/ca.key" -out "${WORK}/r02b-ca.csr" -subj "/CN=Expired-Dev-CA" >/dev/null 2>&1 \
  || fail "r02b: unable to create CSR for expired CA control"
openssl x509 -req -in "${WORK}/r02b-ca.csr" -signkey "${R02B_CERT}/ca.key" -out "${R02B_CERT}/ca.crt" -days -1 >/dev/null 2>&1 \
  || fail "r02b: unable to mint expired CA certificate"
chmod 644 "${R02B_CERT}/ca.crt"
openssl x509 -in "${R02B_CERT}/ca.crt" -noout -checkend 0 >/dev/null 2>&1 \
  && fail "r02b: control certificate is not expired"
BEFORE_EXP="$(hash_tree "${R02B_CERT}")"
if PLATFORM_DEV_CERT_DIR="${R02B_CERT}" "${GEN[@]}" \
  bash "${R02B}/scripts/generate-dev-certs.sh" >"${WORK}/r02b.log" 2>&1; then
  fail "r02b: expired material must fail closed"
fi
AFTER_EXP="$(hash_tree "${R02B_CERT}")"
[[ "${BEFORE_EXP}" == "${AFTER_EXP}" ]] || fail "r02b: expired material was mutated"
grep -Eqi 'expired|invalid|refusing' "${WORK}/r02b.log" || fail "r02b: missing refusal evidence"
pass "r02b: expired existing material refuses overwrite"


# R03: unrelated failure must not satisfy a controlled failpoint test.
R03="${WORK}/r03-unrelated-fail"
reclaim_tree "${R03}"; rm -rf "${R03}"
mkdir -p "${R03}/scripts" "${R03}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R03}/scripts/"
copy_canonical "${R03}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R03}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R03}/scripts/generate-dev-certs.sh" >"${WORK}/r03-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r03-seed.log"; fail "r03 seed failed"; }
# Force unrelated failure: invalid FAIL_AT that never matches, but break openssl in PATH for regenerate child...
# Instead: request failpoint publish:core.key while removing the failpoint handler by using a broken script copy that exits 1 early without injection.
cp "${R03}/scripts/generate-dev-certs.sh" "${R03}/scripts/generate-dev-certs.sh.bak"
# Prepend early exit unrelated to failpoint
sed -i '1a\\nif [[ "${PLATFORM_DEV_CERTS_REGENERATE:-0}" == "1" ]]; then echo "ERROR: unrelated setup failure"; exit 97; fi' "${R03}/scripts/generate-dev-certs.sh"
if PLATFORM_DEV_CERTS_REGENERATE=1 PLATFORM_DEV_CERTS_FAIL_AT="publish:core.key" \
  PLATFORM_DEV_CERT_DIR="${R03}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R03}/scripts/generate-dev-certs.sh" >"${WORK}/r03.log" 2>&1; then
  fail "r03: expected unrelated failure"
fi
# Simulate what fault_case now requires: without injected failure line, must not PASS.
if grep -F "injected failure at publish:core.key" "${WORK}/r03.log"; then
  fail "r03: unrelated failure unexpectedly logged intended failpoint"
fi
grep -F "unrelated setup failure" "${WORK}/r03.log" || fail "r03: unrelated failure marker missing"
pass "r03: unrelated failure does not present intended failpoint evidence"

# ---------------------------------------------------------------------------
# 9c) PKI-R04/R05 ordinary reader recovery integrity
# ---------------------------------------------------------------------------
# R04/R05 success: ordinary refresh recovers readers after project:after-retire,
# verifies restored state, and discards bak only after verified success.
R04S="${WORK}/r04-ordinary-success"
reclaim_tree "${R04S}"; rm -rf "${R04S}"
mkdir -p "${R04S}/scripts" "${R04S}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R04S}/scripts/"
copy_canonical "${R04S}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R04S}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R04S}/scripts/generate-dev-certs.sh" >"${WORK}/r04s-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r04s-seed.log"; fail "r04s seed failed"; }
R04S_CERT="${R04S}/deploy/docker/certs"
BEFORE_R04S_READERS="$(readers_inventory "${R04S_CERT}/readers")"
BEFORE_R04S_CANON="$(hash_tree "${R04S_CERT}")"
if PLATFORM_DEV_CERTS_FAIL_AT="project:after-retire" \
  PLATFORM_DEV_CERT_DIR="${R04S_CERT}" "${GEN[@]}" \
  bash "${R04S}/scripts/generate-dev-certs.sh" >"${WORK}/r04s.log" 2>&1; then
  fail "r04s: ordinary refresh should fail at project:after-retire"
fi
grep -F "injected failure at project:after-retire" "${WORK}/r04s.log" \
  || fail "r04s: intended failpoint not reached"
grep -Eqi 'previous usable projections restored' "${WORK}/r04s.log" \
  || fail "r04s: successful reader recovery message missing"
grep -Eqi 'CRITICAL: ordinary reader refresh failed and restore also failed' "${WORK}/r04s.log" \
  && fail "r04s: false CRITICAL on successful recovery"
grep -Eqi 'recovery backup retained at ' "${WORK}/r04s.log" \
  && fail "r04s: bak should be discarded after verified successful recovery"
AFTER_R04S_READERS="$(readers_inventory "${R04S_CERT}/readers")"
AFTER_R04S_CANON="$(hash_tree "${R04S_CERT}")"
[[ "${BEFORE_R04S_CANON}" == "${AFTER_R04S_CANON}" ]] || fail "r04s: canonical bytes mutated"
[[ "${BEFORE_R04S_READERS}" == "${AFTER_R04S_READERS}" ]] || fail "r04s: readers not fully restored"
[[ "$(find "${R04S_CERT}/readers" -type f | wc -l | tr -d ' ')" == "14" ]] \
  || fail "r04s: expected 14 restored reader files"
pass "r04s: ordinary refresh successful recovery restores and verifies prior readers"

# R04 fail: ordinary refresh + readers-restore failure retains bak.
R04F="${WORK}/r04-ordinary-fail"
reclaim_tree "${R04F}"; rm -rf "${R04F}"
mkdir -p "${R04F}/scripts" "${R04F}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R04F}/scripts/"
copy_canonical "${R04F}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R04F}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R04F}/scripts/generate-dev-certs.sh" >"${WORK}/r04f-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r04f-seed.log"; fail "r04f seed failed"; }
R04F_CERT="${R04F}/deploy/docker/certs"
if PLATFORM_DEV_CERTS_FAIL_AT="project:after-retire,readers-restore" \
  PLATFORM_DEV_CERT_DIR="${R04F_CERT}" "${GEN[@]}" \
  bash "${R04F}/scripts/generate-dev-certs.sh" >"${WORK}/r04f.log" 2>&1; then
  fail "r04f: expected failure when readers-restore is injected"
fi
grep -F "injected failure at project:after-retire" "${WORK}/r04f.log" \
  || fail "r04f: project:after-retire failpoint not reached"
grep -F "injected failure at readers-restore" "${WORK}/r04f.log" \
  || fail "r04f: readers-restore failpoint not reached"
grep -Eqi 'CRITICAL: ordinary reader refresh failed and restore also failed' "${WORK}/r04f.log" \
  || fail "r04f: CRITICAL unsuccessful ordinary recovery missing"
grep -Eqi 'previous usable projections restored' "${WORK}/r04f.log" \
  && fail "r04f: false successful-restore message"
grep -Eqi 'recovery backup retained at ' "${WORK}/r04f.log" \
  || fail "r04f: recovery backup retention message missing"
R04F_BAK="$(sed -n 's/.*recovery backup retained at //p' "${WORK}/r04f.log" | awk '{print $1}' | tail -n1)"
[[ -n "${R04F_BAK}" && -d "${R04F_BAK}" ]] || fail "r04f: recovery backup directory not retained"
[[ -f "${R04F_BAK}/core/core-truststore.p12" ]] || fail "r04f: retained bak missing core truststore projection"
# Cleanup task-owned retained bak after evidence capture.
docker run --rm -v "$(dirname "${R04F_BAK}"):/parent" alpine:3.20 \
  rm -rf "/parent/$(basename "${R04F_BAK}")" >/dev/null 2>&1 || rm -rf "${R04F_BAK}" || true
pass "r04f: unsuccessful ordinary reader recovery retains protected bak"

# R05: canonical restore verification rejects incomplete integrity (hash mismatch path).
# Force restore after publish failure, but mutate bak mid-flight is hard; instead rely on
# verify_canonical_matches_backup via FAIL_AT=restore already covered by r01, and add an
# explicit unit-style control that a successful restore path requires matching hashes.
# Use publish:core.key with healthy restore (no readers-restore) and assert no CRITICAL,
# plus post-state hash equality to pre-failure canonical set.
R05="${WORK}/r05-restore-integrity"
reclaim_tree "${R05}"; rm -rf "${R05}"
mkdir -p "${R05}/scripts" "${R05}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R05}/scripts/"
copy_canonical "${R05}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R05}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R05}/scripts/generate-dev-certs.sh" >"${WORK}/r05-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r05-seed.log"; fail "r05 seed failed"; }
R05_CERT="${R05}/deploy/docker/certs"
BEFORE_R05="$(hash_tree "${R05_CERT}")"
BEFORE_R05_READERS="$(readers_inventory "${R05_CERT}/readers")"
if PLATFORM_DEV_CERTS_REGENERATE=1 PLATFORM_DEV_CERTS_FAIL_AT="publish:core.key" \
  "${GEN[@]}" bash "${R05}/scripts/generate-dev-certs.sh" >"${WORK}/r05.log" 2>&1; then
  fail "r05: expected publish failure"
fi
grep -F "injected failure at publish:core.key" "${WORK}/r05.log" \
  || fail "r05: publish failpoint not reached"
grep -Eqi 'previous usable PKI restored' "${WORK}/r05.log" \
  || fail "r05: verified restore success message missing"
grep -Eqi 'CRITICAL:.*restore from backup also failed' "${WORK}/r05.log" \
  && fail "r05: false CRITICAL on successful verified restore"
grep -Eqi 'recovery backup retained at ' "${WORK}/r05.log" \
  && fail "r05: bak should be discarded after verified canonical restore"
AFTER_R05="$(hash_tree "${R05_CERT}")"
AFTER_R05_READERS="$(readers_inventory "${R05_CERT}/readers")"
[[ "${BEFORE_R05}" == "${AFTER_R05}" ]] || fail "r05: restored canonical hashes differ from prior state"
[[ "${BEFORE_R05_READERS}" == "${AFTER_R05_READERS}" ]] || fail "r05: restored reader hashes differ from prior state"
pass "r05: successful restore verifies complete prior-state integrity before bak discard"

# R05N: negative integrity control — corrupted restored readers must fail verify and retain bak.
R05N="${WORK}/r05-verify-negative"
reclaim_tree "${R05N}"; rm -rf "${R05N}"
mkdir -p "${R05N}/scripts" "${R05N}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R05N}/scripts/"
copy_canonical "${R05N}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R05N}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R05N}/scripts/generate-dev-certs.sh" >"${WORK}/r05n-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r05n-seed.log"; fail "r05n seed failed"; }
R05N_CERT="${R05N}/deploy/docker/certs"
if PLATFORM_DEV_CERTS_FAIL_AT="project:after-retire,readers-verify-corrupt" \
  PLATFORM_DEV_CERT_DIR="${R05N_CERT}" "${GEN[@]}" \
  bash "${R05N}/scripts/generate-dev-certs.sh" >"${WORK}/r05n.log" 2>&1; then
  fail "r05n: expected failure when restored readers fail integrity verify"
fi
grep -F "injected failure at project:after-retire" "${WORK}/r05n.log" \
  || fail "r05n: project:after-retire failpoint not reached"
grep -F "injected failure at readers-verify-corrupt" "${WORK}/r05n.log" \
  || fail "r05n: readers-verify-corrupt failpoint not reached"
grep -Eqi 'restored reader bytes mismatch' "${WORK}/r05n.log" \
  || fail "r05n: integrity mismatch evidence missing"
grep -Eqi 'CRITICAL: ordinary reader refresh failed and restore also failed' "${WORK}/r05n.log" \
  || fail "r05n: CRITICAL unsuccessful recovery missing"
grep -Eqi 'previous usable projections restored' "${WORK}/r05n.log" \
  && fail "r05n: false successful-restore message"
grep -Eqi 'recovery backup retained at ' "${WORK}/r05n.log" \
  || fail "r05n: recovery backup must be retained after verify failure"
R05N_BAK="$(sed -n 's/.*recovery backup retained at //p' "${WORK}/r05n.log" | awk '{print $1}' | tail -n1)"
[[ -n "${R05N_BAK}" && -d "${R05N_BAK}" ]] || fail "r05n: recovery backup directory not retained"
[[ -f "${R05N_BAK}/core/ca.crt" ]] || fail "r05n: retained bak missing intended inventory file"
docker run --rm -v "$(dirname "${R05N_BAK}"):/parent" alpine:3.20 \
  rm -rf "/parent/$(basename "${R05N_BAK}")" >/dev/null 2>&1 || rm -rf "${R05N_BAK}" || true
pass "r05n: failed integrity verify retains bak and reports unsuccessful recovery"

# R05I: missing intended restored inventory must fail verify and retain bak.
R05I="${WORK}/r05-incomplete-inventory"
reclaim_tree "${R05I}"; rm -rf "${R05I}"
mkdir -p "${R05I}/scripts" "${R05I}/deploy/docker/certs"
cp "${FIXTURE}/scripts/generate-dev-certs.sh" "${R05I}/scripts/"
copy_canonical "${R05I}/deploy/docker/certs"
PLATFORM_DEV_CERT_DIR="${R05I}/deploy/docker/certs" "${GEN[@]}" \
  bash "${R05I}/scripts/generate-dev-certs.sh" >"${WORK}/r05i-seed.log" 2>&1 \
  || { tail -n 40 "${WORK}/r05i-seed.log"; fail "r05i seed failed"; }
R05I_CERT="${R05I}/deploy/docker/certs"
if PLATFORM_DEV_CERTS_FAIL_AT="project:after-retire,readers-live-strip" \
  PLATFORM_DEV_CERT_DIR="${R05I_CERT}" "${GEN[@]}" \
  bash "${R05I}/scripts/generate-dev-certs.sh" >"${WORK}/r05i.log" 2>&1; then
  fail "r05i: expected failure when restored inventory is incomplete"
fi
grep -F "injected failure at project:after-retire" "${WORK}/r05i.log" \
  || fail "r05i: project:after-retire failpoint not reached"
grep -F "injected failure at readers-live-strip" "${WORK}/r05i.log" \
  || fail "r05i: readers-live-strip failpoint not reached"
grep -Eqi 'restored readers missing intended' "${WORK}/r05i.log" \
  || fail "r05i: incomplete inventory refusal missing"
grep -Eqi 'CRITICAL: ordinary reader refresh failed and restore also failed' "${WORK}/r05i.log" \
  || fail "r05i: CRITICAL unsuccessful recovery missing"
grep -Eqi 'previous usable projections restored' "${WORK}/r05i.log" \
  && fail "r05i: false successful-restore message"
grep -Eqi 'recovery backup retained at ' "${WORK}/r05i.log" \
  || fail "r05i: recovery backup must be retained after inventory verify failure"
R05I_BAK="$(sed -n 's/.*recovery backup retained at //p' "${WORK}/r05i.log" | awk '{print $1}' | tail -n1)"
[[ -n "${R05I_BAK}" && -d "${R05I_BAK}" ]] || fail "r05i: recovery backup directory not retained"
[[ -f "${R05I_BAK}/core/core-truststore.p12" ]] \
  || fail "r05i: retained bak lost protected inventory while live strip failed verify"
docker run --rm -v "$(dirname "${R05I_BAK}"):/parent" alpine:3.20 \
  rm -rf "/parent/$(basename "${R05I_BAK}")" >/dev/null 2>&1 || rm -rf "${R05I_BAK}" || true
pass "r05i: incomplete restored inventory fails verify and retains bak"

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
if [[ "${FULL_GATE}" == "1" ]]; then
  if [[ "${COMPOSE_STATUS}" != "PASS" || "${JAVA_TRUST_STATUS}" != "PASS" || "${READER_UID_STATUS}" != "PASS" ]]; then
    GATE_STATUS=FAIL
    echo "DEV PKI FULL GATE INCOMPLETE"
    echo "DOCKER_STATUS=${DOCKER_STATUS} COMPOSE_STATUS=${COMPOSE_STATUS} JAVA_TRUST_STATUS=${JAVA_TRUST_STATUS} READER_UID_STATUS=${READER_UID_STATUS}"
    exit 1
  fi
  GATE_STATUS=PASS
  DOCKER_STATUS="${DOCKER_STATUS}"
  echo "DEV PKI PRESERVATION GUARDRAILS PASSED (FULL GATE)"
  echo "DOCKER_STATUS=${DOCKER_STATUS} COMPOSE_STATUS=${COMPOSE_STATUS} JAVA_TRUST_STATUS=${JAVA_TRUST_STATUS} READER_UID_STATUS=${READER_UID_STATUS}"
else
  GATE_STATUS=PREPARATION_ONLY_PARTIAL
  echo "DEV PKI PREPARATION_ONLY PARTIAL COMPLETE (NOT FULL ACCEPTANCE)"
  echo "DOCKER_STATUS=${DOCKER_STATUS} COMPOSE_STATUS=${COMPOSE_STATUS} JAVA_TRUST_STATUS=${JAVA_TRUST_STATUS} READER_UID_STATUS=${READER_UID_STATUS}"
fi
echo "========================================================================"
