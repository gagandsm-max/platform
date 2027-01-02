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
grep -q '^VITE_DEMO_MODE=true$' "${WORKDIR}/install/install.env" || fail "installed UI demo mode flag missing"
test -f "${WORKDIR}/install/secrets/secret.key" || fail "sealing key missing"
mode="$(stat -c '%a' "${WORKDIR}/install/secrets/secret.key")"
test "$mode" = "400" || fail "sealing key mode is ${mode}"
test -f "${WORKDIR}/install/certs/ca.crt" || fail "CA missing"
test -f "${WORKDIR}/install/ui/oidc-config.json" || fail "OIDC config missing"
grep -q 'https://127.0.0.1/oidc/callback' "${WORKDIR}/install/ui/oidc-config.json" || fail "default-port loopback redirect without :443 missing"
grep -q 'https://127.0.0.1:443' "${WORKDIR}/install/ui/oidc-config.json" && fail "oidc-config.json includes :443 on default port"
grep -q 'https://127.0.0.1:443' "${WORKDIR}/install/keycloak-realm.json" && fail "keycloak-realm.json includes :443 on default port"
grep -q 'https://127.0.0.1:443' "${WORKDIR}/install/ui/nginx.conf" && fail "nginx.conf includes :443 on default port"
python3 - "${WORKDIR}/install/keycloak-realm.json" <<'PY'
import json, sys
realm = json.load(open(sys.argv[1], encoding="utf-8"))
client = realm["clients"][0]
assert client["webOrigins"] == ["https://127.0.0.1"], client["webOrigins"]
assert client["redirectUris"] == ["https://127.0.0.1/oidc/callback"], client["redirectUris"]
assert client["attributes"]["post.logout.redirect.uris"] == "https://127.0.0.1/", client["attributes"]
PY
grep -q 'listen 443 ssl' "${WORKDIR}/install/ui/nginx.conf" || fail "HTTPS listener missing"
grep -q 'listen 80' "${WORKDIR}/install/ui/nginx.conf" && fail "port 80 listener present"
python3 - "${WORKDIR}/install/ui/nginx.conf" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()
match = re.search(r"location\s+\^~\s+/api/v1/sensor/\s*\{\s*return\s+404;\s*\}", text)
if not match:
    raise SystemExit("installed nginx.conf does not block /api/v1/sensor/ with 404")
PY
grep -q 'administrator' "${WORKDIR}/install/keycloak-realm.json" || fail "administrator missing"
python3 - "${WORKDIR}/install/keycloak-realm.json" "${WORKDIR}/install/admin/password" <<'PY'
import json, sys
realm = json.load(open(sys.argv[1], encoding="utf-8"))
password = open(sys.argv[2], encoding="utf-8").read().strip()
users = realm["users"]
assert users[0]["username"] == "administrator"
assert users[0]["enabled"] is True
assert users[0]["emailVerified"] is True
assert users[0]["firstName"] == "Platform"
assert users[0]["lastName"] == "Administrator"
assert users[0]["email"] == "administrator@example.invalid"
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
    "flow.read": "TENANT",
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
grep -q 'ui_host=127.0.0.1' "${WORKDIR}/install/state" || fail "default UI host is not loopback"
openssl x509 -in "${WORKDIR}/install/certs/ui.crt" -noout -ext subjectAltName | grep -q 'IP Address:127.0.0.1' || fail "default UI certificate is missing loopback"
if grep -q 'PLATFORM_SENSOR_BOOTSTRAP_TOKEN' "${WORKDIR}/install/install.env"; then
  fail "install env contains an enrollment token"
fi
test ! -e "${WORKDIR}/install/certs/sensor-ca.key" || fail "default install created a Sensor enrollment CA"
if grep -q '^sensor_host=' "${WORKDIR}/install/state"; then
  fail "default install recorded a remote Sensor host"
