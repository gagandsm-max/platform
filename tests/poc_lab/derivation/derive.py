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
HEX40 = set("0123456789abcdef")
HEX64 = HEX40


class Blocked(Exception):
    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    h.update(path.read_bytes())
    return h.hexdigest()


def require_hex(value: Any, n: int, name: str) -> str:
    if not isinstance(value, str) or len(value) != n:
        raise Blocked(f"{name} must be {n}-hex")
    alphabet = HEX40 if n == 40 else HEX64
    if any(c not in alphabet for c in value):
        raise Blocked(f"{name} must be lowercase hex length {n}")
    return value


def require_nonneg_decimal_string(value: Any, name: str) -> None:
    if not isinstance(value, str):
        raise Blocked(f"{name} must be exact decimal string")
    if value == "":
        raise Blocked(f"{name} empty")
    # nonnegative decimal: 0 | [1-9][0-9]* (optional fraction without trailing zeros required by REPORT-1 elsewhere)
    import re

    if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.[0-9]+)?", value):
        raise Blocked(f"{name} not a nonnegative decimal string: {value!r}")


def require_uncertainty(basis: Mapping[str, Any], plan_shas: set[str]) -> None:
    u = basis.get("uncertainty")
    if not isinstance(u, Mapping):
        raise Blocked("missing uncertainty object")
    g = u.get("global")
    if not isinstance(g, Mapping):
        raise Blocked("missing uncertainty.global")
    for k in ("used", "reserve"):
        if k not in g:
            raise Blocked(f"missing uncertainty.global.{k}")
        require_nonneg_decimal_string(g[k], f"uncertainty.global.{k}")
    plans = u.get("plan")
    if not isinstance(plans, Mapping) or not plans:
        raise Blocked("missing uncertainty.plan map")
    for plan_sha, row in plans.items():
        require_hex(plan_sha, 64, "uncertainty.plan key")
        if not isinstance(row, Mapping):
            raise Blocked(f"uncertainty.plan.{plan_sha} not object")
    missing = plan_shas - set(plans.keys())
    if missing:
        raise Blocked(f"uncertainty.plan missing bindings: {sorted(missing)[:3]}")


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
    require_hex(basis["product_commit"], 40, "product_commit")
    require_hex(basis["product_tree"], 40, "product_tree")
    for digest_key in (
        "core_jar_sha256",
        "c4_artifact_sha256",
        "resource_snapshot_sha256",
        "control_configuration_sha256",
    ):
        require_hex(basis[digest_key], 64, digest_key)
    params = basis["parameters"]
    if not isinstance(params, list) or not params:
        raise Blocked("parameters must be non-empty list")
    bindings = basis["plan_bindings"]
    if not isinstance(bindings, list) or not bindings:
        raise Blocked("plan_bindings must be non-empty list")
    plan_shas: set[str] = set()
    for b in bindings:
        if not isinstance(b, Mapping):
            raise Blocked("plan_binding not object")
        if "plan_sha256" not in b or "parameter_ids" not in b:
            raise Blocked("plan_binding missing plan_sha256/parameter_ids")
        require_hex(b["plan_sha256"], 64, "plan_binding.plan_sha256")
        plan_shas.add(b["plan_sha256"])
        if "e_i_proof" not in b and "E_i_proof" not in b:
            raise Blocked("plan_binding missing E_i proof pin")
        if "cadence_ms" not in b:
            raise Blocked("plan_binding missing cadence_ms")
        if b["cadence_ms"] not in (30000, "30000"):
            raise Blocked("cadence outside closed set {30000}")
        if "coefficient" in b:
            raise Blocked("coefficient present without reviewed admission — refuse")
    require_uncertainty(basis, plan_shas)


