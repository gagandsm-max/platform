#!/usr/bin/env bash
# Maintainer-script lifecycle fixtures for LNX-PKG-01 / LNX-PKG-03A-V2.
# systemctl/getent/useradd/groupadd are MOCKED — not native VM evidence.
# Behavioral cases use source-helper fixtures; extracted native DEB hooks cover
# embed-marker / override-refusal only (no host package install).
set -euo pipefail

# Deterministic fixture modes regardless of caller umask (e.g. 0002).
umask 0022

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

# Prevent ambient PLATFORM_AGENT_* / _PLATFORM_AGENT_* from leaking into fixtures.
# Individual cases re-introduce only the values they intentionally require.
for _pa_key in $(compgen -v 'PLATFORM_AGENT_' || true; compgen -v '_PLATFORM_AGENT_' || true); do
  unset -v "$_pa_key"
done
unset -v _pa_key || true

need() { command -v "$1" >/dev/null 2>&1 || { echo "MISSING_TOOL: $1" >&2; exit 78; }; }
need dpkg-deb
need python3
need sha256sum
need getent
[[ -x /usr/bin/getent ]] || { echo "MISSING_TOOL: /usr/bin/getent (native lifecycle allowlist path)" >&2; exit 78; }
need fakeroot
need setfacl

WORKDIR="$(mktemp -d /tmp/platform-agent-pkg-lifecycle.XXXXXX)"
cleanup() { rm -rf "$WORKDIR"; }
trap cleanup EXIT

echo "NOTE: maintainer script evidence below uses MOCKED systemctl/account tools"
echo "NOTE: behavioral cases use source-helper fixtures; extracted native DEB hooks cover embed/override refusal only"

# Fixture binary: non-executed host amd64 ELF (/bin/true). Architecture must match
# the agreed DEB integrity contract (ELF64 LE, machine 62) or fail clearly.
FIXTURE_BIN="/bin/true"
test -r "$FIXTURE_BIN"
FIXTURE_SHA="$(sha256sum "$FIXTURE_BIN" | awk '{print $1}')"
python3 - "$FIXTURE_BIN" "$FIXTURE_SHA" <<'PY'
import struct, sys
path, expect = sys.argv[1], sys.argv[2]
data = open(path, "rb").read()
if data[:4] != b"\x7fELF":
    raise SystemExit(f"FIXTURE_NOT_ELF: {path}")
if data[4] != 2 or data[5] != 1:
    raise SystemExit(f"FIXTURE_NOT_ELF64_LE: class={data[4]} data={data[5]}")
machine = struct.unpack_from("<H", data, 18)[0]
if machine != 62:
    raise SystemExit(f"FIXTURE_ARCH_MISMATCH: machine={machine} want=62 (amd64); arm64=183 not used in this fixture")
import hashlib
digest = hashlib.sha256(data).hexdigest()
if digest != expect:
    raise SystemExit(f"FIXTURE_DIGEST_MISMATCH: {digest} != {expect}")
print(f"FIXTURE_ELF_OK path={path} sha256={digest} machine=62")
PY

# Private sibling of --out under WORKDIR: builder refuses binary-dir/output-dir overlap.
INPUT_DIR="${WORKDIR}/fixture-input"
mkdir -m 0700 "$INPUT_DIR"
BIN="${INPUT_DIR}/platform-agent-linux"
cp -a "$FIXTURE_BIN" "$BIN"
chmod 0755 "$BIN"
BIN_SHA="$(sha256sum "$BIN" | awk '{print $1}')"
[[ "$BIN_SHA" == "$FIXTURE_SHA" ]] || {
  echo "FAIL: packaged fixture digest ${BIN_SHA} != expected ${FIXTURE_SHA}" >&2
  exit 1
}
COMMIT="$(git rev-parse HEAD)"
VERSION="0.0.0+internal.lifecycle"
OUT="${WORKDIR}/out"
mkdir -m 0700 "$OUT"

bash agent/packaging/linux/build-deb.sh \
  --binary "$BIN" \
  --version "$VERSION" \
  --source-commit "$COMMIT" \
  --architecture amd64 \
  --source-date-epoch 0 \
  --binary-sha256 "$BIN_SHA" \
  --out "$OUT" >/dev/null

DEB="$(ls "${OUT}/platform-agent-${VERSION}-amd64-deb"/platform-agent_*.deb)"
test -f "$DEB"
EXTRACT="${WORKDIR}/deb-extract"
mkdir -p "$EXTRACT"
dpkg-deb -R "$DEB" "$EXTRACT"
HOOK_DIR="${EXTRACT}/DEBIAN"
test -x "${HOOK_DIR}/postinst"
test -x "${HOOK_DIR}/preinst"
test -x "${HOOK_DIR}/prerm"
test -x "${HOOK_DIR}/postrm"
# Packaged helper is the source helper with the native-embed marker injected.
HELPER_SRC="${ROOT}/agent/packaging/linux/scripts/platform-agent-lifecycle.sh"
HELPER_SRC_SHA="$(sha256sum "$HELPER_SRC" | awk '{print $1}')"
PACKAGED_HELPER="${EXTRACT}/usr/lib/platform/agent/packaging/platform-agent-lifecycle.sh"
PACKAGED_HELPER_SHA="$(sha256sum "$PACKAGED_HELPER" | awk '{print $1}')"
# Builder injects the marker immediately after `set -euo pipefail` (build-deb.sh).
assert_embed_after_set_euo() {
  local path="$1"
  local label="$2"
  awk -v label="$label" '
    BEGIN { found=0; failed=0 }
    $0 == "set -euo pipefail" {
      if ((getline nxt) <= 0) {
        print "FAIL: " label ": missing line after set -euo pipefail" > "/dev/stderr"
        failed=1
        exit 2
      }
      if (nxt != "_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1") {
        print "FAIL: " label ": embed marker not immediately after set -euo pipefail; got: " nxt > "/dev/stderr"
        failed=1
        exit 3
      }
      found++
    }
    END {
      if (!failed && found != 1) {
        print "FAIL: " label ": set -euo pipefail + embed marker placement not found" > "/dev/stderr"
        exit 4
      }
    }
  ' "$path"
}
grep -qxF '_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1' "$PACKAGED_HELPER" || {
  echo "FAIL: packaged helper missing native embed marker" >&2
  exit 1
}
_embed_count="$(grep -cxF '_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1' "$PACKAGED_HELPER" || true)"
[[ "$_embed_count" -eq 1 ]] || {
  echo "FAIL: packaged helper embed marker count=${_embed_count} want=1" >&2
  exit 1
}
assert_embed_after_set_euo "$PACKAGED_HELPER" "packaged helper"
# Strong integrity: remove exactly that one marker line; remaining bytes must match HELPER_SRC.
PACKAGED_HELPER_STRIPPED="${WORKDIR}/packaged-helper-embed-stripped.sh"
awk '
  $0 == "_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1" && !seen { seen=1; next }
  { print }
' "$PACKAGED_HELPER" > "$PACKAGED_HELPER_STRIPPED"
cmp -s "$PACKAGED_HELPER_STRIPPED" "$HELPER_SRC" || {
  echo "FAIL: packaged helper after single embed-marker removal differs from HELPER_SRC" >&2
  diff -u "$HELPER_SRC" "$PACKAGED_HELPER_STRIPPED" >&2 || true
  exit 1
}
for hook in preinst postinst prerm postrm; do
  grep -qxF '_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1' "${HOOK_DIR}/${hook}" || {
    echo "FAIL: ${hook} missing native embed marker" >&2
    exit 1
  }
  _hook_embed_count="$(grep -cxF '_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1' "${HOOK_DIR}/${hook}" || true)"
  [[ "$_hook_embed_count" -eq 1 ]] || {
    echo "FAIL: ${hook} embed marker count=${_hook_embed_count} want=1" >&2
    exit 1
  }
  assert_embed_after_set_euo "${HOOK_DIR}/${hook}" "hook ${hook}"
  expected_hook="${WORKDIR}/expected-${hook}"
  {
    printf '%s\n' '#!/bin/bash' '# Embedded platform-agent lifecycle (preinst-safe; does not depend on unpacked helpers).' \
      'set -euo pipefail' '_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1'
    sed -e '1{/^#!/d;}' -e '/^set -euo pipefail$/d' -e '/^main "\$@"$/d' "$HELPER_SRC"
    printf 'main %q "$@"\n' "$hook"
  } > "$expected_hook"
  cmp -s "$expected_hook" "${HOOK_DIR}/${hook}" || {
    echo "FAIL: extracted ${hook} body/phase dispatch differs from source-helper embedding contract" >&2
    diff -u "$expected_hook" "${HOOK_DIR}/${hook}" >&2 || true
    exit 1
  }
done
[[ "$PACKAGED_HELPER_SHA" != "$HELPER_SRC_SHA" ]] || {
  echo "FAIL: packaged helper digest unexpectedly identical to fixture-capable source" >&2
  exit 1
}
echo "DEB_HOOKS_EXTRACTED path=${HOOK_DIR} deb_sha256=$(sha256sum "$DEB" | awk '{print $1}') fixture_sha256=${FIXTURE_SHA} helper_src_sha256=${HELPER_SRC_SHA} packaged_helper_sha256=${PACKAGED_HELPER_SHA} embed_stripped_matches_src=1 embed_after_set_euo=1"

install_mocks() {
  local tools="$1"
  mkdir -p "$tools"
  for n in systemctl getent groupadd useradd; do
    cp tests/agent-packaging/fixtures/mock-tools.sh "${tools}/${n}"
    chmod 0755 "${tools}/${n}"
  done
}

new_root() {
  local name="$1"
  local root="${WORKDIR}/${name}"
  mkdir -p "$root"
  printf 'mock-boot\n' > "${WORKDIR}/${name}.boot"
  echo "$root"
}

write_state() {
  local root="$1"
  local json="$2"
  mkdir -p "${root}/mock-state"
  printf '%s\n' "$json" > "${root}/mock-state/boundary-state.json"
}

# Behavioral fixtures invoke the source helper with explicit FIXTURE_MODE.
# Native extracted DEB hooks are exercised only for embed-marker / override-refusal.
run_hook() {
  local stage_root="$1"
  local phase="$2"
  shift 2
  env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
      PLATFORM_AGENT_ROOT="$stage_root" \
      PLATFORM_AGENT_PACKAGE_TOOLS="${stage_root}/private-tools" \
      PLATFORM_AGENT_MOCK_STATE="${stage_root}/mock-state" \
      /bin/bash "$HELPER_SRC" "$phase" "$@"
}

expect_fail() {
  local stage_root="$1"
  local phase="$2"
  shift 2
  if env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
      PLATFORM_AGENT_ROOT="$stage_root" \
      PLATFORM_AGENT_PACKAGE_TOOLS="${stage_root}/private-tools" \
      PLATFORM_AGENT_MOCK_STATE="${stage_root}/mock-state" \
      /bin/bash "$HELPER_SRC" "$phase" "$@" >/dev/null 2>&1; then
    echo "FAIL: expected ${phase} to fail" >&2
    exit 1
  fi
}

