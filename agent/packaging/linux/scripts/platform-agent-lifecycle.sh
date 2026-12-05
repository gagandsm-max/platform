#!/bin/bash
# Platform Linux Agent package lifecycle helpers (Issue #46 LNX-PKG-01).
# Used by generated maintainer scripts and private fixture tests.
# Fixture tool/root overrides require explicit PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1
# and are unavailable when builders inject _PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1.
# systemctl interactions under PLATFORM_AGENT_PACKAGE_TOOLS are MOCKED when that
# directory supplies tool shims; label such evidence as mocked.
set -euo pipefail

# Trusted fixed layout (package-layout.json). Native embeds pin these and refuse
# ambient path/user/group/unit overrides. Fixture mode may remap via PLATFORM_AGENT_ROOT
# and retains these defaults unless a fixture explicitly overrides before phase entry.
PLATFORM_AGENT_TRUSTED_USER="platform-agent"
PLATFORM_AGENT_TRUSTED_GROUP="platform-agent"
PLATFORM_AGENT_TRUSTED_HOME="/var/lib/platform/agent"
PLATFORM_AGENT_TRUSTED_ENV="/etc/platform/agent.env"
PLATFORM_AGENT_TRUSTED_CRED_DIR="/etc/platform/agent"
PLATFORM_AGENT_TRUSTED_OPT_DIR="/opt/platform/agent"
PLATFORM_AGENT_TRUSTED_BINARY="/opt/platform/agent/platform-agent-linux"
PLATFORM_AGENT_TRUSTED_UNIT="platform-agent.service"
PLATFORM_AGENT_TRUSTED_UNMANAGED_LEGACY="/usr/local/bin/platform-agent-linux"

PLATFORM_AGENT_USER="${PLATFORM_AGENT_USER:-$PLATFORM_AGENT_TRUSTED_USER}"
PLATFORM_AGENT_GROUP="${PLATFORM_AGENT_GROUP:-$PLATFORM_AGENT_TRUSTED_GROUP}"
PLATFORM_AGENT_HOME="${PLATFORM_AGENT_HOME:-$PLATFORM_AGENT_TRUSTED_HOME}"
PLATFORM_AGENT_ENV="${PLATFORM_AGENT_ENV:-$PLATFORM_AGENT_TRUSTED_ENV}"
PLATFORM_AGENT_CRED_DIR="${PLATFORM_AGENT_CRED_DIR:-$PLATFORM_AGENT_TRUSTED_CRED_DIR}"
PLATFORM_AGENT_OPT_DIR="${PLATFORM_AGENT_OPT_DIR:-$PLATFORM_AGENT_TRUSTED_OPT_DIR}"
PLATFORM_AGENT_BINARY="${PLATFORM_AGENT_BINARY:-$PLATFORM_AGENT_TRUSTED_BINARY}"
PLATFORM_AGENT_UNIT="${PLATFORM_AGENT_UNIT:-$PLATFORM_AGENT_TRUSTED_UNIT}"
PLATFORM_AGENT_UNMANAGED_LEGACY="${PLATFORM_AGENT_UNMANAGED_LEGACY:-$PLATFORM_AGENT_TRUSTED_UNMANAGED_LEGACY}"

die() {
  local code="$1"
  shift
  echo "PLATFORM_AGENT_PACKAGE_${code}: $*" >&2
  exit 78
}

# Native package embeds set _PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1 at build time.
# Hostile environment variables alone cannot enable fixture overrides on that path.
fixture_overrides_permitted() {
  if [[ "${_PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED:-}" == "1" ]]; then
    return 1
  fi
  [[ "${PLATFORM_AGENT_PACKAGE_FIXTURE_MODE:-}" == "1" ]]
}

refuse_fixture_override_env() {
  local name="$1"
  die FIXTURE_OVERRIDE_DENIED \
    "${name} is fixture-only; set PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1 on the source helper, never on native embeds"
}

# Must run in the main shell (not inside $(...)): die in command substitution only
# kills the subshell and would otherwise allow empty exe / wrong path fallthrough.
assert_no_hostile_fixture_overrides() {
  if [[ -n "${PLATFORM_AGENT_PACKAGE_TOOLS:-}" || -n "${PLATFORM_AGENT_ROOT:-}" ]]; then
    fixture_overrides_permitted || refuse_fixture_override_env PLATFORM_AGENT_PACKAGE_TOOLS_OR_ROOT
  fi
}

