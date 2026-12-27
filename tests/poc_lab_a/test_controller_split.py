import json
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "poc_lab"))
from readiness import REQUIRED
from clients import Blocked
import container_assertions as assertions
import host_controller as host


class AssertionTests(unittest.TestCase):
    def payload(self, unhealthy=False):
        rows = [{"Service": name, "State": "running", "Health": "healthy", "ExitCode": 0} for name in REQUIRED]
        if unhealthy:
            next(row for row in rows if row["Service"] == "valkey")["Health"] = "unhealthy"
        return {"raw": json.dumps(rows), "command_exit": 0, "required": list(REQUIRED), "completed": []}

    def test_healthy_and_empty_controls_run_in_child(self):
        with patch.object(assertions, "bootstrap", side_effect=(0, 1, 1)) as bootstrap:
            self.assertEqual({"ready": True}, assertions.evaluate("ready", self.payload()))
            self.assertEqual(3, bootstrap.call_count)
        payload = self.payload(); payload["raw"] = ""
        with self.assertRaises(ValueError):
            assertions.evaluate("ready", payload)

    def test_unhealthy_control_needs_positive_control_with_only_valkey_repaired(self):
        with patch.object(assertions, "bootstrap", side_effect=(0, 1)):
            self.assertTrue(assertions.evaluate("unhealthy", self.payload(True))["unhealthy_observed"])
        payload = self.payload(True)
        rows = json.loads(payload["raw"]); rows.pop(0); payload["raw"] = json.dumps(rows)
        with self.assertRaises(ValueError):
            assertions.evaluate("unhealthy", payload)

    def test_password_marker_never_echoes_config(self):
        self.assertEqual({"default_password_marker_occurrences": 0}, assertions.evaluate("default-passwords", {"config": {"services": {}}}))
        with self.assertRaises(AssertionError):
            assertions.evaluate("default-passwords", {"config": {"services": {"core": {"environment": {"SECRET": "change_in_prod"}}}}})
        with self.assertRaises(ValueError):
            assertions.evaluate("default-passwords", {"config": {}})


class ControllerTests(unittest.TestCase):
    def test_command_has_no_socket_lock_network_ports_or_mutable_source(self):
        command = host.argv("/owned/source", "poc-lab-fixture-assert-123", "fixture")
        self.assertEqual("none", command[command.index("--network")+1])
        self.assertEqual("/owned/source:/src:ro", command[command.index("--volume")+1])
        self.assertIn(host.IMAGE, command)
        for forbidden in ("--privileged", "--publish", "--mount", "/var/run/docker.sock", "/home/gagan/amrudai-evidence/runtime"):
            self.assertNotIn(forbidden, command)
        for path in ("/home/gagan/nms", "/home/gagan/nms/child", "/home/gagan/amrudai-evidence/runtime"):
            with self.assertRaises(Blocked): host.argv(path, "fixture", "fixture")

    def test_no_lease_means_no_docker_command(self):
        with patch.object(host.subprocess, "run") as run:
            with self.assertRaises(Blocked): host.assert_in_container(None, "ready", {})
            run.assert_not_called()

    def test_timeout_always_attempts_owned_cleanup_under_live_lease(self):
        session = SimpleNamespace(run="fixture")
        with patch.object(host, "require_session"), patch.object(host, "remove_helper") as cleanup, patch.object(host.subprocess, "run", side_effect=subprocess.TimeoutExpired("docker", 30)):
            with self.assertRaises(subprocess.TimeoutExpired): host.assert_in_container(session, "ready", {})
            cleanup.assert_called_once()

    def test_foreign_helper_never_removed(self):
        with patch.object(host, "require_session"), patch.object(host.subprocess, "run", return_value=SimpleNamespace(returncode=0, stdout=b'{}')) as run:
            with self.assertRaises(Blocked): host.remove_helper(object(), "fixture", "fixture")
            self.assertEqual(1, run.call_count)

    def test_child_result_binds_exit_code_and_suppresses_private_output(self):
        session = SimpleNamespace(run="fixture")
        for code, body in ((0, b'{"assertion":"FAIL"}'), (1, b'{"assertion":"PASS"}'), (0, b'{"assertion":"PASS","actual":{"secret":"never export"}}')):
            with patch.object(host, "require_session"), patch.object(host, "remove_helper"), patch.object(host.subprocess, "run", return_value=SimpleNamespace(returncode=code, stdout=body, stderr=b"private")):
                with self.assertRaises(Blocked) as error: host.assert_in_container(session, "ready", {})
                self.assertNotIn("private", str(error.exception).replace("private output suppressed", ""))

    def test_case_restores_health_when_fault_assertion_fails(self):
        session = SimpleNamespace(run="fixture", saved_valkey_healthcheck={"test": ["original"]})
        calls = []
        session.act = lambda *args: calls.append(args)
        with patch.object(host, "require_session"), patch.object(Path, "is_file", return_value=True), patch.object(host, "wait_for", side_effect=({}, AssertionError("fixture rejection"), {})) as wait:
            with self.assertRaises(AssertionError): host.run_case(session, "POC-DEP-02")
            self.assertEqual([("force-unhealthy", "valkey"), ("restore-health", "valkey")], calls)
            self.assertEqual(3, wait.call_count)


if __name__ == "__main__": unittest.main()
