#!/usr/bin/env python3
"""Adversarial unit tests for thinned Builder B wiring into #467's single launcher.

Covers:
1. One launcher only: duplicate container_transport_b.py is removed and host_controller_b
   delegates session, source_binding, network/consumer custody, and cleanup to #467.
2. Host controller + runner static import graph uses Python stdlib only.
3. Live entry stays fail-closed (BLOCKED) in host_controller_b, run_poc_b, and playwright_ui_poc.mjs.
4. Playwright child argv inherits #467's hardened flags, mounts only RO harness + RO ca.crt
   (never full private_root, ca.key, docker.sock, or canonical lock), and enforces network/consumer custody.
5. Playwright runner rejects foreign bridge-host overrides while keeping --self-check functional.
"""
import inspect
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

POC_B_DIR = Path(__file__).resolve().parent
REPO_ROOT = POC_B_DIR.parents[1]
POC_A_LAB = REPO_ROOT / "tests" / "poc_lab"
POC_A_DIR = REPO_ROOT / "tests" / "poc_lab_a"

for _p in (str(POC_B_DIR), str(POC_A_LAB), str(POC_A_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

import stdlib_only  # noqa: E402
import host_controller  # noqa: E402
import host_controller_b  # noqa: E402


class LiveWiringPhase1Test(unittest.TestCase):
    def _fake_session(self, private_root: Path, run: str = "livep1"):
        labels = {
            host_controller.OWNER: "poc-lab",
            host_controller.RUN: run,
            "com.docker.compose.project": "poc-lab",
        }
        row = {
            "kind": "network",
            "name": f"poc-lab-{run}-platform-net",
            "labels": labels,
            "consumers": [],
        }
        binding = Mock()
        binding.harness_root = host_controller.REPO
        backend = Mock()
        backend.inventory.return_value = [row]
        return SimpleNamespace(
            run=run,
            private_root=private_root,
            source_binding=binding,
            config={"networks": {"platform_net": {"name": row["name"]}}},
            backend=backend,
        ), row

    def test_one_launcher_dedup_removes_duplicate_transport_and_delegates_to_467(self):
        self.assertFalse((POC_B_DIR / "container_transport_b.py").exists())
        src = inspect.getsource(host_controller_b)
        self.assertNotIn("def remove_helper", src)
        self.assertNotIn("def verify_bridge_network", src)
        self.assertNotIn("def launch_contained", src)
        self.assertIn("launcher_host.require_session", src)
        self.assertIn("launcher_host.argv", src)

    def test_host_controller_graph_is_stdlib_only(self):
        audited = stdlib_only.audit(
            POC_A_LAB,
            ("run_poc_b", "host_controller_b", "poc_receipt", "runtime", "readiness", "guard"),
            (POC_B_DIR, POC_A_DIR),
        )
        self.assertIn("host_controller_b", audited)
        self.assertIn("host_controller", audited)
        self.assertIn("run_poc_b", audited)

    def test_live_stays_fail_closed_across_all_entrypoints(self):
        self.assertFalse(host_controller_b.LIVE_WIRING_ENABLED)
        with tempfile.TemporaryDirectory() as tmp:
            priv = Path(tmp) / "priv"
            priv.mkdir(mode=0o700)
            session, _ = self._fake_session(priv)
            with patch.object(host_controller_b.launcher_host, "require_session"):
                with self.assertRaises(host_controller_b.LiveWiringBlocked):
                    host_controller_b.run_phase1_live_case(
                        session=session,
                        test_id="POC-UI-01",
                        private_root=priv,
                    )

        r_py = subprocess.run(
            [sys.executable, str(POC_B_DIR / "run_poc_b.py"), "--live"],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(2, r_py.returncode)
        self.assertIn("BLOCKED", r_py.stderr)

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

    def test_playwright_argv_delegates_to_467_and_rejects_foreign_network_or_ca(self):
        with tempfile.TemporaryDirectory() as tmp:
            priv = Path(tmp) / "priv"
            certs = priv / "certs"
            certs.mkdir(parents=True, mode=0o700)
            ca = certs / "ca.crt"
            ca.write_text("public-ca")
            ca.chmod(0o600)
            out_dir = Path(tmp) / "out"
            out_dir.mkdir(mode=0o700)
            session, row = self._fake_session(priv)

            with patch.object(host_controller_b.launcher_host, "require_session"), \
                 patch.object(host_controller_b.launcher_host, "REPO", Path("/owned/harness")):
                session.source_binding.harness_root = Path("/owned/harness")
                pw_argv = host_controller_b.build_playwright_argv(
                    session=session,
                    ca_file=ca,
                    out_dir=out_dir,
                    name="poc-lab-livep1-ui-1",
                )
                joined = " ".join(pw_argv)
                self.assertIn(host_controller_b.PINNED_PLAYWRIGHT_IMAGE, pw_argv)
                self.assertIn("--network poc-lab-livep1-platform-net", joined)
                self.assertIn(f"{ca.resolve()}:/poc/ca.crt:ro", joined)
                self.assertIn("--read-only", joined)
                self.assertIn("--cap-drop ALL", joined)
                self.assertIn("no-new-privileges:true", joined)
                for forbidden in (
                    f"{priv}:", "/var/run/docker.sock", "ca.key",
                    "platform-dev-runner.lock", "/home/gagan/nms/", "--network host",
                ):
                    self.assertNotIn(forbidden, joined)

                # Foreign consumer on bridge network must refuse
                session.backend.inventory.return_value = [{**row, "consumers": [{"labels": {}}]}]
                with self.assertRaises(host_controller_b.LiveWiringBlocked):
                    host_controller_b.build_playwright_argv(
                        session=session, ca_file=ca, out_dir=out_dir, name="poc-lab-livep1-ui-2"
                    )

                # Protected out_dir under /home/gagan/nms must refuse
                session.backend.inventory.return_value = [row]
                with self.assertRaises(host_controller_b.LiveWiringBlocked):
                    host_controller_b.build_playwright_argv(
                        session=session, ca_file=ca, out_dir=Path("/home/gagan/nms/out"), name="poc-lab-livep1-ui-3"
                    )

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