# Native embeds admit only the trusted fixed layout. Detect ambient overrides, then pin.
pin_native_layout_constants() {
  if fixture_overrides_permitted; then
    return 0
  fi
  local -a bad=()
  [[ "${PLATFORM_AGENT_USER}" == "${PLATFORM_AGENT_TRUSTED_USER}" ]] || bad+=(PLATFORM_AGENT_USER)
  [[ "${PLATFORM_AGENT_GROUP}" == "${PLATFORM_AGENT_TRUSTED_GROUP}" ]] || bad+=(PLATFORM_AGENT_GROUP)
  [[ "${PLATFORM_AGENT_HOME}" == "${PLATFORM_AGENT_TRUSTED_HOME}" ]] || bad+=(PLATFORM_AGENT_HOME)
  [[ "${PLATFORM_AGENT_ENV}" == "${PLATFORM_AGENT_TRUSTED_ENV}" ]] || bad+=(PLATFORM_AGENT_ENV)
  [[ "${PLATFORM_AGENT_CRED_DIR}" == "${PLATFORM_AGENT_TRUSTED_CRED_DIR}" ]] || bad+=(PLATFORM_AGENT_CRED_DIR)
  [[ "${PLATFORM_AGENT_OPT_DIR}" == "${PLATFORM_AGENT_TRUSTED_OPT_DIR}" ]] || bad+=(PLATFORM_AGENT_OPT_DIR)
  [[ "${PLATFORM_AGENT_BINARY}" == "${PLATFORM_AGENT_TRUSTED_BINARY}" ]] || bad+=(PLATFORM_AGENT_BINARY)
  [[ "${PLATFORM_AGENT_UNIT}" == "${PLATFORM_AGENT_TRUSTED_UNIT}" ]] || bad+=(PLATFORM_AGENT_UNIT)
  [[ "${PLATFORM_AGENT_UNMANAGED_LEGACY}" == "${PLATFORM_AGENT_TRUSTED_UNMANAGED_LEGACY}" ]] || bad+=(PLATFORM_AGENT_UNMANAGED_LEGACY)
  if ((${#bad[@]} > 0)); then
    die LAYOUT_OVERRIDE_DENIED "native embed refuses ambient layout overrides: ${bad[*]}"
  fi
  PLATFORM_AGENT_USER="${PLATFORM_AGENT_TRUSTED_USER}"
  PLATFORM_AGENT_GROUP="${PLATFORM_AGENT_TRUSTED_GROUP}"
  PLATFORM_AGENT_HOME="${PLATFORM_AGENT_TRUSTED_HOME}"
  PLATFORM_AGENT_ENV="${PLATFORM_AGENT_TRUSTED_ENV}"
  PLATFORM_AGENT_CRED_DIR="${PLATFORM_AGENT_TRUSTED_CRED_DIR}"
  PLATFORM_AGENT_OPT_DIR="${PLATFORM_AGENT_TRUSTED_OPT_DIR}"
  PLATFORM_AGENT_BINARY="${PLATFORM_AGENT_TRUSTED_BINARY}"
  PLATFORM_AGENT_UNIT="${PLATFORM_AGENT_TRUSTED_UNIT}"
  PLATFORM_AGENT_UNMANAGED_LEGACY="${PLATFORM_AGENT_TRUSTED_UNMANAGED_LEGACY}"
}

assert_phase_admission() {
  assert_no_hostile_fixture_overrides
  pin_native_layout_constants
}

rooted() {
  local p="$1"
  if [[ -n "${PLATFORM_AGENT_ROOT:-}" ]]; then
    # Admission already required via assert_no_hostile_fixture_overrides at phase entry.
    printf '%s%s' "${PLATFORM_AGENT_ROOT}" "$p"
  else
    printf '%s' "$p"
  fi
}

tool_path() {
  local name="$1"
  if [[ -n "${PLATFORM_AGENT_PACKAGE_TOOLS:-}" ]]; then
    # Admission already required via assert_no_hostile_fixture_overrides at phase entry.
    printf '%s/%s' "${PLATFORM_AGENT_PACKAGE_TOOLS}" "$name"
    return 0
  fi
  case "$name" in
    systemctl) printf '%s' /usr/bin/systemctl ;;
    getent) printf '%s' /usr/bin/getent ;;
    groupadd) printf '%s' /usr/sbin/groupadd ;;
    useradd) printf '%s' /usr/sbin/useradd ;;
    *) die TOOL_DENIED "tool not allowlisted: ${name}" ;;
  esac
}

tool() {
  local name="$1"
  shift
  local exe
  exe="$(tool_path "$name")"
  if fixture_overrides_permitted && [[ -n "${PLATFORM_AGENT_PACKAGE_TOOLS:-}" ]]; then
    [[ -x "$exe" ]] || die TOOL_MISSING "mocked tool missing: ${name}"
  fi
  "$exe" "$@"
}

is_symlink() {
  [[ -L "$(rooted "$1")" ]]
}

is_regular_file() {
  local p
  p="$(rooted "$1")"
  [[ -f "$p" && ! -L "$p" ]]
}

is_dir() {
  local p
  p="$(rooted "$1")"
  [[ -d "$p" && ! -L "$p" ]]
}

refuse_symlink_path() {
  local p="$1"
  if is_symlink "$p"; then
    die SYMLINK_REFUSED "refusing symlink at $p"
  fi
}

refuse_unmanaged_legacy() {
  local legacy
  legacy="$(rooted "${PLATFORM_AGENT_UNMANAGED_LEGACY}")"
  if [[ -e "$legacy" || -L "$legacy" ]]; then
    die UNMANAGED_USR_LOCAL \
      "unmanaged ${PLATFORM_AGENT_UNMANAGED_LEGACY} present; native package uses ${PLATFORM_AGENT_BINARY} and will not migrate/delete /usr/local installs"
  fi
}

path_mode_bits() {
  # Portable numeric mode bits (no leading encoding). Prefer GNU -c %a.
  local p="$1"
  local mode
  mode="$(stat -c '%a' "$p" 2>/dev/null || stat -f '%OLp' "$p")"
  # Strip leading zeros for octal arithmetic safety while preserving 0.
  printf '%s' "$((8#${mode}))"
}

