#!/usr/bin/env bash
# WO-E2 Core IngestionValidator hop — POC / NOT_CERTIFIED
# Canonical RO/nonblocking lock BEFORE any Docker; pinned Maven image + fixture identity.
set -euo pipefail

CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PRODUCT_HEAD="de25af591b50813aff31f8fd2465034cf59d570c"
REQUIRED_MAVEN_IMAGE="maven:3.9.9-eclipse-temurin-21-alpine@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a"
REQUIRED_MAVEN_DIGEST="5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a"
REQUIRED_FIXTURE_PATH_FILE="/home/gagan/amrudai-poc/b2-successor-de25.path"
REQUIRED_MAVEN_CACHE="/home/gagan/amrudai-poc/b2-maven-cache-20261215"
# Frozen exact-source + class identity (git archive of PRODUCT_HEAD core/ + offline compile)
REQUIRED_SOURCE_TAR_SHA256="3225b796c9e24c4beb24077ade6b0981c7091f4372504ac8bce5072527a1bdfe"
REQUIRED_IV_CLASS_SHA256="fc2c17ebfde6b79859c8a94b772c311ecaa28e5b3d81e4b403574bd4c1cac898"
REQUIRED_GO_BATCH_SHA256="c1e7cebe91a5868929d7fd3c8a99d133953592917d0a76d26abda5146d6c6be2"
REQUIRED_GO_BATCH_BYTES=1698

PRODUCT_HEAD="${PRODUCT_HEAD:-$REQUIRED_PRODUCT_HEAD}"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
MAVEN_IMAGE="${MAVEN_IMAGE:-$REQUIRED_MAVEN_IMAGE}"
FIXTURE_ROOT="${FIXTURE_ROOT:-$(cat "$REQUIRED_FIXTURE_PATH_FILE" 2>/dev/null || true)}"
MAVEN_CACHE="${MAVEN_CACHE:-$REQUIRED_MAVEN_CACHE}"
GO_BYTES_DIR="${GO_BYTES_DIR:-}"
CONTROL="${CONTROL:-}"
MUTANT="${MUTANT:-0}" # 1 = disabled-gate mutant (must exit nonzero with discriminating ASSERT_FAIL)
GO_TRANSPORT_REQUIRED="${GO_TRANSPORT_REQUIRED:-0}" # 1 = strict pinned-byte validateAndExtract oracle

# --- E2-02: lock FIRST before any Docker ---
if [[ ! -e "$CANONICAL_LOCK" ]]; then
  echo "REFUSE reason=canonical_lock_missing path=$CANONICAL_LOCK"
  exit 2
fi
exec {lock_fd}<"$CANONICAL_LOCK"
if ! flock -n "$lock_fd"; then
  echo "BLOCKED: runtime-busy lock=$CANONICAL_LOCK"
  exit 2
fi
echo "LOCK_ACQUIRED path=$CANONICAL_LOCK inode=$(stat -c '%d:%i' "$CANONICAL_LOCK") fd=$lock_fd"

if [[ "$CONTROL" == "busy-lock" ]]; then
  if flock -n "$CANONICAL_LOCK" true; then
    echo "CONTROL_FAIL busy-lock expected contention"
    exit 1
  fi
  echo "CONTROL_PASS busy-lock second_acquire_refused"
  exit 0
fi

# R485-19-01: producer-stage setup failure (exit 137) must classify as NOT_RUN, not product defect.
if [[ "$CONTROL" == "producer-setup-failure" ]]; then
  OUT_DIR="${OUT_DIR:-/tmp/wo-e2-producer-setup-$$}"
  mkdir -p "$OUT_DIR"
  printf '%s\n' 'docker: simulated killed / connection reset' >"$OUT_DIR/product_compile.out"
  COMPILE_RC=137
  if grep -qiE 'Cannot connect to the Docker daemon|docker: .*[Dd]aemon|connection reset|EOF|killed|signal: killed|out of memory|Cannot start|OCI runtime' "$OUT_DIR/product_compile.out" \
    || [[ "$COMPILE_RC" -eq 137 ]] || [[ "$COMPILE_RC" -eq 143 ]] || [[ "$COMPILE_RC" -eq 255 ]]; then
    echo "NOT_RUN reason=container_or_compile_setup_failure_product_stage exit=$COMPILE_RC"
    echo "CONTROL_PASS producer-setup-failure"
    exit 0
  fi
  echo "CONTROL_FAIL producer-setup-failure expected NOT_RUN for exit=137"
  exit 1
