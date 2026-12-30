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
ICMP_ENDPOINT = "018f0e0a-0000-7000-8000-000000000013"


def section(start, end):
    return SCRIPT[SCRIPT.index(start):SCRIPT.index(end)]


MOCK = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
MODE=run
STATE_SET=g3
STATE_DIR="${TEST_STATE_DIR:-}"
DEFAULT_TENANT_ID=018f0e0a-0000-7000-8000-000000000001
created_entity_id=018f0e0a-0000-7000-8000-000000000011
created_icmp_entity_id=018f0e0a-0000-7000-8000-000000000012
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
  local arg url="" method="GET" body=""
  for arg in "$@"; do
    case "$arg" in https://*) url=$arg ;; esac
  done
  local previous=""
  for arg in "$@"; do
    if [[ "$previous" == -X ]]; then method=$arg; fi
    if [[ "$previous" == -d ]]; then body=$arg; fi
    previous=$arg
  done
  printf '%s\t%s\t%s\n' "$method" "$url" "$body" >> "$RUN_DIR/requests"
  case "$url" in
    *"/entities?page=1&limit=200")
      if [[ "$SCENARIO" == rerun ]]; then
        printf '{"items":[{"entityId":"018f0e0a-0000-7000-8000-000000000001","displayName":"poc-sim-d01"},{"entityId":"018f0e0a-0000-7000-8000-000000000002","displayName":"poc-icmp-d10"},{"entityId":"018f0e0a-0000-7000-8000-000000000090","displayName":"unrelated-prod-device"}],"page":1,"limit":200,"total":4,"hasMore":true}\nHTTP_CODE=200\n'
      else
        printf '{"items":[],"page":1,"limit":200,"total":0,"hasMore":false}\nHTTP_CODE=200\n'
      fi ;;
    *"/entities?page=2&limit=200")
      if [[ "$SCENARIO" == rerun ]]; then
        printf '{"items":[{"entityId":"018f0e0a-0000-7000-8000-000000000003","displayName":"poc-sim-d01"},{"entityId":"018f0e0a-0000-7000-8000-000000000011","displayName":"poc-sim-d01"},{"entityId":"018f0e0a-0000-7000-8000-000000000012","displayName":"poc-icmp-d10"}],"page":2,"limit":200,"total":6,"hasMore":false}\nHTTP_CODE=200\n'
      else
        printf '{"items":[],"page":2,"limit":200,"total":0,"hasMore":false}\nHTTP_CODE=200\n'
      fi ;;
    */management-endpoints)
      if [[ "$SCENARIO" == endpoint_denied ]] || [[ "$SCENARIO" == icmp_endpoint_denied && "$url" == *"/entities/${created_icmp_entity_id}/"* ]]; then
        printf '{}\nHTTP_CODE=404\n'
      elif [[ "$url" == *"/entities/${created_icmp_entity_id}/"* ]]; then
        printf '{"endpointId":"018f0e0a-0000-7000-8000-000000000013"}\nHTTP_CODE=201\n'
      else
        printf '{"endpointId":"018f0e0a-0000-7000-8000-000000000010"}\nHTTP_CODE=201\n'
      fi ;;
    */poll-assignments)
      if [[ "$method" == DELETE ]]; then
        printf '\nHTTP_CODE=204\n'
      elif [[ "$SCENARIO" == assignment_denied ]] || [[ "$SCENARIO" == icmp_assignment_denied && "$url" == *"/entities/${created_icmp_entity_id}/"* ]]; then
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
    def run_scenario(self, scenario, registered=1, state_dir=""):
        helpers = section("response_has_observations() {", "flow_response_has_items() {")
        publish = section("# STEP 5a:", "# STEP 6:")
        query = section("query_obs_once() {", "if (( entity_registered == 1 )); then\n  m_deadline")
        with tempfile.TemporaryDirectory() as tmp:
            script = (
                MOCK + "\nPY_IMAGE=python\n" + helpers + f"\nentity_registered={registered}\n" + publish
                + "\nobs_has_data=0\n" + query
                + '\nquery_obs_once\necho "RESULT $poll_published $icmp_poll_published $obs_has_data"\n'
            )
            env = dict(os.environ, RUN_DIR=tmp, SCENARIO=scenario, TEST_STATE_DIR=state_dir)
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
        self.assertIn("RESULT 1 1 1", output)
        self.assertIn("/entities?page=1&limit=200", requests[0])
        endpoint = json.loads(requests[1].split("\t")[2])
        self.assertEqual(endpoint, {"addressType": "IPV4", "address": "192.0.2.10", "primary": True})
        assignment = json.loads(requests[2].split("\t")[2])
        self.assertEqual(
            assignment,
            {"sensorId": "sensor-net-01", "endpointId": ENDPOINT, "protocol": "SNMP", "port": 1161},
        )
        icmp_endpoint = json.loads(requests[3].split("\t")[2])
        self.assertEqual(icmp_endpoint, {"addressType": "IPV4", "address": "192.0.2.10", "primary": True})
        icmp_assignment = json.loads(requests[4].split("\t")[2])
        self.assertEqual(
            icmp_assignment,
            {"sensorId": "sensor-net-01", "endpointId": ICMP_ENDPOINT, "protocol": "ICMP", "port": 0},
        )
        self.assertIn("metricId=.1.3.6.1.2.1.2.2.1.8.1&valueKind=NUMERIC", requests[5])

    def test_publication_failures_do_not_pass(self):
        for scenario in ("missing", "endpoint_denied", "assignment_denied", "icmp_endpoint_denied", "icmp_assignment_denied"):
            with self.subTest(scenario=scenario):
                output, _ = self.run_scenario(scenario)
                self.assertIn("FAIL step5a_poll_assignment", output)
                self.assertNotIn("PASS step5a_poll_assignment", output)
                if scenario in ("icmp_endpoint_denied", "icmp_assignment_denied"):
                    self.assertIn("RESULT 1 0 1", output)
                else:
                    self.assertIn("RESULT 0 0 0", output)
        output, _ = self.run_scenario("success", registered=0)
        self.assertIn("RESULT 0 0 0", output)

    def test_rerun_revokes_prior_lab_assignments_and_keeps_unrelated_entities(self):
        with tempfile.TemporaryDirectory() as state_dir:
            output, requests = self.run_scenario("rerun", state_dir=state_dir)
            self.assertIn("PASS step5a_poll_assignment", output)
            self.assertIn("RESULT 1 1 1", output)
            deletes = [r.split("\t")[1] for r in requests if r.startswith("DELETE\t")]
            self.assertEqual(len(deletes), 3)
            self.assertTrue(any("000000000001/poll-assignments" in d for d in deletes))
            self.assertTrue(any("000000000002/poll-assignments" in d for d in deletes))
            self.assertTrue(any("000000000003/poll-assignments" in d for d in deletes))
            self.assertFalse(any("000000000090" in d for d in deletes))
            self.assertFalse(any("000000000011" in d or "000000000012" in d for d in deletes))

            # Second rerun with persistent state skips already-revoked prior IDs cleanly.
            _, second_requests = self.run_scenario("rerun", state_dir=state_dir)
            self.assertEqual([r for r in second_requests if r.startswith("DELETE\t")], [])

    def test_empty_api_response_does_not_pass(self):
        output, _ = self.run_scenario("empty")
        self.assertIn("RESULT 1 1 0", output)

    def test_mismatched_entity_api_response_does_not_pass(self):
        output, _ = self.run_scenario("wrong_entity")
        self.assertIn("RESULT 1 1 0", output)

    def test_override_uses_private_read_only_community(self):
        override = section('  cat > "$OVERRIDE_FILE"', '  chmod 0600 "$OVERRIDE_FILE"')
        self.assertEqual(override.count('PLATFORM_LAB_POLLING_ENABLED: "true"'), 2)
        self.assertIn(
            "${RUN_DIR}/snmp-sensor/community:/run/poc-snmp/community:ro", override
        )
        self.assertNotIn("sim_comm", override)
        cleanup = section("cleanup() {", "trap cleanup EXIT")
        self.assertIn("/cleanup/snmp-sensor", cleanup)

    def test_step6_diagnostics_filters_redacts_and_counts_read_only(self):
        redact = section("redact_text() {", "\nrecord_fail()")
        step6_tail = section(
            "if (( entity_registered == 1 && obs_has_data == 1 )); then",
            "# STEP 7:",
        )
        self.assertIn("emit_step6_diagnostics", step6_tail)
        self.assertLess(
            SCRIPT.index("emit_step6_diagnostics\nfi"),
            SCRIPT.rindex("if ! teardown_lab; then"),
        )

        mock_diag = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
