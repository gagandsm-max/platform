#!/usr/bin/env bash
# LNX-PKG-04 identity admission regression (MOCKED getent/useradd/groupadd/systemctl).
# Runnable from repository root:
#   bash tests/agent-packaging/test-identity-admission.sh
# Scratch under TMPDIR; no root, no network, no host account/NSS/systemd mutation.
# Not native lifecycle certification — helper engineering correction only.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

HELPER="${ROOT}/agent/packaging/linux/scripts/platform-agent-lifecycle.sh"
MOCK_SRC="${ROOT}/tests/agent-packaging/fixtures/mock-tools.sh"
test -x "$HELPER"
test -r "$MOCK_SRC"
need() { command -v "$1" >/dev/null 2>&1 || { echo "MISSING_TOOL: $1" >&2; exit 78; }; }
need python3
need mktemp

WORKDIR="$(mktemp -d "${TMPDIR:-/tmp}/platform-agent-identity-admission.XXXXXX")"
cleanup() { rm -rf "$WORKDIR"; }
trap cleanup EXIT

echo "NOTE: identity admission evidence uses MOCKED systemctl/account tools under private PLATFORM_AGENT_ROOT"
echo "NOTE: no host package install, no real NSS/account/group/systemd changes"

install_mocks() {
  local tools="$1"
  mkdir -p "$tools"
  local n
  for n in systemctl getent groupadd useradd; do
    cp "$MOCK_SRC" "${tools}/${n}"
    chmod 0755 "${tools}/${n}"
  done
}

install_mismatched_useradd_readback() {
  # Synthetic create-path defect: useradd appears to succeed but primary GID
  # readback does not match the dedicated service-group GID. Still a private
  # mock under PLATFORM_AGENT_PACKAGE_TOOLS — not a host useradd.
  local tools="$1"
  cat > "${tools}/useradd" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
STATE_DIR="${PLATFORM_AGENT_MOCK_STATE:?PLATFORM_AGENT_MOCK_STATE required}"
STATE_FILE="${STATE_DIR}/boundary-state.json"
python3 - "$STATE_FILE" "$@" <<'PY'
import json, pathlib, sys
state_path = pathlib.Path(sys.argv[1])
args = sys.argv[2:]
state = json.loads(state_path.read_text())
state.setdefault("calls", []).append(["useradd", *args])
uname = args[-1]
if uname in state.get("users", {}):
    state_path.write_text(json.dumps(state))
    sys.exit(9)
gid_name = args[args.index("--gid") + 1]
home = args[args.index("--home-dir") + 1]
# Ignore the real dedicated-group GID and plant a conflicting nonzero primary GID.
uid = 33001 + len(state.get("users", {}))
state.setdefault("users", {})[uname] = f"{uname}:x:{uid}:39999::{home}:/usr/sbin/nologin"
# Keep group table untouched so readback cross-bind fails closed.
_ = gid_name
state_path.write_text(json.dumps(state))
PY
EOF
  chmod 0755 "${tools}/useradd"
}

new_root() {
  local name="$1"
  local root="${WORKDIR}/${name}"
  mkdir -p "$root"
  echo "$root"
}

write_state() {
  local root="$1"
  local json="$2"
  mkdir -p "${root}/mock-state"
  printf '%s\n' "$json" > "${root}/mock-state/boundary-state.json"
}

run_postinst() {
  local stage_root="$1"
  shift
  env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
      PLATFORM_AGENT_ROOT="$stage_root" \
      PLATFORM_AGENT_PACKAGE_TOOLS="${stage_root}/private-tools" \
      PLATFORM_AGENT_MOCK_STATE="${stage_root}/mock-state" \
      /bin/bash "$HELPER" postinst "$@"
}

expect_refuse() {
  # expect_refuse <root> <diag-substring> [postinst-args...]
  local stage_root="$1"
  local diag="$2"
  shift 2
  local out rc=0
  set +e
  out="$(run_postinst "$stage_root" "$@" 2>&1)"
  rc=$?
  set -e
  if [[ "$rc" -ne 78 ]]; then
    echo "FAIL: expected rc=78 for ${diag}; got rc=${rc}" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi
  printf '%s\n' "$out" | grep -q "$diag" || {
    echo "FAIL: expected diagnostic containing ${diag}; rc=${rc}" >&2
    printf '%s\n' "$out" >&2
    exit 1
  }
  if printf '%s\n' "$out" | grep -q 'PLATFORM_AGENT_PACKAGE_POSTINST_OK'; then
    echo "FAIL: POSTINST_OK present despite refusal for ${diag}" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi
  # Already-present unsafe identities: no account mutation, no state dirs, no systemctl.
  python3 - "$stage_root" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1])
st = json.loads((root / "mock-state" / "boundary-state.json").read_text())
calls = st.get("calls") or []
assert not any(c and c[0] in ("useradd", "groupadd") for c in calls), calls
assert not any(c and c[0] == "systemctl" for c in calls), calls
for rel in (
    "var/lib/platform/agent",
    "etc/platform/agent",
    "opt/platform/agent",
):
    assert not (root / rel).exists(), rel
print("REFUSAL_SIDE_EFFECTS_OK")
PY
  printf '%s\n' "$out"
}