expected_env_owner_uid() {
  # Native: root-owned only. Fixture: current euid, overridable for ENV_OWNER negatives.
  # PLATFORM_AGENT_FIXTURE_ASSUME_ENV_UID is independent of directory-ancestor euid checks.
  if fixture_overrides_permitted; then
    printf '%s' "${PLATFORM_AGENT_FIXTURE_ASSUME_ENV_UID:-$(id -u)}"
  else
    printf '%s' "0"
  fi
}

refuse_extended_acl() {
  # GNU ls prints a trailing '+' on the mode when a POSIX ACL is present.
  # Do not weaken ACLs; refuse any extended ACL on trusted package path nodes.
  local logical="$1"
  local physical="$2"
  local ls_mode
  ls_mode="$(ls -ld -- "$physical" | awk '{print $1; exit}')"
  if [[ "$ls_mode" == *+ ]]; then
    die UNSAFE_ACL "refusing extended ACL on directory at $logical"
  fi
}

resolve_owner_ugid() {
  # Resolve user:group to uid:gid via getent. Prints "uid:gid" on success.
  local spec="$1"
  local user group pent gent uid gid
  [[ "$spec" == *:* ]] || die PATH_OWNER "malformed owner spec '${spec}'"
  user="${spec%%:*}"
  group="${spec#*:}"
  [[ -n "$user" && -n "$group" && "$user" != *:* && "$group" != *:* ]] \
    || die PATH_OWNER "malformed owner spec '${spec}'"
  pent="$(tool getent passwd "$user")" || die PATH_OWNER "cannot resolve owner user '${user}'"
  gent="$(tool getent group "$group")" || die PATH_OWNER "cannot resolve owner group '${group}'"
  uid="$(printf '%s' "$pent" | awk -F: '{print $3; exit}')"
  gid="$(printf '%s' "$gent" | awk -F: '{print $3; exit}')"
  is_decimal_uint "$uid" || die PATH_OWNER "resolved uid for '${user}' is not a decimal uint"
  is_decimal_uint "$gid" || die PATH_OWNER "resolved gid for '${group}' is not a decimal uint"
  printf '%s:%s' "$uid" "$gid"
}

