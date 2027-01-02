#!/usr/bin/env bash
# Issue single-use enrollment tokens for a remote Sensor (one) or for Linux Agents (--role AGENT).
# Uses the installed administrator credentials over the local UI HTTPS endpoint with install CA verification.
set -euo pipefail

INSTALL_ROOT="${PLATFORM_INSTALL_ROOT:-/var/lib/platform-install}"
ROLE="NETWORK"
SITE_ID=""
DEPLOYMENT_ID="default"
TTL_SECONDS="3600"
COUNT="1"
RENEW_AGENT_ID=""

usage() {
  cat <<'EOF'
Usage: scripts/issue-sensor-token.sh [options]
  --install-root PATH    Install root (default: /var/lib/platform-install)
  --role ROLE            NETWORK or INFRASTRUCTURE Sensor, or AGENT (default: NETWORK)
  --count N              AGENT only: number of one-time tokens, 1..500 (default: 1)
  --renew AGENT_ID       AGENT only: token that replaces that Agent's certificate
  --site-id UUID         Optional tenant site UUID
  --deployment-id NAME   Deployment identifier (default: default)
  --ttl SECONDS          Token TTL in seconds, 1..86400 (default: 3600)
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --install-root) INSTALL_ROOT="$2"; shift 2 ;;
    --role) ROLE="$2"; shift 2 ;;
    --site-id) SITE_ID="$2"; shift 2 ;;
    --deployment-id) DEPLOYMENT_ID="$2"; shift 2 ;;
    --ttl) TTL_SECONDS="$2"; shift 2 ;;
    --count) COUNT="$2"; shift 2 ;;
    --renew) RENEW_AGENT_ID="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

command -v python3 >/dev/null 2>&1 || { echo "ERROR: python3 is required" >&2; exit 1; }

STATE_FILE="${INSTALL_ROOT}/state"
CA_FILE="${INSTALL_ROOT}/certs/ca.crt"
PASSWORD_FILE="${INSTALL_ROOT}/admin/password"

for required in "$STATE_FILE" "$CA_FILE" "$PASSWORD_FILE"; do
  [[ -f "$required" ]] || { echo "ERROR: missing required install file: $required" >&2; exit 1; }
done

PLATFORM_ISSUE_PASSWORD_FILE="$PASSWORD_FILE" \
python3 - "$STATE_FILE" "$CA_FILE" "$ROLE" "$SITE_ID" "$DEPLOYMENT_ID" "$TTL_SECONDS" "$COUNT" "$RENEW_AGENT_ID" <<'PY'
import base64
import hashlib
import html
import http.cookiejar
import json
import os
import re
import secrets
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request

state_path, ca_path, role, site_id, deployment_id, ttl_raw, count_raw, renew_agent_id = sys.argv[1:9]
ttl_seconds = int(ttl_raw)
state_vals = {}
with open(state_path, encoding="utf-8") as fh:
    for line in fh:
        if "=" in line:
            k, v = line.rstrip("\n").split("=", 1)
            state_vals[k] = v

ui_origin = state_vals.get("ui_origin", "").strip()
sensor_origin = state_vals.get("sensor_origin", "").strip()
if not ui_origin:
    raise SystemExit("ERROR: ui_origin missing from install state")

with open(os.environ["PLATFORM_ISSUE_PASSWORD_FILE"], encoding="utf-8") as fh:
    admin_password = fh.read().strip()
if not admin_password:
    raise SystemExit("ERROR: administrator password file is empty")

ca_ctx = ssl.create_default_context(cafile=ca_path)
with urllib.request.urlopen(ui_origin + "/oidc-config.json", context=ca_ctx, timeout=10) as resp:
    oidc_cfg = json.loads(resp.read().decode("utf-8"))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


opener = urllib.request.build_opener(
    urllib.request.HTTPSHandler(context=ca_ctx),
    urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
    NoRedirect(),
)

