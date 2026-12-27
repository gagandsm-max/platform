#!/usr/bin/env python3
"""Offline fixture controls for POC-UI-01..08 (Stage A; parent NOT_RUN).

Runs only inside pinned Playwright containers (--network=none) via docker argv.
Does not enable live browser mode and does not claim parent workbook PASS.
"""
from __future__ import annotations

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

POC_B = Path(__file__).resolve().parent
REPO = POC_B.parents[1]
PINNED_PLAYWRIGHT = (
    "mcr.microsoft.com/playwright@sha256:"
    "55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d"
)
UI_IDS = [f"POC-UI-0{i}" for i in range(1, 9)]


def _docker_node(argv_tail: list[str], out_dir: Path) -> subprocess.CompletedProcess[str]:
    cmd = [
        "docker", "run", "--rm",
        "--network=none",
        "--cpus=2",
        "--memory=1536m",
        "--pids-limit=128",
        "-v", f"{POC_B}:/src/tests/poc_lab_b:ro",
        "-v", f"{out_dir}:/out:rw",
        "-w", "/src/tests/poc_lab_b",
        PINNED_PLAYWRIGHT,
        "node", "/src/tests/poc_lab_b/playwright_ui_poc.mjs",
        *argv_tail,
        "--out-dir", "/out",
    ]
    return subprocess.run(cmd, cwd=str(REPO), capture_output=True, text=True, check=False)


class UiOfflineFixtureTest(unittest.TestCase):
    def test_oracles_file_quotes_all_eight_ids(self):
        raw = json.loads((POC_B / "ui_oracles.json").read_text(encoding="utf-8"))
        self.assertEqual(
            "c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6",
            raw["workbook_sha256"],
        )
        self.assertEqual(set(UI_IDS), set(raw["cases"]))
        for tid in UI_IDS:
            case = raw["cases"][tid]
            self.assertTrue(case["passing_parameter"])
            self.assertTrue(case["expected_result"])

    def test_self_check_reports_offline_fixture_support(self):
        with tempfile.TemporaryDirectory(prefix="ui-off-self-") as tmp:
            out = Path(tmp)
            proc = _docker_node(
                ["--test-id", "POC-UI-01", "--self-check", "true", "--ui-url", "https://localhost:33000"],
                out,
            )
            self.assertEqual(0, proc.returncode, proc.stderr)
            payload = json.loads(proc.stdout)
            self.assertTrue(payload.get("offlineFixtureSupported"))
            self.assertFalse(payload.get("liveBrowserEnabled"))

    def test_live_path_still_fail_closed(self):
        with tempfile.TemporaryDirectory(prefix="ui-off-live-") as tmp:
            out = Path(tmp)
            proc = _docker_node(
                ["--test-id", "POC-UI-01", "--ui-url", "https://localhost:33000"],
                out,
            )
            self.assertEqual(2, proc.returncode, proc.stderr)
            self.assertIn("BLOCKED", proc.stderr)

    def test_negative_empty_and_wrong_fail_per_id(self):
        for tid in UI_IDS:
            for variant in ("empty", "wrong"):
                with self.subTest(tid=tid, variant=variant):
                    with tempfile.TemporaryDirectory(prefix=f"ui-off-{variant}-") as tmp:
                        out = Path(tmp)
                        proc = _docker_node(
                            ["--test-id", tid, "--offline-fixture", "true", "--fixture-variant", variant],
                            out,
                        )
                        self.assertNotEqual(0, proc.returncode, proc.stdout + proc.stderr)
                        result_path = out / "ui_result.json"
                        self.assertTrue(result_path.exists(), proc.stderr)
                        result = json.loads(result_path.read_text(encoding="utf-8"))
                        self.assertEqual("NOT_RUN", result.get("parentOutcome"))
                        self.assertEqual("OFF", result.get("liveMode"))
                        self.assertEqual("FAIL", result.get("collectorOutcome"))

    def test_positive_offline_pass_per_id_parent_not_run(self):
        for tid in UI_IDS:
            with self.subTest(tid=tid):
                with tempfile.TemporaryDirectory(prefix="ui-off-pos-") as tmp:
                    out = Path(tmp)
                    proc = _docker_node(
                        ["--test-id", tid, "--offline-fixture", "true", "--fixture-variant", "positive"],
                        out,
                    )
                    self.assertEqual(0, proc.returncode, proc.stdout + "\n" + proc.stderr)
                    result = json.loads((out / "ui_result.json").read_text(encoding="utf-8"))
                    self.assertEqual("PASS", result.get("collectorOutcome"))
                    self.assertEqual("NOT_RUN", result.get("parentOutcome"))
                    self.assertEqual("OFF", result.get("liveMode"))
                    self.assertGreaterEqual(len(result.get("assertions") or []), 1)
                    self.assertTrue(all(a.get("ok") for a in result["assertions"]))


if __name__ == "__main__":
    # Avoid accidental host-node dependency: these tests require docker.
    if os.environ.get("UI_OFFLINE_ALLOW_NO_DOCKER") == "1":
        unittest.main()
    else:
        unittest.main()