expect_fail_diag() {
  # expect_fail_diag <root> <phase> <diag-substring> [args...]
  local stage_root="$1"
  local phase="$2"
  local diag="$3"
  shift 3
  local out rc=0
  set +e
  out="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
      PLATFORM_AGENT_ROOT="$stage_root" \
      PLATFORM_AGENT_PACKAGE_TOOLS="${stage_root}/private-tools" \
      PLATFORM_AGENT_MOCK_STATE="${stage_root}/mock-state" \
      /bin/bash "$HELPER_SRC" "$phase" "$@" 2>&1)"
  rc=$?
  set -e
  if [[ "$rc" -eq 0 ]]; then
    echo "FAIL: expected ${phase} to fail for ${diag}" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi
  if ! assert_text_has_marker "$diag" "$out" "expected diagnostic ${diag} (rc=${rc})"; then
    printf '%s\n' "$out" >&2
    exit 1
  fi
  if ! assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out" \
      "POSTINST_OK despite failure for ${diag}" ||
     ! assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_PRERM_OK' "$out" \
      "PRERM_OK despite failure for ${diag}"; then
    printf '%s\n' "$out" >&2
    exit 1
  fi
  printf '%s\n' "$out"
}

seed_configured_env() {
  local root="$1"
  mkdir -p "${root}/etc/platform"
  chmod 0755 "${root}/etc" "${root}/etc/platform"
  printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${root}/etc/platform/agent.env"
  chmod 0600 "${root}/etc/platform/agent.env"
}

# Pre-existing package state/cred dirs must already match lifecycle policy; ensure_dir
# validates and will not chmod/chown arbitrary existing directories.
seed_state_dirs() {
  local root="$1"
  mkdir -p "${root}/etc/platform/agent" "${root}/var/lib/platform/agent"
  chmod 0755 "${root}/etc" "${root}/etc/platform" "${root}/var" "${root}/var/lib" \
    "${root}/var/lib/platform" 2>/dev/null || true
  chmod 0750 "${root}/etc/platform/agent" "${root}/var/lib/platform/agent"
}

# Absence assertions must use grep -qF exit classes (0=present, 1=absent, 2+=error).
# grep -vq is unsafe: it succeeds when ANY line is a non-match, so mixed output that
# still contains the forbidden marker false-greens.
# strip_lifecycle_main: remove the exact terminal `main "$@"` invocation for sourcing.
strip_lifecycle_main() {
  local src="$1"
  local dest="$2"
  local src_lines dest_lines
  grep -vxF 'main "$@"' "$src" > "$dest"
  src_lines="$(wc -l < "$src")"
  dest_lines="$(wc -l < "$dest")"
  [[ "$((src_lines - dest_lines))" -eq 1 ]] || {
    echo "FAIL: strip_lifecycle_main expected to remove exactly one main invocation line" >&2
    exit 1
  }
}

assert_file_lacks_marker() {
  local marker="$1"
  local file="$2"
  local label="${3:-$marker}"
  local rc=0
  grep -qF -- "$marker" "$file" || rc=$?
  if [[ "$rc" -eq 0 ]]; then
    echo "FAIL: forbidden marker present: ${label} (${file})" >&2
    return 1
  fi
  if [[ "$rc" -ne 1 ]]; then
    echo "FAIL: absence check input/matcher error rc=${rc} for ${label} (${file})" >&2
    return 1
  fi
  return 0
}

# Write text to a temp file then grep -qF: avoids SIGPIPE (rc=141) under pipefail
# when positive grep -q exits early on a match in `printf | grep -q`.
# Sets _ATM_PRC / _ATM_RC for callers (producer / grep exit classes).
_assert_text_marker_grep() {
  local marker="$1"
  local text="$2"
  local tmp
  _ATM_PRC=0
  _ATM_RC=0
  tmp="$(mktemp "${WORKDIR}/text-marker.XXXXXX")" || {
    _ATM_PRC=41
    _ATM_RC=2
    return 1
  }
  printf '%s\n' "$text" >"$tmp"
  _ATM_PRC=$?
  grep -qF -- "$marker" "$tmp"
  _ATM_RC=$?
  rm -f "$tmp"
  return 0
}

assert_text_lacks_marker() {
  local marker="$1"
  local text="$2"
  local label="${3:-$marker}"
  local _errexit=0
  [[ $- == *e* ]] && _errexit=1
  set +e
  _assert_text_marker_grep "$marker" "$text"
  [[ "$_errexit" -eq 1 ]] && set -e
  # Grep status first: present / matcher error take precedence over producer.
  if [[ "$_ATM_RC" -eq 0 ]]; then
    echo "FAIL: forbidden marker present: ${label}" >&2
    return 1
  fi
  if [[ "$_ATM_RC" -ne 1 ]]; then
    echo "FAIL: absence check matcher error rc=${_ATM_RC} for ${label}" >&2
    return 1
  fi
  if [[ "$_ATM_PRC" -ne 0 ]]; then
    echo "FAIL: absence check producer error rc=${_ATM_PRC} for ${label}" >&2
    return 1
  fi
  return 0
}

assert_text_has_marker() {
  local marker="$1"
  local text="$2"
  local label="${3:-$marker}"
  local _errexit=0
  [[ $- == *e* ]] && _errexit=1
  set +e
  _assert_text_marker_grep "$marker" "$text"
  [[ "$_errexit" -eq 1 ]] && set -e
  if [[ "$_ATM_PRC" -ne 0 ]]; then
    echo "FAIL: presence check producer error rc=${_ATM_PRC} for ${label}" >&2
    return 1
  fi
  if [[ "$_ATM_RC" -eq 0 ]]; then
    return 0
  fi
  if [[ "$_ATM_RC" -eq 1 ]]; then
    echo "FAIL: expected marker absent: ${label}" >&2
    return 1
  fi
  echo "FAIL: presence check matcher error rc=${_ATM_RC} for ${label}" >&2
  return 1
}

# Presence matcher must remain reliable on large text when callers use pipefail.
_PRESENT_LARGE=$'LARGE_PRESENCE_SENTINEL\n'"$(printf '%0131072d' 0 | tr '0' 'x')"
assert_text_has_marker 'LARGE_PRESENCE_SENTINEL' "$_PRESENT_LARGE" 'large presence payload'
_present_err="${WORKDIR}/presence-helper-missing.err"
_present_rc_file="${WORKDIR}/presence-helper-missing.rc"
rm -f "$_present_err" "$_present_rc_file"
(
  grep() { return 2; }
  set +e
  assert_text_has_marker 'PRESENCE_MATCHER_SENTINEL' 'ordinary text' 'presence matcher error' 2>"$_present_err"
  echo "$?" >"$_present_rc_file"
)
[[ "$(cat "$_present_rc_file")" -ne 0 ]] || { echo "FAIL: assert_text_has_marker passed with matcher error" >&2; exit 1; }
grep -qF 'presence check matcher error rc=2' "$_present_err" || {
  echo "FAIL: presence matcher error classification missing:" >&2; cat "$_present_err" >&2; exit 1;
}
echo "PRESENCE_MATCHER_LARGE_AND_ERROR_CONTRACT_OK"

# --- Absence-matcher contract (grep -vq false-green regression) ---
_ABS_MIXED="${WORKDIR}/absence-contract-mixed.txt"
_ABS_ONLY="${WORKDIR}/absence-contract-marker-only.txt"
_ABS_CLEAN="${WORKDIR}/absence-contract-clean.txt"
_ABS_EMPTY="${WORKDIR}/absence-contract-empty.txt"
_ABS_MISS="${WORKDIR}/absence-contract-missing.txt"
printf '%s\n' 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' 'other nonmatching line' > "$_ABS_MIXED"
printf '%s\n' 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' > "$_ABS_ONLY"
printf '%s\n' 'legitimate line' 'another line' > "$_ABS_CLEAN"
: > "$_ABS_EMPTY"
rm -f "$_ABS_MISS"
_legacy_rc=0
grep -vqF 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_MIXED" || _legacy_rc=$?
[[ "$_legacy_rc" -eq 0 ]] || {
  echo "FAIL: expected legacy grep -vq false-green on mixed lines (rc=${_legacy_rc})" >&2
  exit 1
}
echo "ABSENCE_LEGACY_GREP_VQ_FALSE_GREEN_REPRODUCED mixed_rc=${_legacy_rc}"
_rc=0
assert_file_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_MIXED" 'contract-mixed' || _rc=$?
[[ "$_rc" -ne 0 ]] || { echo "FAIL: corrected absence passed on mixed lines" >&2; exit 1; }
_rc=0
assert_file_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_ONLY" 'contract-marker-only' || _rc=$?
[[ "$_rc" -ne 0 ]] || { echo "FAIL: corrected absence passed on marker-only input" >&2; exit 1; }
assert_file_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_CLEAN" 'contract-clean'
# Empty input: marker absent is true; surrounding required positive diagnostics own emptiness.
assert_file_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_EMPTY" 'contract-empty'
_miss_err="${WORKDIR}/absence-contract-missing.err"
_rc=0
assert_file_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_MISS" 'contract-missing' \
  2>"$_miss_err" || _rc=$?
[[ "$_rc" -ne 0 ]] || { echo "FAIL: corrected absence passed on missing input" >&2; exit 1; }
grep -qF 'absence check input/matcher error rc=2' "$_miss_err" || {
  echo "FAIL: missing-input control expected input/matcher error rc=2 classification; got:" >&2
  cat "$_miss_err" >&2
  exit 1
}
echo "ABSENCE_MISSING_INPUT_CLASSIFIED_OK"
_rc=0
assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' \
  $'ABSENCE_CONTRACT_FORBIDDEN_MARKER\nother nonmatching line' 'contract-text-mixed' || _rc=$?
[[ "$_rc" -ne 0 ]] || { echo "FAIL: corrected text absence passed on mixed lines" >&2; exit 1; }
_rc=0
assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' \
  'ABSENCE_CONTRACT_FORBIDDEN_MARKER' 'contract-text-marker-only' || _rc=$?
[[ "$_rc" -ne 0 ]] || { echo "FAIL: corrected text absence passed on marker-only input" >&2; exit 1; }
assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' \
  $'legitimate line\nanother line' 'contract-text-clean'
assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' '' 'contract-text-empty'
# Producer/matcher errors must not invert to absence success (! grep -q on missing does).
_bang_rc=0
! grep -qF 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' "$_ABS_MISS" || _bang_rc=$?
[[ "$_bang_rc" -eq 0 ]] || {
  echo "FAIL: expected ! grep -q missing-input false-green (rc=${_bang_rc})" >&2
  exit 1
}
echo "ABSENCE_BANG_GREP_Q_MISSING_FALSE_GREEN_REPRODUCED"
# Exercise assert_text_lacks_marker itself under isolated producer/matcher faults.
# Overrides are confined to subshells so later cases use real printf/grep.
_prod_err="${WORKDIR}/absence-helper-producer.err"
_prod_rc_file="${WORKDIR}/absence-helper-producer.rc"
rm -f "$_prod_err" "$_prod_rc_file"
(
  printf() {
    command printf "$@"
    return 41
  }
  set +e
  assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' \
    'legitimate line' 'contract-text-producer' 2>"$_prod_err"
  echo "$?" >"$_prod_rc_file"
)
_prod_helper_rc="$(cat "$_prod_rc_file")"
[[ "$_prod_helper_rc" -ne 0 ]] || {
  echo "FAIL: assert_text_lacks_marker passed with failing producer" >&2
  exit 1
}
grep -q 'absence check producer error rc=41' "$_prod_err" || {
  echo "FAIL: expected producer error classification from helper; got:" >&2
  cat "$_prod_err" >&2
  exit 1
}
echo "ABSENCE_HELPER_PRODUCER_ERROR_CLASSIFIED_OK producer_rc=41 helper_rc=${_prod_helper_rc}"
_match_err="${WORKDIR}/absence-helper-matcher.err"
_match_rc_file="${WORKDIR}/absence-helper-matcher.rc"
rm -f "$_match_err" "$_match_rc_file"
(
  grep() { return 2; }
  set +e
  assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' \
    'legitimate line' 'contract-text-matcher' 2>"$_match_err"
  echo "$?" >"$_match_rc_file"
)
_match_helper_rc="$(cat "$_match_rc_file")"
[[ "$_match_helper_rc" -ne 0 ]] || {
  echo "FAIL: assert_text_lacks_marker passed with matcher execution error" >&2
  exit 1
}
grep -q 'absence check matcher error rc=2' "$_match_err" || {
  echo "FAIL: expected matcher error classification from helper; got:" >&2
  cat "$_match_err" >&2
  exit 1
}
echo "ABSENCE_HELPER_MATCHER_ERROR_CLASSIFIED_OK matcher_rc=2 helper_rc=${_match_helper_rc}"
# Confirm overrides did not leak: ordinary absence still passes with real tools.
assert_text_lacks_marker 'ABSENCE_CONTRACT_FORBIDDEN_MARKER' \
  $'legitimate line\nanother line' 'contract-text-clean-after-override'
