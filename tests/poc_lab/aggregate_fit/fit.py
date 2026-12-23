#!/usr/bin/env python3
"""Aggregate-fit tool (catalogue v2.1 §11) — POC / NOT_CERTIFIED.

Consumes C4 artifact, formula basis, finite set, post-STOP resource snapshot +
control, structural E_i proof pins. Independently recomputes retained demands
and §3–§7 equations. Writes aggregate_fit_report.json (no self-digest),
POC_TOOL_EXECUTION_RECEIPT_V1, SHA256SUMS.

Exit 0 only for fully derived PASS. DENY=2, BLOCKED=3, invalid inputs=4.
Process exit alone never upgrades a result.

Consumes #490 modules (catalogue_math / nested_encode / vendor_report1) —
no vendored copies. dependency #490 head eee1c1761ac9aded53f487b77d141f00c0b955f8.

TEST_ONLY dry-run (--test-only): C7 fixtures + synthetic FS recompute +
nonempty finite-set equality; stamps NOT ADMISSIBLE / TEST_ONLY. Empty or
incomplete synthetic inputs refuse (nonzero). Governed mode stays BLOCKED
until structural E_i proof is reviewed.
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
    parse_uncertainty_factor,
    projected_u_strict1,
    route0_fs_compare,
)
from nested_encode import encode_nested, format_rational_exact, json_loads_strict  # noqa: E402
from vendor_report1.report1 import Report1Error  # noqa: E402

SCHEMA_RECEIPT = "POC_TOOL_EXECUTION_RECEIPT_V1.schema.json"
REQUIRED_RECEIPT_SCHEMA_SHA256 = "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
REQUIRED_RECEIPT_SCHEMA_BYTES = 1905
DEP_490 = "eee1c1761ac9aded53f487b77d141f00c0b955f8"
DEP_490_PRIOR = "fb3b498e1d5b51f1503fde2e19e067a8a0dd6d8e"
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


def require_nonempty_unique_ids(ids: list[str], label: str) -> list[str]:
    """REPORT-1: no empty fit set can PASS; expected set must be unique."""
    if len(ids) < 1:
        raise ToolError(EXIT_INVALID, f"empty {label} binding set refused")
    if len(ids) != len(set(ids)):
        raise ToolError(EXIT_INVALID, f"duplicate {label} binding ids refused")
    return ids


def parse_synthetic_filesystem(finite: Mapping[str, Any]) -> dict[str, Any]:
    """Parse TEST_ONLY synthetic FS + per-binding maxima (not live capacity admission)."""
    synth = finite.get("synthetic_filesystem")
    if not isinstance(synth, dict):
        raise ToolError(EXIT_INVALID, "finite_set.synthetic_filesystem required for TEST_ONLY recompute")
    for key in ("fs_id", "capacity_bytes", "used_bytes", "reserve_bytes", "placements", "u_used", "u_reserve"):
        if key not in synth:
            raise ToolError(EXIT_INVALID, f"synthetic_filesystem missing {key}")
    capacity = synth["capacity_bytes"]
    used = synth["used_bytes"]
    reserve = synth["reserve_bytes"]
    if not isinstance(capacity, int) or capacity <= 0:
        raise ToolError(EXIT_INVALID, "synthetic capacity_bytes must be positive int")
    if not isinstance(used, int) or used < 0:
        raise ToolError(EXIT_INVALID, "synthetic used_bytes must be nonnegative int")
    if not isinstance(reserve, int) or reserve < 0:
        raise ToolError(EXIT_INVALID, "synthetic reserve_bytes must be nonnegative int")
    placements = synth["placements"]
    if not isinstance(placements, list) or len(placements) < 1:
        raise ToolError(EXIT_INVALID, "synthetic placements must be nonempty list")
    core_max: list[int] = []
    sensor_max: list[int] = []
    u_bindings: list[Fraction] = []
    mapped: list[str] = []
    for row in placements:
        if not isinstance(row, dict):
            raise ToolError(EXIT_INVALID, "synthetic placement must be object")
        bid = row.get("binding_id")
        if not isinstance(bid, str) or not bid:
            raise ToolError(EXIT_INVALID, "synthetic placement.binding_id required")
        cmax = row.get("core_max_bytes")
        smax = row.get("sensor_max_bytes")
        ub = row.get("u_binding")
        if not isinstance(cmax, int) or cmax < 0 or not isinstance(smax, int) or smax < 0:
            raise ToolError(EXIT_INVALID, "synthetic placement maxima must be nonnegative int")
        if not isinstance(ub, str):
            raise ToolError(EXIT_INVALID, "synthetic placement.u_binding must be decimal string")
        try:
            u_e = parse_uncertainty_factor(ub)
        except Report1Error as e:
            raise ToolError(EXIT_INVALID, f"synthetic u_binding invalid: {e}") from e
        mapped.append(bid)
        core_max.append(cmax)
        sensor_max.append(smax)
        u_bindings.append(u_e)
    if len(mapped) != len(set(mapped)):
        raise ToolError(EXIT_INVALID, "synthetic placements duplicate binding_id refused")
    try:
        u_used = parse_uncertainty_factor(str(synth["u_used"]))
        u_reserve = parse_uncertainty_factor(str(synth["u_reserve"]))
    except Report1Error as e:
        raise ToolError(EXIT_INVALID, f"synthetic u_used/u_reserve invalid: {e}") from e
    return {
        "fs_id": str(synth["fs_id"]),
        "capacity_bytes": capacity,
        "used_bytes": used,
        "reserve_bytes": reserve,
        "binding_ids": mapped,
        "binding_core_max": core_max,
        "binding_sensor_max": sensor_max,
        "u_bindings": u_bindings,
        "u_used": u_used,
        "u_reserve": u_reserve,
    }


def run_test_only_c7(
    *,
    finite: Mapping[str, Any],
    c4: Mapping[str, Any],
    input_digests: Mapping[str, str] | None = None,
) -> dict[str, Any]:
    """Catalogue C7 + synthetic FS recompute + finite-set equality (NOT ADMISSIBLE / TEST_ONLY)."""
    _ = format_rational_exact(6, 5)
    c7 = {
        "799": c7_fixture_verdict(1000, 799),
        "800": c7_fixture_verdict(1000, 800),
        "801": c7_fixture_verdict(1000, 801),
    }
    if c7 != {"799": "PASS", "800": "DENY", "801": "DENY"}:
        raise ToolError(EXIT_INVALID, "C7 fixture arithmetic mismatch")

    # R24-491-02: do not treat empty list as missing (falsy `or` fallback).
    if "expected_binding_ids" in finite:
        expected = finite.get("expected_binding_ids")
    else:
        expected = c4.get("binding_ids")
    actual = finite.get("binding_ids")
    if not isinstance(actual, list) or not all(isinstance(x, str) for x in actual):
        raise ToolError(EXIT_INVALID, "finite_set.binding_ids must be string list")
    if not isinstance(expected, list) or not all(isinstance(x, str) for x in expected):
        raise ToolError(EXIT_INVALID, "expected_binding_ids required for TEST_ONLY equality")
    expected = require_nonempty_unique_ids(list(expected), "expected")
    actual_list = list(actual)
    if len(actual_list) < 1:
        raise ToolError(EXIT_INVALID, "empty actual binding set refused")

    equality = finite_set_equality(expected, actual_list)
    omit = finite_set_equality(["e1", "e2", "e3"], ["e1", "e2"])  # omitted
    dup = finite_set_equality(["e1", "e2"], ["e1", "e1", "e2"])  # duplicated
    add = finite_set_equality(["e1", "e2"], ["e1", "e2", "e3"])  # added

    # R24-491-01: recompute projected demand from synthetic per-binding maxima + FS map.
    synth = parse_synthetic_filesystem(finite)
    if sorted(synth["binding_ids"]) != sorted(expected):
        raise ToolError(EXIT_INVALID, "synthetic placements must cover expected binding set exactly")
    u = projected_u_strict1(
        used=synth["used_bytes"],
        reserve=synth["reserve_bytes"],
        binding_core_max=synth["binding_core_max"],
        binding_sensor_max=synth["binding_sensor_max"],
        u_used=synth["u_used"],
        u_reserve=synth["u_reserve"],
        u_bindings=synth["u_bindings"],
    )
    projected = int(u["projected_bytes"])  # type: ignore[arg-type]
    route = route0_fs_compare(capacity_bytes=synth["capacity_bytes"], projected_bytes=projected)
    # Threshold controls: capacity/demand flips must change the arithmetic report.
    # 5*23=115 vs 4*28=112 => DENY; 5*800=4000 vs 4*1000=4000 => DENY (not <).
    capacity_tight = route0_fs_compare(capacity_bytes=28, projected_bytes=projected)
    demand_800 = route0_fs_compare(capacity_bytes=1000, projected_bytes=800)
    stricter = projected_u_strict1(
        used=synth["used_bytes"],
        reserve=synth["reserve_bytes"],
        binding_core_max=synth["binding_core_max"],
        binding_sensor_max=synth["binding_sensor_max"],
        u_used=Fraction(3, 2),
        u_reserve=Fraction(3, 2),
        u_bindings=synth["u_bindings"],
    )
    if capacity_tight["result"] != "DENY" or demand_800["result"] != "DENY":
        raise ToolError(EXIT_INVALID, "threshold control arithmetic mismatch")
    if int(stricter["projected_bytes"]) <= projected:  # type: ignore[arg-type]
        raise ToolError(EXIT_INVALID, "stricter global factors must increase projected demand")

    fit_ok = route["result"] == "PASS"
    status = "PASS" if equality == "PASS" and fit_ok else "DENY"

    return {
        "schema": "POC_AGGREGATE_FIT_TEST_ONLY_V1",
        "stamp": STAMP,
        "admissible": "false",
        "status": status,
        "c7": c7,
        "finite_set_equality": equality,
        "entity_negative_controls": {
            "omitted": omit,
            "duplicated": dup,
            "added": add,
        },
        "synthetic_recompute": {
            "fs_id": str(synth["fs_id"]),
            "capacity_bytes": str(synth["capacity_bytes"]),
            "used_bytes": str(synth["used_bytes"]),
            "reserve_bytes": str(synth["reserve_bytes"]),
            "projected_bytes": str(projected),
            "comparison_left_bytes": str(route["comparison_left_bytes"]),
            "comparison_right_bytes": str(route["comparison_right_bytes"]),
            "result": str(route["result"]),
            "used_uncertainty_multiplier": str(u["used_uncertainty_multiplier"]),
            "threshold_controls": {
                "capacity_28_vs_projected": str(capacity_tight["result"]),
                "demand_800_of_1000": str(demand_800["result"]),
                "stricter_global_1_5_projected": str(stricter["projected_bytes"]),
            },
        },
        "input_digests": dict(input_digests or {}),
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
        if not isinstance(finite.get("binding_ids"), list):
            raise ToolError(EXIT_INVALID, "finite_set.binding_ids required")

        if args.test_only:
            digests = {
                "c4_sha256": sha256_bytes(c4_raw),
                "basis_sha256": sha256_bytes(basis_raw),
                "finite_set_sha256": sha256_bytes(finite_raw),
            }
            report = run_test_only_c7(finite=finite, c4=c4, input_digests=digests)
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
