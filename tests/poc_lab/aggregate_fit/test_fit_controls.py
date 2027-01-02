"""Failing-first controls for aggregate-fit TEST_ONLY — POC / NOT_CERTIFIED.

R24-491-01 / R24-491-02 regressions. Stdlib only; imports #490 derivation modules.
"""
from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from fit import (
    EXIT_INVALID,
    EXIT_PASS,
    ToolError,
    finite_set_equality,
    main,
    require_nonempty_unique_ids,
    run_test_only_c7,
)

HERE = Path(__file__).resolve().parent
TEST_ONLY = HERE / "TEST_ONLY"


def _load(name: str) -> dict:
    return json.loads((TEST_ONLY / name).read_text(encoding="utf-8"))


class AggregateFitControls(unittest.TestCase):
    def test_empty_expected_refused(self):
        with self.assertRaises(ToolError) as ctx:
            require_nonempty_unique_ids([], "expected")
        self.assertEqual(ctx.exception.code, EXIT_INVALID)

    def test_duplicate_expected_refused(self):
        with self.assertRaises(ToolError) as ctx:
            require_nonempty_unique_ids(["b1", "b1"], "expected")
        self.assertEqual(ctx.exception.code, EXIT_INVALID)

    def test_empty_empty_does_not_pass(self):
        """R24-491-02: empty/empty must not become TEST_ONLY PASS."""
        finite = _load("finite_set_empty.json")
        c4 = _load("c4_empty.json")
        with self.assertRaises(ToolError) as ctx:
            run_test_only_c7(finite=finite, c4=c4)
        self.assertEqual(ctx.exception.code, EXIT_INVALID)
        self.assertIn("empty", ctx.exception.reason)

    def test_incomplete_synthetic_refused(self):
        """Missing synthetic_filesystem must refuse (not fixed 799/1000 PASS)."""
        finite = _load("finite_set_incomplete.json")
        c4 = _load("c4.json")
        with self.assertRaises(ToolError) as ctx:
            run_test_only_c7(finite=finite, c4=c4)
        self.assertEqual(ctx.exception.code, EXIT_INVALID)
        self.assertIn("synthetic_filesystem", ctx.exception.reason)

    def test_synthetic_recompute_projected_23(self):
        """R24-491-01: shared helpers recompute projected=23 from synthetic inputs."""
        finite = _load("finite_set.json")
        c4 = _load("c4.json")
        report = run_test_only_c7(finite=finite, c4=c4, input_digests={"finite_set_sha256": "ab"})
        self.assertEqual(report["stamp"], "NOT ADMISSIBLE / TEST_ONLY")
        self.assertEqual(report["admissible"], "false")
        self.assertEqual(report["status"], "PASS")
        self.assertEqual(report["finite_set_equality"], "PASS")
        synth = report["synthetic_recompute"]
        self.assertEqual(synth["projected_bytes"], "23")
        self.assertEqual(synth["result"], "PASS")
        self.assertEqual(synth["threshold_controls"]["capacity_28_vs_projected"], "DENY")
        self.assertEqual(synth["threshold_controls"]["demand_800_of_1000"], "DENY")
        self.assertEqual(synth["threshold_controls"]["stricter_global_1_5_projected"], "28")
        self.assertEqual(report["input_digests"]["finite_set_sha256"], "ab")
        self.assertEqual(report["governed_promotion"], "BLOCKED_UNTIL_STRUCTURAL_EI_REVIEWED")

    def test_capacity_reduction_changes_status(self):
        finite = _load("finite_set.json")
        finite["synthetic_filesystem"]["capacity_bytes"] = 28
        c4 = _load("c4.json")
        report = run_test_only_c7(finite=finite, c4=c4)
        self.assertEqual(report["synthetic_recompute"]["projected_bytes"], "23")
        self.assertEqual(report["synthetic_recompute"]["result"], "DENY")
        self.assertEqual(report["status"], "DENY")

    def test_omit_entity_denies_equality(self):
        self.assertEqual(finite_set_equality(["e1", "e2", "e3"], ["e1", "e2"]), "DENY")

    def test_main_test_only_pass_and_empty_invalid(self):
        pins = TEST_ONLY / "pins_ok.json"
        snap = TEST_ONLY / "snapshot_fresh.json"
        ctrl = TEST_ONLY / "control.json"
        basis = TEST_ONLY / "basis.json"
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "ok"
            rc = main(
                [
                    "--c4-artifact",
                    str(TEST_ONLY / "c4.json"),
                    "--formula-basis",
                    str(basis),
                    "--finite-set",
                    str(TEST_ONLY / "finite_set.json"),
                    "--resource-snapshot",
                    str(snap),
                    "--control",
                    str(ctrl),
                    "--structural-proof-pins",
                    str(pins),
                    "--out-dir",
                    str(out),
                    "--candidate-commit",
                    "0" * 40,
                    "--candidate-tree",
                    "1" * 40,
                    "--test-only",
                ]
            )
            self.assertEqual(rc, EXIT_PASS)
            report = json.loads((out / "aggregate_fit_report.json").read_text(encoding="utf-8"))
            self.assertEqual(report["status"], "PASS")
            self.assertEqual(report["synthetic_recompute"]["projected_bytes"], "23")
            self.assertIn("finite_set_sha256", report["input_digests"])

            out_bad = Path(td) / "empty"
            rc_bad = main(
                [
                    "--c4-artifact",
                    str(TEST_ONLY / "c4_empty.json"),
                    "--formula-basis",
                    str(basis),
                    "--finite-set",
                    str(TEST_ONLY / "finite_set_empty.json"),
                    "--resource-snapshot",
                    str(snap),
                    "--control",
                    str(ctrl),
                    "--structural-proof-pins",
                    str(pins),
                    "--out-dir",
                    str(out_bad),
                    "--candidate-commit",
                    "0" * 40,
                    "--candidate-tree",
                    "1" * 40,
                    "--test-only",
                ]
            )
            self.assertEqual(rc_bad, EXIT_INVALID)


if __name__ == "__main__":
    unittest.main()
