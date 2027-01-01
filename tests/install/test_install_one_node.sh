#!/usr/bin/env bash
# Prepare-only checks for the one-node install script. Does not start containers.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="${ROOT_DIR}/scripts/install-one-node.sh"
WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

bash -n "$SCRIPT"

PLATFORM_INSTALL_ROOT="$WORKDIR/install" \
PLATFORM_INSTALL_PREPARE_ONLY=1 \
PLATFORM_INSTALL_TEST=1 \
PLATFORM_UI_HOST_PORT=443 \
  bash "$SCRIPT" > "${WORKDIR}/first.log"

grep -q 'Prepare-only finished' "${WORKDIR}/first.log" || fail "prepare-only did not finish"
grep -E 'platform_dev_|change_in_prod|poc-lab-override-before-up' "${WORKDIR}/install/install.env" && fail "development default present"
grep -q 'PLATFORM_ENV=production' "${WORKDIR}/install/install.env" || fail "production env missing"
test -f "${WORKDIR}/install/secrets/secret.key" || fail "sealing key missing"
mode="$(stat -c '%a' "${WORKDIR}/install/secrets/secret.key")"
test "$mode" = "400" || fail "sealing key mode is ${mode}"
test -f "${WORKDIR}/install/certs/ca.crt" || fail "CA missing"
test -f "${WORKDIR}/install/ui/oidc-config.json" || fail "OIDC config missing"
grep -q 'https://127.0.0.1:443/oidc/callback' "${WORKDIR}/install/ui/oidc-config.json" || fail "loopback redirect missing"
grep -q 'listen 443 ssl' "${WORKDIR}/install/ui/nginx.conf" || fail "HTTPS listener missing"
grep -q 'listen 80' "${WORKDIR}/install/ui/nginx.conf" && fail "port 80 listener present"
grep -q 'administrator' "${WORKDIR}/install/keycloak-realm.json" || fail "administrator missing"
python3 - "${WORKDIR}/install/keycloak-realm.json" "${WORKDIR}/install/admin/password" <<'PY'
import json, sys
realm = json.load(open(sys.argv[1], encoding="utf-8"))
password = open(sys.argv[2], encoding="utf-8").read().strip()
users = realm["users"]
assert users[0]["username"] == "administrator"
assert users[0]["credentials"][0]["value"] == password
assert "platform_dev_" not in password
assert len(password) >= 24
PY
grep -q 'platform-keycloak' "${WORKDIR}/install/admin/directory.sql" || fail "administrator directory seed missing"
python3 - "${WORKDIR}/install/admin/directory.sql" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()
bindings = {
    "tenant.read": "TENANT",
    "tenant.update": "TENANT",
    "site.read": "SITE",
    "site.create": "SITE",
    "site.update": "SITE",
    "group.read": "GROUP",
    "group.create": "GROUP",
    "group.update": "GROUP",
    "tag.read": "TAG",
    "tag.create": "TAG",
    "entity.read": "ENTITY",
    "entity.create": "ENTITY",
    "entity.update": "ENTITY",
    "entity.identifier.read": "ENTITY",
    "entity.identifier.create": "ENTITY",
    "entity.identifier.remove": "ENTITY_IDENTIFIER",
    "entity.group.read": "ENTITY",
    "entity.group.assign": "ENTITY",
    "entity.group.remove": "ENTITY",
    "entity.tag.read": "ENTITY",
    "entity.tag.assign": "ENTITY",
    "entity.tag.remove": "ENTITY",
    "credential.use": "CREDENTIAL",
    "credential.edit": "CREDENTIAL",
    "alerts.read": "TENANT",
    "ncm.read": "TENANT",
    "ncm.backup": "TENANT",
    "capability_pack.read": "TENANT",
    "capability_pack.manage": "TENANT",
}
found = dict(re.findall(r"\('([a-z0-9_.]+)', '([A-Z_]+)'\)", text))
missing = [name for name in bindings if found.get(name) != bindings[name]]
if missing:
    raise SystemExit("administrator grants do not match permission resource bindings: " + ", ".join(missing))
PY
grep -q 'prepare_runtime_ownership' "${ROOT_DIR}/scripts/install-one-node.sh" || fail "Keycloak file ownership step missing"
grep -q 'javax.net.ssl.trustStore=/certs/core-truststore.p12' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "Core trust store entrypoint missing"
grep -q 'PLATFORM_INSTALL_SECRET_KEY=' "${WORKDIR}/install/install.env" || fail "secret key path missing"
grep -q 'core-standby' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "standby key mount missing"
grep -q '/run/platform/secret.key:ro' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "read-only key mount missing"

key_before="$(sha256sum "${WORKDIR}/install/secrets/secret.key" | awk '{print $1}')"
env_before="$(sha256sum "${WORKDIR}/install/install.env" | awk '{print $1}')"
cert_before="$(sha256sum "${WORKDIR}/install/certs/ca.crt" | awk '{print $1}')"
pass_before="$(sha256sum "${WORKDIR}/install/admin/password" | awk '{print $1}')"

PLATFORM_INSTALL_ROOT="$WORKDIR/install" \
PLATFORM_INSTALL_PREPARE_ONLY=1 \
PLATFORM_INSTALL_TEST=1 \
  bash "$SCRIPT" > "${WORKDIR}/second.log"

grep -q 'Keeping passwords, certificates and the sealing key' "${WORKDIR}/second.log" || fail "second run did not keep existing material"
test "$(sha256sum "${WORKDIR}/install/secrets/secret.key" | awk '{print $1}')" = "$key_before" || fail "sealing key changed"
test "$(sha256sum "${WORKDIR}/install/install.env" | awk '{print $1}')" = "$env_before" || fail "passwords changed"
test "$(sha256sum "${WORKDIR}/install/certs/ca.crt" | awk '{print $1}')" = "$cert_before" || fail "certificate changed"
test "$(sha256sum "${WORKDIR}/install/admin/password" | awk '{print $1}')" = "$pass_before" || fail "administrator password changed"

rm -f "${WORKDIR}/install/state"
if PLATFORM_INSTALL_ROOT="$WORKDIR/install" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 bash "$SCRIPT" > "${WORKDIR}/partial.log" 2>&1; then
  fail "partial install state was accepted"
fi
grep -q 'incomplete' "${WORKDIR}/partial.log" || fail "partial state did not fail closed"

grep -q 'Backup and restore' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits backup and restore"
grep -q 'Upgrade' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits upgrade"

if command -v docker >/dev/null 2>&1; then
  set -a
  # shellcheck disable=SC1091
  source "${WORKDIR}/install/install.env"
  set +a
  docker compose -p platform-install-configcheck --env-file "${WORKDIR}/install/install.env" \
    -f "${ROOT_DIR}/compose.yaml" -f "${ROOT_DIR}/deploy/install/compose.install.yaml" config \
    > "${WORKDIR}/rendered.yaml"
  if grep -E 'platform_dev_|change_in_prod|poc-lab-override-before-up' "${WORKDIR}/rendered.yaml" >/dev/null; then
    fail "rendered install compose still contains a development default"
  fi
  grep -q 'platform-install-core' "${WORKDIR}/rendered.yaml" || fail "install core name missing"
fi

printf 'PASS: one-node install prepare-only checks\n'