fi

refuse_wrong_source() {
  local head="$1" root="$2"
  if [[ "$head" != "$REQUIRED_PRODUCT_HEAD" ]]; then
    echo "REFUSE reason=wrong-source expected=$REQUIRED_PRODUCT_HEAD got=$head"
    return 4
  fi
  if [[ -z "$root" || ! -d "$root/core" ]]; then
    echo "REFUSE reason=wrong-source missing_fixture_root root=$root"
    return 4
  fi
  if [[ ! -f "$root/source.tar" ]]; then
    echo "REFUSE reason=wrong-source missing_source_tar root=$root"
    return 4
  fi
  local got_tar
  got_tar="$(sha256sum "$root/source.tar" | awk '{print $1}')"
  if [[ "$got_tar" != "$REQUIRED_SOURCE_TAR_SHA256" ]]; then
    echo "REFUSE reason=source_tar_mismatch expected=$REQUIRED_SOURCE_TAR_SHA256 got=$got_tar"
    return 4
  fi
  return 0
}

refuse_class_identity() {
  local iv_class="$1"
  if [[ ! -f "$iv_class" ]]; then
    echo "REFUSE reason=missing_IngestionValidator_class path=$iv_class"
    return 4
  fi
  local got
  got="$(sha256sum "$iv_class" | awk '{print $1}')"
  if [[ "$got" != "$REQUIRED_IV_CLASS_SHA256" ]]; then
    echo "REFUSE reason=class_digest_mismatch path=$iv_class expected=$REQUIRED_IV_CLASS_SHA256 got=$got"
    return 4
  fi
  echo "CLASS_IDENTITY path=$iv_class sha256=$got"
  return 0
}
refuse_wrong_image() {
  local img="$1"
  if [[ "$img" != "$REQUIRED_MAVEN_IMAGE" ]]; then
    echo "REFUSE reason=wrong-image expected=$REQUIRED_MAVEN_IMAGE got=$img"
    return 4
  fi
  case "$img" in
    *@sha256:"$REQUIRED_MAVEN_DIGEST") ;;
    *)
      echo "REFUSE reason=image_digest_unpinned got=$img"
      return 4
      ;;
  esac
  return 0
}

if [[ "$CONTROL" == "wrong-source" ]]; then
  if refuse_wrong_source "0000000000000000000000000000000000000000" "/tmp/no-such-fixture"; then
    echo "CONTROL_FAIL wrong-source"
    exit 1
  fi
  echo "CONTROL_PASS wrong-source"
  exit 0
fi
if [[ "$CONTROL" == "wrong-image" ]]; then
  if refuse_wrong_image "maven:latest"; then
    echo "CONTROL_FAIL wrong-image"
    exit 1
  fi
  echo "CONTROL_PASS wrong-image"
  exit 0
fi
if [[ "$CONTROL" == "mismatched-class" ]]; then
  # Discriminating negative: correctly labelled PRODUCT_HEAD + source.tar, but wrong class bytes.
  refuse_wrong_source "$REQUIRED_PRODUCT_HEAD" "$FIXTURE_ROOT" || exit $?
  tmp_iv="$(mktemp /tmp/wo-e2-stale-iv-XXXXXX.class)"
  printf 'STALE_CLASS_BYTES_NOT_PRODUCT\n' > "$tmp_iv"
  if refuse_class_identity "$tmp_iv"; then
    rm -f "$tmp_iv"
    echo "CONTROL_FAIL mismatched-class expected digest refusal"
    exit 1
  fi
  rm -f "$tmp_iv"
  echo "CONTROL_PASS mismatched-class"
  exit 0
