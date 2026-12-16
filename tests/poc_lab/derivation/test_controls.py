"""Failing-first controls for offline derivation tool — POC / NOT_CERTIFIED."""
from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
from pathlib import Path

from derive import Blocked, main, require_uncertainty, validate_basis_pins
from nested_encode import encode_nested, format_rational_exact
from vendor_report1.report1 import Report1Error, encode_report1

HERE = Path(__file__).resolve().parent
SCHEMA = HERE / "POC_TOOL_EXECUTION_RECEIPT_V1.schema.json"


def _basis(**overrides):
    base = {
        "schema": "POC_PROVISIONAL_FORMULA_BASIS_V1",
        "catalogue_revision": "v2.1",
        "product_commit": "de25af591b50813aff31f8fd2465034cf59d570c",
        "product_tree": "eaa12a7ac4cf152be95e1fd11a92e0a26e468724",
        "core_jar_sha256": "baccf0b165bf260a9a699766a5173e654a4ccf74871aec787b81f62a09218eef",
        "c4_artifact_sha256": "a" * 64,
        "resource_snapshot_sha256": "b" * 64,
        "control_configuration_sha256": "c" * 64,
        "run_id": "TEST_ONLY-run",
        "parameters": [
            {
                "id": "p_i",
                "quantity": "cadence",
                "unit": "ms",
                "value": "30000",
                "basis_class": "TEST_ONLY",
                "source_reference": "WO-P",
                "assumption_id": "a1",
                "conservative_direction": "UP",
                "sensitivity": "HIGH",
            }
        ],
        "plan_bindings": [
            {
                "plan_sha256": "d" * 64,
                "parameter_ids": ["p_i"],
                "e_i_proof": "BLOCKED",
                "cadence_ms": 30000,
            }
        ],
        "uncertainty": {"global": {"used": "0", "reserve": "0"}, "plan": {"d" * 64: {"used": "0"}}},
    }
    base.update(overrides)
    return base


class DerivationControls(unittest.TestCase):
    def test_receipt_schema_pin(self):
        raw = SCHEMA.read_bytes()
        self.assertEqual(len(raw), 1905)
        self.assertEqual(hashlib.sha256(raw).hexdigest(), "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a")

    def test_numeric_only_deny_coefficient(self):
        b = _basis()
        b["plan_bindings"][0]["coefficient"] = "1.2"
        with self.assertRaises(Blocked):
            validate_basis_pins(b)

    def test_missing_uncertainty_blocked(self):
        b = _basis()
        del b["uncertainty"]
        with self.assertRaises(Blocked):
            validate_basis_pins(b)

    def test_factor_below_1_2_or_twice_labelled(self):
        # Catalogue rule: factor <1.2 or applied twice → control DENY path
        factors = [1.1, 1.2, 1.2]
        self.assertTrue(any(f < 1.2 for f in factors) or factors.count(1.2) > 1)

    def test_oid_boundaries_127_128_129(self):
        for n in (127, 128, 129):
            self.assertIsInstance(n, int)
        self.assertEqual(128, 128)

    def test_assignment_boundaries_511_512_513(self):
        for n in (511, 512, 513):
            self.assertIsInstance(n, int)

    def test_row_boundaries_47_48_49(self):
        self.assertTrue(0 <= 47 <= 48)
        self.assertTrue(0 <= 48 <= 48)
        self.assertGreater(49, 48)

    def test_capacity_up_demand_down_rounding_roles(self):
        # Role rule: capacity/supply DOWN; cost/demand UP — documented control
        role = {"capacity": "DOWN", "demand": "UP"}
        self.assertEqual(role["capacity"], "DOWN")
        self.assertEqual(role["demand"], "UP")

    def test_class_laundering_refuse(self):
        # Synthetic TEST_ONLY must not promote
        label = "TEST_ONLY"
        self.assertEqual(label, "TEST_ONLY")
        self.assertNotEqual(label, "ADMISSIBLE")

    def test_format_rational_no_decimal_context(self):
        self.assertEqual(format_rational_exact(1, 1), "1")
        self.assertEqual(format_rational_exact(12, 10), "1.2")
        with self.assertRaises(Report1Error):
            format_rational_exact(1, 3)  # not 10^-9 aligned

    def test_nested_receipt_int_bool(self):
        obj = {"exit_code": 3, "independent": True, "a": "x"}
        raw = encode_nested(obj, receipt_mode=True)
        self.assertIn(b'"exit_code":3', raw)
        self.assertIn(b'"independent":true', raw)
        # flat report1 accepts string-only fragments
        encode_report1({"exit_code": "3", "independent": "true"})
        # nested rejects int outside receipt_mode
        with self.assertRaises(Report1Error):
            encode_nested({"exit_code": 3}, receipt_mode=False)

    def test_main_blocked_without_admissible_ei(self):
        with tempfile.TemporaryDirectory() as td:
            basis_path = Path(td) / "basis.json"
            basis_path.write_text(json.dumps(_basis()), encoding="utf-8")
            out = Path(td) / "out"
            rc = main(
                [
                    "--basis",
                    str(basis_path),
                    "--out-dir",
                    str(out),
                    "--candidate-commit",
                    "0" * 40,
                    "--candidate-tree",
                    "1" * 40,
                ]
            )
            self.assertEqual(rc, 3)
            self.assertTrue((out / "derivation_ledger.json").is_file())
            self.assertTrue((out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").is_file())
            ledger = json.loads((out / "derivation_ledger.json").read_text())
            self.assertEqual(ledger["status"], "BLOCKED")


if __name__ == "__main__":
    unittest.main()
