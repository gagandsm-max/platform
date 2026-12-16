"""Failing-first controls for offline derivation tool — POC / NOT_CERTIFIED."""
from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
from fractions import Fraction
from pathlib import Path

from catalogue_math import (
    STAMP,
    c7_fixture_verdict,
    codex_capacity_vectors,
    projected_u_strict1,
)
from derive import Blocked, main, require_uncertainty, validate_basis_pins
from nested_encode import (
    HAS_NESTED_ROUNDTRIP,
    assert_canonical_roundtrip,
    assert_canonical_roundtrip_raw,
    encode_nested,
    format_rational_exact,
    json_loads_strict,
)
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
        "uncertainty": {
            "global": {"used": "1.2", "reserve": "1.2"},
            "plan": {"d" * 64: {"used": "1.2"}},
        },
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

    def test_non_hex_commit_blocked(self):
        b = _basis()
        b["product_commit"] = "z" * 40
        with self.assertRaises(Blocked):
            validate_basis_pins(b)

    def test_non_hex_digest_blocked(self):
        b = _basis()
        b["core_jar_sha256"] = "G" * 64
        with self.assertRaises(Blocked):
            validate_basis_pins(b)

    def test_missing_cadence_blocked(self):
        b = _basis()
        del b["plan_bindings"][0]["cadence_ms"]
        with self.assertRaises(Blocked):
            validate_basis_pins(b)

    def test_uncertainty_plan_must_cover_bindings(self):
        b = _basis()
        b["uncertainty"]["plan"] = {"e" * 64: {"used": "1.2"}}
        with self.assertRaises(Blocked):
            validate_basis_pins(b)

    def test_uncertainty_below_minimum_blocked(self):
        """#490-21-02: U-STRICT-1 floor 1.2 must reject global used < 1.2."""
        b = _basis()
        b["uncertainty"]["global"]["used"] = "1.1"
        with self.assertRaises(Blocked):
            validate_basis_pins(b)
        b2 = _basis()
        b2["uncertainty"]["global"]["reserve"] = "1.19"
        with self.assertRaises(Blocked):
            validate_basis_pins(b2)
        b3 = _basis()
        b3["uncertainty"]["plan"]["d" * 64]["used"] = "1.1"
        with self.assertRaises(Blocked):
            validate_basis_pins(b3)

    def test_main_coefficient_blocked_exit_3(self):
        """#490-21-01: coefficient via main() must BLOCKED exit=3 with ledger+receipt (ASCII reason)."""
        with tempfile.TemporaryDirectory() as td:
            b = _basis()
            b["plan_bindings"][0]["coefficient"] = "1.2"
            basis_path = Path(td) / "basis.json"
            basis_path.write_text(json.dumps(b), encoding="utf-8")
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
            ledger_path = out / "derivation_ledger.json"
            receipt_path = out / "POC_TOOL_EXECUTION_RECEIPT_V1.json"
            self.assertTrue(ledger_path.is_file())
            self.assertTrue(receipt_path.is_file())
            ledger = json.loads(ledger_path.read_text(encoding="utf-8"))
            self.assertEqual(ledger["status"], "BLOCKED")
            self.assertIn("coefficient", ledger["reason"])
            self.assertTrue(all(ord(c) < 128 for c in ledger["reason"]))
            receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
            self.assertEqual(receipt["exit_code"], 3)
            self.assertEqual(receipt["product_outcome"], "BLOCKED")

    def test_vendor_c4_import(self):
        from vendor_c4 import canonical as c4
        from vendor_c4.monitor_contract import STATUS_REJECT

        self.assertTrue(hasattr(c4, "STATUS_REJECT") or hasattr(c4, "encode_nested") or hasattr(c4, "sha256_hex"))
        self.assertEqual(getattr(c4, "STATUS_REJECT", STATUS_REJECT), STATUS_REJECT)
        self.assertIsNotNone(c4)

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
        encode_report1({"exit_code": "3", "independent": "true"})
        with self.assertRaises(Report1Error):
            encode_nested({"exit_code": 3}, receipt_mode=False)
        self.assertTrue(HAS_NESTED_ROUNDTRIP)
        assert_canonical_roundtrip({"a": "1.2", "b": "quote\" slash/ backslash\\"}, receipt_mode=False)

    def test_json_loads_strict_rejects_duplicate_keys(self):
        with self.assertRaises(Report1Error):
            json_loads_strict(b'{"a":"1","a":"2"}')
        # Negative control: stock json.loads would accept duplicates; our hook must not.
        accepted = json.loads('{"a":"1","a":"2"}')
        self.assertEqual(accepted, {"a": "2"})
        with self.assertRaises(Report1Error):
            json_loads_strict(json.dumps(accepted).replace("}", ',"a":"3"}').encode("utf-8") if False else b'{"a":1,"a":2}')

    def test_canonical_roundtrip_from_raw_bytes(self):
        raw = encode_nested({"a": "1.2", "b": "quote\" slash/ backslash\\", "c": "bytes"}, receipt_mode=False)
        again = assert_canonical_roundtrip_raw(raw, receipt_mode=False)
        self.assertEqual(again, raw)

    def test_codex_capacity_vectors_exact_bytes(self):
        rows = codex_capacity_vectors()
        want = {
            "L=65536": 796_722_639_732,
            "L=32768": 416_198_393_856,
            "L=16384": 225_936_270_972,
            "sample_27_5_KiB": 356_741_480_448,
        }
        self.assertEqual(len(rows), 4)
        for row in rows:
            self.assertTrue(row["match"], msg=row)
            self.assertEqual(row["core_bytes_total"], want[row["case"]])  # type: ignore[index]
            self.assertEqual(row["stamp"], STAMP)

    def test_u_strict1_and_c7_fixtures(self):
        u12 = projected_u_strict1(
            used=10,
            reserve=5,
            binding_core_max=[3],
            binding_sensor_max=[0],
            u_used=Fraction(6, 5),
            u_reserve=Fraction(6, 5),
            u_bindings=[Fraction(3, 2)],
        )
        self.assertEqual(u12["projected_bytes"], 23)
        u15 = projected_u_strict1(
            used=10,
            reserve=5,
            binding_core_max=[3],
            binding_sensor_max=[0],
            u_used=Fraction(3, 2),
            u_reserve=Fraction(3, 2),
            u_bindings=[Fraction(3, 2)],
        )
        self.assertEqual(u15["projected_bytes"], 28)
        self.assertEqual(c7_fixture_verdict(1000, 799), "PASS")
        self.assertEqual(c7_fixture_verdict(1000, 800), "DENY")
        self.assertEqual(c7_fixture_verdict(1000, 801), "DENY")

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
                    "--executor-family",
                    "cursor",
                    "--code-author-family",
                    "cursor",
                ]
            )
            self.assertEqual(rc, 3)
            self.assertTrue((out / "derivation_ledger.json").is_file())
            self.assertTrue((out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").is_file())
            ledger = json.loads((out / "derivation_ledger.json").read_text())
            self.assertEqual(ledger["status"], "BLOCKED")
            self.assertIn("basis_sha256", ledger)
            self.assertIn("plans", ledger)
            receipt = json.loads((out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").read_text())
            self.assertIs(receipt["independent"], False)
            self.assertIn("--candidate-commit", receipt["command"])
            self.assertIn("0" * 40, receipt["command"])
            self.assertIn("--candidate-tree", receipt["command"])

    def test_main_test_only_dry_run(self):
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
                    "--test-only",
                ]
            )
            self.assertEqual(rc, 0)
            ledger = json.loads((out / "derivation_ledger.json").read_text())
            self.assertEqual(ledger["stamp"], STAMP)
            self.assertEqual(ledger["admissible"], "false")
            self.assertFalse((out / "c4_artifact.json").exists())
            self.assertFalse((out / "c4_envelope.json").exists())
            self.assertTrue((out / "test_only_marker.json").is_file())
            vectors = ledger["section6"]["codex_capacity_vectors"]
            self.assertEqual(len(vectors), 4)
            self.assertTrue(all(v["match"] == "true" for v in vectors))
            self.assertEqual(ledger["u_strict_1"]["binding_1_5_global_1_2_projected"], "23")
            self.assertEqual(ledger["section7_c7"]["799"], "PASS")
            receipt = json.loads((out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").read_text())
            self.assertEqual(receipt["exit_code"], 0)
            self.assertIn("--test-only", receipt["command"])


if __name__ == "__main__":
    unittest.main()