fi

refuse_wrong_source "$PRODUCT_HEAD" "$FIXTURE_ROOT" || exit $?
refuse_wrong_image "$MAVEN_IMAGE" || exit $?
if [[ "$MAVEN_CACHE" != "$REQUIRED_MAVEN_CACHE" ]]; then
  echo "REFUSE reason=wrong-source maven_cache_override got=$MAVEN_CACHE"
  exit 4
fi

RUN_ID="${RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
if [[ -z "${OUT_DIR+x}" ]] || [[ -z "${OUT_DIR:-}" ]]; then
  OUT_DIR="/tmp/wo-e2-core-hop-out-$RUN_ID"
fi

if [[ "$CONTROL" == "existing-output" ]]; then
  # Exercise the NORMAL runner branch (existing OUT_DIR must refuse), not a canned probe path.
  OUT_DIR="/tmp/wo-e2-core-existing-output-$$"
  rm -rf "$OUT_DIR"
  mkdir -p "$OUT_DIR"
fi
if [[ -e "$OUT_DIR" ]]; then
  echo "REFUSE reason=existing_output path=$OUT_DIR"
  if [[ "$CONTROL" == "existing-output" ]]; then
    echo "CONTROL_PASS existing-output"
    rm -rf "$OUT_DIR"
    exit 0
  fi
  exit 5
fi
if [[ "$CONTROL" == "existing-output" ]]; then
  echo "CONTROL_FAIL existing-output expected refuse on existing OUT_DIR"
  exit 1
fi

mkdir -p "$OUT_DIR"
echo "PRODUCT_HEAD=$PRODUCT_HEAD"
echo "FIXTURE_ROOT=$FIXTURE_ROOT"
echo "MAVEN_CACHE=$MAVEN_CACHE"
echo "OUT_DIR=$OUT_DIR"
echo "MAVEN_IMAGE=$MAVEN_IMAGE"
echo "MUTANT=$MUTANT"

# Cache inventory: hash artifact BYTES (not path names)
if [[ -d "$MAVEN_CACHE" ]]; then
  : > "$OUT_DIR/maven_cache_bytes.sha256sums"
  # Bound inventory to jars actually used (exact pins) — byte hashes
  for j in \
    "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar" \
    "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar" \
    "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar" \
    "$MAVEN_CACHE/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.17.2/jackson-datatype-jsr310-2.17.2.jar" \
    "$MAVEN_CACHE/org/springframework/spring-web/6.1.13/spring-web-6.1.13.jar" \
    "$MAVEN_CACHE/org/springframework/spring-core/6.1.13/spring-core-6.1.13.jar" \
    "$MAVEN_CACHE/org/springframework/spring-beans/6.1.13/spring-beans-6.1.13.jar" \
    "$MAVEN_CACHE/org/springframework/spring-jcl/6.1.13/spring-jcl-6.1.13.jar" \
    "$MAVEN_CACHE/org/springframework/spring-context/6.1.13/spring-context-6.1.13.jar" \
    "$MAVEN_CACHE/org/springframework/spring-aop/6.1.13/spring-aop-6.1.13.jar" \
    "$MAVEN_CACHE/org/springframework/spring-expression/6.1.13/spring-expression-6.1.13.jar" \
    "$MAVEN_CACHE/io/micrometer/micrometer-core/1.13.4/micrometer-core-1.13.4.jar" \
    "$MAVEN_CACHE/org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar" \
    "$MAVEN_CACHE/jakarta/annotation/jakarta.annotation-api/2.1.1/jakarta.annotation-api-2.1.1.jar"
  do
    if [[ -f "$j" ]]; then
      sha256sum "$j" >> "$OUT_DIR/maven_cache_bytes.sha256sums"
    else
      echo "MISSING_PINNED_JAR=$j" | tee -a "$OUT_DIR/maven_cache_path.txt"
    fi
  done
  sha256sum "$OUT_DIR/maven_cache_bytes.sha256sums" | tee "$OUT_DIR/maven_cache_inventory.sha256"