echo "ABSENCE_MATCHER_CONTRACT_OK"

# --- Case 1: clean staged install (no agent.env) ---
R1="$(new_root root-staged)"
install_mocks "${R1}/private-tools"
mkdir -p "${R1}/mock-state"
run_hook "$R1" preinst install | tee "${WORKDIR}/c1-preinst.txt"
run_hook "$R1" postinst configure | tee "${WORKDIR}/c1-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=STAGED_INACTIVE' "${WORKDIR}/c1-postinst.txt"
grep -q 'systemctl enable --now' "${WORKDIR}/c1-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R1}/mock-state/boundary-state.json"))
assert "platform-agent" in st["users"]
assert "platform-agent" in st["groups"]
uid=st["users"]["platform-agent"].split(":")[2]
gid=st["groups"]["platform-agent"].split(":")[2]
assert uid != "0" and gid != "0", st
unit=st["units"].get("platform-agent.service", {})
assert unit.get("enabled", "disabled") != "enabled", unit
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE1_STAGED_OK mocked")
PY

# --- Case 2: URL-only / mode-safe env is NOT activation authority ---
R2="$(new_root root-url-only)"
install_mocks "${R2}/private-tools"
mkdir -p "${R2}/mock-state" "${R2}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R2}/etc/platform/agent.env"
chmod 0600 "${R2}/etc/platform/agent.env"
run_hook "$R2" preinst install >/dev/null
run_hook "$R2" postinst configure | tee "${WORKDIR}/c2-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=STAGED_INACTIVE' "${WORKDIR}/c2-postinst.txt"
assert_file_lacks_marker 'CONFIGURED_ENABLED' "${WORKDIR}/c2-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R2}/mock-state/boundary-state.json"))
unit=st["units"].get("platform-agent.service", {})
assert unit.get("enabled", "disabled") != "enabled", unit
assert unit.get("active", "inactive") != "active", unit
assert ["systemctl","is-enabled","platform-agent.service"] in st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","start"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
print("CASE2_URL_ONLY_STAGED_OK mocked")
PY

# --- Case 3: refuse unmanaged /usr/local binary ---
R3="$(new_root root-usr-local)"
install_mocks "${R3}/private-tools"
mkdir -p "${R3}/usr/local/bin" "${R3}/mock-state"
printf 'legacy\n' > "${R3}/usr/local/bin/platform-agent-linux"
expect_fail "$R3" preinst install
echo "CASE3_USR_LOCAL_REFUSED_OK"

# --- Case 4: refuse symlink at opt binary path ---
R4="$(new_root root-symlink)"
install_mocks "${R4}/private-tools"
mkdir -p "${R4}/opt/platform/agent" "${R4}/mock-state" "${R4}/tmp"
printf 'x\n' > "${R4}/tmp/target"
ln -s /tmp/target "${R4}/opt/platform/agent/platform-agent-linux"
expect_fail "$R4" preinst install
echo "CASE4_SYMLINK_REFUSED_OK"

# --- Case 5: pre-existing safe account is accepted ---
R5="$(new_root root-preexisting)"
install_mocks "${R5}/private-tools"
write_state "$R5" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32100:"},"users":{"platform-agent":"platform-agent:x:32100:32100::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
run_hook "$R5" preinst install >/dev/null
run_hook "$R5" postinst configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R5}/mock-state/boundary-state.json"))
assert not any(c[0]=="useradd" for c in st["calls"]), st["calls"]
assert not any(c[0]=="groupadd" for c in st["calls"]), st["calls"]
print("CASE5_PREEXISTING_ACCOUNT_OK")
PY

# --- Case 6: unsafe interactive shell account refused ---
R6="$(new_root root-bad-shell)"
install_mocks "${R6}/private-tools"
write_state "$R6" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32101:"},"users":{"platform-agent":"platform-agent:x:32101:32101::/var/lib/platform/agent:/bin/bash"},"units":{},"fail":null}'
expect_fail_diag "$R6" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
echo "CASE6_BAD_SHELL_REFUSED_OK"

# --- Case 7: remove preserves state paths and disables unit (mocked) ---
R7="$(new_root root-remove)"
install_mocks "${R7}/private-tools"
mkdir -p "${R7}/mock-state"
seed_state_dirs "$R7"
printf 'PLATFORM_AGENT_ID=keep-me\n' > "${R7}/etc/platform/agent.env"
chmod 0600 "${R7}/etc/platform/agent.env"
printf 'spool\n' > "${R7}/var/lib/platform/agent/spool.marker"
printf 'cert\n' > "${R7}/etc/platform/agent/agent.crt"
# Pretend prior authorized activation so remove exercises stop/disable.
write_state "$R7" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":null}'
run_hook "$R7" preinst install >/dev/null
run_hook "$R7" postinst configure >/dev/null
run_hook "$R7" prerm remove | tee "${WORKDIR}/c7-prerm.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_PRERM_OK' "${WORKDIR}/c7-prerm.txt"
run_hook "$R7" postrm remove | tee "${WORKDIR}/c7-postrm.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE_PRESERVED' "${WORKDIR}/c7-postrm.txt"
test -f "${R7}/etc/platform/agent.env"
test -f "${R7}/var/lib/platform/agent/spool.marker"
test -f "${R7}/etc/platform/agent/agent.crt"
python3 - <<PY
import json
st=json.load(open("${R7}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="disabled"
assert st["units"]["platform-agent.service"]["active"]=="inactive"
print("CASE7_REMOVE_PRESERVE_OK mocked")
PY

# --- Case 8: purge refuses customer-state deletion ---
run_hook "$R7" postrm purge | tee "${WORKDIR}/c8-purge.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_PURGE_REFUSED' "${WORKDIR}/c8-purge.txt"
test -f "${R7}/etc/platform/agent.env"
test -f "${R7}/var/lib/platform/agent/spool.marker"
echo "CASE8_PURGE_REFUSE_OK"

# --- Case 9: open env mode refused ---
R9="$(new_root root-open-env)"
install_mocks "${R9}/private-tools"
mkdir -p "${R9}/mock-state" "${R9}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R9}/etc/platform/agent.env"
chmod 0644 "${R9}/etc/platform/agent.env"
run_hook "$R9" preinst install >/dev/null
expect_fail "$R9" postinst configure
echo "CASE9_OPEN_ENV_REFUSED_OK"

# --- Case 10: repeated configure idempotent; never enables from env ---
R10="$(new_root root-idempotent)"
install_mocks "${R10}/private-tools"
mkdir -p "${R10}/mock-state" "${R10}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R10}/etc/platform/agent.env"
chmod 0600 "${R10}/etc/platform/agent.env"
run_hook "$R10" preinst install >/dev/null
run_hook "$R10" postinst configure >/dev/null
run_hook "$R10" postinst configure >/dev/null
run_hook "$R10" postinst configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R10}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert st["units"].get("platform-agent.service",{}).get("enabled","disabled")!="enabled"
print("CASE10_IDEMPOTENT_STAGED_OK mocked")
PY

# --- Case 11: upgrade prerm does not disable an already-enabled unit ---
R11="$(new_root root-upgrade)"
install_mocks "${R11}/private-tools"
mkdir -p "${R11}/mock-state" "${R11}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R11}/etc/platform/agent.env"
chmod 0600 "${R11}/etc/platform/agent.env"
write_state "$R11" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":null}'
run_hook "$R11" preinst install >/dev/null
run_hook "$R11" postinst configure >/dev/null
run_hook "$R11" prerm upgrade 0.0.0+internal.lifecycle >/dev/null
python3 - <<PY
import json
st=json.load(open("${R11}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="enabled"
assert not any(c[:2]==["systemctl","disable"] for c in st["calls"]), st["calls"]
print("CASE11_UPGRADE_PRERM_KEEPS_ENABLE_OK mocked")
PY

# --- Case 12: failed-upgrade / abort-upgrade keeps identity and does not purge state ---
R12="$(new_root root-failed-upgrade)"
install_mocks "${R12}/private-tools"
mkdir -p "${R12}/mock-state"
seed_state_dirs "$R12"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R12}/etc/platform/agent.env"
chmod 0600 "${R12}/etc/platform/agent.env"
printf 'pending-spool\n' > "${R12}/var/lib/platform/agent/spool.marker"
write_state "$R12" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":null}'
run_hook "$R12" preinst install >/dev/null
run_hook "$R12" postinst configure >/dev/null
run_hook "$R12" prerm upgrade "0.0.0+internal.lifecycle" >/dev/null
run_hook "$R12" preinst abort-upgrade "0.0.0+internal.lifecycle" >/dev/null
run_hook "$R12" postinst abort-upgrade "0.0.0+internal.lifecycle" >/dev/null
test -f "${R12}/etc/platform/agent.env"
test -f "${R12}/var/lib/platform/agent/spool.marker"
python3 - <<PY
import json
st=json.load(open("${R12}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="enabled"
assert ["systemctl","try-restart","platform-agent.service"] in st["calls"]
print("CASE12_FAILED_UPGRADE_PRESERVE_OK mocked")
PY

# --- Case 13: rollback-shaped remove after upgrade attempt preserves spool/env ---
run_hook "$R12" prerm remove >/dev/null
run_hook "$R12" postrm remove >/dev/null
test -f "${R12}/etc/platform/agent.env"
test -f "${R12}/var/lib/platform/agent/spool.marker"
echo "CASE13_ROLLBACK_SHAPED_REMOVE_PRESERVE_OK mocked"

# --- Case 14: refuse UID 0 ---
R14="$(new_root root-uid0)"
install_mocks "${R14}/private-tools"
write_state "$R14" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32114:"},"users":{"platform-agent":"platform-agent:x:0:32114::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_fail_diag "$R14" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R14}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
print("CASE14_UID0_REFUSED_OK mocked")
PY

# --- Case 15: refuse service-group GID 0 ---
R15="$(new_root root-sgid0)"
install_mocks "${R15}/private-tools"
write_state "$R15" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:0:"},"users":{},"units":{},"fail":null}'
expect_fail_diag "$R15" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
echo "CASE15_SERVICE_GROUP_GID0_REFUSED_OK mocked"

# --- Case 16: refuse account primary GID 0 ---
R16="$(new_root root-pgid0)"
install_mocks "${R16}/private-tools"
write_state "$R16" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32116:"},"users":{"platform-agent":"platform-agent:x:32116:0::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_fail_diag "$R16" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_UNSAFE' configure >/dev/null
echo "CASE16_PRIMARY_GID0_REFUSED_OK mocked"

# --- Case 17: malformed identity record ---
R17="$(new_root root-malformed)"
install_mocks "${R17}/private-tools"
write_state "$R17" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32117:"},"users":{"platform-agent":"platform-agent:x:not-a-uid:32117::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
expect_fail_diag "$R17" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_MALFORMED' configure >/dev/null
echo "CASE17_MALFORMED_IDENTITY_REFUSED_OK mocked"

# --- Case 18: erroring identity lookup must not be treated as absent ---
R18="$(new_root root-lookup-err)"
install_mocks "${R18}/private-tools"
write_state "$R18" '{"calls":[],"groups":{},"users":{},"units":{},"fail":null,"getent_error":{"passwd":{"platform-agent":1}}}'
out18="$(expect_fail_diag "$R18" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_LOOKUP_FAILED' configure)"
python3 - <<PY
import json
st=json.load(open("${R18}/mock-state/boundary-state.json"))
assert not any(c[0]=="useradd" for c in st["calls"]), st["calls"]
print("CASE18_LOOKUP_ERROR_NOT_ABSENT_OK mocked")
PY

# --- Case 19: failed identity read-back after create ---
R19="$(new_root root-readback)"
install_mocks "${R19}/private-tools"
write_state "$R19" '{"calls":[],"groups":{},"users":{},"units":{},"fail":null,"suppress_user_readback":true}'
expect_fail_diag "$R19" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_READBACK_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R19}/mock-state/boundary-state.json"))
assert any(c[0]=="useradd" for c in st["calls"]), st["calls"]
assert "platform-agent" in st["users"]
print("CASE19_READBACK_FAILED_OK mocked")
PY

# --- Case 20: newly created identities are validated (non-zero ids, nologin home) ---
R20="$(new_root root-new-identity)"
install_mocks "${R20}/private-tools"
mkdir -p "${R20}/mock-state"
run_hook "$R20" postinst configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R20}/mock-state/boundary-state.json"))
u=st["users"]["platform-agent"].split(":")
g=st["groups"]["platform-agent"].split(":")
assert u[2] != "0" and u[3] != "0" and g[2] != "0"
assert u[5] == "/var/lib/platform/agent"
assert u[6] == "/usr/sbin/nologin"
assert any(c[0]=="useradd" for c in st["calls"])
assert any(c[0]=="groupadd" for c in st["calls"])
print("CASE20_NEW_IDENTITY_VALIDATED_OK mocked")
PY

# --- Case 21: operator disablement preserved (disabled+inactive => STAGED_INACTIVE; no enable) ---
R21="$(new_root root-disabled-preserved)"
install_mocks "${R21}/private-tools"
seed_configured_env "$R21"
write_state "$R21" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"disabled"}},"fail":null}'
run_hook "$R21" postinst configure | tee "${WORKDIR}/c21-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=STAGED_INACTIVE' "${WORKDIR}/c21-postinst.txt"
assert_file_lacks_marker 'DISABLED_PRESERVED' "${WORKDIR}/c21-postinst.txt"
assert_file_lacks_marker 'CONFIGURED_ENABLED' "${WORKDIR}/c21-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R21}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="disabled"
assert st["units"]["platform-agent.service"]["active"]=="inactive"
assert ["systemctl","is-enabled","platform-agent.service"] in st["calls"]
assert ["systemctl","is-active","platform-agent.service"] in st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","start"] for c in st["calls"]), st["calls"]
print("CASE21_DISABLED_INACTIVE_STAGED_OK mocked")
PY

