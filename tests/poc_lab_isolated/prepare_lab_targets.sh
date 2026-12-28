#!/usr/bin/env bash
# Prepare ephemeral SNMP and SSH target credentials outside Git for compose.lab-targets.yaml.
# Usage: prepare_lab_targets.sh <new-output-dir-outside-repo>
set -euo pipefail
umask 077

if (( $# != 1 )); then
  echo "Usage: $0 <new-output-dir-outside-repo>" >&2
  exit 2
fi

OUT_DIR="$1"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
ALPINE_IMAGE="alpine:3.20@sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc"

[[ ! -e "$OUT_DIR" ]] || { echo "ERROR: output directory already exists: $OUT_DIR" >&2; exit 2; }
mkdir -p "$OUT_DIR"
OUT_REAL="$(cd "$OUT_DIR" && pwd -P)"
case "$OUT_REAL/" in
  "$REPO_ROOT/"*)
    rmdir "$OUT_DIR" >/dev/null 2>&1 || true
    echo "ERROR: output directory must be outside the repository" >&2
    exit 2
    ;;
esac

chmod 0700 "$OUT_REAL"
mkdir -p "$OUT_REAL/snmp" "$OUT_REAL/ncm"
chmod 0700 "$OUT_REAL/snmp" "$OUT_REAL/ncm"

SNMP_COMM="pocsnmp$(openssl rand -hex 6)"
SNMP_USER="pocv3$(openssl rand -hex 4)"
SNMP_AUTH="$(openssl rand -hex 16)"
SNMP_PRIV="$(openssl rand -hex 16)"
NCM_USER="pocncm"
NCM_PASS="$(openssl rand -hex 16)"

if ! command -v docker >/dev/null 2>&1 || ! docker image inspect --format '{{.Id}}' "$ALPINE_IMAGE" >/dev/null 2>&1; then
  echo "ERROR: docker and pinned helper image ${ALPINE_IMAGE} are required to set UID/GID 10001 ownership on credentials" >&2
  exit 2
fi

cat > "$OUT_REAL/snmp/credentials.json" <<EOF
{
  "community": "${SNMP_COMM}",
  "username": "${SNMP_USER}",
  "auth_key": "${SNMP_AUTH}",
  "privacy_key": "${SNMP_PRIV}"
}
EOF
chmod 0600 "$OUT_REAL/snmp/credentials.json"

cat > "$OUT_REAL/ncm/credentials.json" <<EOF
{
  "username": "${NCM_USER}",
  "password": "${NCM_PASS}"
}
EOF
chmod 0600 "$OUT_REAL/ncm/credentials.json"

# Simulator image runs as UID/GID 10001:10001; restrict both SNMP and NCM secrets strictly to 10001 with 0600.
docker run --rm --pull=never --network none -v "${OUT_REAL}/snmp:/snmp" -v "${OUT_REAL}/ncm:/ncm" "$ALPINE_IMAGE" \
  sh -c 'chown 10001:10001 /snmp/credentials.json /ncm/credentials.json && chmod 0755 /snmp /ncm && chmod 0600 /snmp/credentials.json /ncm/credentials.json' >/dev/null

cat > "$OUT_REAL/compose.targets-override.yaml" <<EOF
services:
  sim-snmp-01:
    volumes:
      - ${OUT_REAL}/snmp/credentials.json:/run/poc/credentials.json:ro
  sim-ssh-01:
    volumes:
      - ${OUT_REAL}/ncm/credentials.json:/run/poc-ncm/credentials.json:ro
EOF
chmod 0600 "$OUT_REAL/compose.targets-override.yaml"

echo "Prepared isolated lab target credentials in ${OUT_REAL} (0600, outside repo)"
