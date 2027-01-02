#!/usr/bin/env python3
"""Offline derivation tool (catalogue v2.1 §11) — POC / NOT_CERTIFIED.

Reads POC_PROVISIONAL_FORMULA_BASIS_V1; writes derivation_ledger.json,
c4_artifact.json, c4_envelope.json, POC_TOOL_EXECUTION_RECEIPT_V1.
Stdlib only. Missing/unpinned inputs → BLOCKED (never zero-fill).

TEST_ONLY dry-run (--test-only): computes catalogue §§3–7 + U-STRICT-1 exact
rationals, stamps every output "NOT ADMISSIBLE / TEST_ONLY", never writes a
governed C4 artifact. Governed mode (default) stays exit 3 BLOCKED until the
structural E_i proof is reviewed (Lead Note 38 §3.4).
"""
from __future__ import annotations

import argparse
import hashlib
import sys
from datetime import datetime, timezone
from fractions import Fraction
from pathlib import Path
from typing import Any, Mapping

from catalogue_math import (
    STAMP,
    b_core_i,
    c7_fixture_verdict,
    ceil9_str,
    codex_capacity_vectors,
    core_bytes_equal_bindings,
    lead_planning_capacity_vector,
    cpu_i,
    floor9_str,
    n_i,
    p_min_ms,
    parse_uncertainty_factor,
    plan_pwu,
    projected_u_strict1,
    q_i,
    route0_fs_compare,
    u_pair,
)
from nested_encode import encode_nested, format_rational_exact, json_loads_strict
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
    import re

    if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.[0-9]+)?", value):
        raise Blocked(f"{name} not a nonnegative decimal string: {value!r}")


def _require_uncertainty_factor(value: Any, name: str) -> None:
    """U-STRICT-1: pinned uncertainty multipliers must be exact decimal >= 1.2."""
    require_nonneg_decimal_string(value, name)
    try:
        parse_uncertainty_factor(value)
    except Report1Error as e:
        raise Blocked(f"{name} below approved minimum 1.2: {e}") from e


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
        _require_uncertainty_factor(g[k], f"uncertainty.global.{k}")
    plans = u.get("plan")
    if not isinstance(plans, Mapping) or not plans:
        raise Blocked("missing uncertainty.plan map")
    for plan_sha, row in plans.items():
        require_hex(plan_sha, 64, "uncertainty.plan key")
        if not isinstance(row, Mapping):
            raise Blocked(f"uncertainty.plan.{plan_sha} not object")
        # Per-plan multipliers when present must also meet the 1.2 floor.
        for k in ("used", "reserve", "u_e", "uncertainty_multiplier"):
            if k in row:
                _require_uncertainty_factor(row[k], f"uncertainty.plan.{plan_sha}.{k}")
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
            raise Blocked("coefficient present without reviewed admission - refuse")
    require_uncertainty(basis, plan_shas)


def load_basis_json(path: Path) -> tuple[bytes, dict[str, Any]]:
    """Decode basis bytes; wrap decode / duplicate-key errors as Report1Error."""
    try:
        raw = path.read_bytes()
    except OSError as e:
        raise Report1Error(f"basis read failed: {e}") from e
    try:
        basis = json_loads_strict(raw)
    except Report1Error as e:
        raise Report1Error(f"basis decode failed: {e}") from e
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


def _s(v: Any) -> str:
    """REPORT-1 non-receipt mode requires string quantities."""
    if isinstance(v, bool):
        return "true" if v else "false"
    return str(v)