# --- Case 22: enabled+active try-restart; enabled+inactive preserved without start ---
R22="$(new_root root-active-restart)"
install_mocks "${R22}/private-tools"
seed_configured_env "$R22"
write_state "$R22" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":null}'
run_hook "$R22" postinst configure | tee "${WORKDIR}/c22-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=ENABLED_PRESERVED' "${WORKDIR}/c22-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "${WORKDIR}/c22-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R22}/mock-state/boundary-state.json"))
assert ["systemctl","is-enabled","platform-agent.service"] in st["calls"]
assert ["systemctl","try-restart","platform-agent.service"] in st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","start"] for c in st["calls"]), st["calls"]
print("CASE22_ENABLED_ACTIVE_RESTART_OK mocked")
PY

R22b="$(new_root root-enabled-inactive)"
install_mocks "${R22b}/private-tools"
seed_configured_env "$R22b"
write_state "$R22b" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"enabled"}},"fail":null}'
run_hook "$R22b" postinst configure | tee "${WORKDIR}/c22b-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=ENABLED_PRESERVED' "${WORKDIR}/c22b-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R22b}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="enabled"
assert st["units"]["platform-agent.service"]["active"]=="inactive"
assert ["systemctl","is-active","platform-agent.service"] in st["calls"]
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","start"] for c in st["calls"]), st["calls"]
print("CASE22B_ENABLED_INACTIVE_NO_START_OK mocked")
PY

# --- Case 23: active unit restart failure suppresses POSTINST_OK ---
R23="$(new_root root-restart-fail)"
install_mocks "${R23}/private-tools"
seed_configured_env "$R23"
write_state "$R23" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":["systemctl","try-restart"]}'
expect_fail_diag "$R23" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_RESTART_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R23}/mock-state/boundary-state.json"))
print("CASE23_RESTART_FAIL_NO_POSTINST_OK mocked")
PY
test -f "${R23}/etc/platform/agent.env"

# --- Case 24: stop failure on remove suppresses PRERM_OK ---
R24="$(new_root root-stop-fail)"
install_mocks "${R24}/private-tools"
seed_configured_env "$R24"
write_state "$R24" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32124:"},"users":{"platform-agent":"platform-agent:x:32124:32124::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":["systemctl","stop"]}'
seed_state_dirs "$R24"
printf 'spool\n' > "${R24}/var/lib/platform/agent/spool.marker"
expect_fail_diag "$R24" prerm 'PLATFORM_AGENT_PACKAGE_SERVICE_STOP_FAILED' remove >/dev/null
test -f "${R24}/etc/platform/agent.env"
test -f "${R24}/var/lib/platform/agent/spool.marker"
echo "CASE24_STOP_FAIL_NO_PRERM_OK mocked"

# --- Case 25: disable failure on remove suppresses PRERM_OK ---
R25="$(new_root root-disable-fail)"
install_mocks "${R25}/private-tools"
seed_configured_env "$R25"
seed_state_dirs "$R25"
printf 'spool\n' > "${R25}/var/lib/platform/agent/spool.marker"
write_state "$R25" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32125:"},"users":{"platform-agent":"platform-agent:x:32125:32125::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":["systemctl","disable"]}'
expect_fail_diag "$R25" prerm 'PLATFORM_AGENT_PACKAGE_SERVICE_DISABLE_FAILED' remove >/dev/null
test -f "${R25}/etc/platform/agent.env"
test -f "${R25}/var/lib/platform/agent/spool.marker"
python3 - <<PY
import json
st=json.load(open("${R25}/mock-state/boundary-state.json"))
assert ["systemctl","stop","platform-agent.service"] in st["calls"]
assert ["systemctl","disable","platform-agent.service"] in st["calls"]
print("CASE25_DISABLE_FAIL_NO_PRERM_OK mocked")
PY

# --- Case 26: active-state query failure on enabled unit is not treated as inactive ---
R26="$(new_root root-state-query-fail)"
install_mocks "${R26}/private-tools"
seed_configured_env "$R26"
write_state "$R26" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"enabled","query_error":true,"query_error_exit":1}},"fail":null}'
expect_fail_diag "$R26" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R26}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
print("CASE26_ACTIVE_STATE_QUERY_FAIL_OK mocked")
PY

# --- Case 27: unavailable service manager is unsupported/unapplied (not a success) ---
R27="$(new_root root-no-systemctl)"
install_mocks "${R27}/private-tools"
seed_configured_env "$R27"
mkdir -p "${R27}/mock-state"
rm -f "${R27}/private-tools/systemctl"
expect_fail_diag "$R27" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_MANAGER_UNSUPPORTED' configure >/dev/null
test -f "${R27}/etc/platform/agent.env"
echo "CASE27_SERVICE_MANAGER_UNSUPPORTED_OK mocked"

# --- Case 28: pre-existing safe "*" password account from fixture cwd with >=2 entries ---
R28="$(new_root root-preexisting-star)"
install_mocks "${R28}/private-tools"
write_state "$R28" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32128:"},"users":{"platform-agent":"platform-agent:*:32128:32128::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
FIXTURE_CWD="${R28}/fixture-cwd"
mkdir -p "$FIXTURE_CWD"
printf 'one\n' > "${FIXTURE_CWD}/visible-a"
printf 'two\n' > "${FIXTURE_CWD}/visible-b"
(
  cd "$FIXTURE_CWD"
  # shellcheck disable=SC2035
  visible=(*)
  [[ "${#visible[@]}" -ge 2 ]] || { echo "FAIL: fixture cwd needs >=2 visible entries" >&2; exit 1; }
  run_hook "$R28" preinst install >/dev/null
  run_hook "$R28" postinst configure >/dev/null
)
python3 - <<PY
import json
st=json.load(open("${R28}/mock-state/boundary-state.json"))
assert not any(c[0]=="useradd" for c in st["calls"]), st["calls"]
assert not any(c[0]=="groupadd" for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE28_STAR_PASSWORD_PREEXISTING_OK")
PY

# --- Case 29: empty group-members field is accepted (exactly four group fields) ---
R29="$(new_root root-empty-group-members)"
install_mocks "${R29}/private-tools"
write_state "$R29" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32129:"},"users":{"platform-agent":"platform-agent:x:32129:32129::/var/lib/platform/agent:/usr/sbin/nologin"},"units":{},"fail":null}'
run_hook "$R29" preinst install >/dev/null
run_hook "$R29" postinst configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R29}/mock-state/boundary-state.json"))
assert st["groups"]["platform-agent"].endswith(":"), st["groups"]["platform-agent"]
assert not any(c[0]=="useradd" for c in st["calls"]), st["calls"]
assert not any(c[0]=="groupadd" for c in st["calls"]), st["calls"]
print("CASE29_EMPTY_GROUP_MEMBERS_OK")
PY

# --- Case 30: group record missing fields refused (IDENTITY_MALFORMED; no enable) ---
R30="$(new_root root-group-missing-fields)"
install_mocks "${R30}/private-tools"
write_state "$R30" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32130"},"users":{},"units":{},"fail":null}'
expect_fail_diag "$R30" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_MALFORMED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R30}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE30_GROUP_MISSING_FIELDS_REFUSED_OK")
PY

# --- Case 31: group record extra fields refused (IDENTITY_MALFORMED; no enable) ---
R31="$(new_root root-group-extra-fields)"
install_mocks "${R31}/private-tools"
write_state "$R31" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32131:members:extra"},"users":{},"units":{},"fail":null}'
expect_fail_diag "$R31" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_MALFORMED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R31}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE31_GROUP_EXTRA_FIELDS_REFUSED_OK")
PY

# --- Case 32: passwd record too few fields refused (IDENTITY_MALFORMED; no enable) ---
R32="$(new_root root-passwd-too-few)"
install_mocks "${R32}/private-tools"
write_state "$R32" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32132:"},"users":{"platform-agent":"platform-agent:x:32132:32132::/var/lib/platform/agent"},"units":{},"fail":null}'
expect_fail_diag "$R32" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_MALFORMED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R32}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE32_PASSWD_TOO_FEW_FIELDS_REFUSED_OK")
PY