fi
grep -q 'prepare_runtime_ownership' "${ROOT_DIR}/scripts/install-one-node.sh" || fail "Keycloak file ownership step missing"
grep -q 'chown 70:70 "${INSTALL_ROOT}/postgres/create-keycloak-db.sh" "${INSTALL_ROOT}/secrets/keycloak-db.password"' "${ROOT_DIR}/scripts/install-one-node.sh" || fail "PostgreSQL init ownership missing"
grep -q 'chmod 0500 "${INSTALL_ROOT}/postgres/create-keycloak-db.sh"' "${ROOT_DIR}/scripts/install-one-node.sh" || fail "PostgreSQL init executable mode missing"
grep -q '@/run/platform/core-java.args' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "Core argument file entrypoint missing"
grep -q 'trustStore=/certs/core-truststore.jks' "${WORKDIR}/install/core/java.args" || fail "Core JKS trust store argument missing"
grep -q 'trustStoreType=JKS' "${WORKDIR}/install/core/java.args" || fail "Core JKS trust store type missing"
grep -q 'trustStorePassword' "${WORKDIR}/install/core/java.args" && fail "trust store password still in Core java.args"
grep -q 'core-truststore.jks:/certs/core-truststore.jks:ro' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "Core JKS trust store mount missing"
grep -q 'trustStorePassword=' "${ROOT_DIR}/deploy/install/compose.install.yaml" && fail "trust store password is on the Core command line"
grep -q -- '-storepass:env CORE_TRUSTSTORE_PASSWORD' "${ROOT_DIR}/scripts/install-one-node.sh" || fail "keytool does not read the trust store password from the environment"
grep -q 'storepass "$CORE_TRUSTSTORE_PASSWORD"' "${ROOT_DIR}/scripts/install-one-node.sh" && fail "keytool still takes the trust store password on the command line"
grep -q 'PLATFORM_INSTALL_ADMIN_PASSWORD_FILE=' "${ROOT_DIR}/scripts/install-one-node.sh" || fail "realm writer does not read the administrator password from a file"
grep -q 'python3 - "${INSTALL_ROOT}/keycloak-realm.json" "$keycloak_user_id" "$admin_password"' "${ROOT_DIR}/scripts/install-one-node.sh" && fail "administrator password is passed to Python on the command line"
grep -q 'requirepass' "${ROOT_DIR}/deploy/install/compose.install.yaml" && fail "cache password is on the Valkey command line"
grep -q 'valkey-cli -a' "${ROOT_DIR}/deploy/install/compose.install.yaml" && fail "cache healthcheck puts the password on the command line"
grep -q 'KC_DB: postgres' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "Keycloak is not using PostgreSQL"
grep -q 'KC_DB: dev-file' "${ROOT_DIR}/deploy/install/compose.install.yaml" && fail "Keycloak still uses the development file database"
grep -q 'CREATE DATABASE keycloak' "${WORKDIR}/install/postgres/create-keycloak-db.sh" || fail "Keycloak database bootstrap missing"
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

for cidrs in 10.20.0.0/16 10.20.0.0/16,192.168.5.25; do
  PLATFORM_INSTALL_ROOT="$WORKDIR/install" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 \
    PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS="$cidrs" bash "$SCRIPT" > "${WORKDIR}/cidrs.log"
  test "$(grep -c '^PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS=' "${WORKDIR}/install/install.env")" = 1 || fail "internal mail range not stored once"
  grep -q "^PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS=${cidrs}$" "${WORKDIR}/install/install.env" || fail "internal mail range not updated"
done
if PLATFORM_INSTALL_ROOT="$WORKDIR/install" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 \
  PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS='10.0.0.0/8 $(id)' bash "$SCRIPT" > "${WORKDIR}/cidrs-bad.log" 2>&1; then
  fail "a malformed internal range was accepted"
fi

# An install made before flow.read existed gets the grant on re-run, exactly once.
DIRECTORY="${WORKDIR}/install/admin/directory.sql"
rerun_install() {
  PLATFORM_INSTALL_ROOT="$WORKDIR/install" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 bash "$SCRIPT" > "${WORKDIR}/rerun.log" 2>&1
}
grep -q 'Added the flow read permission' "${WORKDIR}/second.log" && fail "re-run changed a current directory seed"
sed -i "/'flow.read'/d" "$DIRECTORY"
cp "$DIRECTORY" "${WORKDIR}/legacy.sql"
cp "${WORKDIR}/install/state" "${WORKDIR}/state.saved"
sed -i "s/^admin_subject=.*/admin_subject=x'; DROP/" "${WORKDIR}/install/state"
if rerun_install; then
  fail "an invalid administrator subject was accepted"
