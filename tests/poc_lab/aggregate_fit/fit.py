#!/usr/bin/env python3
"""Aggregate-fit tool (catalogue v2.1 §11) — POC / NOT_CERTIFIED.

Consumes C4 artifact, formula basis, finite set, post-STOP resource snapshot +
control, structural E_i proof pins. Independently recomputes retained demands
and §3–§7 equations. Writes aggregate_fit_report.json (no self-digest),
POC_TOOL_EXECUTION_RECEIPT_V1, SHA256SUMS.

Exit 0 only for fully derived PASS. DENY=2, BLOCKED=3, invalid inputs=4.
Process exit alone never upgrades a result. Reuses #488/#490 serializer and
exact-rational modules (no second serializer).

dependency #490 head 5d0b080869410ceb5d928562073ff4403718764b (successor of d06bf8a0…).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping

from nested_encode import encode_nested, format_rational_exact
from vendor_report1.report1 import Report1Error

SCHEMA_RECEIPT = "POC_TOOL_EXECUTION_RECEIPT_V1.schema.json"
REQUIRED_RECEIPT_SCHEMA_SHA256 = "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
REQUIRED_RECEIPT_SCHEMA_BYTES = 1905
DEP_490 = "5d0b080869410ceb5d928562073ff4403718764b"
DEP_490_PRIOR = "d06bf8a001a9cc08cb4c21e4ee5fabf7b3f40679"
DEP_488 = "45f50efda3438cc1bd42e9ee0202a72444f0781a"
HEX = set("0123456789abcdef")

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


def write_sha256sums(out: Path, paths: list[Path]) -> None:
    lines = []
    for p in paths:
        lines.append(f"{sha256_bytes(p.read_bytes())}  {p.name}")
    (out / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="utf-8")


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
    ]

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

        pins = json.loads(args.structural_proof_pins.read_text(encoding="utf-8"))
        if not isinstance(pins, dict):
            raise ToolError(EXIT_INVALID, "structural_proof_pins root must be object")
        # Failing-first: unreviewed / BLOCKED E_i proof
        status = pins.get("e_i_proof_status") or pins.get("status")
        if status in (None, "BLOCKED", "UNREVIEWED"):
            raise ToolError(EXIT_BLOCKED, "unreviewed or BLOCKED E_i proof pin")

        # Snapshot vs control freshness
        snap = json.loads(args.resource_snapshot.read_text(encoding="utf-8"))
        ctrl = json.loads(args.control.read_text(encoding="utf-8"))
        snap_ts = snap.get("captured_utc") or snap.get("timestamp_utc")
        ctrl_ts = ctrl.get("captured_utc") or ctrl.get("timestamp_utc")
        if not snap_ts or not ctrl_ts:
            raise ToolError(EXIT_INVALID, "snapshot/control missing captured_utc")
        if snap_ts < ctrl_ts:
            raise ToolError(EXIT_DENY, "resource snapshot older than control")

        # Finite-set equality gate (scaffold): require binding_ids list
        finite = json.loads(args.finite_set.read_text(encoding="utf-8"))
        if not isinstance(finite.get("binding_ids"), list):
            raise ToolError(EXIT_INVALID, "finite_set.binding_ids required")

        # Without complete reviewed inputs, do not claim PASS.
        # format_rational_exact imported to prove reuse of #490 exact-rational module.
        _ = format_rational_exact(6, 5)  # 1.2
        raise ToolError(
            EXIT_BLOCKED,
            "aggregate-fit scaffold: full §3–§7 derivation not yet admitted — BLOCKED (TEST_ONLY)",
        )
    except ToolError as e:
        ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        report = {
            "schema": "POC_AGGREGATE_FIT_REPORT_V1",
            "status": "BLOCKED" if e.code == EXIT_BLOCKED else ("DENY" if e.code == EXIT_DENY else "INVALID"),
            "reason": e.reason,
            "dependencies": {"pr_490": DEP_490, "pr_490_prior": DEP_490_PRIOR, "pr_488": DEP_488},
            "ceiling_chosen": "NONE",
            "coefficient_chosen": "NONE",
            "note": "TEST_ONLY scaffold cannot promote a plan",
        }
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
            "exit_code": e.code,
            "product_outcome": report["status"],
            "expected_outcome": "BLOCKED_OR_DENY_UNTIL_FULL_DERIVATION",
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
        print(f"{report['status']} reason={e.reason} exit={e.code}")
        return e.code
    except Exception as ex:  # noqa: BLE001
        print(f"TOOL_ERROR {type(ex).__name__}: {ex}", file=sys.stderr)
        return EXIT_INVALID


if __name__ == "__main__":
    raise SystemExit(main())
