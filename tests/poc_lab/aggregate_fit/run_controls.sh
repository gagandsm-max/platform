#!/usr/bin/env bash
# Aggregate-fit failing-first controls — POC / NOT_CERTIFIED
# Mounts tests/poc_lab so fit.py can import #490 derivation modules (no vendored copies).
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PY_IMAGE="python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
POC_LAB="$(cd "$HARNESS_DIR/.." && pwd)"
EV="${EV:-/home/gagan/amrudai-evidence/cursor-session-18/aggregate-fit-controls}"
COMMIT=0000000000000000000000000000000000000000
TREE=1111111111111111111111111111111111111111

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

run_fit() {
  local outname="$1"; shift
  local rc=0
  docker run --rm --pull=never --network none --read-only \
    --tmpfs /tmp:rw,size=64m,mode=1777 \
    --cap-drop ALL --security-opt no-new-privileges:true \
    --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
    -v "$POC_LAB:/src:ro" -w /src/aggregate_fit \
    "$REQUIRED_PY_IMAGE" \
    python /src/aggregate_fit/fit.py "$@" \
    >"$EV/$outname" 2>&1 || rc=$?
  cat "$EV/$outname"
  return "$rc"
}

# 1) BLOCKED E_i proof → exit 3
set +e
run_fit blocked.out \
  --c4-artifact /src/aggregate_fit/TEST_ONLY/c4.json \
  --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
  --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
  --resource-snapshot /src/aggregate_fit/TEST_ONLY/snapshot.json \
  --control /src/aggregate_fit/TEST_ONLY/control.json \
  --structural-proof-pins /src/aggregate_fit/TEST_ONLY/pins_blocked.json \
  --out-dir /tmp/out-blocked \
  --candidate-commit "$COMMIT" --candidate-tree "$TREE" \
  --executor-family cursor --code-author-family cursor
RC=$?
set -e
if [[ "$RC" -ne 3 ]]; then
  echo "CONTROL_FAIL expected BLOCKED exit=3 got=$RC"
  exit 1
fi
echo "CONTROL_PASS blocked_ei_proof"

# 1b) #491-21-01: governed mode with pins_ok + fresh snapshot must BLOCKED exit=3
#     (em-dash-safe reason; emit report + receipt + SHA256SUMS — not crash exit=1)
set +e
run_fit governed_pins_ok.out \
  --c4-artifact /src/aggregate_fit/TEST_ONLY/c4.json \
  --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
  --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
  --resource-snapshot /src/aggregate_fit/TEST_ONLY/snapshot_fresh.json \
  --control /src/aggregate_fit/TEST_ONLY/control.json \
  --structural-proof-pins /src/aggregate_fit/TEST_ONLY/pins_ok.json \
  --out-dir /tmp/out-governed-pins-ok \
  --candidate-commit "$COMMIT" --candidate-tree "$TREE" \
  --executor-family cursor --code-author-family cursor
RC=$?
set -e
if [[ "$RC" -ne 3 ]]; then
  echo "CONTROL_FAIL expected governed pins_ok BLOCKED exit=3 got=$RC"
  exit 1
fi
if ! grep -q 'BLOCKED' "$EV/governed_pins_ok.out"; then
  echo "CONTROL_FAIL governed pins_ok missing BLOCKED on stdout"
  exit 1
fi
set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$POC_LAB:/src:ro" -w /src/aggregate_fit \
  "$REQUIRED_PY_IMAGE" \
  python /src/aggregate_fit/assert_governed_pins_ok.py \
  >"$EV/governed_pins_ok_schema.out" 2>&1
RC=$?
set -e
cat "$EV/governed_pins_ok_schema.out"
if [[ "$RC" -ne 0 ]]; then
  echo "CONTROL_FAIL governed_pins_ok_schema exit=$RC"
  exit 1
fi
echo "CONTROL_PASS governed_pins_ok_blocked"

# 2) DENY: pins_ok but snapshot older than control → exit 2
set +e
run_fit deny.out \
  --c4-artifact /src/aggregate_fit/TEST_ONLY/c4.json \
  --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
  --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
  --resource-snapshot /src/aggregate_fit/TEST_ONLY/snapshot.json \
  --control /src/aggregate_fit/TEST_ONLY/control.json \
  --structural-proof-pins /src/aggregate_fit/TEST_ONLY/pins_ok.json \
  --out-dir /tmp/out-deny \
  --candidate-commit "$COMMIT" --candidate-tree "$TREE" \
  --executor-family cursor --code-author-family antigravity
RC=$?
set -e
if [[ "$RC" -ne 2 ]]; then
  echo "CONTROL_FAIL expected DENY exit=2 got=$RC"
  exit 1