fi
cmp -s "$DIRECTORY" "${WORKDIR}/legacy.sql" || fail "refused re-run changed the directory seed"
cp "${WORKDIR}/state.saved" "${WORKDIR}/install/state"
rerun_install || fail "re-run over an older directory seed failed"
admin_subject="$(awk -F= '$1 == "admin_subject" { print $2 }' "${WORKDIR}/install/state")"
cmp -n "$(stat -c %s "${WORKDIR}/legacy.sql")" "$DIRECTORY" "${WORKDIR}/legacy.sql" || fail "re-run rewrote the existing directory seed"
grep -q "'flow.read', 'TENANT', 'TENANT_WIDE'" "$DIRECTORY" || fail "re-run did not add flow.read"
grep -q "scope.subject_id = '${admin_subject}'::uuid" "$DIRECTORY" || fail "flow.read is not bound to the installed administrator"
grep -q "scope.tenant_id = '018f0e0a-0000-7000-8000-000000000001'::uuid" "$DIRECTORY" || fail "flow.read is not bound to the installed tenant"
test "$(stat -c '%a' "$DIRECTORY")" = "600" || fail "directory seed mode changed"
cp "$DIRECTORY" "${WORKDIR}/upgraded.sql"
rerun_install || fail "second re-run failed"
cmp -s "$DIRECTORY" "${WORKDIR}/upgraded.sql" || fail "flow.read was added twice"

# A proxy file written before the Sensor route block gains only that block on a re-run.
PROXY_CONF="${WORKDIR}/install/ui/nginx.conf"
rerun_prepare() { PLATFORM_INSTALL_ROOT="$WORKDIR/install" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 bash "$SCRIPT"; }
cp "$PROXY_CONF" "${WORKDIR}/proxy.new"
python3 - "$PROXY_CONF" "${WORKDIR}/proxy.old" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()
old = re.sub(r"(?:[ \t]*#[^\n]*\n)*[ \t]*location \^~ /api/v1/sensor/ \{[^}]*\}\n\n", "", text)
assert old != text
open(sys.argv[2], "w", encoding="utf-8").write(old + "# kept operator comment\n")
PY
cp "${WORKDIR}/proxy.old" "$PROXY_CONF"
rerun_prepare > "${WORKDIR}/proxy-rerun.log"
{ cat "${WORKDIR}/proxy.new"; printf '# kept operator comment\n'; } | cmp -s - "$PROXY_CONF" || fail "re-run did not add exactly the Sensor route block"
cmp -s "${WORKDIR}/proxy.old" "${PROXY_CONF}.before-sensor-block" || fail "previous proxy configuration was not kept"
test -f "${PROXY_CONF}.reload-pending" || fail "proxy reload was not recorded"
test "$(stat -c '%a' "$PROXY_CONF")" = "644" || fail "proxy configuration mode changed"
cp "$PROXY_CONF" "${WORKDIR}/proxy.patched"
rerun_prepare > "${WORKDIR}/proxy-again.log"
cmp -s "${WORKDIR}/proxy.patched" "$PROXY_CONF" || fail "second re-run changed the proxy configuration"
sed 's|location /api/ {|location /api/v1/sensor/ {|' "${WORKDIR}/proxy.old" > "$PROXY_CONF"
cp "$PROXY_CONF" "${WORKDIR}/proxy.custom"
if rerun_prepare > "${WORKDIR}/proxy-custom.log" 2>&1; then
  fail "an unrecognised proxy configuration was accepted"
fi
cmp -s "${WORKDIR}/proxy.custom" "$PROXY_CONF" || fail "an unrecognised proxy configuration was modified"
cp "${WORKDIR}/proxy.new" "$PROXY_CONF"

rm -f "${WORKDIR}/install/state"
if PLATFORM_INSTALL_ROOT="$WORKDIR/install" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 bash "$SCRIPT" > "${WORKDIR}/partial.log" 2>&1; then
  fail "partial install state was accepted"
fi
grep -q 'incomplete' "${WORKDIR}/partial.log" || fail "partial state did not fail closed"

