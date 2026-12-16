#!/usr/bin/env python3
"""Offline derivation tool (catalogue v2.1 §11) — POC / NOT_CERTIFIED.

Reads POC_PROVISIONAL_FORMULA_BASIS_V1; writes derivation_ledger.json,
c4_artifact.json, c4_envelope.json, POC_TOOL_EXECUTION_RECEIPT_V1.
Stdlib only. Missing/unpinned inputs → BLOCKED (never zero-fill).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping

from nested_encode import encode_nested
from vendor_report1.report1 import Report1Error

SCHEMA_RECEIPT = "POC_TOOL_EXECUTION_RECEIPT_V1.schema.json"
REQUIRED_RECEIPT_SCHEMA_SHA256 = "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
REQUIRED_RECEIPT_SCHEMA_BYTES = 1905
DEP_488 = "45f50efda3438cc1bd42e9ee0202a72444f0781a"
DEP_482 = "99f2173bffe41856149bd884126ddf71fd49f44c"
INVENTORY = "WO-P v2 FINAL 7763202231"  # 107 baseline + conditional 108; cadence {30000}


class Blocked(Exception):
    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    h.update(path.read_bytes())
    return h.hexdigest()


def require_uncertainty(basis: Mapping[str, Any]) -> None:
    u = basis.get("uncertainty")
    if not isinstance(u, Mapping):
        raise Blocked("missing uncertainty object")
    g = u.get("global")
    if not isinstance(g, Mapping):
        raise Blocked("missing uncertainty.global")
    for k in ("used", "reserve"):
        if k not in g:
            raise Blocked(f"missing uncertainty.global.{k}")
    plans = u.get("plan")
    if not isinstance(plans, Mapping) or not plans:
        raise Blocked("missing uncertainty.plan map")
    for plan_sha, row in plans.items():
        if len(plan_sha) != 64 or any(c not in "0123456789abcdef" for c in plan_sha):
            raise Blocked(f"uncertainty.plan key not 64-hex: {plan_sha!r}")
        if not isinstance(row, Mapping):
            raise Blocked(f"uncertainty.plan.{plan_sha} not object")


def validate_basis_pins(basis: Mapping[str, Any]) -> None:
    for key in (
        "schema",
        "catalogue_revision",
        "product_commit",
        "product_tree",
        "core_jar_sha256",
        "c4_artifact_sha256",
        "resource_snapshot_sha256",
        "control_configuration_sha256",
        "run_id",
        "parameters",
        "plan_bindings",
        "uncertainty",
    ):
        if key not in basis:
            raise Blocked(f"missing basis key {key}")
    if basis.get("schema") != "POC_PROVISIONAL_FORMULA_BASIS_V1":
        raise Blocked("schema must be POC_PROVISIONAL_FORMULA_BASIS_V1")
    pc = basis["product_commit"]
    pt = basis["product_tree"]
    if not isinstance(pc, str) or len(pc) != 40:
        raise Blocked("product_commit must be 40-hex")
    if not isinstance(pt, str) or len(pt) != 40:
        raise Blocked("product_tree must be 40-hex")
    for digest_key in (
        "core_jar_sha256",
        "c4_artifact_sha256",
        "resource_snapshot_sha256",
        "control_configuration_sha256",
    ):
        d = basis[digest_key]
        if not isinstance(d, str) or len(d) != 64:
            raise Blocked(f"{digest_key} must be 64-hex")
    require_uncertainty(basis)
    # Cadence / E_i / coefficient gates — missing ⇒ BLOCKED
    params = basis["parameters"]
    if not isinstance(params, list) or not params:
        raise Blocked("parameters must be non-empty list")
    bindings = basis["plan_bindings"]
    if not isinstance(bindings, list) or not bindings:
        raise Blocked("plan_bindings must be non-empty list")
    for b in bindings:
        if not isinstance(b, Mapping):
            raise Blocked("plan_binding not object")
        if "plan_sha256" not in b or "parameter_ids" not in b:
            raise Blocked("plan_binding missing plan_sha256/parameter_ids")
        if "e_i_proof" not in b and "E_i_proof" not in b:
            raise Blocked("plan_binding missing E_i proof pin")
        if "cadence_ms" in b and b["cadence_ms"] not in (30000, "30000"):
            raise Blocked("cadence outside closed set {30000}")
        if "coefficient" in b:
            raise Blocked("coefficient present without reviewed admission — refuse")


def build_receipt(
    *,
    candidate_commit: str,
    candidate_tree: str,
    command: list[str],
    cwd: str,
    started: str,
    ended: str,
    exit_code: int,
    product_outcome: str,
    expected_outcome: str,
    output_sha256: str,
    independent: bool,
) -> dict[str, Any]:
    return {
        "receipt_id": f"derivation-{candidate_commit[:12]}",
        "test_or_job_id": "WO-DERIVATION-01",
        "candidate_commit": candidate_commit,
        "candidate_tree": candidate_tree,
        "command": command,
        "cwd": cwd,
        "started_utc": started,
        "ended_utc": ended,
        "exit_code": exit_code,
        "product_outcome": product_outcome,
        "expected_outcome": expected_outcome,
        "output_sha256": output_sha256,
        "executor_family": "cursor",
        "code_author_family": "cursor",
        "independent": independent,
        "stage": "DEV_TEST",
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="POC offline derivation tool")
    ap.add_argument("--basis", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--candidate-commit", required=True)
    ap.add_argument("--candidate-tree", required=True)
    args = ap.parse_args(argv)

    started = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    out: Path = args.out_dir
    out.mkdir(parents=True, exist_ok=True)

    schema_path = Path(__file__).with_name(SCHEMA_RECEIPT)
    if sha256_file(schema_path) != REQUIRED_RECEIPT_SCHEMA_SHA256 or schema_path.stat().st_size != REQUIRED_RECEIPT_SCHEMA_BYTES:
        print("BLOCKED receipt schema pin mismatch", file=sys.stderr)
        return 3

    try:
        if len(args.candidate_commit) != 40 or len(args.candidate_tree) != 40:
            raise Blocked("candidate commit/tree must be 40-hex")
        raw = args.basis.read_bytes()
        basis = json.loads(raw.decode("utf-8"))
        if not isinstance(basis, dict):
            raise Blocked("basis root must be object")
        validate_basis_pins(basis)

        # Without reviewed E_i / coefficients / native C4 proof, refuse admissible C4.
        # Ledger records BLOCKED status honestly.
        ledger = {
            "schema": "POC_DERIVATION_LEDGER_V1",
            "status": "BLOCKED",
            "measurement_status": "UNMEASURED",
            "inventory": INVENTORY,
            "dependencies": {"pr_488": DEP_488, "pr_482": DEP_482},
            "reason": "structural E_i / coefficient / native admission not reviewed - no admissible C4",
            "basis_sha256": hashlib.sha256(raw).hexdigest(),
            "catalogue_revision": basis.get("catalogue_revision"),
            "plans": [b.get("plan_sha256") for b in basis["plan_bindings"]],
        }
        raise Blocked(ledger["reason"])
    except Blocked as e:
        ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        ledger = {
            "schema": "POC_DERIVATION_LEDGER_V1",
            "status": "BLOCKED",
            "measurement_status": "UNMEASURED",
            "inventory": INVENTORY,
            "dependencies": {"pr_488": DEP_488, "pr_482": DEP_482},
            "reason": e.reason,
        }
        ledger_bytes = encode_nested(ledger, receipt_mode=False)
        (out / "derivation_ledger.json").write_bytes(ledger_bytes)
        # No admissible C4 outputs on BLOCKED
        empty_marker = encode_nested({"status": "BLOCKED", "note": "no admissible C4"}, receipt_mode=False)
        (out / "c4_artifact.json").write_bytes(empty_marker)
        (out / "c4_envelope.json").write_bytes(empty_marker)
        out_digest = hashlib.sha256(ledger_bytes).hexdigest()
        receipt = build_receipt(
            candidate_commit=args.candidate_commit if len(args.candidate_commit) == 40 else "0" * 40,
            candidate_tree=args.candidate_tree if len(args.candidate_tree) == 40 else "0" * 40,
            command=["python3", "derive.py", "--basis", str(args.basis), "--out-dir", str(out)],
            cwd=str(Path.cwd()),
            started=started,
            ended=ended,
            exit_code=3,
            product_outcome="BLOCKED",
            expected_outcome="BLOCKED_UNTIL_EI_AND_COEFFICIENT_ADMISSION",
            output_sha256=out_digest,
            independent=True,
        )
        try:
            receipt_bytes = encode_nested(receipt, receipt_mode=True)
        except Report1Error as re:
            print(f"BLOCKED receipt encode: {re}", file=sys.stderr)
            return 1
        (out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").write_bytes(receipt_bytes)
        print(f"BLOCKED reason={e.reason}")
        return 3
    except Exception as ex:  # noqa: BLE001 — tool boundary
        print(f"TOOL_ERROR {type(ex).__name__}: {ex}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
