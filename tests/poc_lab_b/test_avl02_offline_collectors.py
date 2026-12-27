#!/usr/bin/env python3
"""Failing-first controls for offline POC-AVL-02A..H collectors (parent NOT_RUN; live OFF)."""
from __future__ import annotations

import hashlib
import json
import sys
import unittest
import zipfile
import xml.etree.ElementTree as ET
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from avl02_offline_collectors import (  # noqa: E402
    AVL02_CASE_IDS,
    WORKBOOK_SHA256,
    LiveExecutionBlockedError,
    build_avl02_fixture,
    evaluate_avl02_case,
    validate_wire_ack,
    validate_wire_batch,
)
from verify_avl02_citations import check_citation_format_only  # noqa: E402
WORKBOOK_PATH = REPO_ROOT / "project_documentation" / "poc" / "AmrudAi NMS POC Test Cases v2.2.xlsx"
ORACLES_PATH = SCRIPT_DIR / "avl02_oracles.json"


def _read_workbook_test_cases() -> dict[str, dict[str, str]]:
    ns = {
        "m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main",
        "r": "http://schemas.openxmlformats.org/officeDocument/2006/relationships",
    }
    with zipfile.ZipFile(WORKBOOK_PATH) as zf:
        wb = ET.fromstring(zf.read("xl/workbook.xml"))
        rels = ET.fromstring(zf.read("xl/_rels/workbook.xml.rels"))
        rmap = {el.attrib["Id"]: el.attrib["Target"] for el in rels}
        sheet_target = None
        for sheet in wb.findall(".//m:sheet", ns):
            if sheet.attrib.get("name") == "Test_Cases":
                rid = sheet.attrib["{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id"]
                sheet_target = rmap[rid].lstrip("/")
                if not sheet_target.startswith("xl/"):
                    sheet_target = "xl/" + sheet_target
                break
        if sheet_target is None:
            raise AssertionError("Test_Cases sheet missing in workbook")
        root = ET.fromstring(zf.read(sheet_target))
        rows: dict[int, dict[str, str]] = {}
        for row in root.findall(".//m:sheetData/m:row", ns):
            rnum = int(row.attrib["r"])
            vals: dict[str, str] = {}
            for cell in row.findall("m:c", ns):
                col = "".join(ch for ch in cell.attrib["r"] if ch.isalpha())
                if cell.attrib.get("t", "") == "inlineStr":
                    vals[col] = "".join(t.text or "" for t in cell.findall(".//m:t", ns))
                else:
                    v = cell.find("m:v", ns)
                    vals[col] = v.text if v is not None and v.text is not None else ""
            rows[rnum] = vals

    by_id: dict[str, dict[str, str]] = {}
    for rnum, row in rows.items():
        tid = row.get("A", "")
        if tid.startswith("POC-AVL-02"):
            by_id[tid] = {
                "row": str(rnum),
                "priority": row.get("B", ""),
                "area": row.get("C", ""),
                "level": row.get("D", ""),
                "title": row.get("E", ""),
                "req_dev_test": row.get("F", ""),
                "req_integ_test": row.get("G", ""),
                "req_verify": row.get("H", ""),
                "preconditions": row.get("Q", ""),
                "steps": row.get("R", ""),
                "expected_result": row.get("S", ""),
                "passing_parameter": row.get("T", ""),
                "control": row.get("U", ""),
                "evidence": row.get("V", ""),
                "references": row.get("Y", ""),
            }
    return by_id