grep -q 'Backup and restore' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits backup and restore"
grep -q 'CLICKHOUSE_FLOW_RAW_TTL_DAYS' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits raw flow retention"
grep -q 'Upgrade' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits upgrade"
grep -q 'customer Sensor enrollment API' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits the enrollment gap"
grep -q 'PLATFORM_INSTALL_UI_HOST' "${ROOT_DIR}/docs/stage1/INSTALL_ONE_NODE.md" || fail "guide omits the UI address choice"
# Device polling capacity; keep in step with sensor/cmd/sensor/device_polling_capacity_test.go.
grep -qF "PLATFORM_SENSOR_SCHEDULER_MAX_WORKERS: \"194\"" "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "network Sensor polling capacity changed"
grep -qF "PLATFORM_SENSOR_SCHEDULER_MAX_QUEUE_DEPTH: \"196\"" "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "network Sensor polling capacity changed"
grep -qF "PLATFORM_SENSOR_SCHEDULER_MAX_TRACKED_ASSIGNMENTS: \"1100\"" "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "network Sensor polling capacity changed"
grep -qF "PLATFORM_SENSOR_SCHEDULER_MAX_TRACKED_JOBS: \"390\"" "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "network Sensor polling capacity changed"
grep -qF "PLATFORM_SENSOR_SCHEDULER_POOLS_JSON: '{\"NETWORK_POLL\":{\"workers\":192,\"queueDepth\":192},\"STREAMING\":{\"workers\":2,\"queueDepth\":4}}'" "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "network Sensor polling capacity changed"
grep -qF "PLATFORM_SENSOR_TRANSPORT_MAX_RESPONSE_BYTES: \"8388608\"" "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "network Sensor polling capacity changed"
grep -q 'PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT: "false"' "${ROOT_DIR}/deploy/install/compose.install.yaml" || fail "install overlay turned development bootstrap on"
test "$(grep -c 'PLATFORM_SENSOR_CONTROL_REGISTER_INSTALLED_SENSORS: "true"' "${ROOT_DIR}/deploy/install/compose.install.yaml")" = 2 || fail "install overlay does not register the bundled Sensors on both Core services"

REMOTE_ROOT="${WORKDIR}/remote"
PLATFORM_INSTALL_ROOT="$REMOTE_ROOT" \
PLATFORM_INSTALL_PREPARE_ONLY=1 \
PLATFORM_INSTALL_TEST=1 \
PLATFORM_INSTALL_UI_HOST=ui.example \
PLATFORM_UI_HOST_PORT=443 \
  bash "$SCRIPT" > "${WORKDIR}/remote.log"
grep -q 'https://ui.example/oidc/callback' "${REMOTE_ROOT}/ui/oidc-config.json" || fail "chosen UI origin without :443 missing from sign-in config"
grep -q 'https://ui.example:443' "${REMOTE_ROOT}/ui/oidc-config.json" && fail "remote oidc-config.json includes :443 on default port"
grep -q 'https://ui.example:443' "${REMOTE_ROOT}/keycloak-realm.json" && fail "remote keycloak-realm.json includes :443 on default port"
grep -q 'https://ui.example:443' "${REMOTE_ROOT}/ui/nginx.conf" && fail "remote nginx.conf includes :443 on default port"
grep -q 'server_name ui.example localhost 127.0.0.1' "${REMOTE_ROOT}/ui/nginx.conf" || fail "chosen UI name missing from the proxy"
grep -q 'PLATFORM_UI_BIND=0.0.0.0' "${REMOTE_ROOT}/install.env" || fail "DNS name did not publish the UI beyond loopback"
openssl x509 -in "${REMOTE_ROOT}/certs/ui.crt" -noout -ext subjectAltName | grep -q 'DNS:ui.example' || fail "chosen UI name missing from the certificate"
python3 - "${REMOTE_ROOT}/keycloak-realm.json" <<'PY'
import json, sys
realm = json.load(open(sys.argv[1], encoding="utf-8"))
client = realm["clients"][0]
assert client["redirectUris"] == ["https://ui.example/oidc/callback"]
assert client["webOrigins"] == ["https://ui.example"]
assert client["attributes"]["post.logout.redirect.uris"] == "https://ui.example/"
PY
remote_cert="$(sha256sum "${REMOTE_ROOT}/certs/ui.crt" | awk '{print $1}')"
PLATFORM_INSTALL_ROOT="$REMOTE_ROOT" \
PLATFORM_INSTALL_PREPARE_ONLY=1 \
PLATFORM_INSTALL_TEST=1 \
  bash "$SCRIPT" > "${WORKDIR}/remote-second.log"
grep -q 'Keeping passwords, certificates and the sealing key' "${WORKDIR}/remote-second.log" || fail "second remote run did not keep existing material"
test "$(sha256sum "${REMOTE_ROOT}/certs/ui.crt" | awk '{print $1}')" = "$remote_cert" || fail "second remote run replaced the UI certificate"
grep -q 'https://ui.example/oidc/callback' "${REMOTE_ROOT}/ui/oidc-config.json" || fail "second remote run changed the UI origin"
if PLATFORM_INSTALL_ROOT="$REMOTE_ROOT" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 PLATFORM_INSTALL_UI_HOST=other.example bash "$SCRIPT" > "${WORKDIR}/remote-mismatch.log" 2>&1; then
  fail "a different UI address was accepted on a later run"