# --- Case 33: passwd record too many fields refused (IDENTITY_MALFORMED; no enable) ---
R33="$(new_root root-passwd-too-many)"
install_mocks "${R33}/private-tools"
write_state "$R33" '{"calls":[],"groups":{"platform-agent":"platform-agent:x:32133:"},"users":{"platform-agent":"platform-agent:x:32133:32133::/var/lib/platform/agent:/usr/sbin/nologin:extra"},"units":{},"fail":null}'
expect_fail_diag "$R33" postinst 'PLATFORM_AGENT_PACKAGE_IDENTITY_MALFORMED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R33}/mock-state/boundary-state.json"))
assert not any(c[0] in ("useradd","groupadd") for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE33_PASSWD_TOO_MANY_FIELDS_REFUSED_OK")
PY

# --- Case 34: masked unit preserved; no enable/unmask/restart ---
R34="$(new_root root-masked)"
install_mocks "${R34}/private-tools"
seed_configured_env "$R34"
write_state "$R34" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"masked"}},"fail":null}'
run_hook "$R34" postinst configure | tee "${WORKDIR}/c34-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=MASKED_PRESERVED' "${WORKDIR}/c34-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R34}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="masked"
assert not any(c[:2] in (["systemctl","enable"],["systemctl","unmask"],["systemctl","try-restart"],["systemctl","start"]) for c in st["calls"]), st["calls"]
print("CASE34_MASKED_PRESERVED_OK mocked")
PY

# --- Case 35: unknown is-enabled word fails closed ---
R35="$(new_root root-unknown-enabled)"
install_mocks "${R35}/private-tools"
seed_configured_env "$R35"
write_state "$R35" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"bad"}},"fail":null}'
expect_fail_diag "$R35" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R35}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
print("CASE35_UNKNOWN_ENABLE_STATE_FAIL_CLOSED_OK mocked")
PY

# --- Case 36: is-enabled query error fails closed ---
R36="$(new_root root-enable-query-fail)"
install_mocks "${R36}/private-tools"
seed_configured_env "$R36"
write_state "$R36" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"disabled","enable_query_error":true,"enable_query_error_exit":1}},"fail":null}'
expect_fail_diag "$R36" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R36}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE36_ENABLE_QUERY_FAIL_OK mocked")
PY

# --- Case 37: disabled-active => DISABLED_PRESERVED (not STAGED_INACTIVE); no try-restart ---
R37="$(new_root root-disabled-active)"
install_mocks "${R37}/private-tools"
seed_configured_env "$R37"
write_state "$R37" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"disabled"}},"fail":null}'
run_hook "$R37" postinst configure | tee "${WORKDIR}/c37-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=DISABLED_PRESERVED' "${WORKDIR}/c37-postinst.txt"
assert_file_lacks_marker 'STAGED_INACTIVE' "${WORKDIR}/c37-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R37}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="disabled"
assert st["units"]["platform-agent.service"]["active"]=="active"
assert ["systemctl","is-active","platform-agent.service"] in st["calls"]
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","start"] for c in st["calls"]), st["calls"]
print("CASE37_DISABLED_ACTIVE_PRESERVED_NO_RESTART_OK mocked")
PY

# --- Case 38: runtime-only enablement preserved without boot enable/restart ---
R38="$(new_root root-runtime-only)"
install_mocks "${R38}/private-tools"
seed_configured_env "$R38"
write_state "$R38" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled-runtime"}},"fail":null}'
run_hook "$R38" postinst configure | tee "${WORKDIR}/c38-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=RUNTIME_ONLY_PRESERVED' "${WORKDIR}/c38-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R38}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="enabled-runtime"
assert not any(c[:2] in (["systemctl","enable"],["systemctl","try-restart"],["systemctl","start"]) for c in st["calls"]), st["calls"]
print("CASE38_RUNTIME_ONLY_PRESERVED_OK mocked")
PY

# --- Case 38b: linked-runtime preserved (non-zero is-enabled exit); no enable/restart ---
R38b="$(new_root root-linked-runtime)"
install_mocks "${R38b}/private-tools"
seed_configured_env "$R38b"
write_state "$R38b" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"linked-runtime"}},"fail":null}'
run_hook "$R38b" postinst configure | tee "${WORKDIR}/c38b-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=RUNTIME_ONLY_PRESERVED' "${WORKDIR}/c38b-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R38b}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="linked-runtime"
assert not any(c[:2] in (["systemctl","enable"],["systemctl","try-restart"],["systemctl","start"],["systemctl","unmask"]) for c in st["calls"]), st["calls"]
print("CASE38B_LINKED_RUNTIME_PRESERVED_OK mocked")
PY

# --- Case 39: repeated configure/upgrade/abort on enabled-active; sentinel bytes unchanged ---
R39="$(new_root root-sentinels)"
install_mocks "${R39}/private-tools"
seed_state_dirs "$R39"
ENV_SENT='PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\nPLATFORM_AGENT_ID=sentinel-env-bytes\n'
CERT_SENT='SENTINEL_CERT_BYTES_DO_NOT_MUTATE\n'
SPOOL_SENT='SENTINEL_SPOOL_BYTES_DO_NOT_MUTATE\n'
printf '%b' "$ENV_SENT" > "${R39}/etc/platform/agent.env"
chmod 0600 "${R39}/etc/platform/agent.env"
printf '%b' "$CERT_SENT" > "${R39}/etc/platform/agent/agent.crt"
chmod 0600 "${R39}/etc/platform/agent/agent.crt"
printf '%b' "$SPOOL_SENT" > "${R39}/var/lib/platform/agent/spool.marker"
write_state "$R39" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled"}},"fail":null}'
sha_env_before="$(sha256sum "${R39}/etc/platform/agent.env" | awk '{print $1}')"
sha_cert_before="$(sha256sum "${R39}/etc/platform/agent/agent.crt" | awk '{print $1}')"
sha_spool_before="$(sha256sum "${R39}/var/lib/platform/agent/spool.marker" | awk '{print $1}')"
run_hook "$R39" postinst configure >/dev/null
run_hook "$R39" postinst configure >/dev/null
run_hook "$R39" postinst abort-upgrade "0.0.0+internal.lifecycle" >/dev/null
run_hook "$R39" postinst abort-remove >/dev/null
run_hook "$R39" preinst upgrade "0.0.0+internal.lifecycle" >/dev/null
run_hook "$R39" postinst configure >/dev/null
test "$(sha256sum "${R39}/etc/platform/agent.env" | awk '{print $1}')" = "$sha_env_before"
test "$(sha256sum "${R39}/etc/platform/agent/agent.crt" | awk '{print $1}')" = "$sha_cert_before"
test "$(sha256sum "${R39}/var/lib/platform/agent/spool.marker" | awk '{print $1}')" = "$sha_spool_before"
python3 - <<PY
import json
st=json.load(open("${R39}/mock-state/boundary-state.json"))
assert st["units"]["platform-agent.service"]["enabled"]=="enabled"
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","disable"] for c in st["calls"]), st["calls"]
assert sum(1 for c in st["calls"] if c[:2]==["systemctl","try-restart"]) >= 3
print("CASE39_SENTINEL_BYTES_AND_REPEAT_OK mocked")
PY

# --- Case 40: maintenance ActiveState on enabled unit skips restart ---
R40="$(new_root root-maintenance)"
install_mocks "${R40}/private-tools"
seed_configured_env "$R40"
write_state "$R40" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"maintenance","enabled":"enabled"}},"fail":null}'
run_hook "$R40" postinst configure | tee "${WORKDIR}/c40-postinst.txt"
grep -q 'PLATFORM_AGENT_PACKAGE_STATE=ENABLED_PRESERVED' "${WORKDIR}/c40-postinst.txt"
python3 - <<PY
import json
st=json.load(open("${R40}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","start"] for c in st["calls"]), st["calls"]
print("CASE40_MAINTENANCE_NO_RESTART_OK mocked")
PY

# --- Case 41: disabled stdout with exit 0 is inconsistent and rejected ---
R41="$(new_root root-disabled-exit0)"
install_mocks "${R41}/private-tools"
seed_configured_env "$R41"
write_state "$R41" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"disabled","enable_exit":0}},"fail":null}'
expect_fail_diag "$R41" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R41}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
print("CASE41_DISABLED_EXIT0_REJECTED_OK mocked")
PY

# --- Case 42: masked with exit 0 inconsistent; enabled-runtime with non-zero inconsistent ---
R42="$(new_root root-masked-exit0)"
install_mocks "${R42}/private-tools"
seed_configured_env "$R42"
write_state "$R42" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"masked","enable_exit":0}},"fail":null}'
expect_fail_diag "$R42" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
echo "CASE42_MASKED_EXIT0_REJECTED_OK mocked"

R42b="$(new_root root-enabled-runtime-exit1)"
install_mocks "${R42b}/private-tools"
seed_configured_env "$R42b"
write_state "$R42b" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"enabled-runtime","enable_exit":1}},"fail":null}'
expect_fail_diag "$R42b" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
python3 - <<PY
import json
st=json.load(open("${R42b}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","try-restart"] for c in st["calls"]), st["calls"]
print("CASE42B_ENABLED_RUNTIME_EXIT1_REJECTED_OK mocked")
PY

R42c="$(new_root root-linked-runtime-exit0)"
install_mocks "${R42c}/private-tools"
seed_configured_env "$R42c"
write_state "$R42c" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"active","enabled":"linked-runtime","enable_exit":0}},"fail":null}'
expect_fail_diag "$R42c" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure >/dev/null
echo "CASE42C_LINKED_RUNTIME_EXIT0_REJECTED_OK mocked"

# --- Case 43: disabled + active-state query failure fails closed (no STAGED_INACTIVE claim) ---
R43="$(new_root root-disabled-active-query-fail)"
install_mocks "${R43}/private-tools"
seed_configured_env "$R43"
write_state "$R43" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"disabled","query_error":true,"query_error_exit":1}},"fail":null}'
out43="$(expect_fail_diag "$R43" postinst 'PLATFORM_AGENT_PACKAGE_SERVICE_STATE_QUERY_FAILED' configure)"
assert_text_lacks_marker 'STAGED_INACTIVE' "$out43" \
  'STAGED_INACTIVE claimed despite active-state query failure'
python3 - <<PY
import json
st=json.load(open("${R43}/mock-state/boundary-state.json"))
assert not any(c[:2]==["systemctl","enable"] for c in st["calls"]), st["calls"]
print("CASE43_DISABLED_ACTIVE_QUERY_FAIL_NO_INACTIVE_CLAIM_OK mocked")
PY

# --- Case 44: attacker-writable ancestor refused (no chmod of existing dirs) ---
R44="$(new_root root-writable-ancestor)"
install_mocks "${R44}/private-tools"
mkdir -p "${R44}/mock-state" "${R44}/var/lib"
chmod 0777 "${R44}/var/lib"
mode44_before="$(stat -c '%a' "${R44}/var/lib" 2>/dev/null || stat -f '%OLp' "${R44}/var/lib")"
[[ "$mode44_before" == "777" ]] || {
  echo "FAIL: Case44 setup expected parent mode 777 got ${mode44_before}" >&2
  exit 1
}
expect_fail_diag "$R44" postinst 'PLATFORM_AGENT_PACKAGE_UNSAFE_ANCESTOR' configure >/dev/null
test ! -e "${R44}/var/lib/platform/agent"
mode44_after="$(stat -c '%a' "${R44}/var/lib" 2>/dev/null || stat -f '%OLp' "${R44}/var/lib")"
[[ "$mode44_after" == "$mode44_before" ]] || {
  echo "FAIL: Case44 mutated rejected parent mode (before=${mode44_before} after=${mode44_after})" >&2
  exit 1
}
echo "CASE44_ATTACKER_WRITABLE_ANCESTOR_REFUSED_OK parent_mode_unchanged=${mode44_after}"

