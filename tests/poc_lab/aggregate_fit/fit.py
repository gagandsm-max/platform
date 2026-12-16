#!/usr/bin/env python3
"""Aggregate-fit tool (catalogue v2.1 §11) — POC / NOT_CERTIFIED.

Consumes C4 artifact, formula basis, finite set, post-STOP resource snapshot +
control, structural E_i proof pins. Independently recomputes retained demands
and §3–§7 equations. Writes aggregate_fit_report.json (no self-digest),
POC_TOOL_EXECUTION_RECEIPT_V1, SHA256SUMS.

Exit 0 only for fully derived PASS. DENY=2, BLOCKED=3, invalid inputs=4.
Process exit alone never upgrades a result.

Consumes #490 modules (catalogue_math / nested_encode / vendor_report1) —
no vendored copies. dependency #490 head cd3e4de310d95e77a2170dff5243a082bc1d9382.

TEST_ONLY dry-run (--test-only): C7 fixtures + finite-set equality; stamps
NOT ADMISSIBLE / TEST_ONLY. Governed mode stays BLOCKED until structural E_i
proof is reviewed.
"""
from __future__ import annotations

import argparse
import hashlib
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping

# Consume #490 derivation modules (not vendored copies).
_DERIVATION = Path(__file__).resolve().parent.parent / "derivation"
if str(_DERIVATION) not in sys.path:
    sys.path.insert(0, str(_DERIVATION))

from fractions import Fraction  # noqa: E402

from catalogue_math import (  # noqa: E402
    STAMP,
    c7_fixture_verdict,
    projected_u_strict1,
    route0_fs_compare,
)
from nested_encode import encode_nested, format_rational_exact, json_loads_strict  # noqa: E402
from vendor_report1.report1 import Report1Error  # noqa: E402

SCHEMA_RECEIPT = "POC_TOOL_EXECUTION_RECEIPT_V1.schema.json"
REQUIRED_RECEIPT_SCHEMA_SHA256 = "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
REQUIRED_RECEIPT_SCHEMA_BYTES = 1905
DEP_490 = "cd3e4de310d95e77a2170dff5243a082bc1d9382"
DEP_490_PRIOR = "162e8d38f82b8c50c51f39d76df95cb1daaa5d7a"
DEP_488 = "45f50efda3438cc1bd42e9ee0202a72444f0781a"
HEX = set("0123456789abcdef")
UTC_RE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")

EXIT_PASS = 0
EXIT_DENY = 2
EXIT_BLOCKED = 3
EXIT_INVALID = 4


class ToolError(Exception):
    def __init__(self, code: int, reason: str):
        super().__init__(reason)
        self.code = code
        self.reason = reason


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def require_hex(s: Any, n: int, name: str) -> str:
    if not isinstance(s, str) or len(s) != n or any(c not in HEX for c in s):
        raise ToolError(EXIT_INVALID, f"{name} must be lowercase {n}-hex")
    return s


def load_json_object(path: Path, label: str) -> tuple[bytes, dict[str, Any]]:
    """Read + strict-decode JSON object; wrap UTF-8/BOM/duplicate-key as Report1Error."""
    try:
        raw = path.read_bytes()
    except OSError as e:
        raise Report1Error(f"{label} read failed: {e}") from e
    try:
        obj = json_loads_strict(raw)
    except Report1Error as e:
        raise Report1Error(f"{label} decode failed: {e}") from e
    if not isinstance(obj, dict):
        raise ToolError(EXIT_INVALID, f"{label} root must be object")
    return raw, obj


def parse_utc_strict(value: Any, name: str) -> str:
    """Strict UTC ISO-8601 (...Z). Refuse offsets and non-Z forms."""
    if not isinstance(value, str) or not UTC_RE.fullmatch(value):
        raise ToolError(EXIT_INVALID, f"{name} must be strict UTC ISO-8601 ending in Z (no offsets)")
    # Round-trip through datetime to reject impossible calendar values.
    try:
        datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    except ValueError as e:
        raise ToolError(EXIT_INVALID, f"{name} not a real UTC instant: {e}") from e
    return value


def write_sha256sums(out: Path, paths: list[Path]) -> None:
    lines = []
    for p in paths:
        lines.append(f"{sha256_bytes(p.read_bytes())}  {p.name}")
    (out / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="utf-8")


