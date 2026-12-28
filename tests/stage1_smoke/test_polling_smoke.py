"""Offline checks for the smoke runner's polling and metric readback steps."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = (ROOT / "tests/stage1_smoke/run_smoke.sh").read_text()
ENDPOINT = "018f0e0a-0000-7000-8000-000000000010"


def section(start, end):
    return SCRIPT[SCRIPT.index(start):SCRIPT.index(end)]


MOCK = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
DEFAULT_TENANT_ID=018f0e0a-0000-7000-8000-000000000001
created_entity_id=018f0e0a-0000-7000-8000-000000000011
query_entity_id=$created_entity_id
METRIC_SELECTOR_OID=.1.3.6.1.2.1.2.2.1.8.1
METRIC_VALUE_KIND=NUMERIC
CURL_IMAGE=curl
COMPOSE_BASE=base
OVERRIDE_FILE=override
ENV_FILE=env
obs_from=from
obs_to=to
record_pass() { echo "PASS $1"; }
record_fail() { echo "FAIL $1"; }
docker() {
  if [[ "$1" == run ]]; then
    local prev="" py_code="" is_py=0 envs=()
    for arg in "$@"; do
      if [[ "$prev" == -e && "$arg" == *=* ]]; then
        envs+=("$arg")
      elif [[ "$arg" == python3 ]]; then
        is_py=1
      elif [[ "$is_py" == 1 && "$prev" == -c ]]; then
        py_code="$arg"
        break
      fi
      prev="$arg"
    done
    if [[ "$is_py" == 1 ]]; then
      env "${envs[@]}" python3 -B -c "$py_code"
      return $?
    fi
  fi
  if [[ "$1" == compose ]]; then
    case " $* " in
      *" ps "*) [[ "$SCENARIO" == missing ]] || echo simulator-container ;;
      *" exec "*) printf '1\t1\n' ;;
    esac
    return 0
  fi
  if [[ "$1" == inspect ]]; then
    echo 192.0.2.10
    return 0
  fi
  local arg url="" body=""
  for arg in "$@"; do
    case "$arg" in https://*) url=$arg ;; esac
  done
  local previous=""
  for arg in "$@"; do
    if [[ "$previous" == -d ]]; then body=$arg; fi
    previous=$arg
  done
  printf '%s\t%s\n' "$url" "$body" >> "$RUN_DIR/requests"
  case "$url" in
    */management-endpoints)
      if [[ "$SCENARIO" == endpoint_denied ]]; then
        printf '{}\nHTTP_CODE=404\n'
      else
        printf '{"endpointId":"018f0e0a-0000-7000-8000-000000000010"}\nHTTP_CODE=201\n'
      fi ;;
    */poll-assignments)
      if [[ "$SCENARIO" == assignment_denied ]]; then
        printf '{}\nHTTP_CODE=404\n'
      else
        printf '{}\nHTTP_CODE=200\n'
      fi ;;
    *metric-observations*)
      if [[ "$SCENARIO" == empty ]]; then
        printf '{"entityId":"018f0e0a-0000-7000-8000-000000000011","metricId":".1.3.6.1.2.1.2.2.1.8.1","observationState":"NO_DATA","observations":[]}\nHTTP_CODE=200\n'
      elif [[ "$SCENARIO" == wrong_entity ]]; then
        printf '{"entityId":"018f0e0a-0000-7000-8000-000000000099","metricId":".1.3.6.1.2.1.2.2.1.8.1","observationState":"OK","observations":[{"numericValue":1}]}\nHTTP_CODE=200\n'
      else
        printf '{"entityId":"018f0e0a-0000-7000-8000-000000000011","metricId":".1.3.6.1.2.1.2.2.1.8.1","observationState":"OK","observations":[{"numericValue":1}]}\nHTTP_CODE=200\n'
      fi ;;
    *) return 1 ;;
  esac
}
'''


class PollingSmokeTest(unittest.TestCase):
    def run_scenario(self, scenario, registered=1):
        helpers = section("response_has_observations() {", "flow_response_has_items() {")
        publish = section("# STEP 5a:", "# STEP 6:")
        query = section("query_obs_once() {", "if (( entity_registered == 1 )); then\n  m_deadline")
        with tempfile.TemporaryDirectory() as tmp:
            script = (
                MOCK + "\nPY_IMAGE=python\n" + helpers + f"\nentity_registered={registered}\n" + publish
                + "\nobs_has_data=0\n" + query
                + '\nquery_obs_once\necho "RESULT $poll_published $obs_has_data"\n'
            )
            env = dict(os.environ, RUN_DIR=tmp, SCENARIO=scenario)
            result = subprocess.run(
                ["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            path = Path(tmp) / "requests"
            requests = path.read_text().splitlines() if path.exists() else []
            return result.stdout, requests

    def test_publishes_assignment_and_reads_metric(self):
        output, requests = self.run_scenario("success")
        self.assertIn("PASS step5a_poll_assignment", output)
        self.assertIn("RESULT 1 1", output)
        endpoint = json.loads(requests[0].split("\t")[1])
        self.assertEqual(endpoint, {"addressType": "IPV4", "address": "192.0.2.10", "primary": True})
        assignment = json.loads(requests[1].split("\t")[1])
        self.assertEqual(
            assignment,
            {"sensorId": "sensor-net-01", "endpointId": ENDPOINT, "protocol": "SNMP", "port": 1161},
        )
        self.assertIn("metricId=.1.3.6.1.2.1.2.2.1.8.1&valueKind=NUMERIC", requests[2])

    def test_publication_failures_do_not_pass(self):
        for scenario in ("missing", "endpoint_denied", "assignment_denied"):
            with self.subTest(scenario=scenario):
                output, _ = self.run_scenario(scenario)
                self.assertIn("FAIL step5a_poll_assignment", output)
                self.assertIn("RESULT 0 0", output)
        output, _ = self.run_scenario("success", registered=0)
        self.assertIn("RESULT 0 0", output)

    def test_empty_api_response_does_not_pass(self):
        output, _ = self.run_scenario("empty")
        self.assertIn("RESULT 1 0", output)

    def test_mismatched_entity_api_response_does_not_pass(self):
        output, _ = self.run_scenario("wrong_entity")
        self.assertIn("RESULT 1 0", output)

    def test_override_uses_private_read_only_community(self):
        override = section('  cat > "$OVERRIDE_FILE"', '  chmod 0600 "$OVERRIDE_FILE"')
        self.assertEqual(override.count('PLATFORM_LAB_POLLING_ENABLED: "true"'), 2)
        self.assertIn(
            "${RUN_DIR}/snmp-sensor/community:/run/poc-snmp/community:ro", override
        )
        self.assertNotIn("sim_comm", override)
        cleanup = section("cleanup() {", "trap cleanup EXIT")
        self.assertIn("/cleanup/snmp-sensor", cleanup)


if __name__ == "__main__":
    unittest.main()