# --- Case 45: dangling / symlink agent.env refused ---
R45="$(new_root root-env-symlink)"
install_mocks "${R45}/private-tools"
mkdir -p "${R45}/mock-state" "${R45}/etc/platform"
chmod 0755 "${R45}/etc" "${R45}/etc/platform"
ln -s "${R45}/etc/platform/missing-env" "${R45}/etc/platform/agent.env"
expect_fail_diag "$R45" postinst 'PLATFORM_AGENT_PACKAGE_ENV_SYMLINK' configure >/dev/null
echo "CASE45_DANGLING_ENV_SYMLINK_REFUSED_OK"

R45b="$(new_root root-env-symlink-live)"
install_mocks "${R45b}/private-tools"
mkdir -p "${R45b}/mock-state" "${R45b}/etc/platform" "${R45b}/tmp"
chmod 0755 "${R45b}/etc" "${R45b}/etc/platform" "${R45b}/tmp"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R45b}/tmp/real.env"
chmod 0600 "${R45b}/tmp/real.env"
ln -s "${R45b}/tmp/real.env" "${R45b}/etc/platform/agent.env"
expect_fail_diag "$R45b" postinst 'PLATFORM_AGENT_PACKAGE_ENV_SYMLINK' configure >/dev/null
echo "CASE45B_LIVE_ENV_SYMLINK_REFUSED_OK"

# --- Case 46: wrong env type (directory) refused ---
R46="$(new_root root-env-dir)"
install_mocks "${R46}/private-tools"
mkdir -p "${R46}/mock-state" "${R46}/etc/platform/agent.env"
chmod 0755 "${R46}/etc" "${R46}/etc/platform"
expect_fail_diag "$R46" postinst 'PLATFORM_AGENT_PACKAGE_ENV_TYPE' configure >/dev/null
echo "CASE46_ENV_DIRECTORY_TYPE_REFUSED_OK"

# --- Case 47: wrong env owner refused (fixture assume-euid seam) ---
# Compare against the actual fixture-file UID; hardcoding ASSUME=0 false-greens when
# the file is also UID 0 (e.g. Docker/root). Ownership assertion stays strict.
R47="$(new_root root-env-owner)"
install_mocks "${R47}/private-tools"
mkdir -p "${R47}/mock-state" "${R47}/etc/platform"
chmod 0755 "${R47}/etc" "${R47}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R47}/etc/platform/agent.env"
chmod 0600 "${R47}/etc/platform/agent.env"
env_uid47="$(stat -c '%u' "${R47}/etc/platform/agent.env" 2>/dev/null || stat -f '%u' "${R47}/etc/platform/agent.env")"
if [[ "$env_uid47" -eq 0 ]]; then
  wrong_uid47=1
else
  wrong_uid47=0
fi
[[ "$wrong_uid47" != "$env_uid47" ]] || {
  echo "FAIL: could not select UID distinct from fixture owner ${env_uid47}" >&2
  exit 1
}
set +e
out47="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
    PLATFORM_AGENT_FIXTURE_ASSUME_ENV_UID="$wrong_uid47" \
    PLATFORM_AGENT_ROOT="$R47" \
    PLATFORM_AGENT_PACKAGE_TOOLS="${R47}/private-tools" \
    PLATFORM_AGENT_MOCK_STATE="${R47}/mock-state" \
    /bin/bash "$HELPER_SRC" postinst configure 2>&1)"
rc47=$?
set -e
[[ "$rc47" -eq 78 ]] || {
  echo "FAIL: wrong owner expected rc=78 got ${rc47} (file_uid=${env_uid47} assume_uid=${wrong_uid47})" >&2
  printf '%s\n' "$out47" >&2
  exit 1
}
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_ENV_OWNER' "$out47" 'ENV_OWNER'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out47" \
  'POSTINST_OK despite ENV_OWNER'
echo "CASE47_ENV_WRONG_OWNER_REFUSED_OK file_uid=${env_uid47} assume_uid=${wrong_uid47}"

# --- Case 47b: owner-matches positive control (assume UID equals actual file UID) ---
R47b="$(new_root root-env-owner-match)"
install_mocks "${R47b}/private-tools"
mkdir -p "${R47b}/mock-state" "${R47b}/etc/platform"
chmod 0755 "${R47b}/etc" "${R47b}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R47b}/etc/platform/agent.env"
chmod 0600 "${R47b}/etc/platform/agent.env"
env_uid47b="$(stat -c '%u' "${R47b}/etc/platform/agent.env" 2>/dev/null || stat -f '%u' "${R47b}/etc/platform/agent.env")"
set +e
out47b="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
    PLATFORM_AGENT_FIXTURE_ASSUME_ENV_UID="$env_uid47b" \
    PLATFORM_AGENT_ROOT="$R47b" \
    PLATFORM_AGENT_PACKAGE_TOOLS="${R47b}/private-tools" \
    PLATFORM_AGENT_MOCK_STATE="${R47b}/mock-state" \
    /bin/bash "$HELPER_SRC" postinst configure 2>&1)"
rc47b=$?
set -e
[[ "$rc47b" -eq 0 ]] || {
  echo "FAIL: owner-match positive expected rc=0 got ${rc47b} (file_uid=${env_uid47b})" >&2
  printf '%s\n' "$out47b" >&2
  exit 1
}
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out47b" 'owner-match POSTINST_OK'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_ENV_OWNER' "$out47b" \
  'ENV_OWNER despite matching owner assume'
echo "CASE47B_ENV_OWNER_MATCH_ACCEPTED_OK file_uid=${env_uid47b}"

# --- Case 48: tool/root override without FIXTURE_MODE refused on source helper ---
R48="$(new_root root-override-no-fixture)"
install_mocks "${R48}/private-tools"
mkdir -p "${R48}/mock-state"
set +e
out48="$(env PLATFORM_AGENT_ROOT="$R48" \
    PLATFORM_AGENT_PACKAGE_TOOLS="${R48}/private-tools" \
    PLATFORM_AGENT_MOCK_STATE="${R48}/mock-state" \
    /bin/bash "$HELPER_SRC" postinst configure 2>&1)"
rc48=$?
set -e
[[ "$rc48" -eq 78 ]] || { echo "FAIL: override without fixture mode expected rc=78 got ${rc48}" >&2; printf '%s\n' "$out48" >&2; exit 1; }
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_FIXTURE_OVERRIDE_DENIED' "$out48" \
  'FIXTURE_OVERRIDE_DENIED'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out48" \
  'POSTINST_OK despite fixture override refusal'
[[ ! -e "${R48}/mock-state/boundary-state.json" ]] || {
  echo "FAIL: Case48 invoked mocked tools despite fixture override refusal" >&2
  cat "${R48}/mock-state/boundary-state.json" >&2
  exit 1
}
echo "CASE48_OVERRIDE_WITHOUT_FIXTURE_MODE_REFUSED_OK"

# --- Case 49: native DEB hooks refuse hostile tool-path override even with FIXTURE_MODE ---
R49="$(new_root root-native-hook-override)"
install_mocks "${R49}/private-tools"
mkdir -p "${R49}/mock-state"
set +e
out49="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
    PLATFORM_AGENT_ROOT="$R49" \
    PLATFORM_AGENT_PACKAGE_TOOLS="${R49}/private-tools" \
    PLATFORM_AGENT_MOCK_STATE="${R49}/mock-state" \
    /bin/bash "${HOOK_DIR}/postinst" configure 2>&1)"
rc49=$?
set -e
[[ "$rc49" -eq 78 ]] || { echo "FAIL: native hook override expected rc=78 got ${rc49}" >&2; printf '%s\n' "$out49" >&2; exit 1; }
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_FIXTURE_OVERRIDE_DENIED' "$out49" \
  'native hook FIXTURE_OVERRIDE_DENIED'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out49" \
  'native hook POSTINST_OK despite override refusal'
# Native embed refuses before any mocked tool runs; state file must remain absent.
if [[ -e "${R49}/mock-state/boundary-state.json" ]]; then
  echo "FAIL: native hook executed mocked tools despite override refusal" >&2
  cat "${R49}/mock-state/boundary-state.json" >&2
  exit 1
fi
echo "CASE49_NATIVE_HOOK_TOOL_OVERRIDE_REFUSED_OK"

# Direct packaged-helper override refusal (same native embed marker path as hooks).
R49h="$(new_root root-packaged-helper-override)"
install_mocks "${R49h}/private-tools"
mkdir -p "${R49h}/mock-state"
set +e
out49h="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
    PLATFORM_AGENT_ROOT="$R49h" \
    PLATFORM_AGENT_PACKAGE_TOOLS="${R49h}/private-tools" \
    PLATFORM_AGENT_MOCK_STATE="${R49h}/mock-state" \
    /bin/bash "$PACKAGED_HELPER" postinst configure 2>&1)"
rc49h=$?
set -e
[[ "$rc49h" -eq 78 ]] || {
  echo "FAIL: packaged helper override expected rc=78 got ${rc49h}" >&2
  printf '%s\n' "$out49h" >&2
  exit 1
}
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_FIXTURE_OVERRIDE_DENIED' "$out49h" \
  'packaged helper FIXTURE_OVERRIDE_DENIED'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out49h" \
  'packaged helper POSTINST_OK despite override refusal'
if [[ -e "${R49h}/mock-state/boundary-state.json" ]]; then
  echo "FAIL: packaged helper executed mocked tools despite override refusal" >&2
  exit 1
fi
echo "CASE49H_PACKAGED_HELPER_OVERRIDE_REFUSED_OK"

# --- Case 50: fixture positive — mode-safe root-owned-shaped env still stages ---
R50="$(new_root root-fixture-env-positive)"
install_mocks "${R50}/private-tools"
mkdir -p "${R50}/mock-state" "${R50}/etc/platform"
chmod 0755 "${R50}/etc" "${R50}/etc/platform"
printf 'PLATFORM_AGENT_SENSOR_URL=https://sensor.example.invalid:8443\n' > "${R50}/etc/platform/agent.env"
chmod 0600 "${R50}/etc/platform/agent.env"
run_hook "$R50" postinst configure | tee "${WORKDIR}/c50-postinst.txt"
grep -qF 'PLATFORM_AGENT_PACKAGE_STATE=STAGED_INACTIVE' "${WORKDIR}/c50-postinst.txt"
grep -qF 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "${WORKDIR}/c50-postinst.txt"
echo "CASE50_FIXTURE_ENV_POSITIVE_OK"

# --- Case 51: isolated native validate_existing_directory_node (fakeroot) ---
# Independent finding: UID65534/0750 leaf with require_owner must not be rejected as
# non-root ancestor; root-owned control remains admitted. No host package install.
FUNCS51="$(mktemp "${WORKDIR}/lifecycle-funcs.XXXXXX")"
strip_lifecycle_main "$HELPER_SRC" "$FUNCS51"
ISO51="$(mktemp -d "${WORKDIR}/iso-native-dir.XXXXXX")"
SVC_UID51=65534
set +e
SVC_PASSWD51="$(/usr/bin/getent passwd "$SVC_UID51")"
rc_passwd51=$?
SVC_GROUPENT51="$(/usr/bin/getent group "$SVC_UID51")"
rc_group51=$?
set -e
if [[ "$rc_passwd51" -ne 0 || -z "$SVC_PASSWD51" ]]; then
  echo "FAIL: Case51 getent passwd ${SVC_UID51} failed rc=${rc_passwd51} (NSS lookup error or missing entry)" >&2
  exit 1
