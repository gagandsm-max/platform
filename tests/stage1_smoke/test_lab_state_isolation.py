"""Offline checks that keep rejected flow records out of the spool used for polled metrics."""

import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
LAB = ROOT / "tests/poc_lab_isolated"
sys.path.insert(0, str(LAB))
import check_isolation  # noqa: E402

SCRIPT = (ROOT / "tests/stage1_smoke/run_smoke.sh").read_text()
BASE = check_isolation.parse_compose_yaml((LAB / "compose.poc-lab.yaml").read_text())
BUILD_ONLY_VOLUMES = {"poc-lab-keycloak-build"}


def section(start, end):
    first = SCRIPT.index(start)
    return SCRIPT[first:SCRIPT.index(end, first)]


FLOW_DEFAULT = re.search(r'^ENABLE_FLOW=.*$', SCRIPT, re.M).group(0)
STATE = section('STATE_GENERATION="', "create_runtime_artifacts() {")
OVERRIDE = section('  cat > "$OVERRIDE_FILE"', '  chmod 0600 "$OVERRIDE_FILE"')
STEP7 = section("# STEP 7:", "\n# STEP 7a:")

MOCK = r'''
set -euo pipefail
FLOW_PORT=41205
WAIT_FLOW_SECONDS=0
PROJECT_NAME=poc-lab
DEFAULT_TENANT_ID=tenant
COMPOSE_BASE=base ENV_FILE=env PY_IMAGE=python CURL_IMAGE=curl
OVERRIDE_FILE="$RUN_DIR/override.yaml"
RESULTS=()
record_pass() { echo "PASS $1"; }
record_fail() { echo "FAIL $1"; }
record_defect() { :; }
docker() {
  echo "$*" >> "$RUN_DIR/docker-calls"
  case "$1 $2" in
    "volume inspect") [[ " ${EXISTING_VOLUMES:-} " == *" $3 "* ]] ;;
    "compose -p") return 0 ;;
    "run -i") cat >/dev/null; echo "SENT_FLOW_UDP" ;;
    *) return 1 ;;
  esac
}
'''


class LabStateIsolationTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.run_dir = Path(tmp.name)
        self.state_dir = self.run_dir / "state"

    def run_bash(self, body, flow=None, existing=()):
        env = {k: v for k, v in os.environ.items() if k != "STAGE1_ENABLE_FLOW"}
        env.update(RUN_DIR=str(self.run_dir), STATE_DIR=str(self.state_dir),
                   STAGE1_STATE_DIR=str(self.state_dir), MODE="run",
                   EXISTING_VOLUMES=" ".join(existing))
        if flow is not None:
            env["STAGE1_ENABLE_FLOW"] = flow
        script = "\n".join([MOCK, FLOW_DEFAULT, STATE, body])
        return subprocess.run(["bash", "-c", script], env=env, text=True,
                              capture_output=True, timeout=20)

    def ok(self, body, **kwargs):
        result = self.run_bash(body, **kwargs)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def render(self, flow=None):
        self.ok(OVERRIDE, flow=flow)
        return check_isolation.parse_compose_yaml((self.run_dir / "override.yaml").read_text())

    def volume_names(self, flow=None):
        return {key: cfg["name"] for key, cfg in self.render(flow)["volumes"].items()}

    def docker_calls(self):
        path = self.run_dir / "docker-calls"
        return path.read_text() if path.exists() else ""

    def test_all_state_volumes_move_together_off_earlier_volumes(self):
        expected = set(BASE["volumes"]) - BUILD_ONLY_VOLUMES
        polling = self.volume_names()
        flow = self.volume_names("1")
        self.assertEqual(set(polling), expected)
        self.assertEqual(set(flow), expected)
        earlier = {cfg["name"] for cfg in BASE["volumes"].values()}
        names = list(polling.values()) + list(flow.values())
        self.assertEqual(len(set(names)), len(names))
        self.assertFalse(earlier & set(names))
        for name in names:
            self.assertTrue(name.startswith("poc-lab-"), name)

    def test_default_run_leaves_flow_off_and_sends_nothing(self):
        sensor = self.render()["services"]["sensor-net"]
        self.assertEqual(sensor["environment"]["PLATFORM_SENSOR_ENABLED_CAPABILITIES"], "SNMP,ICMP")
        self.assertNotIn("PLATFORM_SENSOR_FLOW_UDP_PORT", sensor["environment"])
        self.assertNotIn("ports", sensor)
        output = self.ok(STEP7 + '\nprintf "SUMMARY %s\\n" "${RESULTS[@]}"')
        self.assertIn("[SKIP] step7_flow_pipeline", output)
        self.assertIn("SUMMARY SKIP | step7_flow_pipeline", output)
        self.assertNotIn("PASS", output)
        self.assertEqual(self.docker_calls(), "")

    def test_opt_in_run_keeps_flow_step(self):
        sensor = self.render("1")["services"]["sensor-net"]
        self.assertEqual(sensor["environment"]["PLATFORM_SENSOR_ENABLED_CAPABILITIES"], "SNMP,ICMP,FLOW")
        self.assertEqual(str(sensor["environment"]["PLATFORM_SENSOR_FLOW_UDP_PORT"]), "2055")
        self.assertEqual(sensor["ports"], ["127.0.0.1:41205:2055/udp"])
        output = self.ok(STEP7, flow="1")
        self.assertIn("run -i", self.docker_calls())
        self.assertIn("FAIL step7_flow_pipeline", output)
        self.assertNotIn("SKIP", output)

    def test_unknown_flow_setting_is_refused(self):
        result = self.run_bash("echo unreachable", flow="yes")
        self.assertEqual(result.returncode, 2)
        self.assertNotIn("unreachable", result.stdout)

    def test_credentials_belong_to_their_volume_set(self):
        self.state_dir.mkdir()
        legacy = self.state_dir / "db.env"
        legacy.write_text("POC_LAB_POSTGRES_PASSWORD=earlier\n")
        show = 'ensure_persistent_db_credentials\necho "$POC_LAB_POSTGRES_PASSWORD"'
        earlier = [cfg["name"] for cfg in BASE["volumes"].values()]
        polling_pg = self.volume_names()["poc-lab-pg-data"]
        flow_pg = self.volume_names("1")["poc-lab-pg-data"]

        first = self.ok(show, existing=earlier).strip()
        self.assertNotEqual(first, "earlier")
        self.assertEqual(self.ok(show, existing=[polling_pg]).strip(), first)
        other = self.ok(show, flow="1", existing=[polling_pg]).strip()
        self.assertNotEqual(other, first)
        self.assertEqual(self.ok(show, existing=[polling_pg]).strip(), first)
        self.assertEqual(legacy.read_text(), "POC_LAB_POSTGRES_PASSWORD=earlier\n")

        gen = re.search(r'^STATE_GENERATION="([^"]+)"$', SCRIPT, re.M).group(1)
        self.assertEqual(gen, "g3")
        (self.state_dir / f"db-{gen}-flow.env").unlink()
        missing = self.run_bash(show, flow="1", existing=[flow_pg])
        self.assertEqual(missing.returncode, 2)
        self.assertIn("FATAL:", missing.stderr)

    def test_existing_db_env_is_never_overwritten_even_without_volumes(self):
        self.state_dir.mkdir()
        gen = re.search(r'^STATE_GENERATION="([^"]+)"$', SCRIPT, re.M).group(1)
        db_env = self.state_dir / f"db-{gen}.env"
        original = (
            "POC_LAB_POSTGRES_PASSWORD=keep-pg-pass\n"
            "POC_LAB_CLICKHOUSE_PASSWORD=keep-ch-pass\n"
            "POC_LAB_VALKEY_PASSWORD=keep-vk-pass\n"
        )
        db_env.write_text(original)
        out = self.ok('ensure_persistent_db_credentials\necho "$POC_LAB_POSTGRES_PASSWORD"', existing=()).strip()
        self.assertEqual(out, "keep-pg-pass")
        self.assertEqual(db_env.read_text(), original)


if __name__ == "__main__":
    unittest.main()