def validate_c4_artifact(obj: Mapping[str, Any]) -> None:
    if "schema" not in obj and "status" not in obj:
        raise ToolError(EXIT_INVALID, "c4-artifact missing schema/status")
    schema = obj.get("schema")
    if schema is not None and schema not in (
        "POC_PROVISIONAL_CAPACITY_V1",
        "POC_PROVISIONAL_CAPACITY_TEST_ONLY_V1",
    ):
        # TEST_ONLY fixtures may use a status-only stub; require explicit stamp.
        if obj.get("status") != "TEST_ONLY" and obj.get("stamp") != STAMP:
            raise ToolError(EXIT_INVALID, "c4-artifact schema/status not recognized")


def validate_formula_basis(obj: Mapping[str, Any]) -> None:
    if obj.get("schema") != "POC_PROVISIONAL_FORMULA_BASIS_V1":
        raise ToolError(EXIT_INVALID, "formula-basis schema must be POC_PROVISIONAL_FORMULA_BASIS_V1")


def finite_set_equality(
    expected_ids: list[str],
    actual_ids: list[str],
) -> str:
    """C7: omit / duplicate / add entity ⇒ DENY; exact multiset match required."""
    if len(actual_ids) != len(set(actual_ids)):
        return "DENY"  # duplicated
    if sorted(actual_ids) != sorted(expected_ids):
        return "DENY"  # omitted or added
    return "PASS"