else
  echo "NOT_RUN reason=missing_maven_cache"
  exit 3
fi

sha256sum "$FIXTURE_ROOT/source.tar" | tee "$OUT_DIR/source.tar.sha256"

PROBE_SRC="$HARNESS_DIR/CoreRecordSizeProbe.java"
cp "$PROBE_SRC" "$OUT_DIR/CoreRecordSizeProbe.java"
sha256sum "$OUT_DIR/CoreRecordSizeProbe.java" | tee "$OUT_DIR/probe_src.sha256"

# Optional Go-generated transport bytes (from run_harness OUT_DIR)
GO_MOUNT_ARGS=()
GO_ENV_ARGS=(-e GO_BYTES_DIR= -e GO_TRANSPORT_REQUIRED="$GO_TRANSPORT_REQUIRED" -e REQUIRED_GO_BATCH_SHA256="$REQUIRED_GO_BATCH_SHA256" -e REQUIRED_GO_BATCH_BYTES="$REQUIRED_GO_BATCH_BYTES")
if [[ -n "$GO_BYTES_DIR" && -d "$GO_BYTES_DIR" ]]; then
  GO_MOUNT_ARGS=(-v "$GO_BYTES_DIR:/go-bytes:ro")
  GO_ENV_ARGS+=(-e GO_BYTES_DIR=/go-bytes)
  find "$GO_BYTES_DIR" -maxdepth 1 -type f -name 'go_*.json' -print0 | sort -z | while IFS= read -r -d '' f; do
    sha256sum "$f"
  done | tee "$OUT_DIR/go_bytes_inventory.sha256sums" || true
elif [[ "$GO_TRANSPORT_REQUIRED" == "1" ]]; then
  echo "REFUSE reason=GO_TRANSPORT_REQUIRED_but_GO_BYTES_DIR_missing"
  exit 4
fi

# Canonical product-class producer: compile IngestionValidator (+transitive) from source.tar
# with -g -parameters (Lead Note 34 §3.1 / R485-18-01). Probe javac is separate and must not
# be implied as the validator producer.
PRODUCT_CLASSES="$OUT_DIR/product-classes"
mkdir -p "$PRODUCT_CLASSES" "$OUT_DIR/product-src-extract"
set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,exec,size=768m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 1g --pids-limit 256 \
  -e MAVEN_CONFIG=/tmp/.m2 \
  -e REQUIRED_IV_CLASS_SHA256="$REQUIRED_IV_CLASS_SHA256" \
  -v "$FIXTURE_ROOT/source.tar:/fixture/source.tar:ro" \
  -v "$MAVEN_CACHE:/seed:ro" \
  -v "$OUT_DIR:/out:rw" \
  "$MAVEN_IMAGE" \
  sh -c '
set -euo pipefail
javac -version > /out/javac.version.txt 2>&1
java -version > /out/java.version.txt 2>&1
mkdir -p /tmp/src-extract /out/product-classes
tar -xf /fixture/source.tar -C /tmp/src-extract
SRC=/tmp/src-extract/core/src/main/java
test -f "$SRC/com/platform/core/ingestion/IngestionValidator.java"
CP=""
: > /out/compile_dep_jars.sha256sums
for j in \
  /seed/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar \
  /seed/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar \
  /seed/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar \
  /seed/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.17.2/jackson-datatype-jsr310-2.17.2.jar \
  /seed/org/springframework/spring-web/6.1.13/spring-web-6.1.13.jar \
  /seed/org/springframework/spring-core/6.1.13/spring-core-6.1.13.jar \
  /seed/org/springframework/spring-beans/6.1.13/spring-beans-6.1.13.jar \
  /seed/org/springframework/spring-jcl/6.1.13/spring-jcl-6.1.13.jar \
  /seed/org/springframework/spring-context/6.1.13/spring-context-6.1.13.jar \
  /seed/org/springframework/spring-aop/6.1.13/spring-aop-6.1.13.jar \
  /seed/org/springframework/spring-expression/6.1.13/spring-expression-6.1.13.jar \
  /seed/io/micrometer/micrometer-core/1.13.4/micrometer-core-1.13.4.jar \
  /seed/org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar \
  /seed/jakarta/annotation/jakarta.annotation-api/2.1.1/jakarta.annotation-api-2.1.1.jar
