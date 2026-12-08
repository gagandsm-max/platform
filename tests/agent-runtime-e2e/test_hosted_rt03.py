"""Offline regression tests for the GitHub-hosted RT03 runner harness & workflow."""
from __future__ import annotations

import hashlib
import importlib.util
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
import isolation  # noqa: E402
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

    def test_residual_checker_fails_closed_when_resources_remain(self) -> None:
        project = "agent-e2e-gh-48000001-1"

        def fake_runner(cmd, **kwargs):
            if cmd[:2] == ["docker", "volume"]:
                return subprocess.CompletedProcess(cmd, 0, stdout=f"{project}-platform_kafka_data\n", stderr="")
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        residuals = hosted_rt03.check_project_residuals(project, runner=fake_runner)
        self.assertEqual(residuals, [f"volumes: {project}-platform_kafka_data"])

    def test_summary_strictly_excludes_pki_and_key_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp) / "run"
            ev_dir = run_dir / "evidence"
            (ev_dir / "pki").mkdir(parents=True)
            (ev_dir / "pki" / "ca.key").write_text("SECRET_KEY_MATERIAL", encoding="utf-8")
            (ev_dir / "agent.key").write_text("SECRET_KEY_MATERIAL", encoding="utf-8")
            (ev_dir / "results.txt").write_text("PASS", encoding="utf-8")
            (run_dir / "exits.txt").write_text("workload_exit=0\n", encoding="utf-8")

            summary = hosted_rt03.format_non_secret_summary(run_dir, "agent-e2e-gh-12345678-1", [])
            self.assertNotIn("ca.key", summary)
            self.assertNotIn("agent.key", summary)
            self.assertIn("results.txt", summary)
            self.assertIn("workload_exit=0", summary)

    def test_workflow_file_pins_sha_and_preserves_canonical_ci(self) -> None:
        self.assertTrue(WORKFLOW_PATH.is_file())
        self.assertTrue(CANONICAL_CI_PATH.is_file())
        wf = WORKFLOW_PATH.read_text(encoding="utf-8")
        self.assertIn("actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1", wf)
        self.assertIn("persist-credentials: false", wf)
        self.assertIn("permissions:\n  contents: read", wf)
        self.assertIn("runs-on: ubuntu-24.04", wf)
        self.assertIn("timeout-minutes: 60", wf)
        self.assertIn("c57ab918abd5b05ca7e7d0f275875dd1330a695074f309dc9eab1b49efafcd4b", wf)
        self.assertIn("if: always()", wf)
        self.assertNotIn("/home/gagan", wf)
        self.assertNotRegex(wf, r"docker\s+(?:system|volume)\s+prune")
        # Ensure every `uses:` is pinned to a 40-hex commit SHA.
        for m in re.finditer(r"uses:\s*(\S+)", wf):
            self.assertRegex(m.group(1), r"@[0-9a-f]{40}$")


if __name__ == "__main__":
    unittest.main()