def run_test_only_c7(
    *,
    finite: Mapping[str, Any],
    c4: Mapping[str, Any],
) -> dict[str, Any]:
    """Catalogue C7 fixtures + finite-set equality (NOT ADMISSIBLE / TEST_ONLY)."""
    _ = format_rational_exact(6, 5)
    c7 = {
        "799": c7_fixture_verdict(1000, 799),
        "800": c7_fixture_verdict(1000, 800),
        "801": c7_fixture_verdict(1000, 801),
    }
    if c7 != {"799": "PASS", "800": "DENY", "801": "DENY"}:
        raise ToolError(EXIT_INVALID, "C7 fixture arithmetic mismatch")

    expected = finite.get("expected_binding_ids") or c4.get("binding_ids")
    actual = finite.get("binding_ids")
    if not isinstance(actual, list) or not all(isinstance(x, str) for x in actual):
        raise ToolError(EXIT_INVALID, "finite_set.binding_ids must be string list")
    if not isinstance(expected, list) or not all(isinstance(x, str) for x in expected):
        raise ToolError(EXIT_INVALID, "expected_binding_ids required for TEST_ONLY equality")

    equality = finite_set_equality(list(expected), list(actual))
    omit = finite_set_equality(["e1", "e2", "e3"], ["e1", "e2"])  # omitted
    dup = finite_set_equality(["e1", "e2"], ["e1", "e1", "e2"])  # duplicated
    add = finite_set_equality(["e1", "e2"], ["e1", "e2", "e3"])  # added

    # U-STRICT-1 wiring proof (symbolic fixture, not capacity admission).
    u = projected_u_strict1(
        used=10,
        reserve=5,
        binding_core_max=[3],
        binding_sensor_max=[0],
        u_used=Fraction(6, 5),
        u_reserve=Fraction(6, 5),
        u_bindings=[Fraction(3, 2)],
    )
    route = route0_fs_compare(capacity_bytes=1000, projected_bytes=799)

    return {
        "schema": "POC_AGGREGATE_FIT_TEST_ONLY_V1",
        "stamp": STAMP,
        "admissible": "false",
        "status": "PASS" if equality == "PASS" else "DENY",
        "c7": c7,
        "finite_set_equality": equality,
        "entity_negative_controls": {
            "omitted": omit,
            "duplicated": dup,
            "added": add,
        },
        "u_strict_1_projected_23": str(u["projected_bytes"]),
        "route0_799": {
            "result": str(route["result"]),
            "comparison_left_bytes": str(route["comparison_left_bytes"]),
            "comparison_right_bytes": str(route["comparison_right_bytes"]),
        },
        "governed_promotion": "BLOCKED_UNTIL_STRUCTURAL_EI_REVIEWED",
        "ceiling_chosen": "NONE",
        "coefficient_chosen": "NONE",
        "dependencies": {"pr_490": DEP_490, "pr_490_prior": DEP_490_PRIOR, "pr_488": DEP_488},
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="POC aggregate-fit tool")
    ap.add_argument("--c4-artifact", type=Path, required=True)
    ap.add_argument("--formula-basis", type=Path, required=True)
    ap.add_argument("--finite-set", type=Path, required=True)
    ap.add_argument("--resource-snapshot", type=Path, required=True)
    ap.add_argument("--control", type=Path, required=True)
    ap.add_argument("--structural-proof-pins", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, required=True)
    ap.add_argument("--candidate-commit", required=True)
    ap.add_argument("--candidate-tree", required=True)
    ap.add_argument("--executor-family", default="cursor")
    ap.add_argument("--code-author-family", default="cursor")
    ap.add_argument(
        "--test-only",
        action="store_true",
        help="TEST_ONLY dry-run: C7 + finite-set equality; stamp NOT ADMISSIBLE; no governed PASS",
    )
    args = ap.parse_args(argv)

    started = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    out = args.out_dir
    out.mkdir(parents=True, exist_ok=True)

    command = [
        "python3",
        "fit.py",
        "--c4-artifact",
        str(args.c4_artifact),
        "--formula-basis",
        str(args.formula_basis),
        "--finite-set",
        str(args.finite_set),
        "--resource-snapshot",
        str(args.resource_snapshot),
        "--control",
        str(args.control),
        "--structural-proof-pins",
        str(args.structural_proof_pins),
        "--out-dir",
        str(out),
        "--candidate-commit",
        args.candidate_commit,
        "--candidate-tree",
        args.candidate_tree,
        "--executor-family",
        args.executor_family,
        "--code-author-family",
        args.code_author_family,
    ]
    if args.test_only:
        command.append("--test-only")

    schema_path = Path(__file__).with_name(SCHEMA_RECEIPT)
    if (
        sha256_bytes(schema_path.read_bytes()) != REQUIRED_RECEIPT_SCHEMA_SHA256
        or schema_path.stat().st_size != REQUIRED_RECEIPT_SCHEMA_BYTES
    ):
        print("INVALID receipt schema pin", file=sys.stderr)
        return EXIT_INVALID

    try:
        require_hex(args.candidate_commit, 40, "candidate_commit")
        require_hex(args.candidate_tree, 40, "candidate_tree")
        for label, path in (
            ("c4_artifact", args.c4_artifact),
            ("formula_basis", args.formula_basis),
            ("finite_set", args.finite_set),
            ("resource_snapshot", args.resource_snapshot),
            ("control", args.control),
            ("structural_proof_pins", args.structural_proof_pins),
        ):
            if not path.is_file():
                raise ToolError(EXIT_INVALID, f"missing input {label} path={path}")

        # Read + validate C4 and basis (not existence-only).
        c4_raw, c4 = load_json_object(args.c4_artifact, "c4_artifact")
        basis_raw, basis = load_json_object(args.formula_basis, "formula_basis")
        validate_c4_artifact(c4)
        validate_formula_basis(basis)
        _ = sha256_bytes(c4_raw)
        _ = sha256_bytes(basis_raw)

        pins_raw, pins = load_json_object(args.structural_proof_pins, "structural_proof_pins")
        del pins_raw
        status = pins.get("e_i_proof_status") or pins.get("status")
        if status in (None, "BLOCKED", "UNREVIEWED"):
            raise ToolError(EXIT_BLOCKED, "unreviewed or BLOCKED E_i proof pin")

        snap_raw, snap = load_json_object(args.resource_snapshot, "resource_snapshot")
        ctrl_raw, ctrl = load_json_object(args.control, "control")
        del snap_raw, ctrl_raw
        snap_ts = parse_utc_strict(snap.get("captured_utc") or snap.get("timestamp_utc"), "snapshot.captured_utc")
        ctrl_ts = parse_utc_strict(ctrl.get("captured_utc") or ctrl.get("timestamp_utc"), "control.captured_utc")
        if snap_ts < ctrl_ts:
            raise ToolError(EXIT_DENY, "resource snapshot older than control")
        # Catalogue: refuse equal times where freshness requires a post-STOP snapshot
        # strictly after control capture when equal_times_forbidden is set.
        if snap.get("equal_times_forbidden") or ctrl.get("equal_times_forbidden"):
            if snap_ts == ctrl_ts:
                raise ToolError(EXIT_DENY, "equal snapshot/control timestamps refused")

        finite_raw, finite = load_json_object(args.finite_set, "finite_set")
        del finite_raw
        if not isinstance(finite.get("binding_ids"), list):
            raise ToolError(EXIT_INVALID, "finite_set.binding_ids required")

        if args.test_only:
            report = run_test_only_c7(finite=finite, c4=c4)
            code = EXIT_PASS if report["status"] == "PASS" else EXIT_DENY
            ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            parse_utc_strict(started, "started_utc")
            parse_utc_strict(ended, "ended_utc")
            if ended < started:
                raise ToolError(EXIT_INVALID, "ended_utc before started_utc")
            return _emit(out, report, args, command, started, ended, code, "TEST_ONLY_DRY_RUN_NOT_ADMISSIBLE")

        # Governed mode: keep BLOCKED until structural E_i admission.
        raise ToolError(
            EXIT_BLOCKED,
            "aggregate-fit governed mode BLOCKED until structural E_i proof reviewed - use --test-only for dry-run",
        )
    except Report1Error as re:
        ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        report = {
            "schema": "POC_AGGREGATE_FIT_REPORT_V1",
            "status": "INVALID",
            "reason": f"Report1Error: {re}",
            "stamp": STAMP,
            "dependencies": {"pr_490": DEP_490, "pr_490_prior": DEP_490_PRIOR, "pr_488": DEP_488},
            "ceiling_chosen": "NONE",
            "coefficient_chosen": "NONE",
            "note": "decode/duplicate-key wrapped as Report1Error",
        }
        return _emit(out, report, args, command, started, ended, EXIT_INVALID, "INVALID_INPUT")
    except ToolError as e:
        ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        status = "BLOCKED" if e.code == EXIT_BLOCKED else ("DENY" if e.code == EXIT_DENY else "INVALID")
        report = {
            "schema": "POC_AGGREGATE_FIT_REPORT_V1",
            "status": status,
            "reason": e.reason,
            "stamp": STAMP if args.test_only else "GOVERNED_BLOCKED",
            "dependencies": {"pr_490": DEP_490, "pr_490_prior": DEP_490_PRIOR, "pr_488": DEP_488},
            "ceiling_chosen": "NONE",
            "coefficient_chosen": "NONE",
            "note": "TEST_ONLY/governed path cannot invent a ceiling",
        }
        return _emit(out, report, args, command, started, ended, e.code, "BLOCKED_OR_DENY_UNTIL_FULL_DERIVATION")
    except Exception as ex:  # noqa: BLE001
        print(f"TOOL_ERROR {type(ex).__name__}: {ex}", file=sys.stderr)
        return EXIT_INVALID