do
  if [ ! -f "$j" ]; then
    echo "REFUSE reason=missing_pinned_jar path=$j"
    exit 4
  fi
  sha256sum "$j" >> /out/compile_dep_jars.sha256sums
  if [ -z "$CP" ]; then CP="$j"; else CP="$CP:$j"; fi
done
# Exact canonical argv (R485-18-01): -g -parameters --release 21, sourcepath from source.tar
COMPILE_ARGV="javac -J-Xmx512m -g -parameters --release 21 -cp <14-pinned-jars> -sourcepath $SRC -d /out/product-classes $SRC/com/platform/core/ingestion/IngestionValidator.java"
printf "%s\n" "$COMPILE_ARGV" > /out/compile_argv.txt
javac -J-Xmx512m -g -parameters --release 21 -cp "$CP" -sourcepath "$SRC" -d /out/product-classes \
  "$SRC/com/platform/core/ingestion/IngestionValidator.java"
find /out/product-classes -type f -name "*.class" -print0 | sort -z | while IFS= read -r -d "" f; do
  sha256sum "$f"
done > /out/product_class_inventory.sha256sums
IV=/out/product-classes/com/platform/core/ingestion/IngestionValidator.class
test -f "$IV"
GOT=$(sha256sum "$IV" | awk "{print \$1}")
echo "COMPILED_IV_SHA256=$GOT" | tee /out/IngestionValidator.class.sha256
if [ "$GOT" != "$REQUIRED_IV_CLASS_SHA256" ]; then
  echo "REFUSE reason=class_digest_mismatch expected=$REQUIRED_IV_CLASS_SHA256 got=$GOT"
  exit 4
fi
{
  echo "{"
  echo "  \"schema\": \"POC_WO_E2_PRODUCT_CLASS_COMPILE_RECEIPT_V1\","
  echo "  \"product_head\": \"de25af591b50813aff31f8fd2465034cf59d570c\","
  echo "  \"source_tar_sha256\": \"3225b796c9e24c4beb24077ade6b0981c7091f4372504ac8bce5072527a1bdfe\","
  printf "  \"javac_argv\": \"%s\",\n" "$(tr "\n" " " < /out/compile_argv.txt | sed "s/\"/\\\\\"/g")"
  printf "  \"javac_version\": \"%s\",\n" "$(tr "\n" " " < /out/javac.version.txt | sed "s/\"/\\\\\"/g")"
  printf "  \"java_version\": \"%s\",\n" "$(tr "\n" " " < /out/java.version.txt | sed "s/\"/\\\\\"/g")"
  echo "  \"flags\": [\"-J-Xmx512m\", \"-g\", \"-parameters\", \"--release 21\"],"
  echo "  \"ingestion_validator_class_sha256\": \"$GOT\","
  echo "  \"probe_compile_separate\": true,"
  echo "  \"dependency_jar_sha256sums_file\": \"compile_dep_jars.sha256sums\","
  echo "  \"class_inventory_sha256sums_file\": \"product_class_inventory.sha256sums\","
  echo "  \"note\": \"Probe javac compiles only CoreRecordSizeProbe.java and does not produce IngestionValidator.class\""
  echo "}"
} > /out/product_compile_receipt.json
echo "COMPILE_RECEIPT_BYTES=$(wc -c < /out/product_compile_receipt.json)"
echo "PRODUCT_COMPILE_OK classes=$(find /out/product-classes -name "*.class" | wc -l)"
' > "$OUT_DIR/product_compile.out" 2>&1
COMPILE_RC=$?
set -e
cat "$OUT_DIR/product_compile.out"
sha256sum "$OUT_DIR/product_compile.out" | tee "$OUT_DIR/product_compile.out.sha256" || true
if [[ "$COMPILE_RC" -ne 0 ]]; then
  # R485-19-01: container/setup failures (exit 137/killed/connection-reset/daemon)
  # are NOT_RUN — never product_class_compile_failed. Preserve source/image/class
  # identity refusals separately (those exit before this stage).
  if grep -qiE 'Cannot connect to the Docker daemon|docker: .*[Dd]aemon|connection reset|EOF|killed|signal: killed|out of memory|Cannot start|OCI runtime' "$OUT_DIR/product_compile.out" \
    || [[ "$COMPILE_RC" -eq 137 ]] || [[ "$COMPILE_RC" -eq 143 ]] || [[ "$COMPILE_RC" -eq 255 ]]; then
    echo "NOT_RUN reason=container_or_compile_setup_failure_product_stage exit=$COMPILE_RC"
    exit 3
  fi
  # Discriminating compile assertion failure (javac/product source) remains REFUSE.
  if grep -qiE 'error: |javac: |cannot find symbol|package .* does not exist' "$OUT_DIR/product_compile.out"; then
    echo "REFUSE reason=product_class_compile_failed exit=$COMPILE_RC"
    exit 4
  fi
  echo "NOT_RUN reason=product_compile_nondiscriminating_failure exit=$COMPILE_RC"
  exit 3
