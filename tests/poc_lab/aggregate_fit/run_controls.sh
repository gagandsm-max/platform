#!/usr/bin/env bash
# Aggregate-fit failing-first controls — POC / NOT_CERTIFIED
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PY_IMAGE="python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
EV="${EV:-/home/gagan/amrudai-evidence/cursor-session-16/aggregate-fit-controls}"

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

set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$HARNESS_DIR:/src:ro" -w /src \
  "$REQUIRED_PY_IMAGE" \
  python /src/fit.py \
    --c4-artifact /src/TEST_ONLY/c4.json \
    --formula-basis /src/TEST_ONLY/basis.json \
    --finite-set /src/TEST_ONLY/finite_set.json \
    --resource-snapshot /src/TEST_ONLY/snapshot.json \
    --control /src/TEST_ONLY/control.json \
    --structural-proof-pins /src/TEST_ONLY/pins_blocked.json \
    --out-dir /tmp/out-blocked \
    --candidate-commit 0000000000000000000000000000000000000000 \
    --candidate-tree 1111111111111111111111111111111111111111 \
  >"$EV/blocked.out" 2>&1
RC=$?
set -e
cat "$EV/blocked.out"
if [[ "$RC" -ne 3 ]]; then
  echo "CONTROL_FAIL expected BLOCKED exit=3 got=$RC"
  exit 1
fi
echo "CONTROL_PASS blocked_ei_proof"

set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 \
  -v "$HARNESS_DIR:/src:ro" -w /src \
  "$REQUIRED_PY_IMAGE" \
  python /src/fit.py \
    --c4-artifact /src/TEST_ONLY/missing.json \
    --formula-basis /src/TEST_ONLY/basis.json \
    --finite-set /src/TEST_ONLY/finite_set.json \
    --resource-snapshot /src/TEST_ONLY/snapshot.json \
    --control /src/TEST_ONLY/control.json \
    --structural-proof-pins /src/TEST_ONLY/pins_blocked.json \
    --out-dir /tmp/out-missing \
    --candidate-commit 0000000000000000000000000000000000000000 \
    --candidate-tree 1111111111111111111111111111111111111111 \
  >"$EV/missing.out" 2>&1
RC=$?
set -e
if [[ "$RC" -ne 4 ]]; then
  echo "CONTROL_FAIL expected INVALID exit=4 got=$RC"; cat "$EV/missing.out"; exit 1
fi
echo "CONTROL_PASS missing_pin_input"
echo "CONTROLS_OK aggregate_fit scaffold"