fi
grep -q 'different UI address' "${WORKDIR}/remote-mismatch.log" || fail "address change did not fail closed"

BAD_ROOT="${WORKDIR}/bad"
if PLATFORM_INSTALL_ROOT="$BAD_ROOT" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 PLATFORM_INSTALL_UI_HOST='https://ui.example' bash "$SCRIPT" > "${WORKDIR}/bad.log" 2>&1; then
  fail "a URL was accepted as the UI host"
fi
grep -q 'not a usable host' "${WORKDIR}/bad.log" || fail "invalid UI host did not fail closed"
test ! -e "${BAD_ROOT}/secrets/secret.key" || fail "invalid UI host wrote a sealing key"

STUB_BIN="${WORKDIR}/stub-bin"
mkdir -p "$STUB_BIN"
cat > "${STUB_BIN}/docker" <<'EOF'
#!/bin/sh
if [ "$1" = "volume" ] && [ "$2" = "inspect" ]; then
  exit 0
fi
exit 1
EOF
chmod 0755 "${STUB_BIN}/docker"
LOST_ROOT="${WORKDIR}/lost-root"
if PATH="${STUB_BIN}:$PATH" PLATFORM_INSTALL_ROOT="$LOST_ROOT" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 bash "$SCRIPT" > "${WORKDIR}/lost.log" 2>&1; then
  fail "a missing install root was accepted while install volumes exist"
fi
grep -q 'already exists' "${WORKDIR}/lost.log" || fail "existing install volume did not fail closed"
test ! -e "${LOST_ROOT}/secrets/secret.key" || fail "lost install root wrote a new sealing key"

OTHER_ROOT="${WORKDIR}/other-root"
if PATH="${STUB_BIN}:$PATH" PLATFORM_INSTALL_ROOT="$OTHER_ROOT" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 bash "$SCRIPT" > "${WORKDIR}/other.log" 2>&1; then
  fail "a different install root was accepted while install volumes exist"
fi
grep -q 'already exists' "${WORKDIR}/other.log" || fail "different install root did not fail closed"
test ! -e "${OTHER_ROOT}/secrets/secret.key" || fail "different install root wrote a new sealing key"

if grep -q 'trustStorePassword=' "${WORKDIR}/install/core/java.args" >/dev/null; then
  fail "trust store password must not be written to java.args"
fi

PLATFORM_INSTALL_ROOT="$WORKDIR/install-custom-port" \
PLATFORM_INSTALL_PREPARE_ONLY=1 \
PLATFORM_INSTALL_TEST=1 \
PLATFORM_UI_HOST_PORT=8443 \
  bash "$SCRIPT" > "${WORKDIR}/custom-port.log"
grep -q 'https://127.0.0.1:8443/oidc/callback' "${WORKDIR}/install-custom-port/ui/oidc-config.json" || fail "non-default port 8443 missing in oidc-config.json"
python3 - "${WORKDIR}/install-custom-port/keycloak-realm.json" <<'PY'
import json, sys
realm = json.load(open(sys.argv[1], encoding="utf-8"))
client = realm["clients"][0]
assert client["webOrigins"] == ["https://127.0.0.1:8443"], client["webOrigins"]
assert client["redirectUris"] == ["https://127.0.0.1:8443/oidc/callback"], client["redirectUris"]
assert client["attributes"]["post.logout.redirect.uris"] == "https://127.0.0.1:8443/", client["attributes"]
PY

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
  docker compose -p platform-install --env-file "${WORKDIR}/install/install.env" \
    -f "${ROOT_DIR}/compose.yaml" -f "${ROOT_DIR}/deploy/install/compose.install.yaml" config --format json \
    | python3 -c '
import collections, json, sys
services = json.load(sys.stdin)["services"].values()
built = collections.Counter(s["image"] for s in services if s.get("build") and s.get("image"))
twice = sorted(image for image, count in built.items() if count > 1)
if twice:
    raise SystemExit("more than one service builds the same image: " + ", ".join(twice))
' || fail "install builds one image tag more than once"
  grep -q 'host_ip: 127.0.0.1' "${WORKDIR}/rendered.yaml" || fail "default UI publish is not loopback"
  python3 - "${WORKDIR}/rendered.yaml" "${WORKDIR}/install/admin/password" "${WORKDIR}/install/install.env" <<'PY'