fi
CLASSES="$PRODUCT_CLASSES"
IV_CLASS="$CLASSES/com/platform/core/ingestion/IngestionValidator.class"
refuse_class_identity "$IV_CLASS" || exit $?
echo "FIXTURE_IDENTITY product_head=$REQUIRED_PRODUCT_HEAD root=$FIXTURE_ROOT classes=$CLASSES source_tar_sha256=$REQUIRED_SOURCE_TAR_SHA256 iv_sha256=$REQUIRED_IV_CLASS_SHA256 producer=source.tar+-g+-parameters" | tee "$OUT_DIR/fixture_identity.txt"

# Exact pinned classpath only (no wildcard version discovery). Probe compile is SEPARATE from product compile.
set +e
docker run --rm --pull=never --network none --read-only \
  --tmpfs /tmp:rw,exec,size=768m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 1 --memory 1g --pids-limit 256 \
  -e MAVEN_CONFIG=/tmp/.m2 \
  -e WO_E2_DISABLE_VALIDATE_BATCH_BOUNDS="$MUTANT" \
  -e LABEL_SIZE_GATE_ONLY=1 \
  "${GO_ENV_ARGS[@]}" \
  -v "$CLASSES:/classes:ro" \
  -v "$MAVEN_CACHE:/seed:ro" \
  -v "$OUT_DIR:/out:rw" \
  "${GO_MOUNT_ARGS[@]}" \
  "$MAVEN_IMAGE" \
  sh -c '
set -e
CP=/classes
for j in \
  /seed/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar \
  /seed/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar \
  /seed/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar \
  /seed/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.17.2/jackson-datatype-jsr310-2.17.2.jar \
  /seed/org/springframework/spring-web/6.1.13/spring-web-6.1.13.jar \
  /seed/org/springframework/spring-core/6.1.13/spring-core-6.1.13.jar \
  /seed/org/springframework/spring-beans/6.1.13/spring-beans-6.1.13.jar \
  /seed/org/springframework/spring-jcl/6.1.13/spring-jcl-6.1.13.jar \
  /seed/org/springframework/spring-context/6.1.13/spring-context-6.1.13.jar \
  /seed/org/springframework/spring-aop/6.1.13/spring-aop-6.1.13.jar \
  /seed/org/springframework/spring-expression/6.1.13/spring-expression-6.1.13.jar \
  /seed/io/micrometer/micrometer-core/1.13.4/micrometer-core-1.13.4.jar \
  /seed/org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar \
  /seed/jakarta/annotation/jakarta.annotation-api/2.1.1/jakarta.annotation-api-2.1.1.jar