fi
if [[ "$rc_group51" -ne 0 || -z "$SVC_GROUPENT51" ]]; then
  echo "FAIL: Case51 getent group ${SVC_UID51} failed rc=${rc_group51} (NSS lookup error or missing entry)" >&2
  exit 1
fi
SVC_USER51="$(printf '%s\n' "$SVC_PASSWD51" | awk -F: '{print $1; exit}')"
SVC_GROUP51="$(printf '%s\n' "$SVC_GROUPENT51" | awk -F: '{print $1; exit}')"
[[ -n "$SVC_USER51" && -n "$SVC_GROUP51" ]] || {
  echo "FAIL: cannot parse passwd/group names for uid/gid ${SVC_UID51} passwd='${SVC_PASSWD51}' group='${SVC_GROUPENT51}'" >&2
  exit 1
}
OWNER_SPEC51="${SVC_USER51}:${SVC_GROUP51}"
# Single fakeroot session preserves fake ownership; negatives write isolated diag files.
set +e
fakeroot env OWNER_SPEC51="$OWNER_SPEC51" bash -c '
set -euo pipefail
source "'"$FUNCS51"'"
_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1
mkdir -p "'"$ISO51"'/rootleaf" "'"$ISO51"'/svcleaf" "'"$ISO51"'/wrongleaf"
chmod 0750 "'"$ISO51"'/rootleaf" "'"$ISO51"'/svcleaf" "'"$ISO51"'/wrongleaf"
chown 0:0 "'"$ISO51"'/rootleaf"
chown '"$SVC_UID51"':'"$SVC_UID51"' "'"$ISO51"'/svcleaf"
chown 12345:12345 "'"$ISO51"'/wrongleaf"
# CONTROL: root-owned leaf with root:root
validate_existing_directory_node "/opt/platform/agent" "'"$ISO51"'/rootleaf" "0755" "root:root"
# POSITIVE: service-owned leaf matching resolved NSS names for '"$SVC_UID51"'
validate_existing_directory_node "/etc/platform/agent" "'"$ISO51"'/svcleaf" "0750" "$OWNER_SPEC51"
echo "CASE51_ISOLATED_NATIVE_LEAF_OWNER_OK fakeroot owner=$OWNER_SPEC51"
# NEGATIVE A: wrong UID/GID -> PATH_OWNER (isolated stderr)
set +e
( validate_existing_directory_node "/etc/platform/agent" "'"$ISO51"'/wrongleaf" "0750" "$OWNER_SPEC51"; exit $? ) \
  >"'"${WORKDIR}"'/c51-wrong.out" 2>"'"${WORKDIR}"'/c51-wrong.err"
rc_wrong=$?
set -e
[[ "$rc_wrong" -eq 78 ]]
grep -qF "PLATFORM_AGENT_PACKAGE_PATH_OWNER" "'"${WORKDIR}"'/c51-wrong.err"
echo "CASE51A_WRONG_LEAF_OWNER_PATH_OWNER_OK"
# NEGATIVE B: service leaf as ancestor (no require_owner) -> UNSAFE_ANCESTOR
set +e
( validate_existing_directory_node "/etc/platform" "'"$ISO51"'/svcleaf"; exit $? ) \
  >"'"${WORKDIR}"'/c51-anc.out" 2>"'"${WORKDIR}"'/c51-anc.err"
rc_anc=$?
set -e
[[ "$rc_anc" -eq 78 ]]
grep -qF "PLATFORM_AGENT_PACKAGE_UNSAFE_ANCESTOR" "'"${WORKDIR}"'/c51-anc.err"
echo "CASE51B_NONROOT_ANCESTOR_UNSAFE_OK"
' 2>"${WORKDIR}/c51-control.err" | tee "${WORKDIR}/c51-isolated.out"
rc51_session=${PIPESTATUS[0]}
set -e
if [[ "$rc51_session" -ne 0 ]]; then
  echo "FAIL: Case51 fakeroot session rc=${rc51_session}" >&2
  echo "---- c51-control.err ----" >&2
  cat "${WORKDIR}/c51-control.err" >&2 || true
  echo "---- c51-isolated.out ----" >&2
  cat "${WORKDIR}/c51-isolated.out" >&2 || true
  echo "---- c51-wrong.err ----" >&2
  cat "${WORKDIR}/c51-wrong.err" >&2 || true
  echo "---- c51-anc.err ----" >&2
  cat "${WORKDIR}/c51-anc.err" >&2 || true
  exit 1
fi
grep -qF 'CASE51_ISOLATED_NATIVE_LEAF_OWNER_OK' "${WORKDIR}/c51-isolated.out"
grep -qF 'CASE51A_WRONG_LEAF_OWNER_PATH_OWNER_OK' "${WORKDIR}/c51-isolated.out"
grep -qF 'CASE51B_NONROOT_ANCESTOR_UNSAFE_OK' "${WORKDIR}/c51-isolated.out"
grep -qF 'PLATFORM_AGENT_PACKAGE_PATH_OWNER' "${WORKDIR}/c51-wrong.err"
grep -qF 'PLATFORM_AGENT_PACKAGE_UNSAFE_ANCESTOR' "${WORKDIR}/c51-anc.err"

# --- Case 52: fixture second configure/upgrade retains authorized existing state leaves ---
R52="$(new_root root-service-leaf-repeat)"
install_mocks "${R52}/private-tools"
seed_state_dirs "$R52"
seed_configured_env "$R52"
printf 'CERT_BYTES_REPEAT\n' > "${R52}/etc/platform/agent/agent.crt"
chmod 0600 "${R52}/etc/platform/agent/agent.crt"
printf 'QUEUE_BYTES_REPEAT\n' > "${R52}/var/lib/platform/agent/queue.marker"
sha_cert52="$(sha256sum "${R52}/etc/platform/agent/agent.crt" | awk '{print $1}')"
sha_q52="$(sha256sum "${R52}/var/lib/platform/agent/queue.marker" | awk '{print $1}')"
write_state "$R52" '{"calls":[],"groups":{},"users":{},"units":{"platform-agent.service":{"active":"inactive","enabled":"disabled"}},"fail":null}'
run_hook "$R52" preinst install >/dev/null
run_hook "$R52" postinst configure >/dev/null
run_hook "$R52" postinst configure >/dev/null
run_hook "$R52" preinst upgrade "0.0.0+internal.lifecycle" >/dev/null
run_hook "$R52" postinst configure >/dev/null
test "$(sha256sum "${R52}/etc/platform/agent/agent.crt" | awk '{print $1}')" = "$sha_cert52"
test "$(sha256sum "${R52}/var/lib/platform/agent/queue.marker" | awk '{print $1}')" = "$sha_q52"
test -d "${R52}/etc/platform/agent" && test -d "${R52}/var/lib/platform/agent"
echo "CASE52_REPEAT_CONFIGURE_UPGRADE_SERVICE_LEAF_OK"

# --- Case 53: native-embed ensure_dir refuses wrong leaf owner without chown/chmod ---
# Existing ancestors are root-owned; the leaf has an unrelated UID/GID under fakeroot.
FUNCS53="$(mktemp "${WORKDIR}/lifecycle-funcs53.XXXXXX")"
strip_lifecycle_main "$HELPER_SRC" "$FUNCS53"
R53="$(new_root root-wrong-leaf-ensure)"
WRONG_LEAF_UID53=12345
PASSWD53="$(/usr/bin/getent passwd 65534)" || { echo "FAIL: /usr/bin/getent passwd 65534 failed" >&2; exit 1; }
GROUPENT53="$(/usr/bin/getent group 65534)" || { echo "FAIL: /usr/bin/getent group 65534 failed" >&2; exit 1; }
USER53="$(printf '%s\n' "$PASSWD53" | awk -F: '{print $1; exit}')"
GROUP53="$(printf '%s\n' "$GROUPENT53" | awk -F: '{print $1; exit}')"
[[ -n "$USER53" && -n "$GROUP53" ]] || { echo "FAIL: unable to resolve native Case53 owner" >&2; exit 1; }
OWNER_SPEC53="${USER53}:${GROUP53}"
STUB53="${WORKDIR}/path-stubs53"
mkdir -p "$STUB53"
STUB_LOG53="${WORKDIR}/c53-chown-chmod.log"
: > "$STUB_LOG53"
cat > "${STUB53}/chown" <<EOF
#!/bin/bash
printf 'CHOWN %s\n' "\$*" >> '${STUB_LOG53}'
exit 99
EOF
cat > "${STUB53}/chmod" <<EOF
#!/bin/bash
printf 'CHMOD %s\n' "\$*" >> '${STUB_LOG53}'
exit 99
EOF
chmod 0755 "${STUB53}/chown" "${STUB53}/chmod"
# Driver script keeps quoting simple inside the fakeroot session.
DRIVER53="${WORKDIR}/c53-ensure-driver.sh"
cat > "$DRIVER53" <<EOF
#!/bin/bash
set -euo pipefail
source '${FUNCS53}'
_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1
rooted() { printf '%s%s' "${R53}" "\$1"; }
ensure_dir "/etc/platform/agent" "0750" "${OWNER_SPEC53}"
EOF
chmod 0755 "$DRIVER53"
set +e
fakeroot env \
  R53="$R53" \
  WRONG_LEAF_UID53="$WRONG_LEAF_UID53" \
  STUB53="$STUB53" \
  OWNER_SPEC53="$OWNER_SPEC53" \
  DRIVER53="$DRIVER53" \
  WORKDIR53="$WORKDIR" \
  PATH_HOST="$PATH" \
  bash -c '
set -euo pipefail
mkdir -p "${R53}/etc/platform/agent"
chmod 0755 "${R53}/etc" "${R53}/etc/platform"
chmod 0750 "${R53}/etc/platform/agent"
chown 0:0 "${R53}/etc" "${R53}/etc/platform"
chown "${WRONG_LEAF_UID53}:${WRONG_LEAF_UID53}" "${R53}/etc/platform/agent"
leaf="${R53}/etc/platform/agent"
stat -c "%u %g %a" "$leaf" > "${WORKDIR53}/c53-leaf-before.txt"
set +e
out="$(
  env PATH="${STUB53}:${PATH_HOST}" \
    /bin/bash "${DRIVER53}" 2>&1
)"
rc=$?
set -e
printf "%s\n" "$out" > "${WORKDIR53}/c53-ensure.out"
echo "$rc" > "${WORKDIR53}/c53-ensure.rc"
stat -c "%u %g %a" "$leaf" > "${WORKDIR53}/c53-leaf-after.txt"
' 2>"${WORKDIR}/c53-fakeroot.err"
rc53_fr=$?
set -e
if [[ "$rc53_fr" -ne 0 ]]; then
  echo "FAIL: Case53 fakeroot session rc=${rc53_fr}" >&2
  cat "${WORKDIR}/c53-fakeroot.err" >&2 || true
  cat "${WORKDIR}/c53-ensure.out" >&2 || true
  exit 1
