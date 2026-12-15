#!/usr/bin/env python3
"""Adversarial direct-fixture unit tests for Builder B wiring into #467's single launcher.

Covers:
1. One launcher only: duplicate container_transport_b.py is removed and host_controller_b
   delegates session, source_binding, output validation, bridge custody, and cleanup to #467.
2. Host controller + runner static import graph uses Python stdlib only.
3. Builder B runtime files under tests/poc_lab_b/ join source_layout.DIRECTORIES manifest inventory.
4. Live entry stays fail-closed (BLOCKED) in host_controller_b, run_poc_b, and playwright_ui_poc.mjs.
5. Playwright child argv removes caller out_dir, uses #467's fixed approved session output path
   with positive custody, and rejects private-root, parent, source, root, symlink, and perm exposures.
6. Playwright runner rejects foreign bridge-host overrides while keeping --self-check functional.
"""
import hashlib
import inspect
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

POC_B_DIR = Path(__file__).resolve().parent
REPO_ROOT = POC_B_DIR.parents[1]
POC_A_LAB = REPO_ROOT / "tests" / "poc_lab"
POC_A_DIR = REPO_ROOT / "tests" / "poc_lab_a"

for _p in (str(POC_B_DIR), str(POC_A_LAB), str(POC_A_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

import host_controller  # noqa: E402
import host_controller_b  # noqa: E402
import source_layout  # noqa: E402
import stdlib_only  # noqa: E402


class LiveWiringPhase1Test(unittest.TestCase):
    def _git(self, root: Path, *args: str) -> str:
        return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()

    def _init_repo(self, root: Path, files: dict[str, str]) -> str:
        root.mkdir(parents=True, exist_ok=True)
        self._git(root, "init", "-q")
        for rel, content in files.items():
            target = root / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8")
        self._git(root, "add", ".")
        self._git(
            root,
            "-c", "user.name=fixture",
            "-c", "user.email=fixture@example.invalid",
            "commit", "-qm", "direct fixture",
        )
        return self._git(root, "rev-parse", "HEAD")

    def _direct_fixture(self, tmp: Path, run: str = "livep1"):
        product = (tmp / "product").resolve()
        harness = (tmp / "harness").resolve()
        priv = (tmp / "priv").resolve()
        certs = priv / "certs"
        certs.mkdir(parents=True, mode=0o700)
        ca = certs / "ca.crt"
        ca.write_text("public-ca", encoding="utf-8")
        ca.chmod(0o600)

        allowed_out = (tmp / f"poc-lab-{run}-out").resolve()
        allowed_out.mkdir(mode=0o700)

        candidate = self._init_repo(product, {"core/proof.txt": "product\n", "compose.yaml": "name: poc-lab\n"})
        harness_head = self._init_repo(
            harness,
            {
                "tests/poc_lab/runtime.py": "# fixture\n",
                "tests/poc_lab_a/first_session.py": "# fixture\n",
                "tests/poc_lab_b/host_controller_b.py": "# fixture b\n",
                "tests/poc_lab_b/playwright_ui_poc.mjs": "// fixture mjs\n",
                "tests/poc_lab_b/poc_receipt.py": "# fixture receipt\n",
                "tests/poc_lab_b/run_poc_b.py": "# fixture runner\n",
            },
        )
        with patch.object(source_layout, "COMPONENTS", {}):
            manifest = source_layout.build_manifest(product, harness, candidate, harness_head)
        raw_manifest = source_layout.manifest_bytes(manifest)
        manifest_path = tmp / "manifest.json"
        manifest_path.write_bytes(raw_manifest)
        manifest_sha = hashlib.sha256(raw_manifest).hexdigest()
        binding = source_layout.SourceBinding(product, harness, manifest_path, manifest_sha)

        lease_path = tmp / "fixture.lock"
        lease_path.write_text("", encoding="utf-8")
        lease_fd = os.open(lease_path, os.O_RDONLY)
        self.addCleanup(os.close, lease_fd)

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

        class _Backend:
            approved = True
            lease = SimpleNamespace(fd=lease_fd, path=lease_path)

            def __init__(self, rows):
                self._rows = rows

            def inventory(self):
                return self._rows

        session = SimpleNamespace(
            run=run,
            private_root=priv,
            source_binding=binding,
            output_dir=allowed_out,
            output_custody={"owner": "poc-lab", "run": run, "path": str(allowed_out)},
            config={"networks": {"platform_net": {"name": row["name"]}}},
            backend=_Backend([row]),
        )
        return SimpleNamespace(
            tmp=tmp.resolve(),
            product=product,
            harness=harness,
            priv=priv,
            ca=ca,
            allowed_out=allowed_out,
            manifest=manifest,
            binding=binding,
            session=session,
            row=row,
        )

    def test_one_launcher_dedup_removes_duplicate_transport_and_delegates_to_467(self):
        self.assertFalse((POC_B_DIR / "container_transport_b.py").exists())
        src = inspect.getsource(host_controller_b)
        self.assertNotIn("def remove_helper", src)
        self.assertNotIn("def verify_bridge_network", src)
        self.assertNotIn("def launch_contained", src)
        self.assertIn("launcher_host.require_session", src)
        self.assertIn("launcher_host.argv", src)
        sig = inspect.signature(host_controller_b.build_playwright_argv)
        self.assertNotIn("out_dir", sig.parameters)

    def test_host_controller_graph_is_stdlib_only(self):
        audited = stdlib_only.audit(
            POC_A_LAB,
            ("run_poc_b", "host_controller_b", "poc_receipt", "runtime", "readiness", "guard"),
            (POC_B_DIR, POC_A_DIR),
        )
        self.assertIn("host_controller_b", audited)
        self.assertIn("host_controller", audited)
        self.assertIn("run_poc_b", audited)

    def test_builder_b_runtime_files_join_source_manifest_inventory(self):
        self.assertIn("tests/poc_lab_b/", source_layout.DIRECTORIES)
        with tempfile.TemporaryDirectory() as raw_tmp:
            fx = self._direct_fixture(Path(raw_tmp))
            with patch.object(source_layout, "COMPONENTS", {}):
                fx.binding.verify()
                self.assertIn("tests/poc_lab_b/host_controller_b.py", fx.manifest["files"])
                self.assertIn("tests/poc_lab_b/playwright_ui_poc.mjs", fx.manifest["files"])
                self.assertIn("tests/poc_lab_b/poc_receipt.py", fx.manifest["files"])
                self.assertIn("tests/poc_lab_b/run_poc_b.py", fx.manifest["files"])
                (fx.harness / "tests/poc_lab_b/host_controller_b.py").write_text("# tampered\n")
                with self.assertRaises(host_controller_b.Blocked):
                    fx.binding.verify()

    def test_live_stays_fail_closed_across_all_entrypoints(self):
        self.assertFalse(host_controller_b.LIVE_WIRING_ENABLED)
        with tempfile.TemporaryDirectory() as raw_tmp:
            fx = self._direct_fixture(Path(raw_tmp))
            with patch.object(source_layout, "COMPONENTS", {}), \
                 patch.object(host_controller_b.launcher_host, "REPO", fx.harness):
                with self.assertRaises(host_controller_b.LiveWiringBlocked):
                    host_controller_b.run_phase1_live_case(
                        session=fx.session,
                        test_id="POC-UI-01",
                        private_root=fx.priv,
                    )

        r_py = subprocess.run(
            [sys.executable, str(POC_B_DIR / "run_poc_b.py"), "--live"],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(2, r_py.returncode)
        self.assertIn("BLOCKED", r_py.stderr)

        with tempfile.TemporaryDirectory() as raw_tmp:
            sess_file = Path(raw_tmp) / "admitted.json"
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
                    "--out-dir", raw_tmp,
                ],
                capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(2, r_js.returncode)
            self.assertIn("BLOCKED", r_js.stderr)

    def test_playwright_argv_uses_fixed_session_output_and_rejects_exposures(self):
        with tempfile.TemporaryDirectory() as raw_tmp:
            fx = self._direct_fixture(Path(raw_tmp))
            with patch.object(source_layout, "COMPONENTS", {}), \
                 patch.object(host_controller_b.launcher_host, "REPO", fx.harness):
                # Reject caller-chosen bind source argument completely
                with self.assertRaises(TypeError):
                    host_controller_b.build_playwright_argv(
                        session=fx.session,
                        ca_file=fx.ca,
                        out_dir=fx.priv,
                        name="poc-lab-livep1-ui-caller",
                    )

                # Genuine allowed output directory succeeds cleanly
                pw_argv = host_controller_b.build_playwright_argv(
                    session=fx.session,
                    ca_file=fx.ca,
                    name="poc-lab-livep1-ui-1",
                )
                joined = " ".join(pw_argv)
                self.assertIn(host_controller_b.PINNED_PLAYWRIGHT_IMAGE, pw_argv)
                self.assertIn("--network poc-lab-livep1-platform-net", joined)
                self.assertIn(f"{fx.ca}:/poc/ca.crt:ro", joined)
                self.assertIn(f"{fx.allowed_out}:/run/poc/out:rw", joined)
                self.assertIn("--out-dir /run/poc/out", joined)
                self.assertIn("--read-only", joined)
                self.assertIn("--cap-drop ALL", joined)
                self.assertIn("no-new-privileges:true", joined)
                for forbidden in (
                    f"{fx.priv}:", "/var/run/docker.sock", "ca.key",
                    "platform-dev-runner.lock", "/home/gagan/nms/", "--network host",
                ):
                    self.assertNotIn(forbidden, joined)

                # Foreign consumer on bridge network must refuse
                fx.session.backend._rows = [{**fx.row, "consumers": [{"labels": {}}]}]
                with self.assertRaises(host_controller_b.LiveWiringBlocked):
                    host_controller_b.build_playwright_argv(
                        session=fx.session, ca_file=fx.ca, name="poc-lab-livep1-ui-2",
                    )
                fx.session.backend._rows = [fx.row]

                # Missing custody / mismatched run must refuse
                bad_custody_cases = (
                    (None, fx.session.output_custody),
                    (fx.allowed_out, None),
                    (fx.allowed_out, {"owner": "poc-lab", "run": "other-run", "path": str(fx.allowed_out)}),
                    (fx.allowed_out, {"owner": "poc-lab", "run": "livep1", "path": str(fx.priv)}),
                )
                for out_val, custody_val in bad_custody_cases:
                    fx.session.output_dir = out_val
                    fx.session.output_custody = custody_val
                    with self.assertRaises(host_controller_b.LiveWiringBlocked):
                        host_controller_b.build_playwright_argv(
                            session=fx.session, ca_file=fx.ca, name="poc-lab-livep1-ui-custody",
                        )

                # Direct fixtures for private-root, inside-private, parent, product, harness, root, symlink, bad-mode
                priv_sub = fx.priv / "poc-lab-livep1-out"
                priv_sub.mkdir(mode=0o700)
                prod_sub = fx.product / "poc-lab-livep1-out"
                prod_sub.mkdir(mode=0o700)
                sym_to_priv = fx.tmp / "poc-lab-livep1-sym-priv"
                sym_to_priv.symlink_to(fx.priv)
                sym_to_allowed = fx.tmp / "poc-lab-livep1-sym-ok"
                sym_to_allowed.symlink_to(fx.allowed_out)
                sym_parent = fx.tmp / "symparent"
                sym_parent.symlink_to(fx.tmp / "realparent")
                (fx.tmp / "realparent").mkdir(mode=0o700)
                under_sym_parent = sym_parent / "poc-lab-livep1-out"
                under_sym_parent.mkdir(mode=0o700)
                bad_mode_dir = fx.tmp / "poc-lab-livep1-world"
                bad_mode_dir.mkdir(mode=0o755)
                bad_mode_dir.chmod(0o755)
                wrong_name_dir = fx.tmp / "unowned-out"
                wrong_name_dir.mkdir(mode=0o700)

                rejected_paths = (
                    fx.priv,           # private root itself (exact B466-01 case)
                    priv_sub,          # descendant of private root
                    fx.priv.parent,    # parent containing private/product/harness
                    fx.product,        # product clone root
                    prod_sub,          # inside product clone (would fail dirty check too)
                    fx.harness,        # harness clone root
                    Path("/"),         # filesystem root
                    sym_to_priv,       # symlink directly to private root
                    sym_to_allowed,    # symlink to otherwise valid output dir
                    under_sym_parent,  # symlinked ancestor component
                    bad_mode_dir,      # non-0700 directory
                    wrong_name_dir,    # not run-owned name
                )
                for bad_path in rejected_paths:
                    with self.subTest(bad_path=str(bad_path)):
                        fx.session.output_dir = bad_path
                        fx.session.output_custody = {
                            "owner": "poc-lab",
                            "run": "livep1",
                            "path": str(bad_path),
                        }
                        with self.assertRaises(host_controller_b.LiveWiringBlocked):
                            host_controller_b.build_playwright_argv(
                                session=fx.session, ca_file=fx.ca, name="poc-lab-livep1-ui-bad",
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