verifier = secrets.token_urlsafe(48)
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).rstrip(b"=").decode("ascii")
state = secrets.token_urlsafe(16)
nonce = secrets.token_urlsafe(16)
auth_url = oidc_cfg["authorizationEndpoint"] + "?" + urllib.parse.urlencode({
    "client_id": oidc_cfg["clientId"],
    "redirect_uri": oidc_cfg["redirectUri"],
    "response_type": "code",
    "scope": "openid",
    "state": state,
    "nonce": nonce,
    "code_challenge": challenge,
    "code_challenge_method": "S256",
})

with opener.open(auth_url, timeout=10) as resp:
    login_html = resp.read().decode("utf-8", errors="replace")

m = re.search(r'<form[^>]+action="([^"]+)"', login_html)
if not m:
    raise SystemExit("ERROR: could not locate IdP login form action")
action = html.unescape(m.group(1))
if action.startswith("/"):
    action = ui_origin + action

form_bytes = urllib.parse.urlencode({
    "username": "administrator",
    "password": admin_password,
    "credentialId": "",
}).encode("utf-8")
del admin_password

try:
    opener.open(urllib.request.Request(action, data=form_bytes, headers={"Content-Type": "application/x-www-form-urlencoded"}), timeout=10)
    raise SystemExit("ERROR: expected redirect after administrator sign-in")
except urllib.error.HTTPError as exc:
    if exc.code not in (302, 303):
        raise SystemExit(f"ERROR: administrator sign-in failed with HTTP {exc.code}")
    callback_url = exc.headers.get("Location", "")

qs = urllib.parse.parse_qs(urllib.parse.urlparse(callback_url).query)
if "code" not in qs or qs.get("state", [None])[0] != state:
    raise SystemExit("ERROR: OIDC callback did not return an authorization code")

token_req = urllib.request.Request(
    oidc_cfg["tokenEndpoint"],
    data=urllib.parse.urlencode({
        "grant_type": "authorization_code",
        "client_id": oidc_cfg["clientId"],
        "code": qs["code"][0],
        "redirect_uri": oidc_cfg["redirectUri"],
        "code_verifier": verifier,
    }).encode("utf-8"),
    headers={"Content-Type": "application/x-www-form-urlencoded"},
)
with urllib.request.urlopen(token_req, context=ca_ctx, timeout=10) as resp:
    access_token = json.loads(resp.read().decode("utf-8"))["access_token"]

tenants_req = urllib.request.Request(
    ui_origin + "/api/v1/tenants",
    headers={"Authorization": "Bearer " + access_token},
)
with urllib.request.urlopen(tenants_req, context=ca_ctx, timeout=10) as resp:
    tenants = json.loads(resp.read().decode("utf-8")).get("items", [])
if not tenants:
    raise SystemExit("ERROR: no accessible tenant found")
tenant_id = tenants[0]["tenantId"]

def post(path, payload):
    request = urllib.request.Request(
        f"{ui_origin}/api/v1/tenants/{tenant_id}/{path}",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Authorization": "Bearer " + access_token, "Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, context=ca_ctx, timeout=60) as response:
        return json.loads(response.read().decode("utf-8"))


if role == "AGENT":
    agent_payload = {"ttlSeconds": ttl_seconds, "count": int(count_raw)}
    if site_id:
        agent_payload["siteId"] = site_id
    if renew_agent_id:
        agent_payload["renewAgentId"] = renew_agent_id
    issued = post("agent-enrollment-authorities", agent_payload)["authorities"]
    print(json.dumps({
        "tenantId": tenant_id,
        "caCertificateFile": ca_path,
        "coreEndpoint": sensor_origin or None,
        "tokens": [a["token"] for a in issued],
        "expiresAt": issued[0]["expiresAt"],
    }, indent=2))
    raise SystemExit(0)

issue_payload = {
    "role": role,
    "deploymentId": deployment_id,
    "ttlSeconds": ttl_seconds,
}
if site_id:
    issue_payload["siteId"] = site_id

issued = post("sensor-enrollment-authorities", issue_payload)

out = {
    "authorityId": issued["authorityId"],
    "tenantId": issued["tenantId"],
    "role": issued["role"],
    "expiresAt": issued["expiresAt"],
    "caCertificateFile": ca_path,
    "sensorEndpoint": sensor_origin or None,
    "token": issued["token"],
}
print(json.dumps(out, indent=2))
PY
