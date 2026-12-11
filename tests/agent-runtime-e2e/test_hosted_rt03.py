"""Offline regression tests for the GitHub-hosted RT03 runner harness & workflow."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "tests/agent-runtime-e2e"))

import hosted_rt03  # noqa: E402
import runtime_owner  # noqa: E402

WORKFLOW_PATH = ROOT / ".github/workflows/rt03-hosted-qual.yml"
CANONICAL_CI_PATH = ROOT / ".github/workflows/platform-ci.yml"


class HostedRt03ContractTests(unittest.TestCase):
    def test_project_name_matches_isolation_and_observer_prefix(self) -> None:
        for run_id, attempt in [("1234567890", "1"), ("98765", "12"), ("ab_CD", "1")]:
            name = hosted_rt03.make_project_name(run_id, attempt)
            self.assertRegex(name, r"^agent-e2e-[a-z0-9-]{8,80}$")
            self.assertTrue(name.startswith("agent-e2e-"))
            self.assertNotIn("_", name)

    def test_prepare_campaign_passes_runtime_owner_disposable_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            work_dir = Path(tmp) / "rt03-work"
            prepared = hosted_rt03.prepare_campaign(
                ROOT,
                work_dir,
                run_id="48000001",
                run_attempt="2",
            )
            lock_path = prepared["lock_path"]
            run_dir = prepared["run_dir"]
            campaign = prepared["campaign"]
            assert isinstance(lock_path, Path)
            assert isinstance(run_dir, Path)
            assert isinstance(campaign, dict)
            try:
                self.assertFalse(run_dir.exists())
                self.assertTrue(lock_path.exists())
                self.assertFalse(lock_path.is_symlink())
                owner = runtime_owner.Owner(campaign, disposable=True)
                self.assertEqual(owner.c["project"], campaign["project"])
                self.assertEqual(owner.compose, run_dir.resolve() / "compose.json")
                self.assertEqual(owner.volumes, [f"{campaign['project']}-platform_kafka_data"])
            finally:
                if lock_path.exists():
                    lock_path.unlink()

    def test_prepare_campaign_rejects_work_dir_inside_repo(self) -> None:
        with self.assertRaises(ValueError):
            hosted_rt03.prepare_campaign(ROOT, ROOT / "target-inside-repo", run_id="12345678")

    def test_build_observer_manifest_emits_verified_digests(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            src = tdir / "KafkaCommittedRange.java"
            jar = tdir / "kafka-clients-3.8.0.jar"
            cdir = tdir / "classes"
            cdir.mkdir()
            src.write_bytes(b"class KafkaCommittedRange {}\n")
            jar.write_bytes(b"PK-fake-jar")
            (cdir / "KafkaCommittedRange.class").write_bytes(b"\xca\xfe\xba\xbe")
            (cdir / "KafkaCommittedRangeFixture.class").write_bytes(b"\xca\xfe\xba\xbe2")
            (cdir / "Unrelated.class").write_bytes(b"ignored")

            manifest = hosted_rt03.build_observer_manifest(src, jar, cdir)
            written = json.loads((cdir / "build.json").read_text(encoding="utf-8"))
            self.assertEqual(manifest, written)
            self.assertEqual(written["source_sha256"], hashlib.sha256(src.read_bytes()).hexdigest())
            self.assertEqual(written["kafka_client"], "kafka-clients-3.8.0.jar")
            self.assertEqual(written["kafka_client_sha256"], hashlib.sha256(jar.read_bytes()).hexdigest())
            self.assertEqual(
                set(written["classes"].keys()),
                {"KafkaCommittedRange.class", "KafkaCommittedRangeFixture.class"},
            )

    def test_helper_containers_are_attributed_bounded_and_fail_closed_on_rm_failure(self) -> None:
        project = "agent-e2e-gh-48000001-1"
        with tempfile.TemporaryDirectory() as tmp:
            obs_dir = Path(tmp) / "obs"
            seen_cmds = []

            def fake_runner(cmd, **kwargs):
                seen_cmds.append((cmd, kwargs.get("timeout")))
                if cmd[:2] == ["docker", "create"]:
                    self.assertIn(f"amrudai.rt03.project={project}", cmd)
                    self.assertIn(f"com.docker.compose.project={project}", cmd)
                    self.assertIn(f"{project}-helper-kafka-jar", cmd)
                    return subprocess.CompletedProcess(cmd, 0)
                if cmd[:2] == ["docker", "cp"]:
                    dst = Path(cmd[3])
                    dst.write_bytes(b"PK-jar")
                    return subprocess.CompletedProcess(cmd, 0)
                if cmd[:2] == ["docker", "run"]:
                    self.assertIn(f"{project}-helper-observer-javac", cmd)
                    self.assertIn(f"amrudai.rt03.project={project}", cmd)
                    self.assertNotIn("--rm", cmd)
                    (obs_dir / "classes" / "KafkaCommittedRange.class").write_bytes(b"\xca\xfe\xba\xbe")
                    return subprocess.CompletedProcess(cmd, 0)
                if cmd[:3] == ["docker", "rm", "-f"] and f"{project}-helper-kafka-jar" in cmd:
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="rm failed")
                if cmd[:2] == ["docker", "ps"]:
                    for arg in cmd:
                        if arg.startswith("name=") and "^" in arg:
                            raise AssertionError(f"Docker name filter must not use regex: {arg}")
                    if f"name={project}-helper-kafka-jar" in cmd:
                        return subprocess.CompletedProcess(cmd, 0, stdout=f"abc {project}-helper-kafka-jar\n", stderr="")
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                if cmd[:3] == ["docker", "container", "inspect"]:
                    target = cmd[-1]
                    if target == f"{project}-helper-kafka-jar":
                        return subprocess.CompletedProcess(cmd, 0, stdout=f"abc /{target}\n", stderr="")
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr=f"Error response from daemon: No such container: {target}")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            with self.assertRaises(RuntimeError):
                hosted_rt03.stage_kafka_observer(
                    ROOT, obs_dir, project=project, timeout_seconds=180, runner=fake_runner
                )
            lifecycle = json.loads((obs_dir / "observer-lifecycle.json").read_text(encoding="utf-8"))
            self.assertFalse(lifecycle["cleanup_verified"])
            self.assertEqual(lifecycle["helpers"][0]["rm_rc"], 1)
            self.assertEqual(lifecycle["helpers"][1]["rm_rc"], 0)
            self.assertTrue(all(t is not None and t > 0 for _, t in seen_cmds))

    def test_timeout_before_create_rc_with_failed_rm_and_present_or_unproven_helper_fails_closed(self) -> None:
        project = "agent-e2e-gh-48000001-2"
        extract_cid = f"{project}-helper-kafka-jar"
        with tempfile.TemporaryDirectory() as tmp:
            obs_dir = Path(tmp) / "obs"
            seen_filters = []

            def timeout_runner(cmd, **kwargs):
                for arg in cmd:
                    if isinstance(arg, str) and arg.startswith("name="):
                        seen_filters.append(arg)
                        self.assertNotIn("^", arg)
                if cmd[:2] == ["docker", "create"]:
                    raise subprocess.TimeoutExpired(cmd, kwargs.get("timeout", 30))
                if cmd[:3] == ["docker", "rm", "-f"]:
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="daemon error")
                if cmd[:2] == ["docker", "ps"]:
                    # Even if ps returns empty, inspect failing without "No such container" must NOT prove absence.
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                if cmd[:3] == ["docker", "container", "inspect"]:
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="Cannot connect to the Docker daemon")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            with self.assertRaises(subprocess.TimeoutExpired):
                hosted_rt03.stage_kafka_observer(
                    ROOT, obs_dir, project=project, timeout_seconds=180, runner=timeout_runner
                )
            lifecycle = json.loads((obs_dir / "observer-lifecycle.json").read_text(encoding="utf-8"))
            self.assertFalse(lifecycle["cleanup_verified"])
            self.assertIsNone(lifecycle["helpers"][0]["create_rc"])
            self.assertEqual(lifecycle["helpers"][0]["rm_rc"], 1)
            self.assertIn("unverified_inspect_rc=1", lifecycle["helpers"][0]["absence_check"])
            self.assertIn(f"name={extract_cid}", seen_filters)

    def test_residual_checker_inspects_helper_labels_and_exact_non_regex_names(self) -> None:
        project = "agent-e2e-gh-48000001-1"

        def fake_runner(cmd, **kwargs):
            for arg in cmd:
                if isinstance(arg, str) and arg.startswith("name="):
                    self.assertNotIn("^", arg)
            if cmd[:3] == ["docker", "ps", "-a"] and f"label=amrudai.rt03.project={project}" in cmd:
                return subprocess.CompletedProcess(cmd, 0, stdout=f"abc {project}-helper-kafka-jar Created\n", stderr="")
            if cmd[:3] == ["docker", "ps", "-a"] and f"name={project}-" in cmd:
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout=f"111 unrelated-{project}-helper Up\n222 {project}-helper-observer-javac Exited\n",
                    stderr="",
                )
            if cmd[:2] == ["docker", "volume"]:
                return subprocess.CompletedProcess(cmd, 0, stdout=f"{project}-platform_kafka_data\n", stderr="")
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        residuals = hosted_rt03.check_project_residuals(project, runner=fake_runner)
        self.assertIn(f"containers-helper-label: abc {project}-helper-kafka-jar Created", residuals)
        self.assertIn(f"containers-name: 222 {project}-helper-observer-javac Exited", residuals)
        self.assertFalse(any("unrelated-" in item for item in residuals))
        self.assertIn(f"volumes-compose: {project}-platform_kafka_data", residuals)

    def test_job_deadline_enforces_teardown_reserve_and_refuses_exhausted_budget(self) -> None:
        # 500s left to deadline with 360s teardown reserve -> only 140s work budget (admitted, bounded timeouts).
        ok = hosted_rt03.compute_remaining_budgets(1000 + 140, 1000 + 500, now_epoch=1000)
        self.assertTrue(ok["admitted"])
        self.assertLessEqual(ok["session_timeout"], 140)
        self.assertGreaterEqual(ok["cleanup_timeout"], 300)

        # Only 100s left to work cutoff -> refused before lock/workload!
        denied = hosted_rt03.compute_remaining_budgets(1100, 1460, now_epoch=1000)
        self.assertFalse(denied["admitted"])

        with tempfile.TemporaryDirectory() as tmp:
            export_dir = Path(tmp) / "export"
            called = []

            def should_not_run(*args, **kwargs):
                called.append(args)
                return subprocess.CompletedProcess(args[0], 0, stdout="", stderr="")

            rc = hosted_rt03.run_hosted_rt03(
                ROOT,
                Path(tmp) / "work",
                run_id="48000002",
                run_attempt="1",
                export_dir=export_dir,
                source_sha="a" * 40,
                work_cutoff_epoch=1050,
                job_deadline_epoch=1410,
                now_epoch=1000,
                runner=should_not_run,
            )
            self.assertEqual(rc, 75)
            # Only residual check docker queries may run; scripts/platform.sh must not be launched.
            self.assertFalse(any("platform.sh" in str(c) for c in called))
            receipt = json.loads((export_dir / "qualification-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["exit_code"], 75)
            self.assertEqual(receipt["source_sha"], "a" * 40)
            self.assertFalse(receipt["execution_admitted"])
            self.assertTrue(receipt["preflight_refused"])
            self.assertTrue(receipt["preflight_residuals_absent"])
            self.assertIsNone(receipt["owner_cleanup_verified"])
            self.assertIsNone(receipt["owner_release_verified"])
            self.assertFalse(receipt["cleanup_verified"])
            self.assertEqual(receipt["disposition"], "REFUSED_PREFLIGHT")

    def test_run_hosted_rt03_executes_staging_and_workload_inside_runtime_owner_and_exports_non_secret_bundle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            work_dir = t / "work"
            export_dir = t / "export"
            captured = {}

            def fake_runner(cmd, **kwargs):
                if cmd[:2] == ["bash", str(ROOT / "scripts/platform.sh")]:
                    captured["cmd"] = cmd
                    captured["stdin"] = kwargs.get("input", "")
                    owner_ev = work_dir / "runtime-owner-evidence"
                    (owner_ev / "cleanup-result.json").write_text(
                        '{"status":"RELEASE_READY","cleanup_verified": true}\n', encoding="utf-8"
                    )
                    (owner_ev / "lease-released.json").write_text(
                        '{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified": true}\n',
                        encoding="utf-8",
                    )
                    (owner_ev / "command-ledger.json").write_text('[{"label":"stage-kafka-observer","exit":0}]\n', encoding="utf-8")
                    (owner_ev / "runtime-journal.jsonl").write_text('{"event":"RUNTIME_READY"}\n', encoding="utf-8")
                    (owner_ev / "cleanup-mount-inventory.stdout").write_text('[{"Config":{"Env":["DB_PASSWORD=raw"]}}]\n', encoding="utf-8")
                    run_dir = work_dir / "e2e-run"
                    (run_dir / "evidence" / "pki").mkdir(parents=True)
                    (run_dir / "evidence" / "pki" / "ca.key").write_text("SECRET_KEY", encoding="utf-8")
                    (run_dir / "evidence" / "results.txt").write_text(
                        'PASS\nAuthorization: Bearer secret_tok\n{"password": "json_secret_val"}\n',
                        encoding="utf-8",
                    )
                    (run_dir / "rendered-original.json").write_text('{"secret":"raw"}\n', encoding="utf-8")
                    (run_dir / "compose.json").write_text(
                        json.dumps({
                            "name": "p",
                            "services": {
                                "core": {"image": "core:1", "environment": {"DB_PASSWORD": "pw", "LOG": "info"}},
                                "agent": {"image": "agent:1", "environment": ["API_TOKEN=tok123", "MODE=edge"]},
                            },
                        }),
                        encoding="utf-8",
                    )
                    (run_dir / "exits.txt").write_text("workload_exit=0\n", encoding="utf-8")
                    obs_dir = work_dir / "kafka-observer"
                    (obs_dir / "classes").mkdir(parents=True)
                    (obs_dir / "classes" / "build.json").write_text('{"classes":{"KafkaCommittedRange.class":"aa"}}\n', encoding="utf-8")
                    (obs_dir / "observer-lifecycle.json").write_text('{"cleanup_verified":true}\n', encoding="utf-8")
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            rc = hosted_rt03.run_hosted_rt03(
                ROOT,
                work_dir,
                run_id="48000003",
                run_attempt="1",
                export_dir=export_dir,
                source_sha="b" * 40,
                work_cutoff_epoch=4240,
                job_deadline_epoch=4600,
                now_epoch=1000,
                runner=fake_runner,
            )
            self.assertEqual(rc, 0)
            self.assertNotIn("--execute", captured["cmd"])
            stdin_lines = [json.loads(line) for line in captured["stdin"].strip().splitlines()]
            self.assertEqual([x.get("label") or x.get("action") for x in stdin_lines], ["stage-kafka-observer", "workload", "release"])

            self.assertFalse((export_dir / "e2e-run" / "evidence" / "pki" / "ca.key").exists())
            self.assertFalse((export_dir / "e2e-run" / "rendered-original.json").exists())
            self.assertFalse((export_dir / "runtime-owner" / "cleanup-mount-inventory.stdout").exists())
            self.assertTrue((export_dir / "runtime-owner" / "runtime-journal.jsonl").is_file())
            results = (export_dir / "e2e-run" / "evidence" / "results.txt").read_text(encoding="utf-8")
            self.assertNotIn("secret_tok", results)
            self.assertNotIn("json_secret_val", results)
            self.assertIn("[REDACTED]", results)
            graph = json.loads((export_dir / "e2e-run" / "compose-sanitized.json").read_text(encoding="utf-8"))
            self.assertEqual(graph["services"]["core"]["environment"]["DB_PASSWORD"], "[REDACTED]")
            self.assertEqual(graph["services"]["core"]["environment"]["LOG"], "info")
            self.assertEqual(graph["services"]["agent"]["environment"], ["API_TOKEN=[REDACTED]", "MODE=edge"])
            receipt = json.loads((export_dir / "qualification-receipt.json").read_text(encoding="utf-8"))
            self.assertTrue(receipt["execution_admitted"])
            self.assertFalse(receipt["preflight_refused"])
            self.assertTrue(receipt["owner_cleanup_verified"])
            self.assertTrue(receipt["owner_release_verified"])
            self.assertTrue(receipt["cleanup_verified"])
            self.assertTrue(receipt["mandatory_evidence_ok"])
            self.assertEqual(receipt["disposition"], "PASS")
            self.assertEqual(receipt["exit_code"], 0)
            self.assertEqual(receipt["run_id"], "48000003")

    def test_rt03_master01_missing_owner_cleanup_or_release_fails_closed(self) -> None:
        admitted_budget = hosted_rt03.compute_remaining_budgets(4240, 4600, now_epoch=1000)

        # Case 1: Admitted run where owner cleanup-result.json and lease-released.json are missing -> never PASS/True
        with tempfile.TemporaryDirectory() as tmp:
            work_dir = Path(tmp) / "work"
            export_dir = Path(tmp) / "export"

            def missing_cleanup_runner(cmd, **kwargs):
                if cmd[:2] == ["bash", str(ROOT / "scripts/platform.sh")]:
                    owner_ev = work_dir / "runtime-owner-evidence"
                    (owner_ev / "command-ledger.json").write_text("[]\n", encoding="utf-8")
                    run_dir = work_dir / "e2e-run"
                    run_dir.mkdir(parents=True, exist_ok=True)
                    (run_dir / "exits.txt").write_text("workload_exit=0\n", encoding="utf-8")
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            rc = hosted_rt03.run_hosted_rt03(
                ROOT,
                work_dir,
                run_id="48000010",
                run_attempt="1",
                export_dir=export_dir,
                source_sha="c" * 40,
                work_cutoff_epoch=4240,
                job_deadline_epoch=4600,
                now_epoch=1000,
                runner=missing_cleanup_runner,
            )
            self.assertEqual(rc, 1)
            receipt = json.loads((export_dir / "qualification-receipt.json").read_text(encoding="utf-8"))
            self.assertFalse(receipt["owner_cleanup_verified"])
            self.assertFalse(receipt["owner_release_verified"])
            self.assertFalse(receipt["cleanup_verified"])
            self.assertFalse(receipt["mandatory_evidence_ok"])
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertEqual(receipt["exit_code"], 1)
            self.assertIn("runtime-owner/cleanup-result.json", receipt["missing_mandatory"])
            self.assertIn("runtime-owner/lease-released.json", receipt["missing_mandatory"])

        # Case 2: cleanup-result.json positive, but lease-released.json has CLEANUP_INCOMPLETE / false -> fail closed
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            owner_ev = t / "owner"
            owner_ev.mkdir()
            (owner_ev / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "lease-released.json").write_text(
                '{"event":"RUNTIME_RELEASED_EVIDENCE_INCOMPLETE","status":"RELEASED","cleanup_verified":false}\n',
                encoding="utf-8",
            )
            export_dir = t / "export"
            rpath = hosted_rt03.export_non_secret_evidence(
                export_dir,
                source_sha="d" * 40,
                run_id="48000011",
                run_attempt="1",
                project="agent-e2e-gh-48000011-1",
                rc=0,
                residuals=[],
                budget=admitted_budget,
                owner_evidence=owner_ev,
            )
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertTrue(receipt["owner_cleanup_verified"])
            self.assertFalse(receipt["owner_release_verified"])
            self.assertFalse(receipt["cleanup_verified"])
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertEqual(receipt["exit_code"], 1)

    def test_rt03_master02_reserves_mandatory_receipts_enforces_limits_and_rejects_unsafe_symlinks(self) -> None:
        admitted_budget = hosted_rt03.compute_remaining_budgets(4240, 4600, now_epoch=1000)

        # Case A: Huge optional logs flood bundle cap, yet mandatory receipts fit first & bundle cap is enforced
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            owner_ev = t / "owner"
            obs_dir = t / "obs"
            run_dir = t / "run"
            export_dir = t / "export"
            (obs_dir / "classes").mkdir(parents=True)
            (run_dir / "evidence").mkdir(parents=True)
            owner_ev.mkdir(parents=True)

            (owner_ev / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "lease-released.json").write_text('{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "command-ledger.json").write_text('[{"label":"workload","exit":0}]\n', encoding="utf-8")
            (obs_dir / "observer-lifecycle.json").write_text('{"cleanup_verified":true}\n', encoding="utf-8")
            (obs_dir / "classes" / "build.json").write_text('{"classes":{}}\n', encoding="utf-8")
            (run_dir / "exits.txt").write_text("workload_exit=0\n", encoding="utf-8")
            # Huge optional files attempting to exhaust small 16 KiB test bundle budget
            for i in range(6):
                (run_dir / "evidence" / f"noisy-{i}.log").write_text(("X" * 4000) + "\n", encoding="utf-8")

            rpath = hosted_rt03.export_non_secret_evidence(
                export_dir,
                source_sha="e" * 40,
                run_id="48000012",
                run_attempt="1",
                project="agent-e2e-gh-48000012-1",
                rc=0,
                residuals=[],
                budget=admitted_budget,
                owner_evidence=owner_ev,
                run_dir=run_dir,
                observer_dir=obs_dir,
                max_file_bytes=2048,
                max_bundle_bytes=16384,
                receipt_reserve_bytes=4096,
            )
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertTrue(receipt["mandatory_evidence_ok"])
            self.assertEqual(receipt["disposition"], "PASS")
            self.assertIn("runtime-owner/cleanup-result.json", receipt["exported_files"])
            self.assertIn("runtime-owner/lease-released.json", receipt["exported_files"])
            self.assertIn("observer/observer-lifecycle.json", receipt["exported_files"])
            self.assertGreater(receipt["skipped_optional_due_to_budget_count"], 0)
            total_bytes = sum(p.stat().st_size for p in export_dir.rglob("*") if p.is_file())
            self.assertLessEqual(total_bytes, 16384)

        # Case B: Unsafe symlink pointing outside run_dir & restricted .env are rejected without leaking target content
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            outside_secret = t / "host-outside-secret.txt"
            outside_secret.write_text("DO_NOT_LEAK_OUTSIDE_SYMLINK_PAYLOAD", encoding="utf-8")
            owner_ev = t / "owner"
            run_dir = t / "run"
            export_dir = t / "export"
            owner_ev.mkdir()
            (run_dir / "evidence").mkdir(parents=True)
            (owner_ev / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "lease-released.json").write_text('{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified":true}\n', encoding="utf-8")
            (run_dir / "evidence" / ".env").write_text("DB_PASSWORD=topsecret\n", encoding="utf-8")
            (run_dir / "evidence" / "symlink-leak.txt").symlink_to(outside_secret)

            rpath = hosted_rt03.export_non_secret_evidence(
                export_dir,
                source_sha="f" * 40,
                run_id="48000013",
                run_attempt="1",
                project="agent-e2e-gh-48000013-1",
                rc=0,
                residuals=[],
                budget=admitted_budget,
                owner_evidence=owner_ev,
                run_dir=run_dir,
            )
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertFalse((export_dir / "e2e-run" / "evidence" / "symlink-leak.txt").exists())
            self.assertFalse((export_dir / "e2e-run" / "evidence" / ".env").exists())
            self.assertFalse(receipt["mandatory_evidence_ok"])
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertTrue(any("symlink-leak.txt" in item["path"] for item in receipt["rejected_unsafe_references"]))

        # Case C: Mandatory receipt overflowing tight bundle fails closed explicitly (never silent skip)
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            owner_ev = t / "owner"
            export_dir = t / "export"
            owner_ev.mkdir()
            (owner_ev / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "lease-released.json").write_text('{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "runtime-journal.jsonl").write_text(("J" * 3000) + "\n", encoding="utf-8")

            rpath = hosted_rt03.export_non_secret_evidence(
                export_dir,
                source_sha="1" * 40,
                run_id="48000014",
                run_attempt="1",
                project="agent-e2e-gh-48000014-1",
                rc=0,
                residuals=[],
                budget=admitted_budget,
                owner_evidence=owner_ev,
                max_file_bytes=4096,
                max_bundle_bytes=4096,
                receipt_reserve_bytes=2048,
            )
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertFalse(receipt["mandatory_evidence_ok"])
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertGreater(len(receipt["excluded_mandatory_due_to_budget"]), 0)

    def test_summary_symlink_bypass_prefixed_secrets_and_compacted_receipt_size_cap(self) -> None:
        import os

        admitted_budget = hosted_rt03.compute_remaining_budgets(None, None, now_epoch=1000)

        # RT03-CDA-R1 + RT03-CDA-R2: full run_hosted finally path rejects summary symlinks and redacts prefixed/JSON secrets
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            work_dir = t / "work"
            export_dir = t / "export"
            summary_file = t / "github_step_summary.md"
            outside_canary = t / "outside-canary.txt"
            outside_canary.write_text("CANARY_OUTSIDE_SYMLINK_LEAK\n", encoding="utf-8")

            def fake_runner(cmd, **kwargs):
                if cmd[:2] == ["docker", "ps"]:
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                if cmd[:2] == ["docker", "network"]:
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                if cmd[:2] == ["docker", "volume"]:
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                if len(cmd) >= 3 and str(cmd[1]).endswith("scripts/platform.sh"):
                    env_arg = kwargs.get("env") or {}
                    run_dir = Path(env_arg["PLATFORM_E2E_RUN_DIR"])
                    owner_dir = run_dir.parent / "runtime-owner"
                    (run_dir / "evidence").mkdir(parents=True, exist_ok=True)
                    owner_dir.mkdir(parents=True, exist_ok=True)
                    (owner_dir / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
                    (owner_dir / "lease-released.json").write_text('{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified":true}\n', encoding="utf-8")
                    (run_dir / "source-head.txt").write_text("DB_PASSWORD=CANARY_SUMMARY_PW\n", encoding="utf-8")
                    (run_dir / "exits.txt").symlink_to(outside_canary)
                    (run_dir / "evidence" / "diag.json").write_text(
                        json.dumps({
                            "db": {"db_password": "CANARY_NESTED_JSON_PW"},
                            "credentials": {"api_key": "CANARY_API_KEY"},
                            "auth_config": {"api_key": "CANARY_NESTED_API_KEY"},
                            "token_count": 7,
                            "password_policy": "strict",
                        }),
                        encoding="utf-8",
                    )
                    (run_dir / "evidence" / "app.log").write_text(
                        "DB_PASSWORD=CANARY_LOG_PW\nurl=postgres://svc:CANARY_URL_PW@db:5432/nms\n",
                        encoding="utf-8",
                    )
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            old_summary = os.environ.get("GITHUB_STEP_SUMMARY")
            os.environ["GITHUB_STEP_SUMMARY"] = str(summary_file)
            try:
                rc = hosted_rt03.run_hosted_rt03(
                    ROOT,
                    work_dir,
                    run_id="48000099",
                    run_attempt="1",
                    export_dir=export_dir,
                    source_sha="a" * 40,
                    runner=fake_runner,
                )
            finally:
                if old_summary is None:
                    os.environ.pop("GITHUB_STEP_SUMMARY", None)
                else:
                    os.environ["GITHUB_STEP_SUMMARY"] = old_summary

            self.assertNotEqual(rc, 0)
            summary_text = summary_file.read_text(encoding="utf-8")
            self.assertNotIn("CANARY_OUTSIDE_SYMLINK_LEAK", summary_text)
            self.assertNotIn("CANARY_SUMMARY_PW", summary_text)
            self.assertIn("REJECTED_UNSAFE_REFERENCE", summary_text)

            diag_text = (export_dir / "e2e-run" / "evidence" / "diag.json").read_text(encoding="utf-8")
            self.assertNotIn("CANARY_NESTED_JSON_PW", diag_text)
            self.assertNotIn("CANARY_API_KEY", diag_text)
            self.assertNotIn("CANARY_NESTED_API_KEY", diag_text)
            diag_exported = json.loads(diag_text)
            self.assertEqual(diag_exported["db"]["db_password"], "[REDACTED]")
            self.assertEqual(diag_exported["credentials"], "[REDACTED]")
            self.assertEqual(diag_exported["auth_config"]["api_key"], "[REDACTED]")
            self.assertEqual(diag_exported["token_count"], 7)
            self.assertEqual(diag_exported["password_policy"], "strict")
            log_exported = (export_dir / "e2e-run" / "evidence" / "app.log").read_text(encoding="utf-8")
            self.assertNotIn("CANARY_LOG_PW", log_exported)
            self.assertNotIn("CANARY_URL_PW", log_exported)
            receipt = json.loads((export_dir / "qualification-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["disposition"], "FAIL")

        # RT03-CDA-R3: 40 rejected symlink references with max_bundle_bytes=4096 must enforce total size <= 4096
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            outside = t / "outside.txt"
            outside.write_text("SECRET", encoding="utf-8")
            owner_ev = t / "owner"
            run_dir = t / "run"
            export_dir = t / "export"
            owner_ev.mkdir()
            (run_dir / "evidence").mkdir(parents=True)
            (owner_ev / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "lease-released.json").write_text('{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified":true}\n', encoding="utf-8")
            for i in range(40):
                (run_dir / "evidence" / f"bad-symlink-ref-{i:02d}-{'x' * 60}.txt").symlink_to(outside)

            rpath = hosted_rt03.export_non_secret_evidence(
                export_dir,
                source_sha="b" * 40,
                run_id="48000100",
                run_attempt="1",
                project="agent-e2e-gh-48000100-1",
                rc=0,
                residuals=[],
                budget=admitted_budget,
                owner_evidence=owner_ev,
                run_dir=run_dir,
                max_file_bytes=4096,
                max_bundle_bytes=4096,
                receipt_reserve_bytes=2048,
            )
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertFalse(receipt["mandatory_evidence_ok"])
            self.assertGreaterEqual(receipt["rejected_unsafe_references_count"], 40)
            self.assertTrue(receipt.get("receipt_compacted"))
            total_bytes = sum(p.stat().st_size for p in export_dir.rglob("*") if p.is_file())
            self.assertLessEqual(total_bytes, 4096)

    def test_rt03_79_r2_redacts_aws_and_container_secrets_while_preserving_valid_json_and_metadata(self) -> None:
        admitted_budget = hosted_rt03.compute_remaining_budgets(None, None, now_epoch=1000)
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            owner_ev = t / "owner"
            run_dir = t / "run"
            export_dir = t / "export"
            owner_ev.mkdir()
            (run_dir / "evidence").mkdir(parents=True)
            (owner_ev / "cleanup-result.json").write_text('{"status":"RELEASE_READY","cleanup_verified":true}\n', encoding="utf-8")
            (owner_ev / "lease-released.json").write_text('{"event":"RUNTIME_RELEASED","status":"RELEASED","cleanup_verified":true}\n', encoding="utf-8")
            (run_dir / "compose.json").write_text(
                json.dumps({
                    "name": "p",
                    "services": {
                        "core": {
                            "image": "core:1",
                            "environment": {
                                "AWS_SECRET_ACCESS_KEY": "AWS_SECRET_CANARY",
                                "AZURE_CLIENT_SECRET_1": "AZURE_SECRET_CANARY",
                                "DB_PASSWORD": "DB_PASSWORD_CANARY",
                                "LOG_LEVEL": "info",
                                "TOKEN_COUNT": 7,
                                "PASSWORD_POLICY": "strict",
                            },
                        },
                        "agent": {
                            "image": "agent:1",
                            "environment": [
                                "AWS_SECRET_ACCESS_KEY=AWS_LIST_SECRET_CANARY",
                                "KAFKA_SASL_PASSWORD=KAFKA_LIST_CANARY",
                                "MAX_TOKENS=256",
                            ],
                        },
                    },
                }),
                encoding="utf-8",
            )
            (run_dir / "evidence" / "diag.json").write_text(
                json.dumps({
                    "password": ["ARRAY_SECRET_CANARY"],
                    "access_token": {"value": "OBJECT_TOKEN_CANARY"},
                    "nested": {"aws_secret_access_key": "NESTED_AWS_CANARY"},
                    "inline_note": "AWS_SECRET_ACCESS_KEY=INLINE_AWS_CANARY token_count=7",
                    "token_count": 7,
                    "max_tokens": 256,
                    "password_policy": "strict",
                    "credential_profile_id": "prof-01",
                }),
                encoding="utf-8",
            )
            (owner_ev / "runtime-journal.jsonl").write_text(
                json.dumps({"password": ["JSONL_ARRAY_CANARY"], "token_count": 3}) + "\n"
                + "AWS_SECRET_ACCESS_KEY=RAW_JSONL_AWS_CANARY password_policy=strict\n",
                encoding="utf-8",
            )
            (run_dir / "evidence" / "app.log").write_text(
                "AWS_SECRET_ACCESS_KEY=LOG_AWS_CANARY token_count=7 password_policy=strict\n",
                encoding="utf-8",
            )

            rpath = hosted_rt03.export_non_secret_evidence(
                export_dir,
                source_sha="c" * 40,
                run_id="48000101",
                run_attempt="1",
                project="agent-e2e-gh-48000101-1",
                rc=0,
                residuals=[],
                budget=admitted_budget,
                owner_evidence=owner_ev,
                run_dir=run_dir,
            )
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertEqual(receipt["disposition"], "PASS")

            graph_raw = (export_dir / "e2e-run" / "compose-sanitized.json").read_text(encoding="utf-8")
            self.assertNotIn("AWS_SECRET_CANARY", graph_raw)
            self.assertNotIn("AZURE_SECRET_CANARY", graph_raw)
            self.assertNotIn("DB_PASSWORD_CANARY", graph_raw)
            self.assertNotIn("AWS_LIST_SECRET_CANARY", graph_raw)
            self.assertNotIn("KAFKA_LIST_CANARY", graph_raw)
            graph = json.loads(graph_raw)
            core_env = graph["services"]["core"]["environment"]
            self.assertEqual(core_env["AWS_SECRET_ACCESS_KEY"], "[REDACTED]")
            self.assertEqual(core_env["AZURE_CLIENT_SECRET_1"], "[REDACTED]")
            self.assertEqual(core_env["DB_PASSWORD"], "[REDACTED]")
            self.assertEqual(core_env["LOG_LEVEL"], "info")
            self.assertEqual(core_env["TOKEN_COUNT"], 7)
            self.assertEqual(core_env["PASSWORD_POLICY"], "strict")
            self.assertEqual(
                graph["services"]["agent"]["environment"],
                ["AWS_SECRET_ACCESS_KEY=[REDACTED]", "KAFKA_SASL_PASSWORD=[REDACTED]", "MAX_TOKENS=256"],
            )

            diag_raw = (export_dir / "e2e-run" / "evidence" / "diag.json").read_text(encoding="utf-8")
            self.assertNotIn("ARRAY_SECRET_CANARY", diag_raw)
            self.assertNotIn("OBJECT_TOKEN_CANARY", diag_raw)
            self.assertNotIn("NESTED_AWS_CANARY", diag_raw)
            self.assertNotIn("INLINE_AWS_CANARY", diag_raw)
            diag = json.loads(diag_raw)
            self.assertEqual(diag["password"], "[REDACTED]")
            self.assertEqual(diag["access_token"], "[REDACTED]")
            self.assertEqual(diag["nested"]["aws_secret_access_key"], "[REDACTED]")
            self.assertEqual(diag["inline_note"], "AWS_SECRET_ACCESS_KEY=[REDACTED] token_count=7")
            self.assertEqual(diag["token_count"], 7)
            self.assertEqual(diag["max_tokens"], 256)
            self.assertEqual(diag["password_policy"], "strict")
            self.assertEqual(diag["credential_profile_id"], "prof-01")

            jsonl_raw = (export_dir / "runtime-owner" / "runtime-journal.jsonl").read_text(encoding="utf-8")
            self.assertNotIn("JSONL_ARRAY_CANARY", jsonl_raw)
            self.assertNotIn("RAW_JSONL_AWS_CANARY", jsonl_raw)
            first_line = json.loads(jsonl_raw.splitlines()[0])
            self.assertEqual(first_line, {"password": "[REDACTED]", "token_count": 3})
            self.assertIn("AWS_SECRET_ACCESS_KEY=[REDACTED] password_policy=strict", jsonl_raw.splitlines()[1])
            app_log_raw = (export_dir / "e2e-run" / "evidence" / "app.log").read_text(encoding="utf-8")
            self.assertNotIn("LOG_AWS_CANARY", app_log_raw)
            self.assertIn("AWS_SECRET_ACCESS_KEY=[REDACTED] token_count=7 password_policy=strict", app_log_raw)

    def test_rt03_p0_02_preflight_failure_receipt_bounded_non_secret_and_unadmitted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            export_dir = t / "export"
            preflight_log = t / "rt03-preflight.log"
            preflight_log.write_text(
                "Running offline tests...\n"
                "FAIL: test_effective_diff_excludes_product_runtime\n"
                "AWS_SECRET_ACCESS_KEY=PREFLIGHT_SECRET_CANARY\n"
                + ("X" * 16000)
                + "\n",
                encoding="utf-8",
            )

            rpath = hosted_rt03.emit_preflight_failure_receipt(
                export_dir,
                source_sha="a" * 40,
                run_id="48310999",
                run_attempt="1",
                failure_stage="offline_preflight",
                reason="Offline preflight failed with DB_PASSWORD=CANARY_REASON",
                preflight_log=preflight_log,
                max_file_bytes=2048,
                max_bundle_bytes=8192,
                receipt_reserve_bytes=2048,
            )
            self.assertTrue(rpath.is_file())
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertEqual(receipt["exit_code"], 1)
            self.assertFalse(receipt["execution_admitted"])
            self.assertTrue(receipt["preflight_refused"])
            self.assertTrue(receipt["preflight_failure"])
            self.assertFalse(receipt["cleanup_verified"])
            self.assertIsNone(receipt["owner_cleanup_verified"])
            self.assertIsNone(receipt["owner_release_verified"])
            self.assertIsNone(receipt["observer_cleanup_verified"])
            self.assertIsNone(receipt["workload_exit_code"])
            self.assertFalse(receipt["residuals_checked"])
            self.assertIsNone(receipt["preflight_residuals_absent"])
            self.assertEqual(receipt["preflight_failure_stage"], "offline_preflight")
            self.assertNotIn("CANARY_REASON", receipt["preflight_failure_reason"])
            self.assertIn("[REDACTED]", receipt["preflight_failure_reason"])

            exported_log = (export_dir / "preflight" / "preflight-failure.log").read_text(encoding="utf-8")
            self.assertNotIn("PREFLIGHT_SECRET_CANARY", exported_log)
            self.assertIn("AWS_SECRET_ACCESS_KEY=[REDACTED]", exported_log)
            self.assertLessEqual(
                sum(p.stat().st_size for p in export_dir.rglob("*") if p.is_file()),
                8192,
            )

            # only_if_missing must preserve an existing valid receipt (e.g. from run_hosted_rt03).
            sentinel = json.dumps({
                "source_sha": "b" * 40,
                "run_id": "48310999",
                "disposition": "REFUSED_PREFLIGHT",
                "execution_admitted": False,
                "cleanup_verified": False,
            })
            rpath.write_text(sentinel, encoding="utf-8")
            preserved = hosted_rt03.emit_preflight_failure_receipt(
                export_dir,
                source_sha="a" * 40,
                run_id="48310999",
                only_if_missing=True,
            )
            self.assertEqual(json.loads(preserved.read_text(encoding="utf-8"))["disposition"], "REFUSED_PREFLIGHT")

        # Symlink preflight log is rejected cleanly without leaking outside file contents.
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            outside = t / "outside-secret.txt"
            outside.write_text("OUTSIDE_PREFLIGHT_SYMLINK_SECRET", encoding="utf-8")
            symlink_log = t / "symlink-preflight.log"
            symlink_log.symlink_to(outside)
            export_dir = t / "export"
            rpath = hosted_rt03.emit_preflight_failure_receipt(
                export_dir,
                source_sha="c" * 40,
                run_id="48311000",
                preflight_log=symlink_log,
            )
            self.assertFalse((export_dir / "preflight" / "preflight-failure.log").exists())
            receipt = json.loads(rpath.read_text(encoding="utf-8"))
            self.assertFalse(receipt["mandatory_evidence_ok"])
            self.assertEqual(receipt["rejected_unsafe_references_count"], 1)

        # prepare_campaign failure inside run_hosted_rt03 emits bounded failure receipt rather than empty export_dir.
        with tempfile.TemporaryDirectory() as tmp:
            export_dir = Path(tmp) / "export"
            rc = hosted_rt03.run_hosted_rt03(
                ROOT,
                ROOT / "illegal-work-dir-inside-repo",
                run_id="48311001",
                run_attempt="1",
                export_dir=export_dir,
                source_sha="d" * 40,
                work_cutoff_epoch=4240,
                job_deadline_epoch=4600,
                now_epoch=1000,
            )
            self.assertEqual(rc, 1)
            receipt = json.loads((export_dir / "qualification-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["disposition"], "FAIL")
            self.assertFalse(receipt["execution_admitted"])
            self.assertFalse(receipt["cleanup_verified"])
            self.assertEqual(receipt["preflight_failure_stage"], "prepare_campaign")

    def test_rt03_p0_02_verify_clean_never_asserts_cleanup_on_unadmitted_workload(self) -> None:
        import contextlib
        import io

        with tempfile.TemporaryDirectory() as tmp:
            export_dir = Path(tmp) / "export"
            hosted_rt03.emit_preflight_failure_receipt(
                export_dir,
                source_sha="e" * 40,
                run_id="48311002",
                failure_stage="offline_preflight",
            )
            called = []

            def fail_if_docker_called(*args, **kwargs):
                called.append(args)
                raise AssertionError("verify_clean must not assert Docker workload cleanup for unadmitted run")

            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = hosted_rt03.verify_clean(
                    "48311002",
                    "1",
                    export_dir=export_dir,
                    runner=fail_if_docker_called,
                )
            self.assertEqual(rc, 0)
            self.assertEqual(called, [])
            out = buf.getvalue()
            self.assertNotIn("Zero residual Docker & helper resources", out)
            self.assertIn("NOT_ADMITTED", out)

    def test_workflow_file_routes_artifacts_and_preserves_canonical_ci(self) -> None:
        self.assertTrue(WORKFLOW_PATH.is_file())
        self.assertTrue(CANONICAL_CI_PATH.is_file())
        wf = WORKFLOW_PATH.read_text(encoding="utf-8")
        self.assertIn("actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1", wf)
        self.assertIn("actions/upload-artifact@ea165f8d65b6e75b540449e92b4886f43607fa02", wf)
        self.assertIn("pull_request:", wf)
        self.assertIn("types: [labeled]", wf)
        self.assertIn("rt03-hosted-qual", wf)
        self.assertIn("CI_PR_BASE_SHA: ${{ github.event.pull_request.base.sha }}", wf)
        self.assertIn("BASE_SHA: ${{ github.event.pull_request.base.sha || github.event.before }}", wf)
        self.assertIn("preflight-failure", wf)
        self.assertIn("steps.rt03_run.outcome != 'skipped'", wf)
        self.assertIn("--export-dir \"$RUNNER_TEMP/rt03-export\"", wf)
        self.assertIn("persist-credentials: false", wf)
        self.assertIn("permissions:\n  contents: read", wf)
        self.assertIn("runs-on: ubuntu-24.04", wf)
        self.assertIn("timeout-minutes: 60", wf)
        self.assertIn("retention-days: 7", wf)
        self.assertIn("if-no-files-found: error", wf)
        self.assertIn("c57ab918abd5b05ca7e7d0f275875dd1330a695074f309dc9eab1b49efafcd4b", wf)
        self.assertIn("if: always()", wf)
        self.assertNotIn("/home/gagan", wf)
        self.assertNotRegex(wf, r"docker\s+(?:system|volume)\s+prune")
        for m in re.finditer(r"uses:\s*(\S+)", wf):
            self.assertRegex(m.group(1), r"@[0-9a-f]{40}$")


if __name__ == "__main__":
    unittest.main()
