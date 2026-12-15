#!/usr/bin/env python3
"""Failing-first then ENCODING_ONLY / REJECT controls for WO-C4 (NOTE 21 / CODEX #482)."""
from __future__ import annotations

import copy
import hashlib
import json
import unittest
from pathlib import Path

from canonical import (
    C4Error,
    MAX_DEPTH,
    _depth_of,
    assess_contract,
    encode_artifact,
    encode_envelope,
    validate_envelope_bytes,
)
from fixtures import complete_icmp_template, complete_snmp_template, minimal_artifact
from monitor_contract import (
    ContractReject,
    JAVA_GOLDEN_SHA256,
    JAVA_INT_MAX,
    JAVA_LONG_MAX,
    PLAN_HASH_UNVERIFIED,
    STATUS_ENCODING_ONLY,
    STATUS_REJECT,
    java_plan_hash_controls_pass,
    load_java_golden,
    open_id_items,
    reference_plan_sha256,
    reject_wrong_claimed_plan_hash,
    serialize_plan_hash_input,
    validate_complete_monitor_template,
)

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
                if case.get("raw_hex"):
                    raw = bytes.fromhex(case["raw_hex"])
                else:
                    raw = case["canonical_utf8"].encode("utf-8")
                with self.assertRaises(C4Error) as ctx:
                    validate_envelope_bytes(raw)
                self.assertEqual(ctx.exception.rule, case["rule"], case["id"])

    def test_01_encoding_only_vectors(self) -> None:
        # Former ACCEPT vectors relabelled ENCODING_ONLY (NOTE 21 / incomplete→complete).
        rows = self.vectors.get("encoding_only") or self.vectors["accept"]
        self.assertGreaterEqual(len(rows), 2)
        for case in rows:
            if case["id"].startswith("ENCODING_ONLY_depth_within"):
                continue  # note-only duplicate of minimal
            with self.subTest(case["id"]):
                obj, digest = validate_envelope_bytes(case["canonical_utf8"].encode("utf-8"))
                self.assertEqual(digest, case["artifact_sha256"])
                self.assertEqual(obj["artifact_sha256"], case["artifact_sha256"])
                self.assertEqual(case.get("contract_status"), STATUS_ENCODING_ONLY)

    def test_02_encode_matches_encoding_only_minimal(self) -> None:
        art = minimal_artifact()
        env, ash, _ = encode_envelope(art, APPROVAL)
        case = next(
            c
            for c in self.vectors["accept"]
            if c["id"] == "ENCODING_ONLY_minimal_rev1"
        )
        self.assertEqual(env.decode("utf-8"), case["canonical_utf8"])
        self.assertEqual(ash, case["artifact_sha256"])

    def test_03_complete_monitor_template_integers(self) -> None:
        art = minimal_artifact()
        tmpl = art["plans"][0]["monitor_templates"][0]
        self.assertEqual(set(tmpl), set(complete_icmp_template()))
        raw, _ = encode_artifact(art)
        self.assertIn(b'"cadenceMs":60000', raw)
        self.assertIn(b'"samples":1', raw)

    def test_04_unsorted_coefficients_reject(self) -> None:
        art = minimal_artifact()
        art["coefficients"] = [
            {
                "id": "c2",
                "dimension": "provisional_work_units",
                "value": "1",
                "assumption_id": "a1",
                "conservative_direction": "UP",
                "sensitivity": "LOW",
            },
            {
                "id": "c1",
                "dimension": "provisional_work_units_per_active_job",
                "value": "1.5",
                "assumption_id": "a1",
                "conservative_direction": "UP",
                "sensitivity": "MEDIUM",
            },
        ]
        with self.assertRaises(C4Error) as ctx:
            encode_envelope(art, APPROVAL)
        self.assertEqual(ctx.exception.rule, "coefficients_order")

    def test_05_incomplete_template_must_not_be_contract_valid(self) -> None:
        art = minimal_artifact()
        art["plans"][0]["monitor_templates"] = [
            {"protocol": "ICMP", "sampleCount": 5, "optionalBranch": None}
        ]
        with self.assertRaises(C4Error):
            encode_envelope(art, APPROVAL)
        status = assess_contract(art)
        self.assertEqual(STATUS_REJECT, status["status"])

    def test_06_invented_direction_rejects(self) -> None:
        art = minimal_artifact()
        art["assumptions"][0]["conservative_direction"] = "increase_demand"
        with self.assertRaises(C4Error) as ctx:
            encode_envelope(art, APPROVAL)
        self.assertEqual(ctx.exception.rule, "conservative_direction")

    def test_07_assess_run_id_open_forces_encoding_only(self) -> None:
        art = minimal_artifact()
        result = assess_contract(art)
        self.assertEqual(STATUS_ENCODING_ONLY, result["status"])
        self.assertIn("run_id", open_id_items())
        self.assertTrue(result["java_plan_hash_controls_pass"])
        # Marker must not remain once equality + claimed-hash negatives pass.
        self.assertNotIn("PLAN_HASH_UNVERIFIED_AGAINST_JAVA", result)
        self.assertNotIn(PLAN_HASH_UNVERIFIED, result.get("unresolved", []))

    def test_08_depth_15_16_not_depth_exceeded_17_is(self) -> None:
        for case in self.vectors.get("depth_boundary", []):
            with self.subTest(case["id"]):
                with self.assertRaises(C4Error) as ctx:
                    validate_envelope_bytes(case["canonical_utf8"].encode())
                self.assertNotEqual("depth_exceeded", ctx.exception.rule)
        depth17 = next(r for r in self.vectors["reject"] if r["id"] == "REJECT_depth_17")
        with self.assertRaises(C4Error) as ctx:
            validate_envelope_bytes(depth17["canonical_utf8"].encode())
        self.assertEqual("depth_exceeded", ctx.exception.rule)

    def test_09_size_boundaries(self) -> None:
        for cid, expect_bytes in (
            ("ENCODING_ONLY_size_262143", 262143),
            ("ENCODING_ONLY_size_262144", 262144),
        ):
            case = next(c for c in self.vectors["accept"] if c["id"] == cid)
            obj, digest = validate_envelope_bytes(case["canonical_utf8"].encode())
            art_bytes, _ = encode_artifact(obj["artifact"])
            self.assertEqual(expect_bytes, len(art_bytes))
            self.assertEqual(digest, case["artifact_sha256"])
        bad = next(r for r in self.vectors["reject"] if r["id"] == "REJECT_size_262145")
        with self.assertRaises(C4Error) as ctx:
            validate_envelope_bytes(bad["canonical_utf8"].encode())
        self.assertEqual("artifact_size", ctx.exception.rule)

    def test_10_plan_sha256_reference_recomputed(self) -> None:
        art = minimal_artifact()
        monitors = art["plans"][0]["monitor_templates"]
        digest, flag = reference_plan_sha256(
            monitors,
            art["plans"][0]["core_resource_id"],
            art["plans"][0]["sensor_storage_resource_id"],
        )
        self.assertEqual(64, len(digest))
        self.assertIsNone(flag)
        self.assertEqual(digest, art["plans"][0]["plan_sha256"])
        self.assertLessEqual(_depth_of(art, 1), MAX_DEPTH)

    def test_11_java_golden_equality_and_negatives(self) -> None:
        golden = load_java_golden()
        self.assertEqual(
            JAVA_GOLDEN_SHA256,
            hashlib.sha256(
                (HERE / "fixtures" / "C4_JAVA_GOLDEN.json").read_bytes()
            ).hexdigest(),
        )
        self.assertEqual(64, len(JAVA_GOLDEN_SHA256))
        self.assertEqual(6, len(golden["cases"]))
        for case in golden["cases"]:
            with self.subTest(case["id"]):
                raw = serialize_plan_hash_input(
                    case["monitor_templates"],
                    case["core_resource_id"],
                    case["sensor_storage_resource_id"],
                )
                self.assertEqual(case["java_plan_hash_input_utf8"].encode("utf-8"), raw)
                digest, flag = reference_plan_sha256(
                    case["monitor_templates"],
                    case["core_resource_id"],
                    case["sensor_storage_resource_id"],
                )
                self.assertEqual(case["plan_sha256"], digest)
                self.assertIsNone(flag)
                self.assertTrue(reject_wrong_claimed_plan_hash(digest, "0" * 64))
                self.assertFalse(reject_wrong_claimed_plan_hash(digest, digest))
        self.assertTrue(java_plan_hash_controls_pass())

    def test_12_wrong_claimed_plan_hash_rejects_encode(self) -> None:
        art = minimal_artifact()
        art["plans"][0]["plan_sha256"] = "0" * 64
        with self.assertRaises(C4Error) as ctx:
            encode_envelope(art, APPROVAL)
        self.assertEqual("plan_sha256_mismatch", ctx.exception.rule)

    def test_13_role_cost_down_denied(self) -> None:
        art = minimal_artifact()
        art["coefficients"][0]["conservative_direction"] = "DOWN"  # cost must be UP
        with self.assertRaises(C4Error) as ctx:
            encode_envelope(art, APPROVAL)
        self.assertEqual("conservative_direction_role", ctx.exception.rule)

    def test_14_role_supply_up_denied(self) -> None:
        art = minimal_artifact()
        art["coefficients"] = [
            {
                "id": "c1",
                "dimension": "execution_capacity_provisional_work_units",
                "value": "1.5",
                "assumption_id": "a1",
                "conservative_direction": "UP",  # supply must be DOWN
                "sensitivity": "LOW",
            }
        ]
        with self.assertRaises(C4Error) as ctx:
            encode_envelope(art, APPROVAL)
        self.assertEqual("conservative_direction_role", ctx.exception.rule)

    def test_15_role_supply_down_accepted_for_encoding(self) -> None:
        art = minimal_artifact()
        art["coefficients"] = [
            {
                "id": "c1",
                "dimension": "execution_capacity_provisional_work_units",
                "value": "1.5",
                "assumption_id": "a1",
                "conservative_direction": "DOWN",
                "sensitivity": "LOW",
            }
        ]
        env, _, _ = encode_envelope(art, APPROVAL)
        self.assertTrue(env.startswith(b"{"))

    def test_16_native_java_integer_boundaries(self) -> None:
        """C4-NATIVE-01: 18 below/equal/above controls matching Codex native probe."""
        import copy

        fields = (
            ("phaseVersion", JAVA_INT_MAX, "icmp"),
            ("maxOids", JAVA_INT_MAX, "snmp"),
            ("maxWalkEntries", JAVA_INT_MAX, "snmp"),
            ("maxBulkRepetitions", JAVA_LONG_MAX, "snmp"),
            ("maxResults", JAVA_INT_MAX, "snmp"),
            ("maxResultBytes", JAVA_INT_MAX, "snmp"),
        )
        checks = 0
        for field, native_max, kind in fields:
            for delta in (-1, 0, 1):
                value = native_max + delta
                with self.subTest(field=field, delta=delta, value=value):
                    if kind == "icmp":
                        tmpl = complete_icmp_template()
                        tmpl["phaseVersion"] = value
                    else:
                        tmpl = complete_snmp_template()
                        tmpl["snmp"] = copy.deepcopy(tmpl["snmp"])
                        tmpl["snmp"]["limits"][field] = value
                    if delta <= 0:
                        out = validate_complete_monitor_template(tmpl)
                        if field == "phaseVersion":
                            self.assertEqual(out["phaseVersion"], value)
                        else:
                            self.assertEqual(out["snmp"]["limits"][field], value)
                    else:
                        with self.assertRaises(ContractReject) as ctx:
                            validate_complete_monitor_template(tmpl)
                        self.assertIn(field, ctx.exception.rule)
                checks += 1
        self.assertEqual(18, checks)

    def test_17_native_boundary_wrong_claim_rejected(self) -> None:
        """A template claiming max+1 must not validate even if other fields are legal."""
        tmpl = complete_snmp_template()
        tmpl["snmp"]["limits"]["maxOids"] = JAVA_INT_MAX + 1
        with self.assertRaises(ContractReject):
            validate_complete_monitor_template(tmpl)
        tmpl2 = complete_icmp_template()
        tmpl2["phaseVersion"] = JAVA_INT_MAX + 1
        with self.assertRaises(ContractReject):
            validate_complete_monitor_template(tmpl2)


if __name__ == "__main__":
    unittest.main()
