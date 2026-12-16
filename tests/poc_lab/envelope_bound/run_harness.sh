#!/usr/bin/env bash
# WO-E2 envelope bound harness runner — POC / NOT_CERTIFIED
# Canonical RO/nonblocking lock BEFORE any Docker action; pinned image + source identity.
set -euo pipefail

CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PRODUCT_HEAD="de25af591b50813aff31f8fd2465034cf59d570c"
REQUIRED_GO_IMAGE="golang:1.27.1-alpine3.24@sha256:8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414"
REQUIRED_GO_DIGEST="8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414"

PRODUCT_HEAD="${PRODUCT_HEAD:-$REQUIRED_PRODUCT_HEAD}"
REPO_ROOT="${REPO_ROOT:-$(cd "$(dirname "$0")/../../.." && pwd)}"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
GO_IMAGE="${GO_IMAGE:-$REQUIRED_GO_IMAGE}"
CONTROL="${CONTROL:-}" # busy-lock | wrong-source | wrong-image | existing-output | (empty=normal)

# --- E2-02: lock FIRST (read-only open + nonblocking flock) before any Docker ---
if [[ ! -e "$CANONICAL_LOCK" ]]; then
  echo "REFUSE reason=canonical_lock_missing path=$CANONICAL_LOCK"
  exit 2
fi
exec {lock_fd}<"$CANONICAL_LOCK"
if ! flock -n "$lock_fd"; then
  echo "BLOCKED: runtime-busy lock=$CANONICAL_LOCK"
  exit 2
fi
lock_inode="$(stat -c '%d:%i' "$CANONICAL_LOCK")"
echo "LOCK_ACQUIRED path=$CANONICAL_LOCK inode=$lock_inode fd=$lock_fd"

if [[ "$CONTROL" == "busy-lock" ]]; then
  if flock -n "$CANONICAL_LOCK" true; then
    echo "CONTROL_FAIL busy-lock expected contention"
    exit 1
  fi
  echo "CONTROL_PASS busy-lock second_acquire_refused"
  exit 0
fi

refuse_wrong_source() {
  local head="$1"
  if [[ "$head" != "$REQUIRED_PRODUCT_HEAD" ]]; then
    echo "REFUSE reason=wrong-source expected=$REQUIRED_PRODUCT_HEAD got=$head"
    return 4
  fi
  return 0
}
refuse_wrong_image() {
  local img="$1"
  if [[ "$img" != "$REQUIRED_GO_IMAGE" ]]; then
    echo "REFUSE reason=wrong-image expected=$REQUIRED_GO_IMAGE got=$img"
    return 4
  fi
  case "$img" in
    *@sha256:"$REQUIRED_GO_DIGEST") ;;
    *)
      echo "REFUSE reason=image_digest_unpinned got=$img"
      return 4
      ;;
  esac
  return 0
}

if [[ "$CONTROL" == "wrong-source" ]]; then
  if refuse_wrong_source "0000000000000000000000000000000000000000"; then
    echo "CONTROL_FAIL wrong-source expected refuse"
    exit 1
  fi
  echo "CONTROL_PASS wrong-source"
  exit 0
fi

if [[ "$CONTROL" == "wrong-image" ]]; then
  if refuse_wrong_image "golang:latest"; then
    echo "CONTROL_FAIL wrong-image expected refuse"
    exit 1
  fi
  echo "CONTROL_PASS wrong-image"
  exit 0
fi

# Enforce pins for normal run
refuse_wrong_source "$PRODUCT_HEAD" || exit $?
refuse_wrong_image "$GO_IMAGE" || exit $?

RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
# Prefer explicit OUT_DIR only when set for this invocation; otherwise isolated fresh path.
if [[ -z "${OUT_DIR+x}" ]] || [[ -z "${OUT_DIR:-}" ]]; then
  OUT_DIR="/tmp/wo-e2-envelope-out-$RUN_ID"
fi
SCRATCH="${SCRATCH:-/tmp/wo-e2-envelope-scratch-$RUN_ID}"
GOMODCACHE_HOST="${GOMODCACHE_HOST:-$SCRATCH/gomodcache}"
BOOTSTRAP_NETWORK="${BOOTSTRAP_NETWORK:-1}"

if [[ "$CONTROL" == "existing-output" ]]; then
  probe="/tmp/wo-e2-existing-output-probe-$$"
  rm -rf "$probe"
  mkdir -p "$probe"
  if [[ -e "$probe" ]]; then
    echo "REFUSE reason=existing_output path=$probe"
    echo "CONTROL_PASS existing-output"
    rmdir "$probe" 2>/dev/null || true
    exit 0
  fi
  echo "CONTROL_FAIL existing-output"
  exit 1