fi
set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$POC_LAB:/src:ro" -w /src/aggregate_fit \
  "$REQUIRED_PY_IMAGE" \
  python /src/aggregate_fit/assert_deny_schema.py \
  >"$EV/deny_schema.out" 2>&1
RC=$?
set -e
cat "$EV/deny_schema.out"
if [[ "$RC" -ne 0 ]]; then
  echo "CONTROL_FAIL deny_schema exit=$RC"
  exit 1
fi
echo "CONTROL_PASS deny_snapshot_older"

# 3) missing file → INVALID exit 4
set +e
run_fit missing.out \
  --c4-artifact /src/aggregate_fit/TEST_ONLY/missing.json \
  --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
  --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
  --resource-snapshot /src/aggregate_fit/TEST_ONLY/snapshot.json \
  --control /src/aggregate_fit/TEST_ONLY/control.json \
  --structural-proof-pins /src/aggregate_fit/TEST_ONLY/pins_blocked.json \
  --out-dir /tmp/out-missing \
  --candidate-commit "$COMMIT" --candidate-tree "$TREE"
RC=$?
set -e
if [[ "$RC" -ne 4 ]]; then
  echo "CONTROL_FAIL expected INVALID exit=4 got=$RC"; exit 1
fi
echo "CONTROL_PASS missing_pin_input"

# 4) UTF-8 BOM → Report1Error wrapped INVALID (not raw TOOL_ERROR crash without report)
printf '\xef\xbb\xbf{"e_i_proof_status":"REVIEWED_PLACEHOLDER"}' >"$EV/bom_pins.json"
set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$POC_LAB:/src:ro" -v "$EV/bom_pins.json:/bom/pins.json:ro" -w /src/aggregate_fit \
  "$REQUIRED_PY_IMAGE" \
  python /src/aggregate_fit/fit.py \
    --c4-artifact /src/aggregate_fit/TEST_ONLY/c4.json \
    --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
    --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
    --resource-snapshot /src/aggregate_fit/TEST_ONLY/snapshot_fresh.json \
    --control /src/aggregate_fit/TEST_ONLY/control.json \
    --structural-proof-pins /bom/pins.json \
    --out-dir /tmp/out-bom \
    --candidate-commit "$COMMIT" --candidate-tree "$TREE" \
  >"$EV/bom.out" 2>&1
RC=$?
set -e
cat "$EV/bom.out"
if [[ "$RC" -ne 4 ]]; then
  echo "CONTROL_FAIL expected BOM INVALID exit=4 got=$RC"; exit 1
fi
if ! grep -q 'Report1Error' "$EV/bom.out"; then
  echo "CONTROL_FAIL BOM path missing Report1Error wrap"; exit 1
fi
echo "CONTROL_PASS bom_report1error"

# 5) TEST_ONLY pins_ok + fresh snapshot → C7 PASS path exit 0
set +e
run_fit test_only.out \
  --c4-artifact /src/aggregate_fit/TEST_ONLY/c4.json \
  --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
  --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
  --resource-snapshot /src/aggregate_fit/TEST_ONLY/snapshot_fresh.json \
  --control /src/aggregate_fit/TEST_ONLY/control.json \
  --structural-proof-pins /src/aggregate_fit/TEST_ONLY/pins_ok.json \
  --out-dir /tmp/out-test-only \
  --candidate-commit "$COMMIT" --candidate-tree "$TREE" \
  --test-only
RC=$?
set -e
if [[ "$RC" -ne 0 ]]; then
  echo "CONTROL_FAIL expected TEST_ONLY PASS exit=0 got=$RC"; exit 1
fi
echo "CONTROL_PASS test_only_pins_ok"

# 6) offset timestamp refused
set +e
run_fit offset.out \
  --c4-artifact /src/aggregate_fit/TEST_ONLY/c4.json \
  --formula-basis /src/aggregate_fit/TEST_ONLY/basis.json \
  --finite-set /src/aggregate_fit/TEST_ONLY/finite_set.json \
  --resource-snapshot /src/aggregate_fit/TEST_ONLY/offset_ts.json \
  --control /src/aggregate_fit/TEST_ONLY/control.json \
  --structural-proof-pins /src/aggregate_fit/TEST_ONLY/pins_ok.json \
  --out-dir /tmp/out-offset \
  --candidate-commit "$COMMIT" --candidate-tree "$TREE" \
  --test-only
RC=$?
set -e
if [[ "$RC" -ne 4 ]]; then
  echo "CONTROL_FAIL expected offset INVALID exit=4 got=$RC"; exit 1
fi
echo "CONTROL_PASS refuse_offset_timestamp"

sha256sum "$EV"/*.out | tee "$EV/controls.sha256"
echo "CONTROLS_OK aggregate_fit"
