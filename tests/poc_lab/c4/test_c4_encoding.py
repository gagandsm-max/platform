#!/usr/bin/env python3
"""Failing-first then ACCEPT controls for WO-C4 C4 encoding (POC / NOT_CERTIFIED)."""
from __future__ import annotations

import json
import unittest
from pathlib import Path

from canonical import (
    C4Error,
    encode_artifact,
    encode_envelope,
    validate_envelope_bytes,
)
from fixtures import minimal_artifact

HERE = Path(__file__).resolve().parent
VECTORS = HERE / "vectors.json"
APPROVAL = "approval-context-pin-1"


class C4EncodingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.vectors = json.loads(VECTORS.read_text(encoding="utf-8"))

    def test_00_reject_vectors_fail_first(self) -> None:
        rejects = self.vectors["reject"]
        self.assertGreaterEqual(len(rejects), 15)
        for case in rejects:
            with self.subTest(case["id"]):
                raw = case["canonical_utf8"].encode("utf-8")
                with self.assertRaises(C4Error) as ctx:
                    validate_envelope_bytes(raw)
                self.assertEqual(ctx.exception.rule, case["rule"], case["id"])

    def test_01_accept_vectors(self) -> None:
        accepts = self.vectors["accept"]
        self.assertGreaterEqual(len(accepts), 2)
        for case in accepts:
            with self.subTest(case["id"]):
                obj, digest = validate_envelope_bytes(case["canonical_utf8"].encode("utf-8"))
                self.assertEqual(digest, case["artifact_sha256"])
                self.assertEqual(obj["artifact_sha256"], case["artifact_sha256"])

    def test_02_encode_matches_accept_minimal(self) -> None:
        art = minimal_artifact()
        env, ash, _ = encode_envelope(art, APPROVAL)
        case = next(c for c in self.vectors["accept"] if c["id"] == "ACCEPT_minimal_rev1")
        self.assertEqual(env.decode("utf-8"), case["canonical_utf8"])
        self.assertEqual(ash, case["artifact_sha256"])

    def test_03_monitor_template_integer_exception(self) -> None:
        art = minimal_artifact()
        raw, _ = encode_artifact(art)
        self.assertIn(b'"sampleCount":5', raw)
        env, _, _ = encode_envelope(art, APPROVAL)
        validate_envelope_bytes(env)

    def test_04_unsorted_coefficients_reject(self) -> None:
        art = minimal_artifact()
        art["coefficients"] = [
            {
                "id": "c2",
                "dimension": "provisional_work_units",
                "value": "1",
                "assumption_id": "a1",
                "conservative_direction": "increase_demand",
                "sensitivity": "linear_with_poll_count",
            },
            {
                "id": "c1",
                "dimension": "provisional_work_units_per_active_job",
                "value": "1.5",
                "assumption_id": "a1",
                "conservative_direction": "increase_demand",
                "sensitivity": "linear_with_poll_count",
            },
        ]
        with self.assertRaises(C4Error) as ctx:
            encode_artifact(art)
        self.assertEqual(ctx.exception.rule, "coefficients_order")


if __name__ == "__main__":
    unittest.main()
