#!/usr/bin/env bash
# Derivation failing-first controls — POC / NOT_CERTIFIED
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PY_IMAGE="python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
EV="${EV:-/home/gagan/amrudai-evidence/cursor-session-15/derivation-controls}"

if [[ ! -e "$CANONICAL_LOCK" ]]; then
  echo "REFUSE reason=canonical_lock_missing"
  exit 2
fi
exec {lock_fd}<"$CANONICAL_LOCK"
if ! flock -n "$lock_fd"; then
  echo "BLOCKED: runtime-busy lock=$CANONICAL_LOCK"
  exit 2
fi
echo "LOCK_ACQUIRED path=$CANONICAL_LOCK"
mkdir -p "$EV"

python3 - <<PY
import hashlib
from pathlib import Path
p = Path("$HARNESS_DIR/POC_TOOL_EXECUTION_RECEIPT_V1.schema.json")
b = p.read_bytes()
assert len(b) == 1905
assert hashlib.sha256(b).hexdigest() == "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
print("CONTROL_PASS receipt_schema_pin")
PY

( cd "$HARNESS_DIR" && python3 -m unittest -v test_controls.py )

set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$HARNESS_DIR:/src:ro" -w /src \
  "$REQUIRED_PY_IMAGE" \
  python -m unittest -v test_controls.py >"$EV/unittest.out" 2>&1
RC=$?
set -e
cat "$EV/unittest.out"
sha256sum "$EV/unittest.out" | tee "$EV/unittest.out.sha256"
if [[ "$RC" -ne 0 ]]; then
  if grep -qiE 'Cannot connect to the Docker daemon|docker: .*[Dd]aemon' "$EV/unittest.out"; then
    echo "NOT_RUN reason=docker_daemon"; exit 3
  fi
  echo "CONTROL_FAIL unittest exit=$RC"; exit 1
fi
echo "CONTROLS_OK"