def run_test_only_arithmetic() -> dict[str, Any]:
    """Exact-rational §§3–7 + U-STRICT-1 dry-run (NOT ADMISSIBLE / TEST_ONLY)."""
    vectors = codex_capacity_vectors()
    if not all(v["match"] for v in vectors):
        raise Blocked("TEST_ONLY vector mismatch against Codex 7764884234")
    planning = lead_planning_capacity_vector()
    if planning["binding_count"] != 108:
        raise Blocked("TEST_ONLY planning vector binding_count mismatch")
    if planning["walk_e_bytes"] != 16384 + 347 or planning["get_icmp_e_bytes"] != 3072 + 347:
        raise Blocked("TEST_ONLY planning vector E_i mismatch")
    if not planning.get("match") or planning["core_bytes_total"] != 197_308_868_232:
        raise Blocked("TEST_ONLY planning vector mismatch against Lead Note 40")

    # §3 cadence fixtures
    pm = p_min_ms(30000)
    n_core = n_i(604800000, pm)
    n_spool = n_i(240000, pm)
    n_w = n_i(30000, pm)

    # §4/§5 symbolic TEST_ONLY coefficients (explicitly UNMEASURED; not admission).
    # Catalogue C5 complementary pair + A-once + ceil9/floor9 boundaries.
    k_req = Fraction(1, 1)
    k_byte = Fraction(1, 1)
    k_result = Fraction(1, 1)
    q_icmp = q_i(r_i=5, kind="ICMP")
    q_get = q_i(o_i=10, kind="GET")
    q_walk = q_i(o_i=2, w_i=4, kind="WALK")
    # A=2 once: CPU = A*(Q*k_req + E*k_byte + r*k_result); must not multiply A again.
    cpu_a_once = cpu_i(a=2, q=q_walk, e_i=100, r_i=5, k_req=k_req, k_byte=k_byte, k_result=k_result)
    b_cpu = Fraction(10, 1)
    b_mem = Fraction(10, 1)
    # Complementary monitors (.9,.1)+(.1,.9) => joint plan U=1 (not scalar 1.8).
    c_comp = Fraction(9, 1) + Fraction(1, 1)
    m_comp = Fraction(1, 1) + Fraction(9, 1)
    u_joint = u_pair(c_comp, m_comp, b_cpu, b_mem)
    pwu_joint = plan_pwu(c_comp, m_comp, b_cpu, b_mem)
    u_plan_a = u_pair(Fraction(9, 1), Fraction(1, 1), b_cpu, b_mem)
    u_plan_b = u_pair(Fraction(1, 1), Fraction(9, 1), b_cpu, b_mem)
    pwu_a = plan_pwu(Fraction(9, 1), Fraction(1, 1), b_cpu, b_mem)
    pwu_b = plan_pwu(Fraction(1, 1), Fraction(9, 1), b_cpu, b_mem)
    separate_plan_scalar_sum = pwu_a + pwu_b
    ceil9_one_third = ceil9_str(Fraction(1, 3))
    floor9_nine_tenths = floor9_str(Fraction(9, 10))
    ceil9_nine_tenths = ceil9_str(Fraction(9, 10))

    # U-STRICT-1 fixtures (amendment 7736851861 §4): used10/reserve5/bindingMax3
    # binding1.5/global1.2 => projected23; approved global1.5 =>28
    u12 = projected_u_strict1(
        used=10,
        reserve=5,
        binding_core_max=[3],
        binding_sensor_max=[0],
        u_used=Fraction(6, 5),
        u_reserve=Fraction(6, 5),
        u_bindings=[Fraction(3, 2)],
    )
    u15 = projected_u_strict1(
        used=10,
        reserve=5,
        binding_core_max=[3],
        binding_sensor_max=[0],
        u_used=Fraction(3, 2),
        u_reserve=Fraction(3, 2),
        u_bindings=[Fraction(3, 2)],
    )

    # §7 C7 fixtures
    c7 = {
        "799": c7_fixture_verdict(1000, 799),
        "800": c7_fixture_verdict(1000, 800),
        "801": c7_fixture_verdict(1000, 801),
    }

    # Illustrative single-envelope B_core for E=limit+347 at L=65536
    sample = core_bytes_equal_bindings(e_bytes=65883, binding_count=108)
    route0 = route0_fs_compare(capacity_bytes=1000, projected_bytes=799)

    # Independent expected intermediates (failing-first: mismatch => Blocked).
    if q_icmp != 5 or q_get != 10 or q_walk != 10:
        raise Blocked("TEST_ONLY Q_i mismatch against catalogue §4")
    if cpu_a_once != Fraction(230, 1):
        raise Blocked("TEST_ONLY CPU_i A-once mismatch against catalogue §4")
    if u_joint != Fraction(1, 1) or pwu_joint != Fraction(1, 1):
        raise Blocked("TEST_ONLY joint complementary U/plan_PWU mismatch (want 1)")
    if separate_plan_scalar_sum != Fraction(18, 10) and separate_plan_scalar_sum != Fraction(9, 5):
        raise Blocked("TEST_ONLY separate-plan scalar sum mismatch (want 1.8)")
    if c7 != {"799": "PASS", "800": "DENY", "801": "DENY"}:
        raise Blocked("TEST_ONLY C7 fixture mismatch")
    if u12["projected_bytes"] != 23 or u15["projected_bytes"] != 28:
        raise Blocked("TEST_ONLY U-STRICT-1 projected mismatch")

    return {
        "schema": "POC_DERIVATION_TEST_ONLY_V1",
        "stamp": STAMP,
        "admissible": "false",
        "measurement_status": "UNMEASURED",
        "inventory": INVENTORY,
        "dependencies": {"pr_488": DEP_488, "pr_482": DEP_482},
        "section3": {
            "p_min_ms": _s(pm),
            "n_core_7d": _s(n_core),
            "n_spool": _s(n_spool),
            "n_w": _s(n_w),
            "format_rational_1_2": format_rational_exact(6, 5),
        },
        "section4_5": {
            "symbolic_coefficients": "TEST_ONLY_UNMEASURED",
            "q_icmp_r5": _s(q_icmp),
            "q_get_o10": _s(q_get),
            "q_walk_o2_w4": _s(q_walk),
            "cpu_a2_walk_e100_r5": format_rational_exact(cpu_a_once.numerator, cpu_a_once.denominator),
            "a_once_note": "A applied once inside CPU_i; not multiplied again",
            "b_cpu": format_rational_exact(b_cpu.numerator, b_cpu.denominator),
            "b_mem": format_rational_exact(b_mem.numerator, b_mem.denominator),
            "u_plan_a_0_9": format_rational_exact(u_plan_a.numerator, u_plan_a.denominator),
            "u_plan_b_0_9": format_rational_exact(u_plan_b.numerator, u_plan_b.denominator),
            "u_joint_complementary": format_rational_exact(u_joint.numerator, u_joint.denominator),
            "plan_pwu_joint": format_rational_exact(pwu_joint.numerator, pwu_joint.denominator),
            "plan_pwu_separate_sum": format_rational_exact(
                separate_plan_scalar_sum.numerator, separate_plan_scalar_sum.denominator
            ),
            "ceil9_1_over_3": ceil9_one_third,
            "ceil9_9_over_10": ceil9_nine_tenths,
            "floor9_9_over_10": floor9_nine_tenths,
            "note": "symbolic TEST_ONLY Q/CPU/U/plan_PWU via shared helpers; coefficients UNMEASURED; no admission",
        },
        "section6": {
            "b_core_E65883": _s(b_core_i(65883)),
            "codex_capacity_vectors": [
                {
                    "case": _s(v["case"]),
                    "e_bytes": _s(v["e_bytes"]),
                    "b_core_bytes": _s(v["b_core_bytes"]),
                    "per_binding_charge_bytes": _s(v["per_binding_charge_bytes"]),
                    "core_bytes_total": _s(v["core_bytes_total"]),
                    "expected_core_bytes": _s(v["expected_core_bytes"]),
                    "match": "true" if v["match"] else "false",
                }
                for v in vectors
            ],
            "sample_total": _s(sample["core_bytes_total"]),
            "lead_planning_capacity_vector": {
                "stamp": STAMP,
                "case": _s(planning["case"]),
                "walk_limit_bytes": _s(planning["walk_limit_bytes"]),
                "get_icmp_limit_bytes": _s(planning["get_icmp_limit_bytes"]),
                "walk_e_bytes": _s(planning["walk_e_bytes"]),
                "get_icmp_e_bytes": _s(planning["get_icmp_e_bytes"]),
                "walk_bindings": _s(planning["walk_bindings"]),
                "get_icmp_bindings": _s(planning["get_icmp_bindings"]),
                "binding_count": _s(planning["binding_count"]),
                "core_bytes_total": _s(planning["core_bytes_total"]),
                "expected_core_bytes": _s(planning["expected_core_bytes"]),
                "match": "true" if planning["match"] else "false",
                "groups": [
                    {
                        "binding_count": _s(g["binding_count"]),
                        "e_bytes": _s(g["e_bytes"]),
                        "b_core_bytes": _s(g["b_core_bytes"]),
                        "per_binding_charge_bytes": _s(g["per_binding_charge_bytes"]),
                        "group_core_bytes": _s(g["group_core_bytes"]),
                    }
                    for g in planning["groups"]  # type: ignore[union-attr]
                ],
            },
        },
        "u_strict_1": {
            "binding_1_5_global_1_2_projected": _s(u12["projected_bytes"]),
            "binding_1_5_global_1_5_projected": _s(u15["projected_bytes"]),
            "used_uncertainty_multiplier_1_2": _s(u12["used_uncertainty_multiplier"]),
            "used_uncertainty_multiplier_1_5": _s(u15["used_uncertainty_multiplier"]),
        },
        "section7_c7": c7,
        "route0_example": {
            "stamp": STAMP,
            "capacity_bytes": _s(route0["capacity_bytes"]),
            "projected_bytes": _s(route0["projected_bytes"]),
            "comparison_left_bytes": _s(route0["comparison_left_bytes"]),
            "comparison_right_bytes": _s(route0["comparison_right_bytes"]),
            "result": _s(route0["result"]),
        },
        "governed_promotion": "BLOCKED_UNTIL_STRUCTURAL_EI_REVIEWED",
    }