# --- foreign explicit member refused ---
R1="$(new_root foreign-member)"
install_mocks "${R1}/private-tools"
write_state "$R1" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32101:root"},"users":{"platform-agent":"platform-agent:x:32101:32101::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_refuse "$R1" 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
echo "CASE_FOREIGN_MEMBER_REFUSED_OK"

# --- mismatched nonzero primary GID refused ---
R2="$(new_root gid-mismatch)"
install_mocks "${R2}/private-tools"
write_state "$R2" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32102:"},"users":{"platform-agent":"platform-agent:x:32102:32999::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_refuse "$R2" 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
echo "CASE_GID_MISMATCH_REFUSED_OK"

# --- mixed membership (self + foreign) refused ---
R3="$(new_root mixed-members)"
install_mocks "${R3}/private-tools"
write_state "$R3" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32103:platform-agent,wheel"},"users":{"platform-agent":"platform-agent:x:32103:32103::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_refuse "$R3" 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
echo "CASE_MIXED_MEMBERS_REFUSED_OK"

# --- empty members accepted ---
R4="$(new_root empty-members)"
install_mocks "${R4}/private-tools"
write_state "$R4" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32104:"},"users":{"platform-agent":"platform-agent:x:32104:32104::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
run_postinst "$R4" configure | tee "${WORKDIR}/empty-members.out" >/dev/null
grep -q 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "${WORKDIR}/empty-members.out"
python3 - <<PY
import json
st=json.load(open("${R4}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
assert st["groups"]["platform-agent"].endswith(":"), st["groups"]["platform-agent"]
print("CASE_EMPTY_MEMBERS_OK")
PY

# --- self membership only accepted ---
R5="$(new_root self-member)"
install_mocks "${R5}/private-tools"
write_state "$R5" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32105:platform-agent"},"users":{"platform-agent":"platform-agent:x:32105:32105::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
run_postinst "$R5" configure | tee "${WORKDIR}/self-member.out" >/dev/null
grep -q 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "${WORKDIR}/self-member.out"
python3 - <<PY
import json
st=json.load(open("${R5}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
assert st["groups"]["platform-agent"].endswith(":platform-agent"), st["groups"]["platform-agent"]
print("CASE_SELF_MEMBER_OK")
PY

# --- fresh identity create + cross-bind readback ---
R6="$(new_root fresh-identity)"
install_mocks "${R6}/private-tools"
mkdir -p "${R6}/mock-state"
run_postinst "$R6" configure | tee "${WORKDIR}/fresh.out" >/dev/null
grep -q 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "${WORKDIR}/fresh.out"
python3 - <<PY
import json
st=json.load(open("${R6}/mock-state/boundary-state.json"))
u=st["users"]["platform-agent"].split(":")
g=st["groups"]["platform-agent"].split(":")
assert u[2] != "0" and u[3] != "0" and g[2] != "0"
assert u[3] == g[2], (u, g)
assert u[5] == "/var/lib/platform/agent"
assert u[6] == "/usr/sbin/nologin"
assert g[3] == ""
assert any(c[0]=="groupadd" for c in st["calls"])
assert any(c[0]=="useradd" for c in st["calls"])
print("CASE_FRESH_IDENTITY_OK")
PY

# --- synthetic mismatched useradd readback refused ---
R7="$(new_root bad-creation-readback)"
install_mocks "${R7}/private-tools"
install_mismatched_useradd_readback "${R7}/private-tools"
mkdir -p "${R7}/mock-state"
set +e
out7="$(run_postinst "$R7" configure 2>&1)"
rc7=$?
set -e
[[ "$rc7" -eq 78 ]] || {
  echo "FAIL: bad creation readback expected rc=78 got ${rc7}" >&2
  printf '%s\n' "$out7" >&2
  exit 1
}
printf '%s\n' "$out7" | grep -q 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE\|PLATFORM_AGENT_PACKAGE_IDENTITY_READBACK_FAILED' || {
  echo "FAIL: expected typed IDENTITY_UNSAFE or IDENTITY_READBACK_FAILED" >&2
  printf '%s\n' "$out7" >&2
  exit 1
}
printf '%s\n' "$out7" | grep -vq 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' || {
  echo "FAIL: POSTINST_OK despite mismatched create readback" >&2
  exit 1
}
python3 - <<PY
import json
st=json.load(open("${R7}/mock-state/boundary-state.json"))
assert any(c[0]=="useradd" for c in st["calls"]), st["calls"]
# Fail closed before directory ownership / successful configure markers.
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE_BAD_CREATION_READBACK_REFUSED_OK")
PY

# --- malformed member list refused (typed MALFORMED; no mutation) ---
R8="$(new_root malformed-members)"
install_mocks "${R8}/private-tools"
write_state "$R8" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32108:platform-agent,"},"users":{"platform-agent":"platform-agent:x:32108:32108::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_refuse "$R8" 'PLATFORM_AGENT_PACKAGE_IDENTITY_MALFORMED' configure >/dev/null
echo "CASE_MALFORMED_MEMBERS_REFUSED_OK"

echo "LNX_PKG04_IDENTITY_REGRESSION_PASS"
