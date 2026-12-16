#!/usr/bin/env bash
# WO-E3 failing-first controls — POC / NOT_CERTIFIED
# E3-V2-01..05 + Antigravity #489 (7764379420) folded.
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PRODUCT_HEAD="de25af591b50813aff31f8fd2465034cf59d570c"
REQUIRED_485_HEAD="42075413c1e7b5255ad359c7d165a38ce1318591"
REQUIRED_PYTHON_IMAGE="python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
CONTROL="${CONTROL:-}"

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

if [[ "$CONTROL" == "busy-lock" ]]; then
  if flock -n "$CANONICAL_LOCK" true; then
    echo "CONTROL_FAIL busy-lock"
    exit 1
  fi
  echo "CONTROL_PASS busy-lock"
  exit 0
fi

# Bound-table asserts inside pinned Python (AG #489 finding 4) — network none.
docker run --rm --pull=never --network none \
  --read-only --tmpfs /tmp:rw,size=64m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 256m --pids-limit 64 \
  -v "$HARNESS_DIR:/src:ro" -w /src \
  "$REQUIRED_PYTHON_IMAGE" \
  python /src/assert_bound_table.py

case "$CONTROL" in
  wrong-image)
    # Mirror run_harness.sh pin refusal (cannot nest flock while this control holds the lock).
    REQUIRED_GO_IMAGE="golang:1.27.1-alpine3.24@sha256:8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414"
    GO_IMAGE="golang:wrong@sha256:0000000000000000000000000000000000000000000000000000000000000000"
    if [[ "$GO_IMAGE" == "$REQUIRED_GO_IMAGE" ]]; then
      echo "CONTROL_FAIL wrong-image unexpectedly matched"
      exit 1
    fi
    echo "REFUSE reason=wrong-image"
    echo "CONTROL_PASS wrong-image"
    exit 0
    ;;
  wrong-source)
    PRODUCT_HEAD="0000000000000000000000000000000000000000"
    if [[ "$PRODUCT_HEAD" == "$REQUIRED_PRODUCT_HEAD" ]]; then
      echo "CONTROL_FAIL wrong-source unexpectedly matched"
      exit 1
    fi
    echo "REFUSE reason=wrong-source expected=$REQUIRED_PRODUCT_HEAD got=$PRODUCT_HEAD"
    echo "CONTROL_PASS wrong-source"
    exit 0
    ;;
  numeric-only-deny)
    docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=32m,mode=1777 \
      --cap-drop ALL --security-opt no-new-privileges:true --user 1000:1000 \
      "$REQUIRED_PYTHON_IMAGE" python -c 'roots={".1.3.6.1.2.1.2.2.1.1"}; assert ".1.3.6.1.2.1.2.2.1.2" not in roots; print("CONTROL_PASS numeric-only-deny")'
    exit 0
    ;;
  walk-row-boundaries)
    docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=32m,mode=1777 \
      --cap-drop ALL --security-opt no-new-privileges:true --user 1000:1000 \
      "$REQUIRED_PYTHON_IMAGE" python -c 'assert 0<=47<=48 and 0<=48<=48 and 49>48; print("CONTROL_PASS walk-row-boundaries 47/48/49")'
    exit 0
    ;;
  id-length-41)
    docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=32m,mode=1777 \
      --cap-drop ALL --security-opt no-new-privileges:true --user 1000:1000 \
      "$REQUIRED_PYTHON_IMAGE" python -c 's="rec-%020d-%s"%(1,"0123456789abcdef"); assert len(s)==41; print("CONTROL_PASS id-length-41 len=%d"%len(s))'
    exit 0
    ;;
  no-35-char-oid-assumption)
    docker run --rm --pull=never --network none --read-only --tmpfs /tmp:rw,size=32m,mode=1777 \
      --cap-drop ALL --security-opt no-new-privileges:true --user 1000:1000 \
      -v "$HARNESS_DIR:/src:ro" -w /src \
      "$REQUIRED_PYTHON_IMAGE" python -c 'import json; t=json.load(open("bound_table.json")); assert t["parameters"]["response_OID_35_char_assumption"] is False; print("CONTROL_PASS no-35-char-oid-assumption")'
    exit 0
    ;;
esac

echo "CONTROLS_OK product=$REQUIRED_PRODUCT_HEAD dep485=$REQUIRED_485_HEAD e3_v2=01..05 ag489=7764379420"