def _write_test_only(
    out: Path,
    ledger: dict[str, Any],
    args: argparse.Namespace,
    command: list[str],
    started: str,
    ended: str,
) -> int:
    """Write TEST_ONLY dry-run outputs; never emit a governed C4 artifact."""
    ledger_bytes = encode_nested(ledger, receipt_mode=False)
    (out / "derivation_ledger.json").write_bytes(ledger_bytes)
    # Explicit non-governed marker files (not admissible C4).
    marker = encode_nested(
        {
            "status": "TEST_ONLY",
            "stamp": STAMP,
            "note": "dry-run only; no governed C4 artifact written",
        },
        receipt_mode=False,
    )
    (out / "test_only_marker.json").write_bytes(marker)
    # Refuse governed artifact names for TEST_ONLY success path.
    if (out / "c4_artifact.json").exists() or (out / "c4_envelope.json").exists():
        print("TOOL_ERROR governed C4 path present in TEST_ONLY", file=sys.stderr)
        return 1
    out_digest = hashlib.sha256(ledger_bytes).hexdigest()
    receipt = build_receipt(
        candidate_commit=args.candidate_commit,
        candidate_tree=args.candidate_tree,
        command=command,
        cwd=str(Path.cwd()),
        started=started,
        ended=ended,
        exit_code=0,
        product_outcome="PASS",
        expected_outcome="TEST_ONLY_DRY_RUN_NOT_ADMISSIBLE",
        output_sha256=out_digest,
        executor_family=args.executor_family,
        code_author_family=args.code_author_family,
    )
    receipt_bytes = encode_nested(receipt, receipt_mode=True)
    (out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").write_bytes(receipt_bytes)
    print(f"TEST_ONLY ok stamp={STAMP} ledger_sha256={out_digest}")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="POC offline derivation tool")
    ap.add_argument("--basis", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--candidate-commit", required=True)
    ap.add_argument("--candidate-tree", required=True)
    ap.add_argument("--executor-family", default="cursor")
    ap.add_argument("--code-author-family", default="cursor")
    ap.add_argument(
        "--test-only",
        action="store_true",
        help="TEST_ONLY dry-run: compute §§3–7 + U-STRICT-1; stamp NOT ADMISSIBLE; no governed C4",
    )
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
    if args.test_only:
        command.append("--test-only")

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
            from nested_encode import format_rational_exact as _fre

            _ = _fre(6, 5)  # prove exact-rational path wired
            _ = getattr(_c4, "STATUS_REJECT", None)
        except Exception as ie:  # noqa: BLE001
            raise Blocked(f"vendor_c4 import failed: {type(ie).__name__}: {ie}") from ie

        if args.test_only:
            arith = run_test_only_arithmetic()
            arith["basis_sha256"] = hashlib.sha256(raw).hexdigest()
            arith["catalogue_revision"] = basis.get("catalogue_revision")
            arith["plans"] = [b.get("plan_sha256") for b in basis["plan_bindings"]]
            ended = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            return _write_test_only(out, arith, args, command, started, ended)

        # Governed mode: refuse admissible C4 until structural E_i / coefficients reviewed.
        ledger_meta.update(
            {
                "reason": "structural E_i / coefficient / native admission not reviewed - no admissible C4",
                "basis_sha256": hashlib.sha256(raw).hexdigest(),
                "catalogue_revision": basis.get("catalogue_revision"),
                "plans": [b.get("plan_sha256") for b in basis["plan_bindings"]],
                "note": "use --test-only for NOT ADMISSIBLE dry-run arithmetic",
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