validate_existing_directory_node() {
  # Validate an existing path component. Never chmod/chown here.
  # Ancestors (no require_owner): trusted root-owned (native) / fixture-euid chain,
  # non-group/world-writable, no extended ACL, real directory (no symlink).
  # Authorized leaves (require_owner set): exact resolved UID/GID + mode policy;
  # service-owned credential/state leaves are admitted when they match.
  local logical="$1"
  local physical="$2"
  local require_exact_mode="${3:-}"
  local require_owner="${4:-}"

  if [[ -L "$physical" ]]; then
    die SYMLINK_REFUSED "refusing symlink at $logical"
  fi
  if [[ ! -d "$physical" ]]; then
    die PATH_COLLISION "expected directory at $logical"
  fi

  local mode_bits uid gid
  mode_bits="$(path_mode_bits "$physical")"
  uid="$(stat -c '%u' "$physical" 2>/dev/null || stat -f '%u' "$physical")"
  gid="$(stat -c '%g' "$physical" 2>/dev/null || stat -f '%g' "$physical")"

  # Refuse group/other-writable ancestors and leaves (attacker-writable exposure).
  if (( (mode_bits & 8#0022) != 0 )); then
    die UNSAFE_ANCESTOR "refusing group/other-writable directory at $logical"
  fi

  refuse_extended_acl "$logical" "$physical"

  if [[ -n "$require_owner" ]]; then
    # Authorized leaf: exact owner, not the blanket root-only ancestor rule.
    if fixture_overrides_permitted; then
      local expect_uid
      expect_uid="${PLATFORM_AGENT_FIXTURE_ASSUME_EUID:-$(id -u)}"
      if [[ "$uid" != "$expect_uid" ]]; then
        die PATH_OWNER "existing $logical owner uid=${uid} want fixture euid=${expect_uid}; refusing chown of arbitrary existing directory"
      fi
    else
      local want_ugid have_ugid
      want_ugid="$(resolve_owner_ugid "$require_owner")"
      have_ugid="${uid}:${gid}"
      if [[ "$have_ugid" != "$want_ugid" ]]; then
        die PATH_OWNER "existing $logical owner=${have_ugid} want ${want_ugid} (${require_owner}); refusing chown of arbitrary existing directory"
      fi
    fi
  else
    # Trusted non-writable ancestor chain: root-owned native / fixture euid only.
    if fixture_overrides_permitted; then
      local expect_uid
      expect_uid="${PLATFORM_AGENT_FIXTURE_ASSUME_EUID:-$(id -u)}"
      if [[ "$uid" != "$expect_uid" ]]; then
        die UNSAFE_ANCESTOR "refusing unexpected owner uid=${uid} at $logical"
      fi
    else
      if [[ "$uid" != "0" ]]; then
        die UNSAFE_ANCESTOR "refusing non-root owner uid=${uid} at $logical"
      fi
    fi
  fi

  if [[ -n "$require_exact_mode" ]]; then
    local have have_bits want_bits
    have="$(stat -c '%a' "$physical" 2>/dev/null || stat -f '%OLp' "$physical")"
    have_bits="$(path_mode_bits "$physical")"
    want_bits="$((8#${require_exact_mode}))"
    # Accept equal or more restrictive modes; refuse any extra permission bit.
    # Never chmod existing directories to "fix" a more permissive mode.
    if (( (have_bits & ~want_bits & 8#0777) != 0 )); then
      die PATH_PERMS "existing $logical mode=${have} more permissive than ${require_exact_mode}; refusing chmod of arbitrary existing directory"
    fi
  fi
}

ensure_safe_ancestors() {
  # Walk logical absolute path components. Validate every EXISTING component;
  # do not create, chmod, chown, or follow symlinks.
  # Optional \$2/\$3 apply only to the final existing leaf (service-owned dirs).
  local path="$1"
  local leaf_mode="${2:-}"
  local leaf_owner="${3:-}"
  local cur="/"
  local physical
  local IFS='/'
  # shellcheck disable=SC2086
  set -- ${path#/}
  local -a parts=("$@")
  local idx=0
  local n="${#parts[@]}"
  local part
  physical="$(rooted "$cur")"
  if [[ -e "$physical" || -L "$physical" ]]; then
    # "/" is always an ancestor (never a package leaf).
    validate_existing_directory_node "$cur" "$physical"
  fi
  for part in "${parts[@]}"; do
    idx=$((idx + 1))
    cur="${cur%/}/${part}"
    physical="$(rooted "$cur")"
    if [[ -e "$physical" || -L "$physical" ]]; then
      if [[ "$idx" -eq "$n" && ( -n "$leaf_mode" || -n "$leaf_owner" ) ]]; then
        validate_existing_directory_node "$cur" "$physical" "$leaf_mode" "$leaf_owner"
      else
        validate_existing_directory_node "$cur" "$physical"
      fi
    fi
  done
}

ensure_dir() {
  # Create missing components one level at a time. Existing nodes are validated
  # only — never chmod/chown arbitrary pre-existing directories.
  local path="$1"
  local mode="$2"
  local owner="$3"
  local cur="/"
  local target
  local IFS='/'
  # shellcheck disable=SC2086
  set -- ${path#/}
  local -a parts=("$@")
  local idx=0
  local n="${#parts[@]}"
  local part
  for part in "${parts[@]}"; do
    idx=$((idx + 1))
    cur="${cur%/}/${part}"
    target="$(rooted "$cur")"
    if [[ -e "$target" || -L "$target" ]]; then
      if [[ "$idx" -eq "$n" ]]; then
        validate_existing_directory_node "$cur" "$target" "$mode" "$owner"
      else
        validate_existing_directory_node "$cur" "$target"
      fi
      continue
    fi
    mkdir -- "$target"
    # Path-race recheck: refuse if the new node is not a real directory we created.
    if [[ -L "$target" ]]; then
      die SYMLINK_REFUSED "refusing symlink race at $cur"
    fi
    if [[ ! -d "$target" ]]; then
      die PATH_COLLISION "expected directory after mkdir at $cur"
    fi
    if [[ "$idx" -eq "$n" ]]; then
      chmod "$mode" "$target"
      if [[ -n "$owner" ]] && ! fixture_overrides_permitted; then
        chown "$owner" "$target"
      fi
      # Re-validate leaf after create (mode/owner/ACL/type); never skip.
      validate_existing_directory_node "$cur" "$target" "$mode" "$owner"
    else
      chmod 0755 "$target"
      if ! fixture_overrides_permitted; then
        chown root:root "$target"
      fi
      validate_existing_directory_node "$cur" "$target"
    fi
  done
}

is_decimal_uint() {
  # Exact unsigned decimal integer; reject empty, signs, and leading-zero ambiguity (except "0").
  [[ "$1" =~ ^[0-9]+$ ]] || return 1
  [[ "$1" == "0" || "$1" =~ ^[1-9][0-9]*$ ]] || return 1
  return 0
}

passwd_field_count() {
  local ent="$1"
  # Literal colon-delimited field count: no word-splitting and no pathname
  # expansion. Empty fields are preserved (N delimiters => N+1 fields).
  local delim="${ent//[^:]/}"
  printf '%s' "$((${#delim} + 1))"
}

lookup_group_ent() {
  # Prints the group entry on success. Returns 2 when absent. Dies on tool/malformed errors.
  local gname="$1"
  local rc=0
  local out
  out="$(tool getent group "$gname" 2>/dev/null)" && rc=0 || rc=$?
  if [[ "$rc" -eq 2 ]]; then
    return 2
  fi
  if [[ "$rc" -ne 0 ]]; then
    die IDENTITY_LOOKUP_FAILED "getent group ${gname} failed rc=${rc}"
  fi
  if [[ -z "$out" ]]; then
    die IDENTITY_LOOKUP_FAILED "getent group ${gname} returned empty success"
  fi
  # Ambiguous multi-line responses are invalid for a single key lookup.
  if [[ "$(printf '%s\n' "$out" | wc -l)" -ne 1 ]]; then
    die IDENTITY_MALFORMED "ambiguous getent group ${gname} response"
  fi
  printf '%s\n' "$out"
  return 0
}

lookup_passwd_ent() {
  local uname="$1"
  local rc=0
  local out
  out="$(tool getent passwd "$uname" 2>/dev/null)" && rc=0 || rc=$?
  if [[ "$rc" -eq 2 ]]; then
    return 2
  fi
  if [[ "$rc" -ne 0 ]]; then
    die IDENTITY_LOOKUP_FAILED "getent passwd ${uname} failed rc=${rc}"
  fi
  if [[ -z "$out" ]]; then
    die IDENTITY_LOOKUP_FAILED "getent passwd ${uname} returned empty success"
  fi
  if [[ "$(printf '%s\n' "$out" | wc -l)" -ne 1 ]]; then
    die IDENTITY_MALFORMED "ambiguous getent passwd ${uname} response"
  fi
  printf '%s\n' "$out"
  return 0
}

# Populated by validate_group_ent after a dedicated service-group record is admitted.
# Used to cross-bind the service-user primary GID; not an NSS/ACL isolation claim.
_platform_agent_validated_gid=""

validate_group_members() {
  # Dedicated group may be empty or list only the exact service user. Refuse every
  # other membership and malformed member lists. Explicit members only — does not
  # inspect supplemental groups, global NSS, or ACLs.
  local members="$1"
  [[ -z "$members" ]] && return 0
  case "$members" in
    *,,*|,*|*,)
      die IDENTITY_MALFORMED "service-group ${PLATFORM_AGENT_GROUP} member list malformed"
      ;;
  esac
  local rest="$members"
  local member
  while true; do
    if [[ "$rest" == *,* ]]; then
      member="${rest%%,*}"
      rest="${rest#*,}"
    else
      member="$rest"
      rest=""
    fi
    if [[ -z "$member" ]]; then
      die IDENTITY_MALFORMED "service-group ${PLATFORM_AGENT_GROUP} member list malformed"
    fi
    if [[ "$member" != "${PLATFORM_AGENT_USER}" ]]; then
      die IDENTITY_UNSAFE "service-group ${PLATFORM_AGENT_GROUP} admits foreign explicit member"
    fi
    [[ -n "$rest" ]] || break
  done
}

validate_group_ent() {
  local ent="$1"
  local name _pw gid members
  IFS=':' read -r name _pw gid members <<<"$ent" || die IDENTITY_MALFORMED "unable to parse group record"
  [[ "$(passwd_field_count "$ent")" -eq 4 ]] || die IDENTITY_MALFORMED "group record field count invalid: ${ent}"
  [[ "$name" == "${PLATFORM_AGENT_GROUP}" ]] || die IDENTITY_MALFORMED "group name mismatch in record: ${name}"
  is_decimal_uint "$gid" || die IDENTITY_MALFORMED "group GID not a valid decimal integer: ${gid}"
  if [[ "$gid" == "0" ]]; then
    die IDENTITY_UNSAFE "service-group ${PLATFORM_AGENT_GROUP} has GID 0"
  fi
  validate_group_members "$members"
  _platform_agent_validated_gid="$gid"
}

validate_passwd_ent() {
  local ent="$1"
  local expected_gid="${2:-${_platform_agent_validated_gid-}}"
  local name _pw uid gid _gecos home shell
  IFS=':' read -r name _pw uid gid _gecos home shell <<<"$ent" || die IDENTITY_MALFORMED "unable to parse passwd record"
  [[ "$(passwd_field_count "$ent")" -eq 7 ]] || die IDENTITY_MALFORMED "passwd record field count invalid: ${ent}"
  [[ "$name" == "${PLATFORM_AGENT_USER}" ]] || die IDENTITY_MALFORMED "passwd name mismatch in record: ${name}"
  is_decimal_uint "$uid" || die IDENTITY_MALFORMED "UID not a valid decimal integer: ${uid}"
  is_decimal_uint "$gid" || die IDENTITY_MALFORMED "primary GID not a valid decimal integer: ${gid}"
  if [[ "$uid" == "0" ]]; then
    die IDENTITY_UNSAFE "account ${PLATFORM_AGENT_USER} has UID 0"
  fi
  if [[ "$gid" == "0" ]]; then
    die IDENTITY_UNSAFE "account ${PLATFORM_AGENT_USER} has primary GID 0"
  fi
  is_decimal_uint "$expected_gid" || die IDENTITY_MALFORMED \
    "dedicated service-group GID unavailable for primary-GID bind"
  if [[ "$expected_gid" == "0" ]]; then
    die IDENTITY_UNSAFE "dedicated service-group ${PLATFORM_AGENT_GROUP} has GID 0"
  fi
  if [[ "$gid" != "$expected_gid" ]]; then
    die IDENTITY_UNSAFE \
      "account ${PLATFORM_AGENT_USER} primary GID does not match dedicated service-group ${PLATFORM_AGENT_GROUP}"
  fi
  [[ "$home" == "${PLATFORM_AGENT_HOME}" ]] || die IDENTITY_UNSAFE "existing ${PLATFORM_AGENT_USER} home=$home want ${PLATFORM_AGENT_HOME}"
  case "$shell" in
    /usr/sbin/nologin|/sbin/nologin|/bin/false) ;;
    *) die IDENTITY_UNSAFE "existing ${PLATFORM_AGENT_USER} shell=$shell is interactive/login-capable" ;;
  esac
}

readback_group() {
  local ent rc=0
  ent="$(lookup_group_ent "${PLATFORM_AGENT_GROUP}")" && rc=0 || rc=$?
  if [[ "$rc" -eq 2 ]]; then
    die IDENTITY_READBACK_FAILED "group ${PLATFORM_AGENT_GROUP} missing after create"
  fi
  validate_group_ent "$ent"
}

readback_passwd() {
  local ent rc=0
  ent="$(lookup_passwd_ent "${PLATFORM_AGENT_USER}")" && rc=0 || rc=$?
  if [[ "$rc" -eq 2 ]]; then
    die IDENTITY_READBACK_FAILED "account ${PLATFORM_AGENT_USER} missing after create"
  fi
  validate_passwd_ent "$ent" "${_platform_agent_validated_gid}"
}

ensure_identity() {
  local gent pent rc=0

  _platform_agent_validated_gid=""
  gent="$(lookup_group_ent "${PLATFORM_AGENT_GROUP}")" && rc=0 || rc=$?
  if [[ "$rc" -eq 2 ]]; then
    tool groupadd --system "${PLATFORM_AGENT_GROUP}"
    readback_group
  else
    validate_group_ent "$gent"
  fi

  rc=0
  pent="$(lookup_passwd_ent "${PLATFORM_AGENT_USER}")" && rc=0 || rc=$?
  if [[ "$rc" -eq 2 ]]; then
    tool useradd --system \
      --gid "${PLATFORM_AGENT_GROUP}" \
      --home-dir "${PLATFORM_AGENT_HOME}" \
      --no-create-home \
      --shell /usr/sbin/nologin \
      "${PLATFORM_AGENT_USER}"
    # Fail-closed readback: re-admit group then cross-bind user primary GID.
    readback_group
    readback_passwd
  else
    validate_passwd_ent "$pent" "${_platform_agent_validated_gid}"
  fi
}

validate_operational_env_file() {
  # No-follow validation for /etc/platform/agent.env. Absence is staged-safe.
  # Never source/execute contents. Symlink/dangling/non-regular/wrong owner/mode fail closed.
  local logical="${PLATFORM_AGENT_ENV}"
  local envf
  envf="$(rooted "$logical")"
  if [[ -L "$envf" ]]; then
    die ENV_SYMLINK "refusing symlink or dangling symlink at ${logical}"
  fi
  if [[ ! -e "$envf" ]]; then
    return 1
  fi
  if [[ ! -f "$envf" ]]; then
    die ENV_TYPE "refusing non-regular ${logical}"
  fi
  local uid mode expect_uid
  uid="$(stat -c '%u' "$envf" 2>/dev/null || stat -f '%u' "$envf")"
  mode="$(stat -c '%a' "$envf" 2>/dev/null || stat -f '%OLp' "$envf")"
  expect_uid="$(expected_env_owner_uid)"
  if [[ "$uid" != "$expect_uid" ]]; then
    die ENV_OWNER "refusing ${logical} owner uid=${uid}; want uid=${expect_uid}"
  fi
  case "$mode" in
    600|400) ;;
    *) die ENV_PERMS "refusing ${logical} mode=${mode}; require 0600 or 0400" ;;
  esac
  return 0
}

operational_env_present() {
  validate_operational_env_file
}

ensure_service_manager() {
  local exe
  exe="$(tool_path systemctl)"
  if [[ ! -x "$exe" ]]; then
    die SERVICE_MANAGER_UNSUPPORTED \
      "native-systemd packaging requires an executable systemctl (${exe}); service operations unapplied"
  fi
}

daemon_reload() {
  ensure_service_manager
  tool systemctl daemon-reload || die SERVICE_DAEMON_RELOAD_FAILED "systemctl daemon-reload failed"
}

unit_enable() {
  ensure_service_manager
  tool systemctl enable "${PLATFORM_AGENT_UNIT}" \
    || die SERVICE_ENABLE_FAILED "systemctl enable ${PLATFORM_AGENT_UNIT} failed"
}

unit_disable() {
  ensure_service_manager
  tool systemctl disable "${PLATFORM_AGENT_UNIT}" \
    || die SERVICE_DISABLE_FAILED "systemctl disable ${PLATFORM_AGENT_UNIT} failed"
}

unit_stop() {
  ensure_service_manager
  tool systemctl stop "${PLATFORM_AGENT_UNIT}" \
    || die SERVICE_STOP_FAILED "systemctl stop ${PLATFORM_AGENT_UNIT} failed"
}

unit_active_state() {
  # Establish unit ActiveState explicitly. Lookup/tool failures are not "inactive".
  ensure_service_manager
  local rc=0
  local out
  out="$(tool systemctl is-active "${PLATFORM_AGENT_UNIT}" 2>/dev/null)" && rc=0 || rc=$?
  out="$(printf '%s' "$out" | tr -d '\r' | head -n1)"
  case "$rc" in
    0)
      [[ "$out" == "active" ]] || die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-active ${PLATFORM_AGENT_UNIT} rc=0 but state='${out}'"
      printf '%s\n' "active"
      ;;
    3)
      case "$out" in
        inactive|failed|activating|deactivating|maintenance|reloading)
          printf '%s\n' "$out"
          ;;
        "")
          die SERVICE_STATE_QUERY_FAILED \
            "systemctl is-active ${PLATFORM_AGENT_UNIT} rc=3 with empty state"
          ;;
        *)
          die SERVICE_STATE_QUERY_FAILED \
            "systemctl is-active ${PLATFORM_AGENT_UNIT} rc=3 with unexpected state='${out}'"
          ;;
      esac
      ;;
    *)
      die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-active ${PLATFORM_AGENT_UNIT} failed rc=${rc} state='${out}'"
      ;;
  esac
}

