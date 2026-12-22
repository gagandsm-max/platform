#!/usr/bin/env python3
"""Exercise the actual bootstrap readiness loop with a fake Docker command only."""
import os
from pathlib import Path
import re
import shlex
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tests/run-all-tests.sh"
REQUIRED = ("postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net")


def rows():
    return [(name, "running", "healthy", "0") for name in REQUIRED] + [("clickhouse-migrate", "exited", "", "0")]


def loop_result(status_rows, docker_exit=0, restart=False):
    text = SCRIPT.read_text()
    pattern = (r"^for i in \$\(seq 1 45\); do\n.*?^done$" if restart else
               r"^while \[ \$ELAPSED -lt \$START_TIMEOUT \]; do\n.*?^done$")
    match = re.search(pattern, text, re.M | re.S)
    if not match:
        raise AssertionError("bootstrap readiness loop was not found; no source executed")
    helper = ROOT / "tests/helpers/compose-readiness.sh"
    prelude = "source " + shlex.quote(str(helper)) + "\n" if helper.is_file() else ""
    structured = "\n".join("|".join(row) for row in status_rows)
    legacy = "\n".join(row[0] + ":" + row[2] for row in status_rows if row[1] == "running")
    fake = ("docker() { if [[ \"$*\" == *'|'* ]]; then printf '%s\\n' " + shlex.quote(structured)
            + "; else printf '%s\\n' " + shlex.quote(legacy) + "; fi; return " + str(docker_exit) + "; }\n")
    result_flag = "RESTART_ALL_HEALTHY" if restart else "ALL_HEALTHY"
    command = ("set -u\n" + prelude + fake + "sleep() { :; }\nSTART_TIMEOUT=1\nELAPSED=0\n" + result_flag
               + "=false\n" + match[0] + "\nprintf 'READY=%s\\n' \"$" + result_flag + "\"\n")
    result = subprocess.run(["bash", "-c", command], capture_output=True, text=True,
                            env={"PATH": os.environ["PATH"]}, timeout=5)
    if result.returncode:
        raise AssertionError("isolated readiness loop failed: " + result.stderr)
    return "READY=true" in result.stdout


class BootstrapReadinessTest(unittest.TestCase):
    def test_all_required_healthy_and_migration_zero_is_ready(self):
        self.assertTrue(loop_result(rows()))

    def test_unhealthy_is_not_healthy(self):
        data = rows(); data[0] = ("postgres", "running", "unhealthy", "0")
        self.assertFalse(loop_result(data), "unhealthy contains healthy but is not the exact healthy state")

    def test_empty_status_is_not_ready(self):
        self.assertFalse(loop_result([]), "empty Docker status must not become a green")

    def test_failed_status_command_is_not_ready(self):
        self.assertFalse(loop_result([], 17), "failed Docker status must not become a green")

    def test_missing_required_service_is_not_ready(self):
        self.assertFalse(loop_result(rows()[1:]))

    def test_failed_migration_is_not_ready(self):
        data = rows(); data[-1] = ("clickhouse-migrate", "exited", "", "1")
        self.assertFalse(loop_result(data))

    def test_duplicate_service_is_not_ready(self):
        self.assertFalse(loop_result(rows() + [rows()[0]]))

    def test_stopped_required_service_is_not_ready(self):
        data = rows(); data[0] = ("postgres", "exited", "", "0")
        self.assertFalse(loop_result(data))

    def test_restart_uses_same_predicate_and_cannot_ignore_timeout(self):
        self.assertTrue(loop_result(rows(), restart=True))
        data = rows(); data[0] = ("postgres", "running", "unhealthy", "0")
        self.assertFalse(loop_result(data, restart=True))
        self.assertFalse(loop_result([], 17, restart=True))
        text = SCRIPT.read_text()
        self.assertIn('if [ "${RESTART_ALL_HEALTHY}" = "true" ] &&', text)

    def test_helper_is_loaded_by_actual_bootstrap_and_substring_checks_are_absent(self):
        text = SCRIPT.read_text()
        self.assertIn('source "${ROOT_DIR}/tests/helpers/compose-readiness.sh"', text)
        self.assertNotRegex(text, r"grep\s+-v\s+['\"]?healthy")


if __name__ == "__main__":
    unittest.main(verbosity=2)
