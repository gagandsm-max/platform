"""Offline unit tests for Stage 1 smoke step 6a (ICMP metric read) and step 6b (alert list)."""

import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = (ROOT / "tests/stage1_smoke/run_smoke.sh").read_text(encoding="utf-8")
DIRECTORY_SQL = (ROOT / "tests/poc_lab_isolated/operator-directory.sql").read_text(encoding="utf-8")


def section(start, end):
    first = SCRIPT.index(start)
    return SCRIPT[first:SCRIPT.index(end, first)]


VALIDATORS = section("response_has_observations() {", "check_response_validators_offline() {")
STEP6A_AND_6B = section("stage1_tenant_get() {", "\n# STEP 7:")

MOCK = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
DEFAULT_TENANT_ID=018f0e0a-0000-7000-8000-000000000001
PY_IMAGE=python
CURL_IMAGE=curl
COMPOSE_BASE=base
OVERRIDE_FILE=override
ENV_FILE=env
RUN_DIR=/run
obs_from=2026-12-30T00:00:00Z
obs_to=2026-12-30T02:00:00Z
created_icmp_entity_id="${TEST_ICMP_ENTITY_ID:-018f0e0a-0000-7000-8000-0000000000d2}"
entity_registered="${TEST_ENTITY_REGISTERED:-1}"
WAIT_ICMP_SECONDS=1
RESULTS=()
DEFECTS=()
record_pass() { echo "PASS $1 $2"; }
record_fail() { echo "FAIL $1 $2"; if [[ -n "${3:-}" ]]; then printf '%s\n' "$3"; fi; }
record_defect() { echo "DEFECT $1 $2"; }
docker() {
  if [[ "$1" == run && "$*" == *" python3 "* ]]; then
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
    shift 9
    if [[ "$1" == ps && "$2" == -q ]]; then
      [[ "${SIM_PING_CONTAINER:-}" == "$3" ]] && echo sim-icmp-cid
      return 0
    elif [[ "$1" == exec && "$3" == clickhouse ]]; then
      local sql=""
      for arg in "$@"; do sql="$arg"; done
      printf '%s\n' "$sql" >> "$CH_LOG"
      if [[ "$sql" != *"platform.metric_numeric_raw"* ]]; then
        echo "Code: 60. DB::Exception: Table platform.metric_observation does not exist"
        return 60
      fi
      echo "${SIM_CH_ICMP_ROWS:-0}"
      return 0
    fi
    return 0
  fi

  local url=""
  for arg in "$@"; do
    case "$arg" in
      https://*) url=$arg ;;
    esac
  done
  printf '%s\n' "$url" >> "$REQ_LOG"
  case "$url" in
    https://core:8443/api/v1/tenants/*/entities/*/metric-observations*metricId=icmp.packet_loss_pct*)
      case "${ICMP_SCENARIO:-ok}" in
        ok|wrong_entity|invalid_json_200|not_found_404)
          printf '{"tenantId":"%s","entityId":"%s","metricId":"icmp.packet_loss_pct","valueKind":"NUMERIC","observationState":"OK","observations":[{"timestamp":"2026-12-30T01:00:00Z","value":0.0}],"truncated":false}\nHTTP_CODE=200\n' "$DEFAULT_TENANT_ID" "$created_icmp_entity_id" ;;
        full_loss)
          printf '{"tenantId":"%s","entityId":"%s","metricId":"icmp.packet_loss_pct","valueKind":"NUMERIC","observationState":"OK","observations":[{"timestamp":"2026-12-30T01:00:00Z","value":100.0}],"truncated":false}\nHTTP_CODE=200\n' "$DEFAULT_TENANT_ID" "$created_icmp_entity_id" ;;
        missing_loss|empty)
          printf '{"tenantId":"%s","entityId":"%s","metricId":"icmp.packet_loss_pct","valueKind":"NUMERIC","observationState":"NO_DATA","observations":[],"truncated":false}\nHTTP_CODE=200\n' "$DEFAULT_TENANT_ID" "$created_icmp_entity_id" ;;
        unauth)
          printf '{"code":"AUTH_REQUIRED","error":"leak-error-secret-77"}\nHTTP_CODE=401\n' ;;
        err500)
          printf '{"code":"INTERNAL_ERROR","password":"leak-icmp-password-99"}\nHTTP_CODE=500\n' ;;
      esac ;;
    https://core:8443/api/v1/tenants/*/entities/*/metric-observations*)
      case "${ICMP_SCENARIO:-ok}" in
        ok|full_loss|missing_loss)
          printf '{"tenantId":"%s","entityId":"%s","metricId":"icmp.evidence","valueKind":"NUMERIC","observationState":"OK","observations":[{"timestamp":"2026-12-30T01:00:00Z","value":1,"quality":1}],"truncated":false}\nHTTP_CODE=200\n' "$DEFAULT_TENANT_ID" "$created_icmp_entity_id" ;;
        empty)
          printf '{"tenantId":"%s","entityId":"%s","metricId":"icmp.evidence","valueKind":"NUMERIC","observationState":"NO_DATA","observations":[],"truncated":false}\nHTTP_CODE=200\n' "$DEFAULT_TENANT_ID" "$created_icmp_entity_id" ;;
        invalid_json_200)
          printf '{"not_observations":true}\nHTTP_CODE=200\n' ;;
        wrong_entity)
          printf '{"tenantId":"%s","entityId":"018f0e0a-0000-7000-8000-000000000099","metricId":"icmp.evidence","valueKind":"NUMERIC","observationState":"OK","observations":[{"timestamp":"2026-12-30T01:00:00Z","value":1}],"truncated":false}\nHTTP_CODE=200\n' "$DEFAULT_TENANT_ID" ;;
        not_found_404)
          printf '{"code":"NOT_FOUND","error":"leak-error-secret-77"}\nHTTP_CODE=404\n' ;;
        unauth)
          printf '{"code":"AUTH_REQUIRED","error":"leak-error-secret-77","secret":"leak-icmp-secret-99"}\nHTTP_CODE=401\n' ;;
        err500)
          printf '{"code":"INTERNAL_ERROR","password":"leak-icmp-password-99"}\nHTTP_CODE=500\n' ;;
      esac ;;
    https://core:8443/api/v1/tenants/*/metric-observations*)
      # Wrong tenant-level route returns 404 in Core (EntityMetricObservationController maps /entities/{id}/metric-observations).
      printf '{"code":"NOT_FOUND"}\nHTTP_CODE=404\n' ;;
    https://core:8443/api/v1/tenants/*/alerts*)
      case "${ALERT_SCENARIO:-empty}" in
        empty)
          printf '{"items":[],"page":1,"limit":50,"total":0,"hasMore":false}\nHTTP_CODE=200\n' ;;
        non_empty)
          printf '{"items":[{"alertId":"018f0e0a-0000-7000-8000-000000000a01","severity":"MAJOR"}],"page":1,"limit":50,"total":1,"hasMore":false}\nHTTP_CODE=200\n' ;;
        unauth)
          printf '{"code":"AUTH_REQUIRED","error":"leak-error-secret-77","token":"leak-alert-token-99"}\nHTTP_CODE=401\n' ;;
        err500)
          printf '{"code":"INTERNAL_ERROR","secret":"leak-alert-secret-99"}\nHTTP_CODE=500\n' ;;
        invalid_json)
          printf '{"not_items":true}\nHTTP_CODE=200\n' ;;
        missing_total)
          printf '{"items":[],"page":1,"limit":50,"hasMore":false}\nHTTP_CODE=200\n' ;;
        non_int_total)
          printf '{"items":[],"page":1,"limit":50,"total":"0","hasMore":false}\nHTTP_CODE=200\n' ;;
        bool_total)
          printf '{"items":[],"page":1,"limit":50,"total":true,"hasMore":false}\nHTTP_CODE=200\n' ;;
        wrong_page)
          printf '{"items":[],"page":2,"limit":50,"total":0,"hasMore":false}\nHTTP_CODE=200\n' ;;
      esac ;;
    *) return 1 ;;
  esac
}
'''


class IcmpAlertSmokeTest(unittest.TestCase):
    def run_steps(self, extra_env=None):
        with tempfile.TemporaryDirectory() as tmp:
            req_log = Path(tmp) / "requests"
            ch_log = Path(tmp) / "ch_queries"
            env = dict(os.environ, REQ_LOG=str(req_log), CH_LOG=str(ch_log))
            if extra_env:
                env.update(extra_env)
            script = "\n".join([MOCK, VALIDATORS, STEP6A_AND_6B, '(( ${#RESULTS[@]} > 0 )) && printf "RESULT %s\\n" "${RESULTS[@]}" || true'])
            res = subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20)
            self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
            reqs = req_log.read_text(encoding="utf-8").splitlines() if req_log.exists() else []
            ch_sql = ch_log.read_text(encoding="utf-8").splitlines() if ch_log.exists() else []
            return res.stdout, res.stderr, reqs, ch_sql

    def test_lab_operator_has_alerts_read_grant_only_for_operator(self):
        self.assertRegex(DIRECTORY_SQL, r"\('018f0e12-0000-7000-8000-000000000211',\s*'alerts\.read',\s*'TENANT'\)")
        self.assertNotIn("018f0e12-0000-7000-8000-000000000102'::uuid", DIRECTORY_SQL)

    def test_icmp_observation_and_empty_or_nonempty_alert_pages_pass(self):
        expected_entity_url = (
            "/api/v1/tenants/018f0e0a-0000-7000-8000-000000000001/"
            "entities/018f0e0a-0000-7000-8000-0000000000d2/metric-observations"
            "?metricId=icmp.evidence&valueKind=NUMERIC"
        )
        for alert_mode in ("empty", "non_empty"):
            with self.subTest(alert_mode=alert_mode):
                out, err, reqs, ch_sql = self.run_steps(
                    {"ICMP_SCENARIO": "ok", "ALERT_SCENARIO": alert_mode, "SIM_PING_CONTAINER": "sim-icmp-01", "SIM_CH_ICMP_ROWS": "1"}
                )
                self.assertIn("PASS step6a_icmp_metrics target=sim-icmp-01", out)
                self.assertIn("metric=icmp.evidence (NUMERIC) HTTP=200 observations=1 packet_loss_pct<100 (1)", out)
                self.assertIn("PASS step6b_alert_list HTTP=200 page=1", out)
                self.assertNotIn("FAIL", out + err)
                self.assertTrue(any(expected_entity_url in r for r in reqs), f"expected entity route in {reqs}")
                self.assertTrue(any("metricId=icmp.packet_loss_pct&valueKind=NUMERIC" in r for r in reqs), f"expected loss route in {reqs}")
                self.assertTrue(any("platform.metric_numeric_raw" in q for q in ch_sql), ch_sql)
                self.assertFalse(any("platform.metric_observation" in q for q in ch_sql), ch_sql)
                self.assertTrue(any("/alerts?page=1&limit=50" in r for r in reqs))

    def test_icmp_empty_full_loss_and_missing_loss_fail_without_skip(self):
        for scen in ("empty", "full_loss", "missing_loss"):
            with self.subTest(icmp_scenario=scen):
                out, err, reqs, _ = self.run_steps({"ICMP_SCENARIO": scen, "ALERT_SCENARIO": "empty", "SIM_CH_ICMP_ROWS": "1"})
                self.assertIn("FAIL step6a_icmp_metrics", out)
                self.assertNotIn("[SKIP] step6a_icmp_metrics", out)
                self.assertNotIn("SKIP | step6a_icmp_metrics", out)
                self.assertNotIn("PASS step6a_icmp_metrics", out)
                self.assertIn("PASS step6b_alert_list HTTP=200 page=1", out)
                self.assertTrue(any("/entities/018f0e0a-0000-7000-8000-0000000000d2/metric-observations" in r for r in reqs))

    def test_icmp_errors_and_invalid_responses_fail_without_secrets(self):
        for scen in ("invalid_json_200", "wrong_entity", "not_found_404", "unauth", "err500"):
            with self.subTest(icmp_scenario=scen):
                out, err, _, _ = self.run_steps({"ICMP_SCENARIO": scen, "ALERT_SCENARIO": "empty"})
                self.assertIn("FAIL step6a_icmp_metrics", out)
                self.assertNotIn("PASS step6a_icmp_metrics", out)
                self.assertNotIn("SKIP | step6a_icmp_metrics", out)
                self.assertNotIn("leak-icmp-secret-99", out + err)
                self.assertNotIn("leak-icmp-password-99", out + err)
                self.assertNotIn("leak-error-secret-77", out + err)

    def test_alert_401_500_invalid_page_and_wrong_shape_fail_without_secrets(self):
        for scen in ("unauth", "err500", "invalid_json", "missing_total", "non_int_total", "bool_total", "wrong_page"):
            with self.subTest(alert_scenario=scen):
                out, err, _, _ = self.run_steps({"ICMP_SCENARIO": "ok", "ALERT_SCENARIO": scen})
                self.assertIn("FAIL step6b_alert_list", out)
                self.assertNotIn("PASS step6b_alert_list", out)
                self.assertNotIn("leak-alert-token-99", out + err)
                self.assertNotIn("leak-alert-secret-99", out + err)
                self.assertNotIn("leak-error-secret-77", out + err)


if __name__ == "__main__":
    unittest.main()