unit_enable_state() {
  # systemd is-enabled is the sole package activation authority. Status word AND
  # exit code must both match the supported systemd contract; inconsistent pairs
  # fail closed. Exit code alone is insufficient (enabled-runtime also returns 0).
  # Contract (systemctl is-enabled): enabled/enabled-runtime => 0;
  # disabled/masked/masked-runtime/linked/linked-runtime => non-zero.
  ensure_service_manager
  local rc=0
  local out
  out="$(tool systemctl is-enabled "${PLATFORM_AGENT_UNIT}" 2>/dev/null)" && rc=0 || rc=$?
  out="$(printf '%s' "$out" | tr -d '\r' | head -n1)"
  case "$out" in
    enabled)
      [[ "$rc" -eq 0 ]] || die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} state=enabled but rc=${rc}"
      printf '%s\n' "enabled"
      ;;
    disabled)
      [[ "$rc" -ne 0 ]] || die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} state=disabled but rc=0 (inconsistent)"
      printf '%s\n' "disabled"
      ;;
    masked|masked-runtime)
      [[ "$rc" -ne 0 ]] || die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} state=${out} but rc=0 (inconsistent)"
      printf '%s\n' "masked"
      ;;
    enabled-runtime)
      [[ "$rc" -eq 0 ]] || die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} state=enabled-runtime but rc=${rc}"
      # Runtime-only enablement is not boot activation authority.
      printf '%s\n' "runtime-only"
      ;;
    linked|linked-runtime)
      [[ "$rc" -ne 0 ]] || die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} state=${out} but rc=0 (inconsistent)"
      # Linked availability is not boot activation authority.
      printf '%s\n' "runtime-only"
      ;;
    "")
      die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} rc=${rc} with empty state"
      ;;
    *)
      die SERVICE_STATE_QUERY_FAILED \
        "systemctl is-enabled ${PLATFORM_AGENT_UNIT} unexpected state='${out}' rc=${rc}"
      ;;
  esac
}