fi
if [[ -e "$OUT_DIR" ]]; then
  echo "REFUSE reason=existing_output path=$OUT_DIR"
  exit 5
fi

mkdir -p "$SCRATCH/export" "$OUT_DIR" "$GOMODCACHE_HOST"
# Isolated evidence only — never write shared /tmp/envelope-bound-scratch.path
printf '%s\n' "$SCRATCH" > "$OUT_DIR/scratch.path"
printf '%s\n' "$OUT_DIR" > "$OUT_DIR/out.path"

echo "PRODUCT_HEAD=$PRODUCT_HEAD"
echo "SCRATCH=$SCRATCH"
echo "OUT_DIR=$OUT_DIR"
echo "GO_IMAGE=$GO_IMAGE"

git -C "$REPO_ROOT" rev-parse --verify "${PRODUCT_HEAD}^{commit}" >/dev/null
SOURCE_ARCHIVE_SHA="$(git -C "$REPO_ROOT" archive --format=tar "$PRODUCT_HEAD" sensor | sha256sum | awk '{print $1}')"
echo "SOURCE_ARCHIVE_SHA256=$SOURCE_ARCHIVE_SHA" | tee "$OUT_DIR/source_archive.sha256"
git -C "$REPO_ROOT" archive --format=tar "$PRODUCT_HEAD" sensor | tar -xf - -C "$SCRATCH/export"
mkdir -p "$SCRATCH/export/sensor/internal/poclab/envelopebound"
cp "$HARNESS_DIR/harness_test.go.txt" "$SCRATCH/export/sensor/internal/poclab/envelopebound/harness_test.go"

: > "$OUT_DIR/export_file_sha256sums.txt"
while IFS= read -r -d '' f; do
  sha256sum "$f" >> "$OUT_DIR/export_file_sha256sums.txt"
done < <(find "$SCRATCH/export/sensor" -type f -print0 | sort -z)
sha256sum "$OUT_DIR/export_file_sha256sums.txt" | tee "$OUT_DIR/export_inventory.sha256"
sha256sum "$SCRATCH/export/sensor/internal/poclab/envelopebound/harness_test.go" | tee "$OUT_DIR/overlay_harness.sha256"
echo "SOURCE_EXPORT_IDENTITY product_head=$PRODUCT_HEAD archive_sha256=$SOURCE_ARCHIVE_SHA inventory=$(awk '{print $1}' "$OUT_DIR/export_inventory.sha256")" | tee "$OUT_DIR/source_export_identity.txt"

DOCKER_COMMON=(
  --rm
  --read-only
  --tmpfs /tmp:rw,exec,size=2g,mode=1777
  --cap-drop ALL
  --security-opt no-new-privileges:true
  --user 1000:1000
  --cpus 2
  --memory 2g
  --pids-limit 256
  -e GOCACHE=/tmp/go-cache
  -e GOMODCACHE=/gomodcache
  -e CGO_ENABLED=0
  -e TZ=UTC
  -e LC_ALL=C.UTF-8
  -e ENVELOPE_BOUND_OUT=/out
  -v "$SCRATCH/export/sensor:/src:rw"
  -v "$GOMODCACHE_HOST:/gomodcache:rw"
  -v "$OUT_DIR:/out:rw"
  -w /src
)

if [[ "$BOOTSTRAP_NETWORK" == "1" ]]; then
  echo "BOOTSTRAP: one contained go mod download (network allowed)"
  docker run "${DOCKER_COMMON[@]}" --network bridge "$GO_IMAGE" \
    go mod download
else
  echo "BOOTSTRAP: skipped (cache assumed warm)"
fi

echo "RUN: go test --network=none"
set +e
docker run "${DOCKER_COMMON[@]}" --network none "$GO_IMAGE" \
  go test ./internal/poclab/envelopebound/ -count=1 -v
RC=$?
set -e

{
  echo "exit=$RC"
  echo "product_head=$PRODUCT_HEAD"
  echo "go_image=$GO_IMAGE"
  echo "source_archive_sha256=$SOURCE_ARCHIVE_SHA"
  ls -la "$OUT_DIR"
  find "$OUT_DIR" -type f -print0 | sort -z | while IFS= read -r -d '' f; do
    sha256sum "$f"
  done
} | tee "$OUT_DIR/runner_summary.txt"
sha256sum "$OUT_DIR/runner_summary.txt"

exit "$RC"
