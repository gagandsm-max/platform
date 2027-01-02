#!/usr/bin/env bash
# REPORT-1 library tests — POC / NOT_CERTIFIED
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
PY_IMAGE="python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
DIR="$(cd "$(dirname "$0")" && pwd)"

if [[ -e "$CANONICAL_LOCK" ]]; then
  exec {lock_fd}<"$CANONICAL_LOCK"
  if ! flock -n "$lock_fd"; then
    echo "BLOCKED: runtime-busy"
    exit 2
  fi
  echo "LOCK_ACQUIRED fd=$lock_fd"
fi

docker run --rm --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$DIR:/src:ro" -w /src \
  "$PY_IMAGE" \
  python -m unittest -v test_report1.py