import sys
text = open(sys.argv[1], encoding="utf-8").read()
admin = open(sys.argv[2], encoding="utf-8").read().strip()
env = open(sys.argv[3], encoding="utf-8").read().splitlines()
values = dict(line.split("=", 1) for line in env if "=" in line and not line.startswith("#"))
for needle in ("published: \"25432\"", "published: \"28123\"", "published: \"26379\"", "published: \"28443\"", "published: \"23000\"", "published: \"9443\""):
    if needle in text:
        raise SystemExit("internal service port is published: " + needle)
if "sensor-ca" in text or "PLATFORM_SENSOR_CONNECTOR_ENABLED" in text:
    raise SystemExit("rendered install compose enabled remote sensor connector by default")
if "PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT: \"false\"" not in text and "PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT: false" not in text:
    raise SystemExit("rendered install compose does not keep development bootstrap off")
if "VITE_DEMO_MODE: \"true\"" not in text and "VITE_DEMO_MODE: true" not in text:
    raise SystemExit("rendered install UI build does not enable VITE_DEMO_MODE")
if "requirepass" in text or "valkey-cli -a" in text or "trustStorePassword=" in text:
    raise SystemExit("rendered compose still places a secret on a process command line")
if "KC_DB: postgres" not in text and "KC_DB: \"postgres\"" not in text:
    raise SystemExit("rendered Keycloak is not using PostgreSQL")
if "dev-file" in text:
    raise SystemExit("rendered Keycloak still uses the development file database")
if "01-init.sql" not in text or "02-keycloak.sh" not in text:
    raise SystemExit("rendered PostgreSQL is missing the platform or Keycloak bootstrap mount")
for secret in (admin, values["VALKEY_PASSWORD"], values["CORE_TRUSTSTORE_PASSWORD"], values["KEYCLOAK_DB_PASSWORD"]):
    if secret and secret in text and ("requirepass" in text or "trustStorePassword=" in text):
        raise SystemExit("rendered compose exposes a secret on a command")
PY
  set -a
  # shellcheck disable=SC1091
  source "${REMOTE_ROOT}/install.env"
  set +a
  docker compose -p platform-install-remote-configcheck --env-file "${REMOTE_ROOT}/install.env" \
    -f "${ROOT_DIR}/compose.yaml" -f "${ROOT_DIR}/deploy/install/compose.install.yaml" config \
    > "${WORKDIR}/remote-rendered.yaml"
  python3 - "${WORKDIR}/remote-rendered.yaml" <<'PY'
import sys
text = open(sys.argv[1], encoding="utf-8").read()
if "host_ip: 127.0.0.1" in text:
    raise SystemExit("chosen DNS name still publishes the UI on loopback only")
if "published: \"443\"" not in text and "published: 443" not in text:
    raise SystemExit("chosen DNS name does not publish the UI HTTPS port")
for needle in ("published: \"25432\"", "published: \"28123\"", "published: \"26379\"", "published: \"28443\""):
    if needle in text:
        raise SystemExit("internal service port is published: " + needle)
if "requirepass" in text or "trustStorePassword=" in text or "dev-file" in text:
    raise SystemExit("remote render lost a secret or Keycloak persistence check")
PY
fi

SENSOR_ROOT="${WORKDIR}/remote-sensor"
PLATFORM_INSTALL_ROOT="$SENSOR_ROOT" \
PLATFORM_INSTALL_PREPARE_ONLY=1 \
PLATFORM_INSTALL_TEST=1 \
PLATFORM_INSTALL_UI_HOST=ui.example \
PLATFORM_INSTALL_SENSOR_HOST=sensors.example \
PLATFORM_SENSOR_HOST_PORT=9443 \
  bash "$SCRIPT" > "${WORKDIR}/remote-sensor.log"
grep -q 'PLATFORM_SENSOR_BIND=0.0.0.0' "${SENSOR_ROOT}/install.env" || fail "DNS remote sensor host did not bind 0.0.0.0"
grep -q 'sensor_host=sensors.example' "${SENSOR_ROOT}/state" || fail "sensor_host missing from install state"
grep -q 'sensor_origin=https://sensors.example:9443' "${SENSOR_ROOT}/state" || fail "sensor_origin missing from install state"
openssl x509 -in "${SENSOR_ROOT}/certs/sensor-connector.crt" -noout -ext subjectAltName | grep -q 'DNS:sensors.example' || fail "Sensor connector certificate is missing remote sensor SAN"
test -f "${SENSOR_ROOT}/certs/readers/core/sensor-ca.crt" || fail "Core sensor signer CA cert missing"
test -f "${SENSOR_ROOT}/certs/readers/core/sensor-ca.key" || fail "Core sensor signer CA key missing"
for forbidden in ui sensor-net sensor-infra; do
  test ! -e "${SENSOR_ROOT}/certs/readers/${forbidden}/sensor-ca.key" || fail "sensor signer CA key exposed to ${forbidden}"