unit_try_restart_if_safe() {
  # Controlled try-restart only for verified boot-enabled + active units with a
  # mode-safe operational env already validated by the caller. Never start,
  # never restart disabled-active / masked / maintenance / unknown.
  operational_env_present || return 0
  local state
  state="$(unit_active_state)"
  case "$state" in
    active)
      tool systemctl try-restart "${PLATFORM_AGENT_UNIT}" \
        || die SERVICE_RESTART_FAILED "systemctl try-restart ${PLATFORM_AGENT_UNIT} failed"
      ;;
    inactive|failed|activating|deactivating|maintenance|reloading)
      # Preserve non-steady or inactive runtime; do not invent a start.
      ;;
    *)
      die SERVICE_STATE_QUERY_FAILED \
        "refusing try-restart for unexpected ActiveState='${state}'"
      ;;
  esac
}

emit_activation_hint() {
  echo "PLATFORM_AGENT_PACKAGE_HINT: staged/package configure never enables; authorized activation is explicit: systemctl enable --now ${PLATFORM_AGENT_UNIT} (after ${PLATFORM_AGENT_ENV} mode 0600/0400 with Sensor URL and cert path references). Env/URL alone is not activation authority."
}

preinst() {
  local action="${1:-}"
  assert_phase_admission
  refuse_unmanaged_legacy
  # Trusted root-owned ancestors; exact authorized leaf owner/mode when present
  # (repeat configure/upgrade must retain platform-agent credential/state dirs).
  ensure_safe_ancestors "${PLATFORM_AGENT_OPT_DIR}" 0755 "root:root"
  ensure_safe_ancestors "${PLATFORM_AGENT_HOME}" 0750 "${PLATFORM_AGENT_USER}:${PLATFORM_AGENT_GROUP}"
  ensure_safe_ancestors "${PLATFORM_AGENT_CRED_DIR}" 0750 "${PLATFORM_AGENT_USER}:${PLATFORM_AGENT_GROUP}"
  if is_symlink "${PLATFORM_AGENT_OPT_DIR}" || is_symlink "${PLATFORM_AGENT_BINARY}"; then
    die SYMLINK_REFUSED "refusing packaged path that is a symlink"
  fi
  if [[ -e "$(rooted "${PLATFORM_AGENT_BINARY}")" && ! -f "$(rooted "${PLATFORM_AGENT_BINARY}")" ]]; then
    die PATH_COLLISION "binary path exists and is not a regular file"
  fi
  # Upgrade path: existing ownership of state must remain safe.
  if [[ "$action" == "upgrade" || "$action" == "abort-upgrade" ]]; then
    if is_dir "${PLATFORM_AGENT_HOME}"; then
      refuse_symlink_path "${PLATFORM_AGENT_HOME}"
    fi
  fi
  echo "PLATFORM_AGENT_PACKAGE_PREINST_OK action=${action:-install}"
}

