#!/usr/bin/env python3
"""Failing-first adversarial unit tests for Builder B Live-Mode Wiring Phase 1.

Covers:
1. Host controller + runner static import graph uses Python stdlib only.
2. Live entry stays fail-closed (BLOCKED) in host_controller_b, run_poc_b, and playwright_ui_poc.mjs.
3. Contained bridge & Playwright container argvs forbid Docker socket, canonical lock,
   protected /home/gagan/nms mounts, host network, port publishes, dev ports, and unpinned images.
4. Network label custody verification and guaranteed remove_helper cleanup on timeout/error.
5. Contained bridge transport B pins fixed HTTPS origins/destinations, enforces TLS1.2+,
   rejects redirects, proxy overrides, and foreign URLs, and closes raw sockets on failure.
6. Playwright runner rejects foreign bridge-host overrides while keeping --self-check functional.
"""
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

POC_B_DIR = Path(__file__).resolve().parent
REPO_ROOT = POC_B_DIR.parents[1]
POC_A_LAB = REPO_ROOT / "tests" / "poc_lab"

sys.path.insert(0, str(POC_B_DIR))
sys.path.insert(0, str(POC_A_LAB))

import stdlib_only  # noqa: E402
import host_controller_b  # noqa: E402
import container_transport_b  # noqa: E402


class FakeSession:
    def __init__(self, run="livep1"):
        self.run = run
        self.project = "poc-lab"
        self.config = {
            "services": {
                "core": {"healthcheck": {"test": ["CMD", "true"]}},
                "ui": {"healthcheck": {"test": ["CMD", "true"]}},
                "clickhouse": {"healthcheck": {"test": ["CMD", "true"]}},
            }
        }
        self.saved_valkey_healthcheck = None

    def release_guard_active(self):
        return True


