#!/usr/bin/env bash
# WO-E3 real encoder / Append / makeBatch harness — POC / NOT_CERTIFIED
# Pinned Go image; network none; canonical lock first. No ceiling chosen.
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PRODUCT_HEAD="de25af591b50813aff31f8fd2465034cf59d570c"
REQUIRED_GO_IMAGE="golang:1.27.1-alpine3.24@sha256:8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414"
REQUIRED_GO_DIGEST="8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414"
REQUIRED_485_HEAD="42075413c1e7b5255ad359c7d165a38ce1318591"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="${REPO_ROOT:-$(cd "$HARNESS_DIR/../../.." && pwd)}"
PRODUCT_HEAD="${PRODUCT_HEAD:-$REQUIRED_PRODUCT_HEAD}"
GO_IMAGE="${GO_IMAGE:-$REQUIRED_GO_IMAGE}"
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
  if flock -n "$CANONICAL_LOCK" true; then echo "CONTROL_FAIL"; exit 1; fi
  echo "CONTROL_PASS busy-lock"; exit 0
fi
if [[ "$PRODUCT_HEAD" != "$REQUIRED_PRODUCT_HEAD" ]]; then
  echo "REFUSE reason=wrong-source expected=$REQUIRED_PRODUCT_HEAD got=$PRODUCT_HEAD"
  exit 4
fi
if [[ "$GO_IMAGE" != "$REQUIRED_GO_IMAGE" ]]; then
  echo "REFUSE reason=wrong-image"
  exit 4
fi
case "$GO_IMAGE" in *@sha256:"$REQUIRED_GO_DIGEST") ;; *) echo "REFUSE reason=image_digest_unpinned"; exit 4 ;; esac

RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
if [[ -z "${OUT_DIR:-}" ]]; then OUT_DIR="/tmp/wo-e3-out-$RUN_ID"; fi
if [[ -e "$OUT_DIR" ]]; then
  echo "REFUSE reason=existing_output path=$OUT_DIR"
  if [[ "$CONTROL" == "existing-output" ]]; then echo "CONTROL_PASS existing-output"; exit 0; fi
  exit 5
fi
mkdir -p "$OUT_DIR"
SCRATCH="${SCRATCH:-/tmp/wo-e3-scratch-$RUN_ID}"
mkdir -p "$SCRATCH"

# Ephemeral product archive + overlay (same pattern as #485)
git -C "$REPO_ROOT" archive --format=tar "$PRODUCT_HEAD" sensor | tar -xf - -C "$SCRATCH"
mkdir -p "$SCRATCH/sensor/internal/poclab/structuralei"
cp "$HARNESS_DIR/harness_mrecord_mbatch.go.txt" "$SCRATCH/sensor/internal/poclab/structuralei/harness_test.go"
echo "DEPENDENCY_485_HEAD=$REQUIRED_485_HEAD" | tee "$OUT_DIR/deps.txt"
echo "PRODUCT_HEAD=$PRODUCT_HEAD" | tee -a "$OUT_DIR/deps.txt"
sha256sum "$HARNESS_DIR/bound_table.json" | tee "$OUT_DIR/bound_table.sha256"

# Overlay M_batch probe into uploader package (unexported makeBatch).
if [[ -f "$HARNESS_DIR/harness_mbatch_uploader.go.txt" ]]; then
  cp "$HARNESS_DIR/harness_mbatch_uploader.go.txt" "$SCRATCH/sensor/internal/uploader/poc_mbatch_probe_test.go"
fi

set +e
# AG #489 finding 1: unprivileged go test needs HOME/GOCACHE/GOPATH under /tmp.
docker run --rm --pull=never --network none \
  --tmpfs /tmp:rw,exec,size=512m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 1g --pids-limit 256 \
  -e HOME=/tmp \
  -e GOCACHE=/tmp/gocache \
  -e GOPATH=/tmp/gopath \
  -e STRUCTURAL_EI_OUT=/out \
  -v "$SCRATCH/sensor:/src/sensor:ro" \
  -v "$OUT_DIR:/out:rw" \
  -w /src/sensor \
  "$GO_IMAGE" \
  sh -c 'set -e; go test ./internal/poclab/structuralei/ ./internal/uploader/ -count=1 -v -run "TestMRecord|TestAppendRefusal|TestMBatch"' \
  >"$OUT_DIR/harness.out" 2>&1
RC=$?
set -e
tail -120 "$OUT_DIR/harness.out" || true
sha256sum "$OUT_DIR/harness.out" | tee "$OUT_DIR/harness.out.sha256"
if ! grep -q 'STRUCTURAL_EI_PROBE_DONE' "$OUT_DIR/harness.out"; then
  if grep -qiE 'Cannot connect to the Docker daemon|docker: .*[Dd]aemon' "$OUT_DIR/harness.out"; then
    echo "NOT_RUN reason=docker_daemon exit=$RC"
    exit 3
  fi
  echo "REFUSE reason=harness_incomplete exit=$RC"
  exit 4
fi
echo "HARNESS_OK exit=$RC"
exit "$RC"
