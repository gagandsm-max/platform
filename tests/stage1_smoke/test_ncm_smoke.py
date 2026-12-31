"""Offline checks for the Stage 1 SMOKE 4 NCM secret key, simulator override, and backup/diff steps."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
LAB = ROOT / "tests/poc_lab_isolated"
sys.path.insert(0, str(LAB))
import check_isolation  # noqa: E402

SCRIPT = (ROOT / "tests/stage1_smoke/run_smoke.sh").read_text(encoding="utf-8")
BASE = check_isolation.parse_compose_yaml((LAB / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
PROTECTED = json.loads((LAB / "protected_stack.json").read_text(encoding="utf-8"))


def section(start, end):
    first = SCRIPT.index(start)
    return SCRIPT[first:SCRIPT.index(end, first)]


VARS = section("UI_PORT=41300", "while (( $# > 0 )); do")
REDACT = section("redact_text() {", "\nemit_step6_diagnostics()")
STATE = section('STATE_GENERATION="', "check_flow_builders_offline() {")
PREREQS = section("verify_ncm_prerequisites() {", "\nverify_smoke_go_authorization()")
NCM_HELPERS = section("# STEP 7a:", '\nif [[ "$ENABLE_NCM"')
STEP7_NCM = section("# STEP 7a:", "\n# Tear down the owned")


MOCK = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
DEFAULT_TENANT_ID=018f0e0a-0000-7000-8000-000000000001
PY_IMAGE=python
ALPINE_IMAGE=alpine
CURL_IMAGE=curl
SIM_IMAGE=platform-poc-simulator:dev@sha256:4703537edae293ee118eafafd365b7e1768001859efae4fa3a21c307607fe674
COMPOSE_BASE=base
OVERRIDE_FILE="$RUN_DIR/override.yaml"
ENV_FILE="$RUN_DIR/lab.env"
WAIT_NCM_SECONDS="${STAGE1_WAIT_NCM_SECONDS:-2}"
MODE="${TEST_MODE:-run}"
RESULTS=()
obtain_lab_token() { return 0; }
record_pass() { echo "PASS $1 $2"; }
record_fail() {
  echo "FAIL $1 $2"
  if [[ -n "${3:-}" ]]; then
    printf '%s\n' "$3" | redact_text
  fi
}
docker() {
  printf '%s\n' "$*" >> "${REQ_LOG}.docker_argv"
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
  if [[ "$1" == run && "$*" == *"$ALPINE_IMAGE"* ]]; then
    return 0
  fi
  if [[ "$1" == volume && "$2" == inspect ]]; then
    [[ -n "${SIM_PG_VOL_EXISTS:-}" ]] && return 0
    return 1
  fi
  if [[ "$1" == compose ]]; then
    shift 9
    if [[ "$1" == ps && "$2" == -q && "$3" == sim-ssh-01 ]]; then
      echo sim-ssh-cid
      return 0
    elif [[ "$1" == exec && "$3" == postgres ]]; then
      local sql_in
      sql_in="$(cat)"
      printf '%s\n' "$sql_in" >> "${REQ_LOG}.sql_history"
      printf '%s\n' "$sql_in" > "${REQ_LOG}.last.sql"
      if [[ "$sql_in" == *"to_regclass"* ]]; then
        echo "${SIM_NCM_TABLES_FLAG:-1|1}"
        return 0
      fi
      if [[ "${SIM_NCM_TABLES_FLAG:-1|1}" == "0|0" ]] && [[ "$sql_in" == *"FROM platform."* ]]; then
        echo "ERROR: relation does not exist" >&2
        return 1
      fi
      if [[ "$sql_in" == *"SELECT count(*)"* ]]; then
        echo "${SIM_KEY_MISMATCH_COUNT:-0}"
      fi
      return 0
    elif [[ "$1" == logs ]]; then
      echo "sensor-net NCM log"
      return 0
    fi
    return 0
  fi
  if [[ "$1" == inspect ]]; then
    echo 192.0.2.22
    return 0
  fi

  local method="GET" url="" body="" read_stdin=0 previous=""
  for arg in "$@"; do
    case "$arg" in
      https://*) url=$arg ;;
      @-) read_stdin=1 ;;
    esac
    if [[ "$previous" == -X ]]; then method=$arg; fi
    if [[ "$previous" == -d || "$previous" == --data-binary ]]; then
      if [[ "$arg" == "@-" ]]; then
        read_stdin=1
      else
        body=$arg
      fi
    fi
    previous=$arg
  done
  if (( read_stdin == 1 )); then
    body="$(cat)"
  fi
  printf '%s\t%s\t%s\n' "$method" "$url" "$body" >> "$REQ_LOG"
  case "${method}:${url}" in
    POST:*/entities)
      printf '{"entityId":"018f0e0a-0000-7000-8000-0000000000aa"}\nHTTP_CODE=201\n' ;;
    POST:*/management-endpoints)
      printf '{"endpointId":"018f0e0a-0000-7000-8000-0000000000bb"}\nHTTP_CODE=201\n' ;;
    POST:*/credential-profiles)
      if [[ "$NCM_SCENARIO" == key_503 ]]; then
        printf '{"code":"NCM_SECRET_KEY_UNAVAILABLE","message":"No secret key is configured"}\nHTTP_CODE=503\n'
      elif [[ "$NCM_SCENARIO" == echo_secret ]]; then
        local sent_secret
        sent_secret="$(printf '%s' "$body" | python3 -c 'import json,sys; print(json.load(sys.stdin)["secret"])')"
        printf '{"profileId":"018f0e0a-0000-7000-8000-0000000000cc","secret":"%s"}\nHTTP_CODE=201\n' "$sent_secret"
      else
        printf '{"profileId":"018f0e0a-0000-7000-8000-0000000000cc","username":"pocncm","authKind":"PASSWORD"}\nHTTP_CODE=201\n'
      fi ;;
    PUT:*/entities/*/ncm)
      printf '{"entityId":"018f0e0a-0000-7000-8000-0000000000aa","enabled":true}\nHTTP_CODE=200\n' ;;
    POST:*/ncm/jobs)
      local n=1
      [[ -f "$RUN_DIR/job_seq" ]] && n=$(( $(cat "$RUN_DIR/job_seq") + 1 ))
      if [[ "$NCM_SCENARIO" == scheduled_409 && "$n" == "1" ]]; then
        printf '1\n' > "$RUN_DIR/job_seq"
        printf '{"code":"NCM_ACTIVE_JOB","message":"Backup already in progress"}\nHTTP_CODE=409\n'
      else
        printf '%s\n' "$n" > "$RUN_DIR/job_seq"
        if [[ "$n" == "1" ]]; then
          printf '{"jobId":"018f0e0a-0000-7000-8000-000000000101"}\nHTTP_CODE=202\n'
        else
          printf '{"jobId":"018f0e0a-0000-7000-8000-000000000102"}\nHTTP_CODE=202\n'
        fi
      fi ;;
    GET:*/ncm/jobs)
      local n=0 poll=1
      [[ -f "$RUN_DIR/job_seq" ]] && n=$(cat "$RUN_DIR/job_seq")
      [[ -f "$RUN_DIR/job_poll" ]] && poll=$(( $(cat "$RUN_DIR/job_poll") + 1 ))
      printf '%s\n' "$poll" > "$RUN_DIR/job_poll"
      if [[ "$NCM_SCENARIO" == scheduled_409 && "$n" == "1" ]]; then
        if (( poll <= 2 )); then
          printf '[{"jobId":"018f0e0a-0000-7000-8000-000000000199","entityId":"018f0e0a-0000-7000-8000-0000000000aa","mode":"SCHEDULED","state":"RUNNING","targetState":"CAPTURING","resultConfigVersionId":null,"errorCode":null}]\nHTTP_CODE=200\n'
        else
          printf '[{"jobId":"018f0e0a-0000-7000-8000-000000000199","entityId":"018f0e0a-0000-7000-8000-0000000000aa","mode":"SCHEDULED","state":"SUCCEEDED","targetState":"STORED","resultConfigVersionId":"018f0e0a-0000-7000-8000-000000000201","errorCode":null}]\nHTTP_CODE=200\n'
        fi
      elif [[ "$n" == "1" ]]; then
        local st="STORED"
        [[ "$NCM_SCENARIO" == scheduled_unchanged ]] && st="UNCHANGED"
        printf '[{"jobId":"018f0e0a-0000-7000-8000-000000000101","entityId":"018f0e0a-0000-7000-8000-0000000000aa","mode":"ON_DEMAND","state":"SUCCEEDED","targetState":"%s","resultConfigVersionId":"018f0e0a-0000-7000-8000-000000000201","errorCode":null}]\nHTTP_CODE=200\n' "$st"
      elif [[ "$NCM_SCENARIO" == job2_failed ]]; then
        printf '[{"jobId":"018f0e0a-0000-7000-8000-000000000102","entityId":"018f0e0a-0000-7000-8000-0000000000aa","mode":"ON_DEMAND","state":"FAILED","targetState":"FAILED","resultConfigVersionId":null,"errorCode":"NCM_AUTH_FAILED"}]\nHTTP_CODE=200\n'
      else
        printf '[{"jobId":"018f0e0a-0000-7000-8000-000000000102","entityId":"018f0e0a-0000-7000-8000-0000000000aa","mode":"ON_DEMAND","state":"SUCCEEDED","targetState":"STORED","resultConfigVersionId":"018f0e0a-0000-7000-8000-000000000202","errorCode":null}]\nHTTP_CODE=200\n'
      fi ;;
    GET:*/entities/*/configs/018f0e0a-0000-7000-8000-000000000201)
      if [[ "$NCM_SCENARIO" == cfg1_leak ]]; then
        printf '{"version":{"configVersionId":"018f0e0a-0000-7000-8000-000000000201"},"redactedContent":"hostname poc-ncm-sw-01\\nsnmp-server community inv-comm-99 RO\\nenable secret 5 $1$inv$EnableSecret99\\nusername ops password 7 inv-line-pass-99\\n description simulated-uplink-v1\\nsnmp-server community sim-ro-marker-v1 RO\\n"}\nHTTP_CODE=200\n'
      else
        printf '{"version":{"configVersionId":"018f0e0a-0000-7000-8000-000000000201"},"redactedContent":"hostname poc-ncm-sw-01\\nsnmp-server community <redacted:1234abcd>\\n description simulated-uplink-v1\\n"}\nHTTP_CODE=200\n'
      fi ;;
    GET:*/ncm/diffs*)
      if [[ "$NCM_SCENARIO" == diff_leak ]]; then
        printf '{"from":"018f0e0a-0000-7000-8000-000000000201","to":"018f0e0a-0000-7000-8000-000000000202","unifiedDiff":"--- v1\\n+++ v2\\n@@ -1,4 +1,4 @@\\n+snmp-server community inv-diff-comm-77 RO\\n+enable secret 5 $1$inv$DiffSecret77\\n+username ops password 7 inv-diff-pass-77\\n"}\nHTTP_CODE=200\n'
      else
        printf '{"from":"018f0e0a-0000-7000-8000-000000000201","to":"018f0e0a-0000-7000-8000-000000000202","unifiedDiff":"--- v1\\n+++ v2\\n@@ -7,3 +7,6 @@\\n interface GigabitEthernet0/1\\n- description simulated-uplink-v1\\n+ description simulated-uplink-v2\\n+interface Loopback0\\n"}\nHTTP_CODE=200\n'
      fi ;;
    GET:*/ncm/devices*)
      if [[ "$NCM_SCENARIO" == other_device_current ]]; then
        printf '{"items":[{"entityId":"018f0e0a-0000-7000-8000-0000000000ff","status":"CURRENT","versionCount":3},{"entityId":"018f0e0a-0000-7000-8000-0000000000aa","status":"FAILING","versionCount":1}],"total":2,"hasMore":false}\nHTTP_CODE=200\n'
      elif [[ "$NCM_SCENARIO" == paginated_current && "$url" == *"page=1"* ]]; then
        printf '{"items":[{"entityId":"018f0e0a-0000-7000-8000-0000000000ff","status":"CURRENT","versionCount":2}],"total":2,"hasMore":true}\nHTTP_CODE=200\n'
      else
        printf '{"items":[{"entityId":"018f0e0a-0000-7000-8000-0000000000aa","status":"CURRENT","versionCount":2}],"total":1,"hasMore":false}\nHTTP_CODE=200\n'
      fi ;;
    *)
      return 1 ;;
  esac
}
'''


class NcmSmokeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.run_dir = self.root / "run"
        self.state_dir = self.root / "state"
        self.repo_dir = self.root / "repo"
        (self.repo_dir / "tests/poc_lab_isolated").mkdir(parents=True)
        (self.repo_dir / "tests/poc_lab_isolated/ncm_ssh_sim.py").write_text("# sim\n", encoding="utf-8")

    def run_bash(self, body, enable_ncm="1", scenario="success", mode="run", extra_env=None):
        env = dict(os.environ)
        env.update(
            REPO_ROOT=str(self.repo_dir),
            RUN_DIR=str(self.run_dir),
            STATE_DIR=str(self.state_dir),
            STAGE1_STATE_DIR=str(self.state_dir),
            REQ_LOG=str(self.root / "requests"),
            STAGE1_ENABLE_NCM=enable_ncm,
            NCM_SCENARIO=scenario,
            TEST_MODE=mode,
        )
        if extra_env:
            env.update(extra_env)
        script = "\n".join([VARS, REDACT, MOCK, STATE, PREREQS, body])
        return subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20)

    def test_override_mounts_per_run_ncm_key_and_isolated_sim_ssh_service(self):
        res = self.run_bash("create_runtime_artifacts")
        self.assertEqual(res.returncode, 0, res.stderr)
        override_path = Path(res.stdout) if False else None
        # create_runtime_artifacts creates its own mktemp RUN_DIR; inspect via env override or print RUN_DIR.
        res2 = self.run_bash('create_runtime_artifacts\necho "OUT_RUN_DIR=$RUN_DIR"\necho "KEY=$(cat "$STATE_DIR/ncm-key-g3.b64")"')
        self.assertEqual(res2.returncode, 0, res2.stderr)
        lines = dict(line.split("=", 1) for line in res2.stdout.splitlines() if "=" in line)
        out_dir = Path(lines["OUT_RUN_DIR"])
        try:
            self.assertTrue((out_dir / "ncm-core/secret.key").is_file())
            self.assertTrue((out_dir / "ncm-sim/credentials.json").is_file())
            self.assertIn("simulated-uplink-v1", (out_dir / "ncm-sim/running-config.txt").read_text(encoding="utf-8"))
            parsed = check_isolation.parse_compose_yaml((out_dir / "compose.smoke-override.yaml").read_text(encoding="utf-8"))
            core = parsed["services"]["core"]
            self.assertEqual(core["environment"]["PLATFORM_SECRET_KEY_FILE"], "/run/poc-ncm/secret.key")
            self.assertIn(f"{out_dir}/ncm-core/secret.key:/run/poc-ncm/secret.key:ro", core["volumes"])
            sim = parsed["services"]["sim-ssh-01"]
            self.assertEqual(sim["environment"]["NCM_RUNNING_CONFIG_FILE"], "/run/poc-ncm/running-config.txt")
            self.assertFalse(sim.get("ports"))

            sim_for_isolation = {
                **sim,
                "volumes": [v for v in sim["volumes"] if not str(v).startswith(str(out_dir))],
            }
            merged = {
                "name": BASE["name"],
                "networks": dict(BASE.get("networks") or {}),
                "volumes": dict(BASE.get("volumes") or {}),
                "services": {**BASE["services"], "sim-ssh-01": sim_for_isolation},
            }
            errors = check_isolation.check_isolation(
                merged,
                PROTECTED,
                compose_dir=self.repo_dir / "tests/stage1_smoke",
                repo_root=self.repo_dir,
                effective_project="poc-lab",
            )
            self.assertEqual(errors, [], errors)

            # Second run on the same STATE_DIR reuses the exact sealing key.
            res3 = self.run_bash('create_runtime_artifacts\necho "OUT_RUN_DIR=$RUN_DIR"\necho "KEY=$(cat "$STATE_DIR/ncm-key-g3.b64")"')
            lines3 = dict(line.split("=", 1) for line in res3.stdout.splitlines() if "=" in line)
            Path(lines3["OUT_RUN_DIR"]).chmod(0o700)
            subprocess.run(["rm", "-rf", lines3["OUT_RUN_DIR"]], check=True)
            self.assertEqual(lines["KEY"], lines3["KEY"])
        finally:
            subprocess.run(["rm", "-rf", str(out_dir)], check=False)

    def test_smoke_steps_register_backup_mutate_and_diff(self):
        self.run_dir.mkdir()
        (self.run_dir / "ncm-sim").mkdir()
        body = 'create_runtime_artifacts\n' + STEP7_NCM
        res = self.run_bash(body, scenario="success")
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        self.assertIn("PASS step7a_ncm_register", res.stdout)
        self.assertIn("PASS step7b_ncm_backup_one", res.stdout)
        self.assertIn("PASS step7c_ncm_backup_two_and_diff", res.stdout)
        self.assertNotIn("FAIL", res.stdout)

    def test_key_unavailable_and_failed_backup_fail_closed(self):
        self.run_dir.mkdir()
        res503 = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario="key_503")
        self.assertEqual(res503.returncode, 0, res503.stderr)
        self.assertIn("FAIL step7a_ncm_register", res503.stdout)
        self.assertIn("FAIL step7b_ncm_backup_one", res503.stdout)
        self.assertIn("FAIL step7c_ncm_backup_two_and_diff", res503.stdout)

        resfail = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario="job2_failed")
        self.assertEqual(resfail.returncode, 0, resfail.stderr)
        self.assertIn("PASS step7a_ncm_register", resfail.stdout)
        self.assertIn("PASS step7b_ncm_backup_one", resfail.stdout)
        self.assertIn("FAIL step7c_ncm_backup_two_and_diff", resfail.stdout)
        self.assertIn("NCM_AUTH_FAILED", resfail.stdout)

    def test_ncm_opt_out_skips_cleanly(self):
        res = self.run_bash(STEP7_NCM, enable_ncm="0")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("[SKIP] step7a_ncm_backup", res.stdout)
        self.assertNotIn("PASS step7a", res.stdout)
        self.assertNotIn("FAIL step7a", res.stdout)

    def test_prerequisites_require_ncm_sources_unless_opted_out(self):
        res_missing = self.run_bash("verify_ncm_prerequisites")
        self.assertEqual(res_missing.returncode, 2)
        self.assertIn("STAGE1_ENABLE_NCM=1 requires", res_missing.stderr)

        res_skip = self.run_bash("verify_ncm_prerequisites", enable_ncm="0")
        self.assertEqual(res_skip.returncode, 0, res_skip.stderr)

        (self.repo_dir / "core/src/main/java/com/platform/core/api").mkdir(parents=True)
        (self.repo_dir / "core/src/main/resources/db/migrations").mkdir(parents=True)
        (self.repo_dir / "core/src/main/java/com/platform/core/api/NcmController.java").write_text("// ok\n")
        (self.repo_dir / "core/src/main/resources/db/migrations/V023__ncm_config_backup.sql").write_text("-- ok\n")
        res_ok = self.run_bash("verify_ncm_prerequisites")
        self.assertEqual(res_ok.returncode, 0, res_ok.stderr)

    def test_device_status_matches_registered_entity_across_pages(self):
        self.run_dir.mkdir()
        res_other = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario="other_device_current")
        self.assertEqual(res_other.returncode, 0, res_other.stderr)
        self.assertIn("PASS step7b_ncm_backup_one", res_other.stdout)
        self.assertIn("FAIL step7c_ncm_backup_two_and_diff", res_other.stdout)

        res_paged = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario="paginated_current")
        self.assertEqual(res_paged.returncode, 0, res_paged.stderr)
        self.assertIn("PASS step7c_ncm_backup_two_and_diff", res_paged.stdout)

    def test_echoed_json_secret_is_never_logged(self):
        self.run_dir.mkdir()
        res = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario="echo_secret")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("FAIL step7a_ncm_register credential-profiles response echoed secret", res.stdout)
        sent = json.loads((self.root / "requests").read_text().splitlines()[2].split("\t")[2])["secret"]
        self.assertNotIn(sent, res.stdout)

        redacted = self.run_bash('printf \'%s\\n\' \'{"secret":"top-json-secret"}\' | redact_text')
        self.assertEqual(redacted.returncode, 0, redacted.stderr)
        self.assertNotIn("top-json-secret", redacted.stdout)
        self.assertIn('"secret":"[REDACTED]"', redacted.stdout)

    def test_missing_or_mismatched_persistent_ncm_key_fails_closed(self):
        res_init = self.run_bash("create_runtime_artifacts")
        self.assertEqual(res_init.returncode, 0, res_init.stderr)
        (self.state_dir / "ncm-key-g3.b64").unlink()

        res_lost = self.run_bash("ensure_persistent_ncm_key", extra_env={"SIM_PG_VOL_EXISTS": "1"})
        self.assertEqual(res_lost.returncode, 2)
        self.assertIn("persistent NCM sealing key missing", res_lost.stderr)

        self.run_dir.mkdir()
        res_mismatch = self.run_bash(
            'create_runtime_artifacts\n' + STEP7_NCM,
            extra_env={"SIM_KEY_MISMATCH_COUNT": "1"},
        )
        self.assertEqual(res_mismatch.returncode, 0, res_mismatch.stderr)
        self.assertIn("NCM sealing key missing or mismatched", res_mismatch.stdout)
        self.assertNotIn("PASS step7a", res_mismatch.stdout)

    def test_verify_sealing_key_checks_table_existence_before_counting(self):
        self.run_dir.mkdir()
        prefix = 'trap \'chmod -R u+rwx "$RUN_DIR" 2>/dev/null || true; rm -rf "$RUN_DIR"\' EXIT\ncreate_runtime_artifacts\n' + NCM_HELPERS + "\nncm_verify_sealing_key_matches_db"
        res_no_tables = self.run_bash(prefix, extra_env={"SIM_NCM_TABLES_FLAG": "0|0"})
        self.assertEqual(res_no_tables.returncode, 0, res_no_tables.stderr)
        sql_history = (self.root / "requests.sql_history").read_text(encoding="utf-8")
        self.assertIn("to_regclass('platform.credential_profile')", sql_history)
        self.assertNotIn("FROM platform.credential_profile", sql_history)
        self.assertNotIn("FROM platform.ncm_config_content", sql_history)

        res_ok_tables = self.run_bash(
            prefix,
            extra_env={"SIM_NCM_TABLES_FLAG": "1|1", "SIM_KEY_MISMATCH_COUNT": "0"},
        )
        self.assertEqual(res_ok_tables.returncode, 0, res_ok_tables.stderr)

        res_bad_tables = self.run_bash(
            prefix,
            extra_env={"SIM_NCM_TABLES_FLAG": "1|1", "SIM_KEY_MISMATCH_COUNT": "2"},
        )
        self.assertNotEqual(res_bad_tables.returncode, 0)

    def test_preflight_mode_uses_temp_state_dir_and_never_touches_home_state(self):
        fake_home = self.root / "fake_home"
        real_state = fake_home / ".cache/poc-lab-smoke"
        real_state.mkdir(parents=True)
        sentinel = real_state / "db-g3.env"
        sentinel.write_text("POC_LAB_POSTGRES_PASSWORD=do-not-touch\n", encoding="utf-8")

        env = {k: v for k, v in os.environ.items() if k not in ("STATE_DIR", "STAGE1_STATE_DIR")}
        env.update(
            HOME=str(fake_home),
            REPO_ROOT=str(self.repo_dir),
            RUN_DIR=str(self.run_dir),
            REQ_LOG=str(self.root / "requests"),
            STAGE1_ENABLE_NCM="1",
            TEST_MODE="preflight",
        )
        script = "\n".join([VARS, REDACT, MOCK, STATE, PREREQS, 'create_runtime_artifacts\necho "OUT_RUN_DIR=$RUN_DIR"\necho "OUT_STATE_DIR=$STATE_DIR"'])
        res = subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20)
        self.assertEqual(res.returncode, 0, res.stderr)
        lines = dict(line.split("=", 1) for line in res.stdout.splitlines() if "=" in line)
        subprocess.run(["rm", "-rf", lines["OUT_RUN_DIR"]], check=False)
        self.assertTrue(lines["OUT_STATE_DIR"].startswith(lines["OUT_RUN_DIR"]))
        self.assertEqual(sentinel.read_text(encoding="utf-8"), "POC_LAB_POSTGRES_PASSWORD=do-not-touch\n")
        self.assertFalse((real_state / "ncm-key-g3.b64").exists())
        self.assertFalse((real_state / "ncm-key-g3.initialized").exists())

    def test_config_and_diff_failures_never_log_secrets_or_bodies(self):
        for scenario, tokens, expected_step in [
            ("cfg1_leak", ["inv-comm-99", "$1$inv$EnableSecret99", "inv-line-pass-99", "sim-ro-marker-v1", "poc-ncm-sw-01"], "FAIL step7b_ncm_backup_one"),
            ("diff_leak", ["inv-diff-comm-77", "$1$inv$DiffSecret77", "inv-diff-pass-77"], "FAIL step7c_ncm_backup_two_and_diff"),
        ]:
            with self.subTest(scenario=scenario):
                self.run_dir.mkdir(exist_ok=True)
                res = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario=scenario)
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertIn(expected_step, res.stdout)
                self.assertIn("HTTP=200", res.stdout)
                combined = res.stdout + res.stderr
                for secret_tok in tokens:
                    self.assertNotIn(secret_tok, combined)

    def test_ncm_password_and_sealing_key_never_passed_on_docker_cli(self):
        self.run_dir.mkdir()
        res = self.run_bash('create_runtime_artifacts\n' + STEP7_NCM, scenario="success")
        self.assertEqual(res.returncode, 0, res.stderr)
        docker_argv = (self.root / "requests.docker_argv").read_text(encoding="utf-8")
        key_b64 = (self.state_dir / "ncm-key-g3.b64").read_text(encoding="utf-8").strip()
        sent_secret = json.loads((self.root / "requests").read_text().splitlines()[2].split("\t")[2])["secret"]
        self.assertNotIn(key_b64, docker_argv)
        self.assertNotIn("KEY_B64", docker_argv)
        self.assertNotIn(sent_secret, docker_argv)

    def test_scheduled_backup_conflict_and_unchanged_are_tolerated(self):
        for scenario, wait_secs in [("scheduled_409", "10"), ("scheduled_unchanged", "10")]:
            with self.subTest(scenario=scenario):
                req_log = self.root / "requests"
                req_log.unlink(missing_ok=True)
                if self.run_dir.exists():
                    subprocess.run(["rm", "-rf", str(self.run_dir)], check=False)
                self.run_dir.mkdir()
                res = self.run_bash(
                    'create_runtime_artifacts\n' + STEP7_NCM,
                    scenario=scenario,
                    extra_env={"STAGE1_WAIT_NCM_SECONDS": wait_secs, "WAIT_NCM_SECONDS": wait_secs},
                )
                self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
                self.assertIn("PASS step7a_ncm_register", res.stdout)
                self.assertIn("PASS step7b_ncm_backup_one", res.stdout)
                self.assertIn("PASS step7c_ncm_backup_two_and_diff", res.stdout)
                self.assertNotIn("FAIL", res.stdout)


if __name__ == "__main__":
    unittest.main()