fi
rc53="$(cat "${WORKDIR}/c53-ensure.rc")"
out53="$(cat "${WORKDIR}/c53-ensure.out")"
[[ "$rc53" -eq 78 ]] || {
  echo "FAIL: wrong leaf owner expected rc=78 got ${rc53} (expected_owner=${OWNER_SPEC53} wrong_leaf_uid=${WRONG_LEAF_UID53})" >&2
  printf '%s\n' "$out53" >&2
  exit 1
}
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_PATH_OWNER' "$out53" 'PATH_OWNER for wrong leaf owner'
read -r leaf_uid53 leaf_gid53_before leaf_mode53_before < "${WORKDIR}/c53-leaf-before.txt"
read -r leaf_uid53_after leaf_gid53_after leaf_mode53_after < "${WORKDIR}/c53-leaf-after.txt"
[[ "$leaf_uid53" == "$WRONG_LEAF_UID53" ]] || {
  echo "FAIL: Case53 setup leaf uid=${leaf_uid53} want ${WRONG_LEAF_UID53}" >&2
  exit 1
}
[[ "$leaf_uid53_after" == "$leaf_uid53" && "$leaf_gid53_after" == "$leaf_gid53_before" \
  && "$leaf_mode53_after" == "$leaf_mode53_before" ]] || {
  echo "FAIL: Case53 mutated leaf ownership/mode (before uid=${leaf_uid53} gid=${leaf_gid53_before} mode=${leaf_mode53_before}; after uid=${leaf_uid53_after} gid=${leaf_gid53_after} mode=${leaf_mode53_after})" >&2
  exit 1
}
if [[ -s "$STUB_LOG53" ]]; then
  echo "FAIL: Case53 chown/chmod stub was invoked (expected no attempt):" >&2
  cat "$STUB_LOG53" >&2
  exit 1
fi
echo "CASE53_WRONG_LEAF_OWNER_REFUSED_OK leaf_uid=${leaf_uid53} expected_owner=${OWNER_SPEC53} native_embed=1 no_chown_chmod_attempt=1"

# --- Case 53b: leaf owner match/mismatch fixture controls ---
FUNCS53b="$(mktemp "${WORKDIR}/lifecycle-funcs53b.XXXXXX")"
strip_lifecycle_main "$HELPER_SRC" "$FUNCS53b"
ISO53b="$(mktemp -d "${WORKDIR}/iso-match-leaf.XXXXXX")"
mkdir -p "${ISO53b}/leaf"
chmod 0750 "${ISO53b}/leaf"
leaf_uid53b="$(stat -c '%u' "${ISO53b}/leaf" 2>/dev/null || stat -f '%u' "${ISO53b}/leaf")"
set +e
out53b="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
    PLATFORM_AGENT_FIXTURE_ASSUME_EUID="$leaf_uid53b" \
    bash -c '
set -euo pipefail
source "'"$FUNCS53b"'"
validate_existing_directory_node "/etc/platform/agent" "'"$ISO53b"'/leaf" "0750" "platform-agent:platform-agent"
' 2>&1)"
rc53b=$?
set -e
[[ "$rc53b" -eq 0 ]] || {
  echo "FAIL: leaf owner-match positive expected rc=0 got ${rc53b} (leaf_uid=${leaf_uid53b})" >&2
  printf '%s\n' "$out53b" >&2
  exit 1
}
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_PATH_OWNER' "$out53b" \
  'PATH_OWNER despite matching leaf assume euid'
echo "CASE53B_LEAF_OWNER_MATCH_ACCEPTED_OK leaf_uid=${leaf_uid53b}"

out53b_bad="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 \
    PLATFORM_AGENT_FIXTURE_ASSUME_EUID="$((leaf_uid53b + 1))" \
    bash -c '
set -euo pipefail
source "'"$FUNCS53b"'"
validate_existing_directory_node "/etc/platform/agent" "'"$ISO53b"'/leaf" "0750" "platform-agent:platform-agent"
' 2>&1)" || rc53b_bad=$?
rc53b_bad="${rc53b_bad:-0}"
[[ "$rc53b_bad" -eq 78 ]] || {
  echo "FAIL: leaf owner-mismatch fixture expected rc=78 got ${rc53b_bad}" >&2
  printf '%s\n' "$out53b_bad" >&2
  exit 1
}
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_PATH_OWNER' "$out53b_bad" \
  'PATH_OWNER for mismatching fixture euid'
echo "CASE53B_FIXTURE_OWNER_MISMATCH_REFUSED_OK"

# --- Case 54: extended ACL on credential leaf refused ---
R54="$(new_root root-acl-leaf)"
install_mocks "${R54}/private-tools"
seed_state_dirs "$R54"
mkdir -p "${R54}/mock-state"
ACL_UID54=65534
set +e
ACL_PASSWD54="$(getent passwd "$ACL_UID54")"
rc_acl54=$?
set -e
if [[ "$rc_acl54" -ne 0 || -z "$ACL_PASSWD54" ]]; then
  echo "FAIL: Case54 getent passwd ${ACL_UID54} failed rc=${rc_acl54} (portable ACL identity unavailable)" >&2
  exit 1
fi
ACL_USER54="$(printf '%s\n' "$ACL_PASSWD54" | awk -F: '{print $1; exit}')"
[[ -n "$ACL_USER54" ]] || {
  echo "FAIL: Case54 could not parse ACL identity from '${ACL_PASSWD54}'" >&2
  exit 1
}
if ! { test -d "${R54}/etc/platform/agent" && test ! -L "${R54}/etc/platform/agent"; }; then
  echo "FAIL: Case54 expected real credential leaf directory (not symlink) before setfacl" >&2
  exit 1
fi
setfacl -m "u:${ACL_USER54}:r" "${R54}/etc/platform/agent"
expect_fail_diag "$R54" postinst 'PLATFORM_AGENT_PACKAGE_UNSAFE_ACL' configure >/dev/null
if ! { test -d "${R54}/etc/platform/agent" && test ! -L "${R54}/etc/platform/agent"; }; then
  echo "FAIL: Case54 credential leaf must remain a real directory (not symlink) after ACL refusal" >&2
  exit 1
fi
echo "CASE54_ACL_LEAF_REFUSED_OK acl_user=${ACL_USER54}"

# --- Case 55: symlink / wrong-type credential leaf refused ---
R55="$(new_root root-symlink-leaf)"
install_mocks "${R55}/private-tools"
mkdir -p "${R55}/mock-state" "${R55}/etc/platform" "${R55}/var/lib/platform" "${R55}/tmp-real-cred"
chmod 0755 "${R55}/etc" "${R55}/etc/platform" "${R55}/var" "${R55}/var/lib" "${R55}/var/lib/platform"
chmod 0750 "${R55}/tmp-real-cred"
ln -s "${R55}/tmp-real-cred" "${R55}/etc/platform/agent"
expect_fail_diag "$R55" postinst 'PLATFORM_AGENT_PACKAGE_SYMLINK_REFUSED' configure >/dev/null
echo "CASE55_SYMLINK_CRED_LEAF_REFUSED_OK"

R55b="$(new_root root-file-leaf)"
install_mocks "${R55b}/private-tools"
mkdir -p "${R55b}/mock-state" "${R55b}/etc/platform" "${R55b}/var/lib/platform/agent"
chmod 0755 "${R55b}/etc" "${R55b}/etc/platform" "${R55b}/var" "${R55b}/var/lib" "${R55b}/var/lib/platform"
chmod 0750 "${R55b}/var/lib/platform/agent"
printf 'not-a-dir\n' > "${R55b}/etc/platform/agent"
chmod 0750 "${R55b}/etc/platform/agent"
expect_fail_diag "$R55b" postinst 'PLATFORM_AGENT_PACKAGE_PATH_COLLISION' configure >/dev/null
echo "CASE55B_REGULAR_FILE_CRED_LEAF_REFUSED_OK"

# --- Case 56: group-writable trusted parent refused ---
R56="$(new_root root-gw-parent)"
install_mocks "${R56}/private-tools"
mkdir -p "${R56}/mock-state" "${R56}/etc"
chmod 0775 "${R56}/etc"
expect_fail_diag "$R56" postinst 'PLATFORM_AGENT_PACKAGE_UNSAFE_ANCESTOR' configure >/dev/null
echo "CASE56_GROUP_WRITABLE_PARENT_REFUSED_OK"

# --- Case 57: native ambient layout/path overrides refused (paths stay in private root) ---
R57="$(new_root root-layout-override)"
evil_home57="${R57}/evil-home-target"
# Override value is inside the per-case private root so a late write cannot escape.
set +e
out57="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 PLATFORM_AGENT_HOME="$evil_home57" \
    /bin/bash "${HOOK_DIR}/preinst" install 2>&1)"
rc57=$?
set -e
[[ "$rc57" -eq 78 ]] || { echo "FAIL: layout override expected rc=78 got ${rc57}" >&2; printf '%s\n' "$out57" >&2; exit 1; }
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_LAYOUT_OVERRIDE_DENIED' "$out57" \
  'LAYOUT_OVERRIDE_DENIED'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_PREINST_OK' "$out57" \
  'PREINST_OK despite native layout override refusal'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "$out57"
# Refusal must not create the overridden home or any other state under R57.
if [[ -e "$evil_home57" ]]; then
  echo "FAIL: Case57 created overridden HOME path ${evil_home57}" >&2
  exit 1
fi
leftover57="$(find "$R57" -mindepth 1)" || { echo "FAIL: Case57 containment find failed" >&2; exit 1; }
[[ -z "$leftover57" ]] || {
  echo "FAIL: Case57 left escaped/created state under private root:" >&2
  printf '%s\n' "$leftover57" >&2
  exit 1
}
echo "CASE57_NATIVE_LAYOUT_OVERRIDE_REFUSED_OK"

# USER/GROUP overrides have no path payload; preinst refusal must occur before success.
set +e
out57b="$(env PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 PLATFORM_AGENT_USER=attacker PLATFORM_AGENT_GROUP=attacker \
    /bin/bash "${HOOK_DIR}/preinst" install 2>&1)"
rc57b=$?
set -e
[[ "$rc57b" -eq 78 ]] || { echo "FAIL: user override expected rc=78 got ${rc57b}" >&2; printf '%s\n' "$out57b" >&2; exit 1; }
assert_text_has_marker 'PLATFORM_AGENT_PACKAGE_LAYOUT_OVERRIDE_DENIED' "$out57b" \
  'LAYOUT_OVERRIDE_DENIED user override'
assert_text_lacks_marker 'PLATFORM_AGENT_PACKAGE_PREINST_OK' "$out57b" \
  'PREINST_OK despite native user override refusal'
echo "CASE57B_NATIVE_USER_OVERRIDE_REFUSED_OK"

# --- Case 58: fixture-mode positive configure under PLATFORM_AGENT_ROOT ---
# Proves source-helper fixture reaches POSTINST_OK with mocked tools under ROOT.
# Native ambient layout/user override refusal is Case 57/57b (not this case).
R58="$(new_root root-fixture-positive)"
install_mocks "${R58}/private-tools"
mkdir -p "${R58}/mock-state"
run_hook "$R58" postinst configure | tee "${WORKDIR}/c58-postinst.txt"
grep -qF 'PLATFORM_AGENT_PACKAGE_POSTINST_OK' "${WORKDIR}/c58-postinst.txt"
echo "CASE58_FIXTURE_POSITIVE_STAGED_OK"

echo "PASS test-maintainer-scripts.sh (MOCKED systemctl/account tools; behavioral source-helper fixtures + native DEB hook embed/override refusal + isolated fakeroot leaf-owner proof; native VM NOT_RUN; no host package install)"
echo "FIXTURE_BIN_SHA256=${FIXTURE_SHA}"
echo "DEB_PATH=${DEB}"
