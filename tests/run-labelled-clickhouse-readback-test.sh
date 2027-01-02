#!/usr/bin/env bash
# Mandatory direct ClickHouse client/readback gate inside the admitted hosted Compose job.
# This does not certify HTTP authorization or Agent/Sensor/Kafka end-to-end delivery.
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

[[ "${GITHUB_ACTIONS:-}" == true && "${GITHUB_RUN_ID:-}" =~ ^[0-9]+$ && "${GITHUB_RUN_ATTEMPT:-}" =~ ^[0-9]+$ ]] || {
  echo "[ERROR] This gate requires the admitted run-scoped hosted Compose fixture." >&2
  exit 1
}
CI_PROJECT="ci_${GITHUB_RUN_ID}_${GITHUB_RUN_ATTEMPT}"
grep -Fxq "COMPOSE_PROJECT_NAME=${CI_PROJECT}" .env
CH_ID="$(docker compose ps -q clickhouse)"
[[ "$CH_ID" =~ ^[0-9a-f]{64}$ ]]
[[ "$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' "$CH_ID")" == "$CI_PROJECT" ]]
[[ "$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$CH_ID")" == clickhouse ]]
[[ "$(docker port "$CH_ID" 8123/tcp)" == 127.0.0.1:21123 ]]
export CLICKHOUSE_HOST=127.0.0.1 CLICKHOUSE_HTTP_PORT=21123
# Use the admitted container's actual test credentials; do not print them.
CLICKHOUSE_USER="$(docker exec "$CH_ID" printenv CLICKHOUSE_USER)"
CLICKHOUSE_PASSWORD="$(docker exec "$CH_ID" printenv CLICKHOUSE_PASSWORD)"
export CLICKHOUSE_USER CLICKHOUSE_PASSWORD
[[ -n "$CLICKHOUSE_USER" && -n "$CLICKHOUSE_PASSWORD" ]]

REPORT_DIR="$(mktemp -d "${RUNNER_TEMP:?}/labelled-ch-readback-XXXXXX")"
HARNESS_NAME="${CI_PROJECT}_labelled_ch_readback"
HARNESS_OWNER="io.amrudai.labelled-readback.owner"
cleanup() {
  local result=$? cid live owner
  trap - EXIT
  if [[ -s "$REPORT_DIR/container.cid" ]]; then
    cid="$(cat "$REPORT_DIR/container.cid")"
    [[ "$cid" =~ ^[0-9a-f]{64}$ ]] || exit 1
    live="$(docker ps -aq --no-trunc --filter "id=$cid")" || exit 1
    if [[ -n "$live" ]]; then
      [[ "$live" == "$cid" ]] || exit 1
      owner="$(docker inspect -f "{{index .Config.Labels \"$HARNESS_OWNER\"}}" "$cid")" || exit 1
      [[ "$owner" == "$CI_PROJECT" ]] || exit 1
      docker rm -f "$cid" >/dev/null || exit 1
    fi
  fi
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Same immutable Maven/Java base and container-local source-copy convention as Day-02.
# No host project runtimes, Docker socket, or writable source mount are required here.
MAVEN_IMAGE="maven:3.9.9-eclipse-temurin-21-alpine@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a"
MAVEN_STATUS=0
docker run --rm --name "$HARNESS_NAME" --cidfile "$REPORT_DIR/container.cid" \
  --label "$HARNESS_OWNER=$CI_PROJECT" --network host \
  -v "$ROOT_DIR/core:/src:ro" -v "$REPORT_DIR:/reports" \
  -v platform-day02-maven-repo:/root/.m2 \
  -e CLICKHOUSE_HOST -e CLICKHOUSE_HTTP_PORT -e CLICKHOUSE_USER -e CLICKHOUSE_PASSWORD \
  "$MAVEN_IMAGE" sh -ec '
    cp -r /src /build
    rm -rf /build/target
    cd /build
    status=0
    mvn -B -Dtest=DefLnx016LabelledWriteReadbackIT,FlowBatchClickHouseIT,FlowTopTalkersClickHouseIT -DfailIfNoSpecifiedTests=true test || status=$?
    report=target/surefire-reports/TEST-com.platform.core.ingestion.agentingress.DefLnx016LabelledWriteReadbackIT.xml
    if [ -f "$report" ]; then cp "$report" /reports/labelled-readback.xml; fi
    for flow in target/surefire-reports/TEST-*ClickHouseIT.xml; do
      if [ -f "$flow" ]; then cp "$flow" /reports/; fi
    done
    exit "$status"
  ' || MAVEN_STATUS=$?

ACCOUNTING_STATUS=0
python3 - "$REPORT_DIR/labelled-readback.xml" <<'PYXML' || ACCOUNTING_STATUS=$?
import sys
import xml.etree.ElementTree as ET

expected_class = "com.platform.core.ingestion.agentingress.DefLnx016LabelledWriteReadbackIT"
required_methods = {"labelledWriteReadbackPreservesDimensionsCounterAndTenantIsolation"}
suite = ET.parse(sys.argv[1]).getroot()
if suite.tag != "testsuite" or suite.get("name") != expected_class:
    raise SystemExit("FAIL: missing or wrong labelled readback test suite")
counts = {}
for field in ("tests", "failures", "errors", "skipped"):
    value = suite.get(field, "")
    if not value.isascii() or not value.isdigit():
        raise SystemExit("FAIL: invalid or missing test accounting: " + field)
    counts[field] = int(value)
cases = suite.findall("testcase")
if counts["tests"] != len(cases) or len(cases) < len(required_methods):
    raise SystemExit("FAIL: empty or inconsistent labelled readback test accounting")
identities = {(case.get("classname"), case.get("name")) for case in cases}
if len(identities) != len(cases) or any(name != expected_class for name, _ in identities):
    raise SystemExit("FAIL: duplicate or wrong-class labelled readback test cases")
if not required_methods.issubset({name for _, name in identities}):
    raise SystemExit("FAIL: required labelled readback method did not execute")
if any(counts[field] != 0 for field in ("failures", "errors", "skipped")):
    raise SystemExit("FAIL: labelled readback had failures, errors, or skips")
if any(case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped")):
    raise SystemExit("FAIL: labelled readback testcase did not pass")
print("PASS: labelled ClickHouse readback tests=%d failures=0 errors=0 skipped=0" % len(cases))
PYXML
FLOW_ACCOUNTING_STATUS=0
python3 - "$REPORT_DIR" <<'PYFLOW' || FLOW_ACCOUNTING_STATUS=$?
import pathlib
import sys
import xml.etree.ElementTree as ET

required = {
    "com.platform.core.ingestion.FlowBatchClickHouseIT": {
        "batchOverHundredEventDaysIsStored",
        "partitionLimitCodeIsRetryableAndBadClocksAreSkipped",
        "tooManyPartsHoldsOffsetUntilClickHouseRecovers",
    },
    "com.platform.core.telemetry.read.FlowTopTalkersClickHouseIT": {
        "everyDimensionAndMetricRanksNumerically",
        "otherTenantsRowsNeverAppear",
        "windowLimitAndTruncationHold",
    },
}
for suite_name, methods in required.items():
    path = pathlib.Path(sys.argv[1]) / ("TEST-%s.xml" % suite_name)
    if not path.is_file():
        raise SystemExit("FAIL: missing flow ClickHouse suite " + suite_name)
    suite = ET.parse(path).getroot()
    cases = suite.findall("testcase")
    passed = {c.get("name") for c in cases
              if c.get("classname") == suite_name
              and all(c.find(t) is None for t in ("failure", "error", "skipped"))}
    if len(passed) != len(cases) or not methods <= passed:
        raise SystemExit("FAIL: flow ClickHouse tests did not all pass in " + suite_name)
    print("PASS: %s tests=%d" % (suite_name, len(cases)))
PYFLOW
(( ACCOUNTING_STATUS != 0 )) || ACCOUNTING_STATUS=$FLOW_ACCOUNTING_STATUS
printf 'LABELLED_READBACK_MAVEN_EXIT=%s ACCOUNTING_EXIT=%s\n' "$MAVEN_STATUS" "$ACCOUNTING_STATUS"
(( MAVEN_STATUS == 0 )) || exit "$MAVEN_STATUS"
(( ACCOUNTING_STATUS == 0 )) || exit "$ACCOUNTING_STATUS"