class Avl02OfflineCollectorsTest(unittest.TestCase):
    def test_oracles_match_frozen_workbook_v2_2_verbatim(self) -> None:
        raw = json.loads(ORACLES_PATH.read_text(encoding="utf-8"))
        self.assertEqual(WORKBOOK_SHA256, raw["workbook_sha256"])
        self.assertEqual("OFF", raw["live_mode"])
        self.assertEqual("NOT_RUN", raw["parent_outcome"])
        self.assertEqual("A", raw["classification"])
        self.assertEqual(set(AVL02_CASE_IDS), set(raw["cases"]))

        actual_digest = hashlib.sha256(WORKBOOK_PATH.read_bytes()).hexdigest()
        self.assertEqual(WORKBOOK_SHA256, actual_digest)

        wb_cases = _read_workbook_test_cases()
        self.assertEqual(set(AVL02_CASE_IDS), set(wb_cases))
        for tid in AVL02_CASE_IDS:
            with self.subTest(tid=tid):
                expected = raw["cases"][tid]
                wb_row = wb_cases[tid]
                self.assertEqual(int(wb_row["row"]), expected["row"])
                for key in (
                    "priority",
                    "area",
                    "level",
                    "title",
                    "req_dev_test",
                    "req_integ_test",
                    "req_verify",
                    "preconditions",
                    "steps",
                    "expected_result",
                    "passing_parameter",
                    "control",
                    "evidence",
                    "references",
                ):
                    self.assertEqual(wb_row[key], expected[key], f"{tid}.{key} mismatch vs workbook v2.2")

    def test_live_mode_cannot_be_enabled(self) -> None:
        with self.assertRaises(LiveExecutionBlockedError):
            evaluate_avl02_case("POC-AVL-02A", "positive", live=True)

    def test_schemas_edge_wire_envelope_and_ack_validation(self) -> None:
        fixture = build_avl02_fixture("POC-AVL-02A", "positive")
        self.assertEqual([], validate_wire_batch(fixture["wire_batch"]))
        self.assertEqual([], validate_wire_ack(fixture["wire_batch"], fixture["wire_ack"]))

        bad_batch = json.loads(json.dumps(fixture["wire_batch"]))
        bad_batch["checksum"] = "0" * 64
        self.assertTrue(any("checksum" in err for err in validate_wire_batch(bad_batch)))

        bad_ack = dict(fixture["wire_ack"], sensor_identity="wrong-sensor")
        self.assertTrue(any("sensor_identity" in err for err in validate_wire_ack(fixture["wire_batch"], bad_ack)))

    def test_positive_and_governed_blocked_outcomes_with_parent_not_run(self) -> None:
        for tid in AVL02_CASE_IDS:
            with self.subTest(tid=tid):
                result = evaluate_avl02_case(tid, "positive")
                self.assertEqual("NOT_RUN", result["parentOutcome"])
                self.assertEqual("OFF", result["liveMode"])
                self.assertEqual("A", result["classification"])
                self.assertTrue(result["missingControls"], f"{tid} must state missing lab/Stage-B controls")
                self.assertTrue(result["labMustProvide"], f"{tid} must state what the lab must provide")
                self.assertTrue(result["assertions"])
                if tid == "POC-AVL-02F":
                    # Without an authorized Sensor-telemetry terminal clearance mechanism on main,
                    # Case 1 passes while Case 2 MUST report BLOCKED (never PASS).
                    self.assertEqual("BLOCKED", result["collectorOutcome"])
                    self.assertEqual("PASS", result["case1Outcome"])
                    self.assertEqual("BLOCKED", result["case2Outcome"])
                else:
                    self.assertEqual("PASS", result["collectorOutcome"], result.get("error"))
                    self.assertTrue(all(a["ok"] for a in result["assertions"]))

    def test_02f_governed_mechanism_variant_passes_only_when_audited_and_authorized(self) -> None:
        governed = evaluate_avl02_case("POC-AVL-02F", "positive_governed")
        self.assertEqual("PASS", governed["collectorOutcome"], governed.get("error"))
        self.assertEqual("PASS", governed["case1Outcome"])
        self.assertEqual("PASS", governed["case2Outcome"])
        self.assertEqual("NOT_RUN", governed["parentOutcome"])

    def test_empty_and_wrong_fixtures_fail(self) -> None:
        for tid in AVL02_CASE_IDS:
            for variant in ("empty", "wrong"):
                with self.subTest(tid=tid, variant=variant):
                    result = evaluate_avl02_case(tid, variant)
                    self.assertEqual("FAIL", result["collectorOutcome"])
                    self.assertEqual("NOT_RUN", result["parentOutcome"])
                    self.assertEqual("OFF", result["liveMode"])

    def test_adversarial_clause_controls_fail_specifically(self) -> None:
        controls = [
            ("POC-AVL-02A", "wrong_ack_before_pg", "durable_ack_ordering"),
            ("POC-AVL-02A", "wrong_issue218_rejected", "issue218_icmp_rejection"),
            ("POC-AVL-02B", "wrong_wm_mismatch", "watermark_exact_advance"),
            ("POC-AVL-02C", "wrong_partial_snmp_only", "mixed_all_persisted"),
            ("POC-AVL-02D", "wrong_pending_left", "no_pending_reservation_blocking"),
            ("POC-AVL-02D", "wrong_spool_deleted", "sensor_retains_custody"),
            ("POC-AVL-02D", "wrong_next_batch_blocked", "following_valid_batch_not_blocked"),
            ("POC-AVL-02E", "wrong_429_treated_as_ack", "no_ack_on_429_or_503"),
            ("POC-AVL-02E", "wrong_idle_fault_mutated_state", "idle_fault_control_unchanged"),
            ("POC-AVL-02F", "wrong_v020_reused", "no_v020_sensor_reuse"),
            ("POC-AVL-02F", "wrong_abandon_outside_allowlist", "no_unallowlisted_abandon"),
            ("POC-AVL-02F", "wrong_transient_routed_here", "transient_not_routed_permanent"),
            ("POC-AVL-02F", "wrong_case2_claimed_pass", "case2_blocked_without_governed_mechanism"),
            ("POC-AVL-02G", "wrong_post_revocation_persisted", "no_post_revocation_persistence"),
            ("POC-AVL-02G", "wrong_terminal_rejection", "non_terminal_unless_governed"),
            ("POC-AVL-02H", "wrong_conflict_accepted", "conflicting_replay_rejected"),
            ("POC-AVL-02H", "wrong_duplicate_created", "zero_duplicate_logical_observations"),
        ]
        for tid, variant, expected_clause in controls:
            with self.subTest(tid=tid, variant=variant):
                result = evaluate_avl02_case(tid, variant)
                self.assertEqual("FAIL", result["collectorOutcome"])
                self.assertEqual("NOT_RUN", result["parentOutcome"])
                failed_clauses = {a["clause"] for a in result["assertions"] if not a["ok"]}
                self.assertIn(expected_clause, failed_clauses, f"{tid} {variant} got failed={failed_clauses}")

    def test_all_code_citations_name_commit_and_registered_range(self) -> None:
        count = check_citation_format_only(REPO_ROOT)
        self.assertGreaterEqual(count, 10)


if __name__ == "__main__":
    unittest.main()
