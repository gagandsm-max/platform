#!/usr/bin/env bash
# Prepare per-run Keycloak credentials, realm and TLS certificate for the isolated poc-lab.
# Usage: prepare_operator_login.sh <pki-dir> <new-output-dir> <private-env-file>
# The output directory must not exist and must be outside the repository.
set -euo pipefail
umask 077

if (( $# != 3 )); then
  echo "Usage: $0 <pki-dir> <new-output-dir> <private-env-file>" >&2
  exit 2
fi
PKI_DIR="$1"
OUT_DIR="$2"
ENV_FILE="$3"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

[[ -f "$PKI_DIR/ca.crt" && -f "$PKI_DIR/ca.key" && -f "$ENV_FILE" ]] || {
  echo "ERROR: lab PKI or private env file is missing" >&2; exit 2;
}
[[ ! -L "$OUT_DIR" ]] || { echo "ERROR: output directory must not be a symlink" >&2; exit 2; }
if [[ -e "$OUT_DIR" && ! -d "$OUT_DIR" ]]; then
  echo "ERROR: output path exists and is not a directory" >&2
  exit 2
fi
mkdir -p "$OUT_DIR"
PARENT="$(cd "$(dirname "$OUT_DIR")" && pwd -P)"
case "$PARENT/" in
  "$REPO_ROOT/"*) echo "ERROR: output directory must be outside the repository" >&2; exit 2 ;;
esac

mkdir -p "$OUT_DIR/server" "$OUT_DIR/client" "$OUT_DIR/core"
chmod 0755 "$OUT_DIR" "$OUT_DIR/server" "$OUT_DIR/client"
chmod 0700 "$OUT_DIR/core"

CORE_KEY_FILE="$OUT_DIR/core/secret.key"
if [[ ! -s "$CORE_KEY_FILE" ]]; then
  (umask 077 && openssl rand -base64 32 | tr -d '\r\n' > "$CORE_KEY_FILE" && printf '\n' >> "$CORE_KEY_FILE")
  chmod 0600 "$CORE_KEY_FILE"
fi

POC_LAB_OIDC_CLIENT_SECRET="$(openssl rand -hex 24)"
POC_LAB_OIDC_OPERATOR_PASSWORD="$(openssl rand -hex 24)"
POC_LAB_OIDC_DENIED_PASSWORD="$(openssl rand -hex 24)"
export POC_LAB_OIDC_CLIENT_SECRET POC_LAB_OIDC_OPERATOR_PASSWORD POC_LAB_OIDC_DENIED_PASSWORD

cat >> "$ENV_FILE" <<EOF
POC_LAB_OIDC_CLIENT_SECRET=${POC_LAB_OIDC_CLIENT_SECRET}
POC_LAB_OIDC_OPERATOR_PASSWORD=${POC_LAB_OIDC_OPERATOR_PASSWORD}
POC_LAB_OIDC_DENIED_PASSWORD=${POC_LAB_OIDC_DENIED_PASSWORD}
EOF
if ! grep -q '^PLATFORM_SECRET_KEY_FILE=' "$ENV_FILE"; then
  printf 'PLATFORM_SECRET_KEY_FILE=/run/poc-ncm/secret.key\n' >> "$ENV_FILE"
fi
chmod 0600 "$ENV_FILE"

# The smoke runner already uses host Python for its offline checks.
python3 -B - "$SCRIPT_DIR/keycloak-realm.json" "$OUT_DIR" <<'PY'
import json, os, sys
template, out = sys.argv[1:]
with open(template, encoding="utf-8") as f:
    realm = json.load(f)
client_secret = os.environ["POC_LAB_OIDC_CLIENT_SECRET"]
passwords = {
    "poc-lab-operator": os.environ["POC_LAB_OIDC_OPERATOR_PASSWORD"],
    "poc-lab-denied": os.environ["POC_LAB_OIDC_DENIED_PASSWORD"],
}
realm["clients"][0]["secret"] = client_secret
for user in realm["users"]:
    user["credentials"][0]["value"] = passwords[user["username"]]
with open(os.path.join(out, "server", "poc-lab-realm.json"), "w", encoding="utf-8") as f:
    json.dump(realm, f, indent=2)
    f.write("\n")

# curl config files keep credentials out of process arguments.
for name, user in (("operator", "poc-lab-operator"), ("denied", "poc-lab-denied")):
    with open(os.path.join(out, "client", name + ".conf"), "w", encoding="utf-8") as f:
        f.write('data-urlencode = "grant_type=password"\n')
        f.write('data-urlencode = "client_id=poc-lab-operator"\n')
        f.write('data-urlencode = "client_secret=%s"\n' % client_secret)
        f.write('data-urlencode = "username=%s"\n' % user)
        f.write('data-urlencode = "password=%s"\n' % passwords[user])
PY

openssl req -new -newkey rsa:2048 -nodes \
  -keyout "$OUT_DIR/server/keycloak.key" -out "$OUT_DIR/keycloak.csr" \
  -subj "/CN=keycloak" >/dev/null 2>&1
cat > "$OUT_DIR/keycloak.ext" <<'EOF'
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth
subjectAltName = DNS:keycloak
EOF
openssl x509 -req -in "$OUT_DIR/keycloak.csr" \
  -CA "$PKI_DIR/ca.crt" -CAkey "$PKI_DIR/ca.key" \
  -set_serial "0x$(openssl rand -hex 16)" -days 2 \
  -extfile "$OUT_DIR/keycloak.ext" -out "$OUT_DIR/server/keycloak.crt" >/dev/null 2>&1
rm -f "$OUT_DIR/keycloak.csr" "$OUT_DIR/keycloak.ext"
chmod 0600 "$OUT_DIR"/server/* "$OUT_DIR"/client/*
chmod 0644 "$OUT_DIR/server/keycloak.crt"