COMPOSE_BASE=base
OVERRIDE_FILE=override
ENV_FILE=env
docker() {
  if [[ "$1" == compose ]]; then
    shift 9
    if [[ "$1" == logs ]]; then
      local svc="${@: -1}"
      if [[ "$svc" == core ]]; then
        for i in $(seq 1 70); do
          echo "core ingest line $i token=secret-core-$i 10.1.2.3"
        done
        echo "unrelated actuator health ok"
        echo "WARN poll consumer paused Authorization: Bearer abc.def.ghi"
        echo "ERR_INGEST reject community=private_secret aa:bb:cc:dd:ee:ff"
      elif [[ "$svc" == sensor-net ]]; then
        for i in $(seq 1 50); do
          echo "sensor-net upload line $i auth_key=topsecret-$i 192.168.1.5"
        done
        echo "unrelated heartbeat ok"
        echo "sensor poll result ok SNMP spool ERR_TIMEOUT password=hunter"
      fi
      return 0
    elif [[ "$1" == exec && "$3" == kafka ]]; then
      if [[ "$4" == *kafka-topics.sh ]]; then
        printf 'telemetry.raw.v1\nsensor.poll.v1\n'
      elif [[ "$4" == *kafka-get-offsets.sh ]]; then
        printf 'telemetry.raw.v1:0:12\nsensor.poll.v1:0:3\n'
      fi
      return 0
    elif [[ "$1" == exec && "$3" == clickhouse ]]; then
      printf '%s\n' "$6" >> "$DIAG_QUERIES"
      if [[ "$6" == "SHOW TABLES FROM platform" ]]; then
        printf 'metric_numeric_raw\nmetric_numeric\nbad;drop\n'
      elif [[ "$6" == "SELECT count() FROM platform.metric_numeric_raw" ]]; then
        echo 7
      elif [[ "$6" == "SELECT count() FROM platform.metric_numeric" ]]; then
        echo 7
      fi
      return 0
    fi
  fi
  return 1
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            qfile = Path(tmp) / "queries.txt"
            run = subprocess.run(
                ["bash", "-c", mock_diag + redact + "\nemit_step6_diagnostics\n"],
                env=dict(os.environ, DIAG_QUERIES=str(qfile)),
                text=True,
                capture_output=True,
                timeout=20,
            )
            self.assertEqual(run.returncode, 0, run.stderr)
            out = run.stdout
            self.assertIn("=== DIAGNOSTICS ===", out)
            self.assertIn("=== END DIAGNOSTICS ===", out)

            core_sec = out[out.index("--- core log"):out.index("--- sensor-net log")].splitlines()[1:]
            self.assertEqual(len(core_sec), 60)
            self.assertNotIn("unrelated actuator", "\n".join(core_sec))
            self.assertNotIn("secret-core", "\n".join(core_sec))
            self.assertNotIn("private_secret", "\n".join(core_sec))
            self.assertNotIn("10.1.2.3", "\n".join(core_sec))
            self.assertNotIn("aa:bb:cc:dd:ee:ff", "\n".join(core_sec))
            self.assertIn("[REDACTED]", "\n".join(core_sec))
            self.assertIn("[REDACTED_IP]", "\n".join(core_sec))
            self.assertIn("[REDACTED_MAC]", "\n".join(core_sec))

            sensor_sec = out[out.index("--- sensor-net log"):out.index("--- kafka topics")].splitlines()[1:]
            self.assertEqual(len(sensor_sec), 40)
            self.assertNotIn("unrelated heartbeat", "\n".join(sensor_sec))
            self.assertNotIn("topsecret", "\n".join(sensor_sec))
            self.assertNotIn("hunter", "\n".join(sensor_sec))
            self.assertNotIn("192.168.1.5", "\n".join(sensor_sec))
            self.assertIn("poll result", "\n".join(sensor_sec))

            self.assertIn("telemetry.raw.v1:0:12", out)
            self.assertIn("metric_numeric_raw\t7", out)
            self.assertIn("bad;drop\tINVALID_TABLE_NAME", out)
            queries = qfile.read_text(encoding="utf-8").splitlines()
            self.assertEqual(
                queries,
                [
                    "SHOW TABLES FROM platform",
                    "SELECT count() FROM platform.metric_numeric_raw",
                    "SELECT count() FROM platform.metric_numeric",
                ],
            )

    def test_step6_diagnostics_handles_empty_matches_without_aborting(self):
        redact = section("redact_text() {", "\nrecord_fail()")
        mock_empty = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
COMPOSE_BASE=base
OVERRIDE_FILE=override
ENV_FILE=env
docker() {
  if [[ "$1" == compose ]]; then
    shift 9
    if [[ "$1" == logs ]]; then
      echo "completely unrelated startup message"
      return 0
    elif [[ "$1" == exec ]]; then
      return 0
    fi
  fi
  return 1
}
'''
        run = subprocess.run(
            ["bash", "-c", mock_empty + redact + "\nemit_step6_diagnostics\n"],
            text=True,
            capture_output=True,
            timeout=20,
        )
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(run.stdout.count("(none)"), 5)


if __name__ == "__main__":
    unittest.main()