done
grep -q 'PLATFORM_SENSOR_AGENT_URL=https://sensors.example:9444' "${SENSOR_ROOT}/install.env" || fail "Agent telemetry address missing"
openssl verify -purpose sslserver -CAfile "${SENSOR_ROOT}/certs/ca.crt" "${SENSOR_ROOT}/certs/readers/sensor-infra/sensor-agent.crt" >/dev/null || fail "Agent listener certificate is not a server certificate of the install CA"
openssl x509 -in "${SENSOR_ROOT}/certs/readers/sensor-infra/sensor-agent.crt" -noout -ext subjectAltName | grep -q 'DNS:sensors.example' || fail "Agent listener certificate is missing the Sensor host"
if PLATFORM_INSTALL_ROOT="$SENSOR_ROOT" PLATFORM_INSTALL_PREPARE_ONLY=1 PLATFORM_INSTALL_TEST=1 PLATFORM_INSTALL_SENSOR_HOST=other.example bash "$SCRIPT" > "${WORKDIR}/remote-sensor-mismatch.log" 2>&1; then
  fail "different remote sensor host was accepted on rerun"
fi
grep -q 'different remote Sensor configuration' "${WORKDIR}/remote-sensor-mismatch.log" || fail "remote sensor host change did not fail closed"

# Re-run an install with the layout written before remote Sensors existed. Root and Docker are stubbed
# so the ownership, store and start steps all run.
RUN_BIN="${WORKDIR}/run-bin"
mkdir -p "$RUN_BIN"
cat > "${RUN_BIN}/id" <<'EOF'
#!/bin/sh
echo 0
EOF
cat > "${RUN_BIN}/chown" <<'EOF'
#!/bin/sh
shift
for path in "$@"; do
  [ -e "$path" ] || { echo "chown: cannot access '$path'" >&2; exit 1; }
done
EOF
cat > "${RUN_BIN}/docker" <<'EOF'
#!/bin/sh
echo "$*" >> "$STUB_DOCKER_LOG"
case "$1" in
  volume) exit 1 ;;
  run)
    dir=""; store=""
    while [ $# -gt 0 ]; do
      case "$1" in
        -v) dir="${2%:/certs}" ;;
        -keystore) store="$2" ;;
      esac
      shift
    done
    echo stub-store > "${dir}${store#/certs}" ;;
  compose) case " $* " in *" exec -T postgres "*) cat >/dev/null ;; esac ;;
esac
exit 0
EOF
chmod 0755 "${RUN_BIN}/id" "${RUN_BIN}/chown" "${RUN_BIN}/docker"
OLD_ROOT="${WORKDIR}/old-install"
export STUB_DOCKER_LOG="${WORKDIR}/docker.log"
full_run() {
  local log="$1"
  shift
  env PATH="${RUN_BIN}:$PATH" PLATFORM_INSTALL_ROOT="$OLD_ROOT" "$@" bash "$SCRIPT" > "$log" 2>&1 \
    || { cat "$log" >&2; fail "stubbed install run failed"; }
}
full_run "${WORKDIR}/old-first.log"
(cd "$OLD_ROOT" && find . -type f ! -name state ! -name install.env | sort | xargs sha256sum) > "${WORKDIR}/old.sums"
cp "${OLD_ROOT}/state" "${WORKDIR}/old.state"
cp "${OLD_ROOT}/install.env" "${WORKDIR}/old.env"
: > "$STUB_DOCKER_LOG"
full_run "${WORKDIR}/old-rerun.log"
cmp -s "${OLD_ROOT}/state" "${WORKDIR}/old.state" || fail "plain re-run changed install state"
cmp -s "${OLD_ROOT}/install.env" "${WORKDIR}/old.env" || fail "plain re-run changed install env"
if grep -q 'compose.remote-sensor.yaml' "$STUB_DOCKER_LOG"; then
  fail "plain re-run enabled remote Sensors"