class LiveWiringPhase1Test(unittest.TestCase):
    def test_host_controller_graph_is_stdlib_only(self):
        audited = stdlib_only.audit(
            POC_A_LAB,
            ("run_poc_b", "host_controller_b", "poc_receipt", "runtime", "readiness", "guard"),
            (POC_B_DIR,),
        )
        self.assertIn("host_controller_b", audited)
        self.assertIn("run_poc_b", audited)

    def test_live_stays_fail_closed_across_all_entrypoints(self):
        self.assertFalse(host_controller_b.LIVE_WIRING_ENABLED)
        session = FakeSession()
        with tempfile.TemporaryDirectory() as tmp:
            priv = Path(tmp) / "priv"
            priv.mkdir(mode=0o700)
            with self.assertRaises(host_controller_b.LiveWiringBlocked):
                host_controller_b.run_phase1_live_case(
                    session=session,
                    test_id="POC-UI-01",
                    network_name="poc-lab-livep1-platform-net",
                    private_root=priv,
                )

        # CLI --live still fails closed
        r_py = subprocess.run(
            [sys.executable, str(POC_B_DIR / "run_poc_b.py"), "--live"],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(2, r_py.returncode)
        self.assertIn("BLOCKED", r_py.stderr)

        # Playwright direct live entry stays BLOCKED even with a valid 0600 session file
        with tempfile.TemporaryDirectory() as tmp:
            sess_file = Path(tmp) / "admitted.json"
            sess_file.write_text(json.dumps({
                "approved": True,
                "lease_id": "lease-phase1-1",
                "ui_url": "https://localhost:33000",
            }))
            sess_file.chmod(0o600)
            r_js = subprocess.run(
                [
                    "node", str(POC_B_DIR / "playwright_ui_poc.mjs"),
                    "--test-id", "POC-UI-01",
                    "--ui-url", "https://localhost:33000",
                    "--admitted-session-file", str(sess_file),
                    "--out-dir", tmp,
                ],
                capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(2, r_js.returncode)
            self.assertIn("BLOCKED", r_js.stderr)

    def test_container_and_playwright_argvs_exclude_sockets_locks_host_net_and_dev_ports(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo_copy = Path(tmp) / "repo_ro"
            repo_copy.mkdir(mode=0o755)
            priv = Path(tmp) / "priv"
            priv.mkdir(mode=0o700)
            out_dir = Path(tmp) / "out"
            out_dir.mkdir(mode=0o700)

            api_argv = host_controller_b.build_container_argv(
                repo=repo_copy,
                private_root=priv,
                out_dir=out_dir,
                name="poc-lab-livep1-api-1",
                run="livep1",
                network_name="poc-lab-livep1-platform-net",
            )
            pw_argv = host_controller_b.build_playwright_argv(
                repo=repo_copy,
                private_root=priv,
                out_dir=out_dir,
                name="poc-lab-livep1-ui-1",
                run="livep1",
                network_name="poc-lab-livep1-platform-net",
            )

            self.assertIn(host_controller_b.PINNED_NODE_IMAGE, api_argv)
            self.assertIn(host_controller_b.PINNED_PLAYWRIGHT_IMAGE, pw_argv)
            self.assertIn("@sha256:55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d", " ".join(pw_argv))

            for argv in (api_argv, pw_argv):
                joined = " ".join(argv)
                self.assertIn("--network poc-lab-livep1-platform-net", joined)
                self.assertIn("--read-only", joined)
                self.assertIn("--cap-drop ALL", joined)
                self.assertIn("no-new-privileges:true", joined)
                for forbidden in (
                    "/var/run/docker.sock",
                    "platform-dev-runner.lock",
                    "/home/gagan/nms/",
                    "--network host",
                    "18443", "28443", "13000", "23000",
                    " -p ", "--publish",
                ):
                    self.assertNotIn(forbidden, joined)

        # Protected repo /home/gagan/nms must be refused if passed to builder
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(host_controller_b.LiveWiringBlocked):
                host_controller_b.build_container_argv(
                    repo=Path("/home/gagan/nms"),
                    private_root=Path(tmp),
                    out_dir=Path(tmp),
                    name="poc-lab-livep1-api-2",
                    run="livep1",
                    network_name="poc-lab-livep1-platform-net",
                )

    def test_verify_bridge_network_refuses_foreign_and_host_networks(self):
        session = FakeSession("livep1")
        with patch("host_controller_b.subprocess.run") as run_mock:
            run_mock.return_value = Mock(
                returncode=0,
                stdout=json.dumps({
                    "Driver": "bridge",
                    "Labels": {
                        host_controller_b.OWNER: "poc-lab",
                        host_controller_b.RUN: "livep1",
                        "com.docker.compose.project": "poc-lab",
                    },
                }),
            )
            host_controller_b.verify_bridge_network(session, "poc-lab-livep1-platform-net")

            # Foreign owner label must be refused
            run_mock.return_value = Mock(
                returncode=0,
                stdout=json.dumps({
                    "Driver": "bridge",
                    "Labels": {host_controller_b.OWNER: "amrudai-dev", host_controller_b.RUN: "livep1"},
                }),
            )
            with self.assertRaises(host_controller_b.LiveWiringBlocked):
                host_controller_b.verify_bridge_network(session, "poc-lab-livep1-platform-net")

            # Non-bridge driver must be refused
            run_mock.return_value = Mock(
                returncode=0,
                stdout=json.dumps({
                    "Driver": "host",
                    "Labels": {
                        host_controller_b.OWNER: "poc-lab",
                        host_controller_b.RUN: "livep1",
                        "com.docker.compose.project": "poc-lab",
                    },
                }),
            )
            with self.assertRaises(host_controller_b.LiveWiringBlocked):
                host_controller_b.verify_bridge_network(session, "poc-lab-livep1-platform-net")

    def test_launch_contained_always_removes_owned_helper_on_timeout(self):
        session = FakeSession("livep1")
        with patch("host_controller_b.verify_bridge_network"), \
             patch("host_controller_b.subprocess.run") as run_mock, \
             patch("host_controller_b.remove_helper") as rm_mock:
            run_mock.side_effect = subprocess.TimeoutExpired(cmd=["docker"], timeout=30)
            with self.assertRaises(host_controller_b.LiveWiringBlocked):
                host_controller_b.launch_contained(
                    session=session,
                    argv=["docker", "run", "--rm", "node"],
                    container_name="poc-lab-livep1-helper-1",
                    network_name="poc-lab-livep1-platform-net",
                    payload=b"{}",
                    timeout_sec=30,
                )
            rm_mock.assert_called_once_with(session, "poc-lab-livep1-helper-1", "livep1")

        # remove_helper must NEVER rm a foreign container
        with patch("host_controller_b.subprocess.run") as run_mock:
            run_mock.return_value = Mock(
                returncode=0,
                stdout=json.dumps({"amrudai.poc.owner": "dev-other"}),
            )
            with self.assertRaises(host_controller_b.LiveWiringBlocked):
                host_controller_b.remove_helper(session, "dev-postgres", "livep1")
            self.assertEqual(1, run_mock.call_count)  # inspect only, never rm

    def test_container_transport_b_pins_origins_tls_and_socket_cleanup(self):
        self.assertEqual(
            {
                ("localhost", 33000): ("ui", 443),
                ("localhost", 38443): ("core", 8443),
                ("localhost", 38445): ("keycloak-proxy", 8443),
            },
            container_transport_b.ENDPOINTS,
        )
        ctx = ssl.create_default_context()
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.wrap_socket = Mock(return_value=Mock())

        with patch("container_transport_b.socket.create_connection") as connect:
            conn = container_transport_b.BridgeHTTPSConnection("localhost", 38443, context=ctx, timeout=5)
            conn.connect()
            connect.assert_called_once_with(("core", 8443), 5)
            ctx.wrap_socket.assert_called_once_with(connect.return_value, server_hostname="localhost")

        # Foreign destination/origin refused before socket
        with patch("container_transport_b.socket.create_connection") as connect:
            bad = container_transport_b.BridgeHTTPSConnection("localhost", 18443, context=ctx, timeout=5)
            with self.assertRaises(container_transport_b.TransportBlocked):
                bad.connect()
            connect.assert_not_called()

        # TLS failure closes raw socket
        bad_ctx = ssl.create_default_context()
        bad_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        bad_ctx.wrap_socket = Mock(side_effect=ssl.SSLError("bad"))
        with patch("container_transport_b.socket.create_connection") as connect:
            c = container_transport_b.BridgeHTTPSConnection("localhost", 33000, context=bad_ctx, timeout=5)
            with self.assertRaises(ssl.SSLError):
                c.connect()
            connect.return_value.close.assert_called_once()

        # Disabling verification blocked
        unverified = ssl._create_unverified_context()
        with self.assertRaises(container_transport_b.TransportBlocked):
            container_transport_b.BridgeHTTPSConnection("localhost", 33000, context=unverified, timeout=5)

        # URL and redirect negatives
        for bad_url in (
            "http://localhost:33000/api",
            "https://localhost:28443/api",
            "https://user:pass@localhost:33000/api",
            "https://evil.example:33000/api",
        ):
            with self.assertRaises(container_transport_b.TransportBlocked):
                container_transport_b.validate_allowed_url(bad_url)

        redirect_handler = container_transport_b.SafeRedirectHandler()
        with self.assertRaises(container_transport_b.TransportBlocked):
            redirect_handler.http_response(Mock(), Mock(status=302))

    def test_playwright_runner_self_check_and_bridge_host_guard(self):
        ok = subprocess.run(
            ["node", str(POC_B_DIR / "playwright_ui_poc.mjs"), "--test-id", "POC-UI-01", "--self-check", "true"],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(0, ok.returncode, ok.stderr)
        data = json.loads(ok.stdout)
        self.assertEqual("OK", data["status"])
        self.assertIn("--bridge-ui-host", json.dumps(data))

        bad_host = subprocess.run(
            [
                "node", str(POC_B_DIR / "playwright_ui_poc.mjs"),
                "--test-id", "POC-UI-01",
                "--ui-url", "https://localhost:33000",
                "--bridge-ui-host", "evil.internal",
            ],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(3, bad_host.returncode)
        self.assertIn("BLOCKED", bad_host.stderr)


if __name__ == "__main__":
    unittest.main()
