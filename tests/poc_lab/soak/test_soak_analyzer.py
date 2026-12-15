#!/usr/bin/env python3
"""Failing-first then green controls for soak analyzer (stdlib only)."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from analyzer import analyze
from fixtures import (
    fixture_completeness_9949_fail,
    fixture_completeness_995_pass,
    fixture_extra_outage_fail,
    fixture_green,
    fixture_longer_outage_fail,
    fixture_lost_acked_fail,
    fixture_manifest_after_t0_fail,
    fixture_memory_growth_20_pass,
    fixture_memory_growth_201_fail,
    fixture_missing_hourly_not_measured,
    fixture_peak_90_pass,
    fixture_peak_901_fail,
    fixture_raw_dup_falsely_logical_fail,
    fixture_raw_dup_not_logical,
    fixture_restart_outside_fault_fail,
    fixture_unexplained_sensor_outage,
)
from live_adapters import LiveDisabledAdapter


def _clause(report: dict, clause_id: str) -> dict:
    found = [c for c in report["clauses"] if c["id"] == clause_id]
    assert found, f"missing clause {clause_id}"
    return found[0]


class SoakAnalyzerFailingFirstTest(unittest.TestCase):
    def test_00_live_adapter_refuses(self):
        adapter = LiveDisabledAdapter()
        with self.assertRaises(RuntimeError):
            adapter.collect_manifest(Path("/tmp"))

    def test_01_completeness_995_pass(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_completeness_995_pass(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_COMPLETENESS_P17")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertAlmostEqual(0.995, c["detail"]["ratio"], places=9)
            self.assertEqual("NOT_RUN", report["parent_outcomes"]["SOK-01"])

    def test_02_completeness_9949_fail(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_completeness_9949_fail(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_COMPLETENESS_P17")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertAlmostEqual(0.9949, c["detail"]["ratio"], places=9)

    def test_03_memory_growth_20_pass(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_memory_growth_20_pass(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertAlmostEqual(0.20, c["detail"]["growth"], places=9)

    def test_04_memory_growth_201_fail(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_memory_growth_201_fail(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertAlmostEqual(0.201, c["detail"]["growth"], places=9)

    def test_05_peak_90_pass(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_peak_90_pass(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK02_PEAK_MEMORY_P19")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertTrue(all(v <= 0.90 + 1e-12 for v in c["detail"]["peaks"].values()), c)

    def test_06_peak_901_fail(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_peak_901_fail(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK02_PEAK_MEMORY_P19")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertTrue(any(v > 0.90 for v in c["detail"]["peaks"].values()), c)

    def test_07_one_lost_acked_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_lost_acked_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_ACKED_ACCOUNTING_P27")["verdict"])
            self.assertEqual("FAIL", _clause(report, "SOK01_SILENT_LOSS_P28")["verdict"])

    def test_08_manifest_declared_after_t0_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_manifest_after_t0_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_MANIFEST_BEFORE_T0")["verdict"])

    def test_09_extra_outage_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_extra_outage_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_CORE_OUTAGE_H12")["verdict"])

    def test_10_longer_outage_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_longer_outage_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_CORE_OUTAGE_H12")["verdict"])

    def test_11_missing_hourly_not_measured(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_missing_hourly_not_measured(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("NOT_MEASURED", c["verdict"], c)
            self.assertNotEqual("PASS", c["verdict"])

    def test_12_unexplained_sensor_outage_counts_against_completeness(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_unexplained_sensor_outage(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_COMPLETENESS_P17")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertEqual(5, c["detail"]["unexplained_sensor_outage_slots"])
            # 995/1005 ≈ 0.99005 < 0.995
            self.assertLess(c["detail"]["ratio"], 0.995)

    def test_13_restart_outside_fault_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_restart_outside_fault_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_RESTART_OOM")["verdict"])

    def test_14_raw_duplicate_rows_not_logical_duplicates(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_raw_dup_not_logical(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_LOGICAL_DUPLICATE_RULE")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertEqual(4, c["detail"]["raw_extra_rows"])  # raw_row_count=5 → 4 extras
            self.assertEqual(0, c["detail"]["logical_duplicates"])

    def test_15_raw_dup_falsely_marked_logical_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_raw_dup_falsely_logical_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual(
                "FAIL", _clause(report, "SOK01_LOGICAL_DUPLICATE_RULE")["verdict"]
            )

    def test_16_green_bundle_parents_still_not_run(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_green(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("NOT_RUN", report["parent_outcomes"]["SOK-01"])
            self.assertEqual("NOT_RUN", report["parent_outcomes"]["SOK-02"])
            fails = [c for c in report["clauses"] if c["verdict"] == "FAIL"]
            not_m = [c for c in report["clauses"] if c["verdict"] == "NOT_MEASURED"]
            self.assertEqual([], fails, fails)
            self.assertEqual([], not_m, not_m)
            self.assertEqual("OFF", report["live"])


if __name__ == "__main__":
    unittest.main()
