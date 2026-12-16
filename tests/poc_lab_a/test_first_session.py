"""Stage A adversarial fixtures. No Docker/network/real canonical lock execution."""
import copy
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch, Mock
from source_layout import SourceBinding, build_manifest, manifest_bytes, Blocked
import first_session


class SourceLayoutTests(unittest.TestCase):
    def setUp(self):
        patched = patch("source_layout.COMPONENTS", {})
        patched.start()
        self.addCleanup(patched.stop)

    def git(self, root, *args):
        return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()

    def repo(self, root, files):
        root.mkdir()
        self.git(root, "init", "-q")
        for name, data in files.items():
            p = root / name; p.parent.mkdir(parents=True, exist_ok=True); p.write_text(data)
        self.git(root, "add", ".")
        self.git(root, "-c", "user.name=fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "fixture")
        return self.git(root, "rev-parse", "HEAD")

    def fixture(self, temp):
        product, harness = Path(temp) / "product", Path(temp) / "harness"
        candidate = self.repo(product, {"core/proof.txt": "frozen product", "compose.yaml": "fixture"})
        head = self.repo(harness, {"tests/poc_lab/runtime.py": "# fixture runtime\n", "tests/poc_lab_a/first_session.py": "# fixture launcher\n"})
        with patch("source_layout.COMPONENTS", {}):
            manifest = build_manifest(product, harness, candidate, head)
        raw = manifest_bytes(manifest)
        path = Path(temp) / "manifest.json"; path.write_bytes(raw)
        return product, harness, path, hashlib.sha256(raw).hexdigest(), manifest

    def test_separate_exact_sources_and_complete_hash_manifest(self):
        with tempfile.TemporaryDirectory() as temp:
            product, harness, path, digest, manifest = self.fixture(temp)
            binding = SourceBinding(product, harness, path, digest)
            binding.verify()
            self.assertEqual(2, len(manifest["files"]))
            self.assertEqual(self.git(product, "rev-parse", "HEAD^{tree}"), manifest["candidate_tree"])
            self.assertNotEqual(manifest["candidate_commit"], manifest["harness_commit"])
            self.assertFalse(any(str(harness) in key for key in manifest["files"]))

    def test_modified_untracked_missing_symlink_and_wrong_identity_fail_closed(self):
        for change in ("product", "harness", "untracked", "missing", "symlink", "manifest"):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as temp:
                product, harness, path, digest, _ = self.fixture(temp)
                if change == "product": (product / "core/proof.txt").write_text("changed")
                elif change == "harness": (harness / "tests/poc_lab/runtime.py").write_text("changed")
                elif change == "untracked": (harness / "extra.py").write_text("untracked")
                elif change == "missing": (harness / "tests/poc_lab/runtime.py").unlink()
                elif change == "symlink":
                    target = harness / "tests/poc_lab/runtime.py"; target.unlink(); target.symlink_to(product / "core/proof.txt")
                else: path.write_bytes(path.read_bytes() + b" ")
                with self.assertRaises(Blocked): SourceBinding(product, harness, path, digest).verify()

    def test_even_rehashed_manifest_cannot_omit_or_escape_tracked_sources(self):
        for change in ("omit", "escape", "wrong_tree"):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as temp:
                product, harness, path, _, manifest = self.fixture(temp)
                if change == "omit": manifest["files"].pop(next(iter(manifest["files"])))
                elif change == "escape": manifest["files"]["../foreign"] = {"sha256": "0" * 64, "mode": "100644"}
                else: manifest["candidate_tree"] = "0" * 40
                raw = manifest_bytes(manifest); path.write_bytes(raw)
                with self.assertRaises(Blocked): SourceBinding(product, harness, path, hashlib.sha256(raw).hexdigest()).verify()

    def test_no_shared_worktree_gitfile_or_overlapping_layout(self):
        with tempfile.TemporaryDirectory() as temp:
            product, harness, path, digest, _ = self.fixture(temp)
            with self.assertRaises(Blocked): SourceBinding(product, product, path, digest).verify()
            linked = Path(temp) / "linked"
            self.git(product, "worktree", "add", "--detach", str(linked), "HEAD")
            with self.assertRaises(Blocked): SourceBinding(linked, harness, path, digest).verify()
            with self.assertRaises(Blocked): SourceBinding(product, harness, path, digest).verify()

    def test_approval_must_pin_harness_and_manifest_not_only_candidate(self):
        with tempfile.TemporaryDirectory() as temp:
            product, harness, path, digest, manifest = self.fixture(temp)
            binding = SourceBinding(product, harness, path, digest)
            with self.assertRaises(Blocked): binding.require_approval("STAGE B GO\n> Founder " + manifest["candidate_commit"])
            binding.require_approval("STAGE B GO\n> Founder " + manifest["candidate_commit"] + " " + manifest["harness_commit"] + " " + digest)


class FirstSessionTests(unittest.TestCase):
    def test_live_refuses_before_files_discovery_or_guard_even_with_fake_go(self):
        with patch("first_session.SourceBinding", side_effect=AssertionError("read source")), patch("first_session.admitted_session", side_effect=AssertionError("entered runtime")):
            self.assertEqual(2, first_session.main(["--live", "--manifest", "/missing", "--manifest-sha256", "0" * 64,
                                                 "--product-root", "/missing", "--harness-root", "/missing"]))

    def test_startup_only_prepared_callback_runs_under_one_session_no_reacquire(self):
        events = []
        session = Mock()
        session.run = "fixture-20261214"
        binding = Mock()
        binding.manifest = {"candidate_commit": "a" * 40}
        with patch("first_session.LIVE_ENABLED", True), patch("first_session.admitted_session") as enter, patch("first_session.wait_for", side_effect=lambda *args: events.append(args[1]) or {"ready": True}), patch("first_session.assert_transport", side_effect=lambda *args: events.append("transport") or {"ui_tls_ready": True}):
            enter.return_value.__enter__.return_value = session
            result = first_session.prepared_session(binding, "fixture-20261214", Path("/fixture/config.json"), Path("/fixture/private"), 123)
            self.assertEqual(["initial-ready", "transport"], events)
            enter.assert_called_once()
            session.act.assert_not_called()  # guard owns the one initial up, not a duplicate
            self.assertEqual("NOT_RUN", result["parent_case_outcome"])
            self.assertNotIn("PASS", result.values())

    def test_callback_failure_and_source_drift_do_not_escape_context_cleanup(self):
        binding = Mock(); binding.manifest = {"candidate_commit": "a" * 40}
        with patch("first_session.LIVE_ENABLED", True), patch("first_session.admitted_session") as enter, patch("first_session.wait_for", side_effect=RuntimeError("fixture readiness failure")):
            with self.assertRaises(RuntimeError): first_session.prepared_session(binding, "fixture-20261214", Path("/fixture/config"), Path("/fixture/private"), 123)
            enter.return_value.__exit__.assert_called_once()

    def test_initial_readiness_requires_frozen_minimum_and_no_bootstrap_claim(self):
        from container_assertions import evaluate
        rows = [{"Service": s, "State": "running", "Health": "healthy"} for s in
                ("postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net")]
        rows += [{"Service": "clickhouse-migrate", "State": "exited", "ExitCode": 0}]
        payload = {"raw": json.dumps(rows), "command_exit": 0,
                   "required": [r["Service"] for r in rows[:-1]], "completed": ["clickhouse-migrate"]}
        self.assertEqual({"ready": True}, evaluate("initial-ready", payload))
        for bad in ({**payload, "raw": ""}, {**payload, "command_exit": 1}, {**payload, "required": ["core"]},
                    {**payload, "raw": json.dumps(rows[1:])}, {**payload, "completed": []}):
            with self.assertRaises((ValueError, AssertionError)): evaluate("initial-ready", bad)

class HiddenSourceTests(unittest.TestCase):
    setUp = SourceLayoutTests.setUp
    git = SourceLayoutTests.git
    repo = SourceLayoutTests.repo
    fixture = SourceLayoutTests.fixture
    def test_hidden_index_flags_and_same_stat_edits_cannot_claim_exact_tree(self):
        import os
        for hidden in (False, True):
            with self.subTest(hidden=hidden), tempfile.TemporaryDirectory() as temp:
                product, harness, path, digest, _ = self.fixture(temp)
                target = product / "core/proof.txt"; before = target.stat()
                if hidden: self.git(product, "update-index", "--assume-unchanged", "core/proof.txt")
                target.write_text("changed product")
                os.utime(target, ns=(before.st_atime_ns, before.st_mtime_ns))
                with self.assertRaises(Blocked): SourceBinding(product, harness, path, digest).verify()

    def test_contained_transport_uses_only_reviewed_opener_and_bounded_fixed_root(self):
        from container_capture import transport_ready
        response = Mock(); response.status = 200; response.geturl.return_value = "https://localhost:33000/"; response.read.return_value = b"fixture"
        with patch("container_capture.build_transport") as build:
            build.return_value.open.return_value.__enter__.return_value = response
            self.assertEqual({"ui_tls_ready": True}, transport_ready({"mode": "transport-ready", "payload": {}}))
            build.assert_called_once()
            self.assertEqual("/poc/ca.crt", build.call_args.args[0])
            for envelope in ({"mode": "other", "payload": {}}, {"mode": "transport-ready", "payload": {"url": "https://foreign"}}):
                with self.assertRaises(Blocked): transport_ready(envelope)
            response.status = 302
            with self.assertRaises(Blocked): transport_ready({"mode": "transport-ready", "payload": {}})

class GuardCompositionTests(unittest.TestCase):
    def config(self, harness):
        from guard import OWNER, RUN
        labels = {OWNER: "poc-lab", RUN: "fixture"}
        return {"name": "poc-lab", "services": {"d01": {"container_name": "poc-lab-fixture-d01",
                "labels": labels, "image": "poc-lab-fixture-simulator",
                "build": {"context": str(harness / "tests/poc_lab"), "dockerfile": "simulator/Dockerfile"},
                "networks": {"platform_net": {}}}}, "networks": {"platform_net": {"name": "poc-lab-fixture-network", "labels": labels}}}

    def test_only_the_fixed_manifest_bound_harness_context_and_projection_are_allowed(self):
        from guard import validate_config, Refused
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); product = root / "product"; harness = root / "harness"; private = root / "private"
            config = self.config(harness)
            validate_config("poc-lab", "fixture", config, private, product, harness_root=harness)
            with self.assertRaises(Refused): validate_config("poc-lab", "fixture", config, private, product)
            for path, dockerfile in ((harness, "Dockerfile"), (harness / "tests/poc_lab", "../../Dockerfile")):
                bad = copy.deepcopy(config); bad["services"]["d01"]["build"] = {"context": str(path), "dockerfile": dockerfile}
                with self.assertRaises(Refused): validate_config("poc-lab", "fixture", bad, private, product, harness_root=harness)
            good = {"type": "bind", "source": str(harness / "tests/poc_lab/projection_permissions.py"), "target": "/opt/poc/projection_permissions.py", "read_only": True}
            config["services"]["d01"]["volumes"] = [good]
            validate_config("poc-lab", "fixture", config, private, product, harness_root=harness)
            for update in ({"read_only": False}, {"source": str(harness / "tests/poc_lab/runtime.py")}):
                config["services"]["d01"]["volumes"] = [{**good, **update}]
                with self.assertRaises(Refused): validate_config("poc-lab", "fixture", config, private, product, harness_root=harness)

    def test_source_drift_blocks_new_mutation_but_not_owned_cleanup(self):
        from runtime import Session
        backend = Mock(); session = Session(backend, self.config(Path("/harness")), "fixture")
        session.source_binding = Mock(); session.source_binding.verify.side_effect = Blocked("source changed")
        backend.inventory.return_value = []
        with self.assertRaises(Blocked): session.act("up")
        backend.inventory.assert_not_called(); backend.mutate.assert_not_called()
        session.startup_attempted = True
        session.cleanup_if_started()  # Empty owned inventory: no mutation/adoption.
        backend.inventory.assert_called_once(); backend.mutate.assert_not_called()

    def test_transport_attests_network_and_mounts_only_canonical_ca(self):
        from types import SimpleNamespace
        from guard import OWNER, RUN
        import host_controller as host
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp); ca = private / "certs/ca.crt"; ca.parent.mkdir(); ca.write_text("fixture CA public bytes"); ca.chmod(0o600)
            labels = {OWNER: "poc-lab", RUN: "fixture", "com.docker.compose.project": "poc-lab"}
            row = {"kind": "network", "name": "poc-lab-fixture-network", "labels": labels, "consumers": []}
            binding = Mock(); binding.harness_root = host.REPO
            session = SimpleNamespace(run="fixture", private_root=private, source_binding=binding,
                                      config={"networks": {"platform_net": {"name": row["name"]}}}, backend=Mock())
            session.backend.inventory.return_value = [row]
            result = SimpleNamespace(returncode=0, stdout=b'{"assertion":"PASS","actual":{"ui_tls_ready":true}}', stderr=b'')
            with patch.object(host, "require_session"), patch.object(host, "remove_helper") as cleanup, patch.object(host.subprocess, "run", return_value=result) as run:
                self.assertEqual((0, {"ui_tls_ready": True}), host.assert_in_container(session, "transport-ready", {}, transport_ca=ca))
                command = run.call_args.args[0]
                self.assertEqual(row["name"], command[command.index("--network")+1])
                self.assertIn(str(ca) + ":/poc/ca.crt:ro", command)
                self.assertEqual("container_capture.py", command[-1])
                self.assertNotIn("docker.sock", " ".join(command)); self.assertNotIn("ca.key", " ".join(command))
                cleanup.assert_called_once()
                for rows in ([], [row, row], [{**row, "labels": {}}], [{**row, "consumers": [{"labels": {}}]}]):
                    run.reset_mock(); session.backend.inventory.return_value = rows
                    with self.assertRaises(Blocked): host.assert_in_container(session, "transport-ready", {}, transport_ca=ca)
                    run.assert_not_called()

    def test_late_ready_does_not_pass_and_direct_prepared_call_is_off(self):
        import host_controller as host
        with patch.object(host.time, "monotonic", side_effect=[0, 0, 0, 0, 2]), patch.object(host, "observe", return_value={}), patch.object(host, "assert_in_container", return_value=(0, {"ready": True})):
            with self.assertRaises(AssertionError): host.wait_for(object(), "initial-ready", 1)
        binding = Mock()
        with self.assertRaises(Blocked): first_session.prepared_session(binding, "fixture", Path("/x"), Path("/p"), 1)
        binding.verify.assert_not_called()

    def test_empty_or_wrong_mode_success_protocol_is_rejected(self):
        import host_controller as host
        from types import SimpleNamespace
        session = SimpleNamespace(run="fixture")
        for actual in ({}, {"ui_tls_ready": True}, {"ready": False}, {"ready": 1}):
            with self.subTest(actual=actual), patch.object(host, "require_session"), patch.object(host, "remove_helper"), patch.object(host.subprocess, "run", return_value=SimpleNamespace(returncode=0, stdout=json.dumps({"assertion": "PASS", "actual": actual}).encode(), stderr=b"")):
                with self.assertRaises(Blocked): host.assert_in_container(session, "initial-ready", {})

    def test_first_session_static_import_closure_stays_stdlib_only(self):
        from stdlib_only import audit
        root = Path(__file__).resolve().parents[1]
        modules = audit(root / "poc_lab", ("first_session",), (root / "poc_lab_a",))
        self.assertIn("source_layout", modules)
        self.assertNotIn("container_capture", modules)
        self.assertNotIn("container_transport", modules)
