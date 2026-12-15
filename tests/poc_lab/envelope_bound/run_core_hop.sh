#!/usr/bin/env bash
# WO-E2 Core IngestionValidator hop — POC / NOT_CERTIFIED
# Pinned Maven image; offline cache if present; network none after optional one bootstrap.
set -euo pipefail

PRODUCT_HEAD="${PRODUCT_HEAD:-de25af591b50813aff31f8fd2465034cf59d570c}"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
MAVEN_IMAGE="${MAVEN_IMAGE:-maven:3.9.9-eclipse-temurin-21-alpine@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a}"
FIXTURE_ROOT="${FIXTURE_ROOT:-$(cat /home/gagan/amrudai-poc/b2-successor-de25.path 2>/dev/null || true)}"
MAVEN_CACHE="${MAVEN_CACHE:-/home/gagan/amrudai-poc/b2-maven-cache-20261215}"
OUT_DIR="${OUT_DIR:-$(mktemp -d /tmp/wo-e2-core-hop-XXXXXX)}"
mkdir -p "$OUT_DIR"

echo "PRODUCT_HEAD=$PRODUCT_HEAD"
echo "FIXTURE_ROOT=$FIXTURE_ROOT"
echo "MAVEN_CACHE=$MAVEN_CACHE"
echo "OUT_DIR=$OUT_DIR"
echo "MAVEN_IMAGE=$MAVEN_IMAGE"

if [[ -z "$FIXTURE_ROOT" || ! -d "$FIXTURE_ROOT/core" ]]; then
  echo "NOT_RUN reason=missing_de25_fixture_tree"
  exit 3
fi

# Record cache digest (read-only inventory)
if [[ -d "$MAVEN_CACHE" ]]; then
  (cd "$(dirname "$MAVEN_CACHE")" && find "$(basename "$MAVEN_CACHE")" -type f | sort | sha256sum) | tee "$OUT_DIR/maven_cache_filelist.sha256"
  echo "MAVEN_CACHE_PATH=$MAVEN_CACHE" | tee "$OUT_DIR/maven_cache_path.txt"
else
  echo "MAVEN_CACHE_MISSING=1" | tee "$OUT_DIR/maven_cache_path.txt"
fi

# Prefer engineering classes + jackson from seed cache (Codex native-probe pattern).
CLASSES="$FIXTURE_ROOT/core/target-engineering/classes"
if [[ ! -d "$CLASSES" ]]; then
  CLASSES="$FIXTURE_ROOT/core/target/classes"
fi
if [[ ! -d "$CLASSES" ]]; then
  echo "NOT_RUN reason=missing_compiled_core_classes"
  exit 3
fi

CP_JARS=""
for j in \
  "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar" \
  "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar" \
  "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar" \
  "$MAVEN_CACHE/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.17.2/jackson-datatype-jsr310-2.17.2.jar" \
  "$MAVEN_CACHE/org/springframework/spring-web/6.1.14/spring-web-6.1.14.jar" \
  "$MAVEN_CACHE/org/springframework/spring-core/6.1.14/spring-core-6.1.14.jar" \
  "$MAVEN_CACHE/org/springframework/spring-beans/6.1.14/spring-beans-6.1.14.jar" \
  "$MAVEN_CACHE/org/springframework/spring-context/6.1.14/spring-context-6.1.14.jar" \
  "$MAVEN_CACHE/org/springframework/spring-aop/6.1.14/spring-aop-6.1.14.jar" \
  "$MAVEN_CACHE/org/springframework/spring-expression/6.1.14/spring-expression-6.1.14.jar" \
  "$MAVEN_CACHE/io/micrometer/micrometer-core/1.13.6/micrometer-core-1.13.6.jar" \
  "$MAVEN_CACHE/org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar"
 do
  if [[ -f "$j" ]]; then
    CP_JARS="$CP_JARS:$j"
  fi
done

# Discover actual jackson/spring versions present if pins missing
if [[ ! -f "$MAVEN_CACHE/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar" ]]; then
  mapfile -t FOUND < <(find "$MAVEN_CACHE" -name 'jackson-databind-*.jar' 2>/dev/null | head -3)
  echo "JACKSON_DATABIND_CANDIDATES=${FOUND[*]-}" | tee -a "$OUT_DIR/maven_cache_path.txt"
fi

PROBE_SRC="$HARNESS_DIR/CoreRecordSizeProbe.java"
cp "$PROBE_SRC" "$OUT_DIR/CoreRecordSizeProbe.java"
sha256sum "$OUT_DIR/CoreRecordSizeProbe.java" | tee "$OUT_DIR/probe_src.sha256"

set +e
docker run --rm --network none --read-only \
  --tmpfs /tmp:rw,exec,size=768m,mode=1777 \
  --cap-drop ALL --security-opt no-new-privileges:true \
  --user 1000:1000 --cpus 2 --memory 1g --pids-limit 256 \
  -e MAVEN_CONFIG=/tmp/.m2 \
  -v "$CLASSES:/classes:ro" \
  -v "$MAVEN_CACHE:/seed:ro" \
  -v "$OUT_DIR:/out:rw" \
  "$MAVEN_IMAGE" \
  sh -c '
set -e
# Build classpath from seed jars that exist
CP=/classes
for j in /seed/com/fasterxml/jackson/core/jackson-core/*/jackson-core-*.jar \
         /seed/com/fasterxml/jackson/core/jackson-databind/*/jackson-databind-*.jar \
         /seed/com/fasterxml/jackson/core/jackson-annotations/*/jackson-annotations-*.jar \
         /seed/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/*/jackson-datatype-jsr310-*.jar \
         /seed/org/springframework/spring-web/*/spring-web-*.jar \
         /seed/org/springframework/spring-core/*/spring-core-*.jar \
         /seed/org/springframework/spring-beans/*/spring-beans-*.jar \
         /seed/org/springframework/spring-jcl/*/spring-jcl-*.jar \
         /seed/org/springframework/spring-context/*/spring-context-*.jar \
         /seed/org/springframework/spring-aop/*/spring-aop-*.jar \
         /seed/org/springframework/spring-expression/*/spring-expression-*.jar \
         /seed/io/micrometer/micrometer-core/*/micrometer-core-*.jar \
         /seed/org/slf4j/slf4j-api/*/slf4j-api-*.jar \
         /seed/jakarta/annotation/jakarta.annotation-api/*/jakarta.annotation-api-*.jar
do
  [ -f "$j" ] && CP="$CP:$j"
done
echo "CP_ENTRIES=$(echo "$CP" | tr : "\n" | wc -l)"
javac --release 21 -cp "$CP" -d /tmp /out/CoreRecordSizeProbe.java
java -cp "/tmp:$CP" CoreRecordSizeProbe
' > "$OUT_DIR/core_hop.out" 2>&1
RC=$?
set -e

echo "CORE_HOP_EXIT=$RC" | tee -a "$OUT_DIR/core_hop.out"
tail -80 "$OUT_DIR/core_hop.out"
sha256sum "$OUT_DIR/core_hop.out" | tee "$OUT_DIR/core_hop.out.sha256"
exit "$RC"