fi
: > "$STUB_DOCKER_LOG"
full_run "${WORKDIR}/old-enable.log" PLATFORM_INSTALL_SENSOR_HOST=10.20.30.40 PLATFORM_SENSOR_HOST_PORT=19443
(cd "$OLD_ROOT" && sha256sum -c --quiet "${WORKDIR}/old.sums") || fail "enabling remote Sensors changed existing material"
grep -Ev '^PLATFORM_SENSOR_(BIND|HOST_PORT|AGENT_PORT|AGENT_URL)=' "${OLD_ROOT}/install.env" | cmp -s - "${WORKDIR}/old.env" || fail "enabling remote Sensors changed existing settings"
grep -v '^sensor_' "${OLD_ROOT}/state" | cmp -s - "${WORKDIR}/old.state" || fail "enabling remote Sensors changed existing state"
grep -q 'sensor_origin=https://10.20.30.40:19443' "${OLD_ROOT}/state" || fail "enabled Sensor origin missing"
grep -q 'compose.remote-sensor.yaml up -d' "$STUB_DOCKER_LOG" || fail "remote Sensor overlay was not started"
grep -q 'alias platform-sensor-ca' "$STUB_DOCKER_LOG" || fail "Sensor CA was not imported"
openssl x509 -in "${OLD_ROOT}/certs/sensor-connector.crt" -noout -ext subjectAltName | grep -q 'IP Address:10.20.30.40' || fail "enabled connector certificate SAN missing"
openssl verify -CAfile "${OLD_ROOT}/certs/ca.crt" "${OLD_ROOT}/certs/sensor-connector.crt" >/dev/null || fail "connector certificate is not signed by the install CA"
(cd "$OLD_ROOT" && find . -type f | sort | xargs sha256sum) > "${WORKDIR}/enabled.sums"
: > "$STUB_DOCKER_LOG"
full_run "${WORKDIR}/old-again.log"
(cd "$OLD_ROOT" && sha256sum -c --quiet "${WORKDIR}/enabled.sums") || fail "re-run replaced remote Sensor material"
grep -q 'Remote Sensor endpoint: https://10.20.30.40:19443' "${WORKDIR}/old-again.log" || fail "re-run lost the remote Sensor endpoint"
grep -q 'compose.remote-sensor.yaml up -d' "$STUB_DOCKER_LOG" || fail "re-run dropped the remote Sensor overlay"
rm -f "${OLD_ROOT}/certs/sensor-ca.crt"
if PATH="${RUN_BIN}:$PATH" PLATFORM_INSTALL_ROOT="$OLD_ROOT" bash "$SCRIPT" > "${WORKDIR}/old-lost-ca.log" 2>&1; then
  fail "a missing Sensor CA was silently replaced"
fi
unset STUB_DOCKER_LOG

if command -v docker >/dev/null 2>&1; then
  docker compose -p platform-install-sensor-configcheck --env-file "${SENSOR_ROOT}/install.env" \
    -f "${ROOT_DIR}/compose.yaml" -f "${ROOT_DIR}/deploy/install/compose.install.yaml" -f "${ROOT_DIR}/deploy/install/compose.remote-sensor.yaml" config \
    > "${WORKDIR}/remote-sensor-rendered.yaml"
  python3 - "${WORKDIR}/remote-sensor-rendered.yaml" <<'PY'
import sys
text = open(sys.argv[1], encoding="utf-8").read()
if "published: \"9443\"" not in text and "published: 9443" not in text:
    raise SystemExit("remote sensor overlay did not publish port 9443 on Core")
if "PLATFORM_SENSOR_CONNECTOR_ENABLED: \"true\"" not in text and "PLATFORM_SENSOR_CONNECTOR_ENABLED: true" not in text:
    raise SystemExit("rendered remote sensor compose did not enable connector")
for needle in ("PLATFORM_SENSOR_ENROLLMENT_CA_PRIVATE_KEY_PATH: /certs/sensor-ca.key",
               "file:/certs/sensor-connector-keystore.p12", "file:/certs/sensor-connector-truststore.p12"):
    if needle not in text:
        raise SystemExit("rendered remote sensor compose is missing " + needle)
for needle in ("SENSOR_AGENT_RECEIVER_ENABLED", "platform_install_sensor_agent_spool",
               "PLATFORM_AGENT_ENROLLMENT_SENSOR_URL: https://sensors.example:9444"):
    if needle not in text:
        raise SystemExit("rendered remote sensor compose is missing " + needle)
PY
fi

printf 'PASS: one-node install prepare-only checks\n'