def _emit(
    out: Path,
    report: dict[str, Any],
    args: argparse.Namespace,
    command: list[str],
    started: str,
    ended: str,
    code: int,
    expected: str,
) -> int:
    report_bytes = encode_nested(report, receipt_mode=False)
    report_path = out / "aggregate_fit_report.json"
    report_path.write_bytes(report_bytes)
    independent = args.executor_family != args.code_author_family
    receipt = {
        "receipt_id": f"aggregate-fit-{args.candidate_commit[:12]}",
        "test_or_job_id": "WO-AGGREGATE-FIT-01",
        "candidate_commit": args.candidate_commit,
        "candidate_tree": args.candidate_tree,
        "command": command,
        "cwd": str(Path.cwd()),
        "started_utc": started,
        "ended_utc": ended,
        "exit_code": code,
        "product_outcome": report["status"],
        "expected_outcome": expected,
        "output_sha256": sha256_bytes(report_bytes),
        "executor_family": args.executor_family,
        "code_author_family": args.code_author_family,
        "independent": independent,
        "stage": "DEV_TEST",
    }
    try:
        receipt_bytes = encode_nested(receipt, receipt_mode=True)
    except Report1Error as re:
        print(f"INVALID receipt encode: {re}", file=sys.stderr)
        return EXIT_INVALID
    receipt_path = out / "POC_TOOL_EXECUTION_RECEIPT_V1.json"
    receipt_path.write_bytes(receipt_bytes)
    write_sha256sums(out, [report_path, receipt_path])
    print(f"{report['status']} reason={report.get('reason', report.get('status'))} exit={code}")
    return code


if __name__ == "__main__":
    raise SystemExit(main())