do
  if [ ! -f "$j" ]; then
    echo "REFUSE reason=missing_pinned_jar path=$j"
    exit 4
  fi
  CP="$CP:$j"
done
echo "CP_ENTRIES=$(echo "$CP" | tr : "\n" | grep -c .)"
echo "PROBE_COMPILE_ARGV=javac --release 21 -cp <product-classes+14-jars> -d /tmp /out/CoreRecordSizeProbe.java"
javac --release 21 -cp "$CP" -d /tmp /out/CoreRecordSizeProbe.java
java -cp "/tmp:$CP" CoreRecordSizeProbe
' > "$OUT_DIR/core_hop.out" 2>&1
RC=$?
set -e

echo "CORE_HOP_EXIT=$RC MUTANT=$MUTANT GO_TRANSPORT_REQUIRED=$GO_TRANSPORT_REQUIRED" | tee -a "$OUT_DIR/core_hop.out"
tail -120 "$OUT_DIR/core_hop.out"
sha256sum "$OUT_DIR/core_hop.out" | tee "$OUT_DIR/core_hop.out.sha256"

# Setup/daemon failure is NOT_RUN (Lead Note 33), never mutant success
if ! grep -q 'CORE_HOP_PROBE_DONE' "$OUT_DIR/core_hop.out"; then
  if grep -qiE 'Cannot connect to the Docker daemon|docker: .*[Dd]aemon|javac:|error:|Exception' "$OUT_DIR/core_hop.out"; then
    echo "NOT_RUN reason=container_or_compile_setup_failure exit=$RC"
    exit 3
  fi
fi

# Failing-first mutant: exact intended discrimination only (R485-18-02)
EXPECTED_MUTANT_ASSERT_COUNT=3
if [[ "$MUTANT" == "1" ]]; then
  if ! grep -q 'CORE_HOP_PROBE_DONE' "$OUT_DIR/core_hop.out"; then
    echo "NOT_RUN reason=mutant_without_probe_completion exit=$RC"
    exit 3
  fi
  if ! grep -q 'PROBE_EXIT nonzero' "$OUT_DIR/core_hop.out"; then
    echo "NOT_RUN reason=mutant_missing_PROBE_EXIT_marker exit=$RC"
    exit 3
  fi
  INTENDED_COUNT="$(grep -c 'ASSERT_FAIL mutant expected REJECT for' "$OUT_DIR/core_hop.out" || true)"
  OTHER_ASSERT_COUNT="$(grep 'ASSERT_FAIL' "$OUT_DIR/core_hop.out" | grep -c -v 'ASSERT_FAIL mutant expected REJECT for' || true)"
  for need in record_above_524288 body_above_2097152 records_1001; do
    if ! grep -q "ASSERT_FAIL mutant expected REJECT for ${need}" "$OUT_DIR/core_hop.out"; then
      echo "NOT_RUN reason=mutant_missing_intended_assert id=$need"
      exit 3
    fi
  done
  if [[ "$INTENDED_COUNT" -ne "$EXPECTED_MUTANT_ASSERT_COUNT" ]]; then
    echo "CONTROL_FAIL disabled-gate-mutant intended_assert_count=$INTENDED_COUNT expected=$EXPECTED_MUTANT_ASSERT_COUNT"
    exit 1
  fi
  if [[ "$OTHER_ASSERT_COUNT" -ne 0 ]]; then
    echo "CONTROL_FAIL disabled-gate-mutant unexpected_ASSERT_FAIL_count=$OTHER_ASSERT_COUNT (transport/setup must not mask)"
    exit 1
  fi
  if [[ "$RC" -eq 0 ]]; then
    echo "CONTROL_FAIL disabled-gate-mutant expected nonzero exit"
    exit 1
  fi
  echo "CONTROL_PASS disabled-gate-mutant exit=$RC intended_assert_count=$INTENDED_COUNT unexpected_assert_count=0"
  exit 0
fi

exit "$RC"