postinst() {
  local action="${1:-}"
  assert_phase_admission
  ensure_identity
  ensure_dir /opt/platform 0755 ""
  ensure_dir "${PLATFORM_AGENT_OPT_DIR}" 0755 "root:root"
  ensure_dir /etc/platform 0755 "root:root"
  ensure_dir "${PLATFORM_AGENT_CRED_DIR}" 0750 "${PLATFORM_AGENT_USER}:${PLATFORM_AGENT_GROUP}"
  ensure_dir "${PLATFORM_AGENT_HOME}" 0750 "${PLATFORM_AGENT_USER}:${PLATFORM_AGENT_GROUP}"
  # Never fabricate agent.env, certificates, tenant/agent IDs, or enable eBPF.
  # Never source/execute env contents; mode/owner/type-safe presence is configuration
  # safety only, never activation authority (Platform_15 §4.3.1 / Platform_16 §§3–4).
  validate_operational_env_file || true
  daemon_reload
  # configure/upgrade/abort must not enable/start/unmask or disable/re-enable.
  # Preserve intentional maintenance/disablement, masked, runtime-only, and
  # existing enabled inactive/active units. systemd is-enabled is authoritative.
  local enable_state
  enable_state="$(unit_enable_state)"
  case "$enable_state" in
    enabled)
      case "$action" in
        configure|abort-upgrade|abort-remove)
          unit_try_restart_if_safe
          ;;
      esac
      echo "PLATFORM_AGENT_PACKAGE_STATE=ENABLED_PRESERVED"
      ;;
    disabled)
      # Preserve intentional disablement: never enable/start/restart.
      # Claim STAGED_INACTIVE only when ActiveState is directly verified inactive;
      # otherwise report DISABLED_PRESERVED (e.g. disabled-but-still-active).
      local active_state
      active_state="$(unit_active_state)"
      case "$active_state" in
        inactive)
          echo "PLATFORM_AGENT_PACKAGE_STATE=STAGED_INACTIVE"
          ;;
        *)
          echo "PLATFORM_AGENT_PACKAGE_STATE=DISABLED_PRESERVED"
          ;;
      esac
      emit_activation_hint
      ;;
    masked)
      echo "PLATFORM_AGENT_PACKAGE_STATE=MASKED_PRESERVED"
      ;;
    runtime-only)
      echo "PLATFORM_AGENT_PACKAGE_STATE=RUNTIME_ONLY_PRESERVED"
      emit_activation_hint
      ;;
    *)
      die SERVICE_STATE_QUERY_FAILED "unhandled enable state '${enable_state}'"
      ;;
  esac
  echo "PLATFORM_AGENT_PACKAGE_POSTINST_OK action=${action:-configure} eBPF=not_enabled_by_package signing=UNSIGNED_INTERNAL_ONLY"
}