def load_basis_json(path: Path) -> tuple[bytes, dict[str, Any]]:
    """Decode basis bytes; wrap decode errors as Report1Error (#488 Note 2)."""
    try:
        raw = path.read_bytes()
    except OSError as e:
        raise Report1Error(f"basis read failed: {e}") from e
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as e:
        raise Report1Error(f"basis not utf-8: {e}") from e
    try:
        basis = json.loads(text)
    except json.JSONDecodeError as e:
        raise Report1Error(f"basis JSON decode failed: {e}") from e
    if not isinstance(basis, dict):
        raise Blocked("basis root must be object")
    return raw, basis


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
    executor_family: str,
    code_author_family: str,
) -> dict[str, Any]:
    independent = executor_family != code_author_family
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
        "executor_family": executor_family,
        "code_author_family": code_author_family,
        "independent": independent,
        "stage": "DEV_TEST",
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="POC offline derivation tool")
    ap.add_argument("--basis", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--candidate-commit", required=True)
    ap.add_argument("--candidate-tree", required=True)
    ap.add_argument("--executor-family", default="cursor")
    ap.add_argument("--code-author-family", default="cursor")
    args = ap.parse_args(argv)

    started = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    out: Path = args.out_dir
    out.mkdir(parents=True, exist_ok=True)

    command = [
        "python3",
        "derive.py",
        "--basis",
        str(args.basis),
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

    schema_path = Path(__file__).with_name(SCHEMA_RECEIPT)
    if sha256_file(schema_path) != REQUIRED_RECEIPT_SCHEMA_SHA256 or schema_path.stat().st_size != REQUIRED_RECEIPT_SCHEMA_BYTES:
        print("BLOCKED receipt schema pin mismatch", file=sys.stderr)
        return 3

    ledger_meta: dict[str, Any] = {
        "schema": "POC_DERIVATION_LEDGER_V1",
        "status": "BLOCKED",
        "measurement_status": "UNMEASURED",
        "inventory": INVENTORY,
        "dependencies": {"pr_488": DEP_488, "pr_482": DEP_482},
    }

    try:
        require_hex(args.candidate_commit, 40, "candidate_commit")
        require_hex(args.candidate_tree, 40, "candidate_tree")
        raw, basis = load_basis_json(args.basis)
        validate_basis_pins(basis)

        # Probe vendor_c4 import path (must not ModuleNotFoundError on monitor_contract).
        try:
            from vendor_c4 import canonical as _c4  # noqa: F401
        except Exception as ie:  # noqa: BLE001
            raise Blocked(f"vendor_c4 import failed: {type(ie).__name__}: {ie}") from ie

        # Without reviewed E_i / coefficients / native C4 proof, refuse admissible C4.
        ledger_meta.update(
            {
                "reason": "structural E_i / coefficient / native admission not reviewed - no admissible C4",
                "basis_sha256": hashlib.sha256(raw).hexdigest(),
                "catalogue_revision": basis.get("catalogue_revision"),
                "plans": [b.get("plan_sha256") for b in basis["plan_bindings"]],
            }
        )
        raise Blocked(ledger_meta["reason"])
    except Report1Error as re:
        print(f"BLOCKED report1: {re}", file=sys.stderr)
        ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        ledger = {**ledger_meta, "reason": f"Report1Error: {re}"}
        return _write_blocked(out, ledger, args, command, started, ended)
    except Blocked as e:
        ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        ledger = {**ledger_meta, "reason": e.reason}
        # Preserve basis_sha256 / catalogue_revision / plans when already computed.
        return _write_blocked(out, ledger, args, command, started, ended)
    except Exception as ex:  # noqa: BLE001 — tool boundary
        print(f"TOOL_ERROR {type(ex).__name__}: {ex}", file=sys.stderr)
        return 1


def _write_blocked(
    out: Path,
    ledger: dict[str, Any],
    args: argparse.Namespace,
    command: list[str],
    started: str,
    ended: str,
) -> int:
    ledger_bytes = encode_nested(ledger, receipt_mode=False)
    (out / "derivation_ledger.json").write_bytes(ledger_bytes)
    empty_marker = encode_nested({"status": "BLOCKED", "note": "no admissible C4"}, receipt_mode=False)
    (out / "c4_artifact.json").write_bytes(empty_marker)
    (out / "c4_envelope.json").write_bytes(empty_marker)
    out_digest = hashlib.sha256(ledger_bytes).hexdigest()
    receipt = build_receipt(
        candidate_commit=args.candidate_commit if len(args.candidate_commit) == 40 else "0" * 40,
        candidate_tree=args.candidate_tree if len(args.candidate_tree) == 40 else "0" * 40,
        command=command,
        cwd=str(Path.cwd()),
        started=started,
        ended=ended,
        exit_code=3,
        product_outcome="BLOCKED",
        expected_outcome="BLOCKED_UNTIL_EI_AND_COEFFICIENT_ADMISSION",
        output_sha256=out_digest,
        executor_family=args.executor_family,
        code_author_family=args.code_author_family,
    )
    try:
        receipt_bytes = encode_nested(receipt, receipt_mode=True)
    except Report1Error as re:
        print(f"BLOCKED receipt encode: {re}", file=sys.stderr)
        return 1
    (out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").write_bytes(receipt_bytes)
    print(f"BLOCKED reason={ledger.get('reason')}")
    return 3


if __name__ == "__main__":
    raise SystemExit(main())
