#!/usr/bin/env python3
"""Controls for offline AVL/ALR collectors (parent NOT_RUN; live OFF)."""
from __future__ import annotations

import json
import unittest
from pathlib import Path

from avl_alr_offline_collectors import CASE_IDS, evaluate_case


class AvlAlrOfflineCollectorsTest(unittest.TestCase):
    def test_oracles_cover_all_case_ids(self):
        raw = json.loads((Path(__file__).resolve().parent / "avl_alr_oracles.json").read_text(encoding="utf-8"))
        self.assertEqual(set(CASE_IDS), set(raw["cases"]))
        self.assertEqual(
            "c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6",
            raw["workbook_sha256"],
        )

    def test_positive_pass_parent_not_run(self):
        for tid in CASE_IDS:
            with self.subTest(tid=tid):
                result = evaluate_case(tid, "positive")
                self.assertEqual("PASS", result["collectorOutcome"], result.get("error"))
                self.assertEqual("NOT_RUN", result["parentOutcome"])
                self.assertEqual("OFF", result["liveMode"])
                self.assertTrue(result["assertions"])
                self.assertTrue(all(a["ok"] for a in result["assertions"]))

    def test_empty_and_wrong_fail(self):
        for tid in CASE_IDS:
            for variant in ("empty", "wrong"):
                with self.subTest(tid=tid, variant=variant):
                    result = evaluate_case(tid, variant)
                    self.assertEqual("FAIL", result["collectorOutcome"])
                    self.assertEqual("NOT_RUN", result["parentOutcome"])


if __name__ == "__main__":
    unittest.main()