prerm() {
  local action="${1:-}"
  assert_phase_admission
  case "$action" in
    remove)
      unit_stop
      unit_disable
      ;;
    upgrade|deconfigure|failed-upgrade)
      # Keep unit enabled across upgrade; stop briefly only when needed by dpkg replace.
      ;;
  esac
  echo "PLATFORM_AGENT_PACKAGE_PRERM_OK action=${action:-}"
}

postrm() {
  local action="${1:-}"
  assert_phase_admission
  case "$action" in
    remove|abort-install|abort-upgrade)
      # Best-effort reload after unit file removal; never claim service readiness here.
      if [[ -x "$(tool_path systemctl)" ]]; then
        tool systemctl daemon-reload || true
      fi
      echo "PLATFORM_AGENT_PACKAGE_STATE_PRESERVED paths=${PLATFORM_AGENT_ENV},${PLATFORM_AGENT_CRED_DIR},${PLATFORM_AGENT_HOME}"
      ;;
    purge)
      # Keep on stdout so operators/fixtures observe the refuse marker in logs.
      echo "PLATFORM_AGENT_PACKAGE_PURGE_REFUSED: customer state/config/identity/spool are not deleted by package purge; use a separately audited operator procedure"
      if [[ -x "$(tool_path systemctl)" ]]; then
        tool systemctl daemon-reload || true
      fi
      # Exit 0 so dpkg can finish removing package metadata; state remains.
      ;;
  esac
  echo "PLATFORM_AGENT_PACKAGE_POSTRM_OK action=${action:-}"
}

usage() {
  cat <<'EOF'
Usage: platform-agent-lifecycle.sh <preinst|postinst|prerm|postrm> [dpkg-args...]
Private fixture mode (source helper only): PLATFORM_AGENT_PACKAGE_FIXTURE_MODE=1
  with PLATFORM_AGENT_ROOT and PLATFORM_AGENT_PACKAGE_TOOLS.
Native embeds set _PLATFORM_AGENT_LIFECYCLE_NATIVE_EMBED=1 and refuse fixture
  tool/root overrides and ambient user/group/path/unit/binary/home/env/legacy overrides.
Authorized service-owned credential/state leaves (exact UID/GID/mode) are admitted on
  repeat configure/upgrade; trusted ancestors remain root-owned and non-writable.
EOF
}

main() {
  local phase="${1:-}"
  shift || true
  case "$phase" in
    preinst) preinst "${1:-}" ;;
    postinst) postinst "${1:-}" ;;
    prerm) prerm "${1:-}" ;;
    postrm) postrm "${1:-}" ;;
    -h|--help|help) usage ;;
    *) die USAGE "unknown phase: ${phase:-}" ;;
  esac
}

main "$@"
