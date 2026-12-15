#!/usr/bin/env bash
# WO-E2 envelope bound harness runner — POC / NOT_CERTIFIED
# Uses REAL Sensor observation encoder at product head; no product-code change.
set -euo pipefail

PRODUCT_HEAD="${PRODUCT_HEAD:-de25af591b50813aff31f8fd2465034cf59d570c}"
REPO_ROOT="${REPO_ROOT:-$(cd "$(dirname "$0")/../../.." && pwd)}"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
GO_IMAGE="${GO_IMAGE:-golang:1.27.1-alpine3.24@sha256:8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414}"
SCRATCH="${SCRATCH:-$(mktemp -d /tmp/envelope-bound-XXXXXX)}"
OUT_DIR="${OUT_DIR:-$SCRATCH/out}"
GOMODCACHE_HOST="${GOMODCACHE_HOST:-$SCRATCH/gomodcache}"
BOOTSTRAP_NETWORK="${BOOTSTRAP_NETWORK:-1}"

mkdir -p "$SCRATCH/export" "$OUT_DIR" "$GOMODCACHE_HOST"
printf '%s\n' "$SCRATCH" > /tmp/envelope-bound-scratch.path

echo "PRODUCT_HEAD=$PRODUCT_HEAD"
echo "SCRATCH=$SCRATCH"
echo "GO_IMAGE=$GO_IMAGE"

# Exact product sensor tree (ephemeral export; not committed).
git -C "$REPO_ROOT" archive --format=tar "$PRODUCT_HEAD" sensor | tar -xf - -C "$SCRATCH/export"
# Overlay harness into a same-module package that can import internal/.
mkdir -p "$SCRATCH/export/sensor/internal/poclab/envelopebound"
cp "$HARNESS_DIR/harness_test.go.txt" "$SCRATCH/export/sensor/internal/poclab/envelopebound/harness_test.go"

# Record export + overlay digests.
(
  cd "$SCRATCH/export"
  find sensor -type f | sort | while read -r f; do
    sha256sum "$f"
  done
) > "$OUT_DIR/export_file_sha256sums.txt"
sha256sum "$OUT_DIR/export_file_sha256sums.txt" | tee "$OUT_DIR/export_inventory.sha256"
sha256sum "$SCRATCH/export/sensor/internal/poclab/envelopebound/harness_test.go" | tee "$OUT_DIR/overlay_harness.sha256"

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

# Capture combined measurement lines + report hashes
{
  echo "exit=$RC"
  echo "product_head=$PRODUCT_HEAD"
  ls -la "$OUT_DIR"
  sha256sum "$OUT_DIR"/*.json "$OUT_DIR"/*.sha256 "$OUT_DIR"/*.txt 2>/dev/null || true
} | tee "$OUT_DIR/runner_summary.txt"
sha256sum "$OUT_DIR/runner_summary.txt"

exit "$RC"
