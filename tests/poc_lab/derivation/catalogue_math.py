"""Catalogue v2.1 §§3–7 + U-STRICT-1 exact-rational arithmetic — POC / NOT_CERTIFIED.

TEST_ONLY / NOT ADMISSIBLE. Integer and Fraction only; no float intermediates.
Governed promotion remains BLOCKED until structural E_i proof is reviewed.
"""
from __future__ import annotations

from fractions import Fraction
from typing import Iterable, Mapping, Sequence

from nested_encode import format_rational_exact
from vendor_report1.report1 import Report1Error, ceil_div, ceil9, ceil_ratio, floor9, parse_decimal_string

# Catalogue closed constants (illustrative planning pins — not measured admission).
DEFAULT_P_MS = 30000
DEFAULT_H_CORE_MS = 604800000
DEFAULT_H_SPOOL_MS = 240000
DEFAULT_W_MS = 30000
DEFAULT_BLOCK = 4096
DEFAULT_F_CORE = 4
DEFAULT_H_TIMES_R = 8192
DEFAULT_FRAMING_SUBTOTAL = 347  # illustrative E = limit + 347 (not a proof)
MIN_UNCERTAINTY = Fraction(6, 5)  # 1.2
U_STRICT_LABEL = "U-STRICT-1"
STAMP = "NOT ADMISSIBLE / TEST_ONLY"


def p_min_ms(p_i: int) -> int:
    """§3: p_min = floor(90*p_i/100), at least 1 ms."""
    if p_i < 1:
        raise Report1Error("p_i must be >= 1")
    pm = (90 * p_i) // 100
    if pm < 1:
        raise Report1Error("p_min must be >= 1")
    return pm


def n_i(h_ms: int, p_min: int) -> int:
    """§3: N_i(H) = ceil(H/p_min)+1."""
    if h_ms < 0 or p_min < 1:
        raise Report1Error("invalid H or p_min")
    return ceil_div(h_ms, p_min) + 1


def q_i(*, o_i: int | None = None, w_i: int | None = None, r_i: int | None = None, kind: str) -> int:
    """§4 sample count Q_i by monitor class."""
    k = kind.upper()
    if k == "ICMP":
        if r_i is None or r_i < 0:
            raise Report1Error("ICMP Q_i requires r_i")
        return r_i
    if k in ("GET", "GETNEXT"):
        if o_i is None or o_i < 0:
            raise Report1Error("GET/GETNEXT Q_i requires o_i")
        return o_i
    if k in ("GETBULK", "WALK", "BULKWALK"):
        if o_i is None or w_i is None or o_i < 0 or w_i < 0:
            raise Report1Error("WALK-class Q_i requires o_i and w_i")
        return o_i * (w_i + 1)
    raise Report1Error(f"unknown monitor kind {kind!r}")


def cpu_i(*, a: int, q: int, e_i: int, r_i: int, k_req: Fraction, k_byte: Fraction, k_result: Fraction) -> Fraction:
    """§4: CPU_i = A*(Q_i*k_req + E_i*k_byte + r_i*k_result)."""
    if a < 1:
        raise Report1Error("A must be >= 1")
    for name, k in (("k_req", k_req), ("k_byte", k_byte), ("k_result", k_result)):
        if k <= 0:
            raise Report1Error(f"{name} must be positive")
    return Fraction(a) * (Fraction(q) * k_req + Fraction(e_i) * k_byte + Fraction(r_i) * k_result)


def u_pair(c: Fraction, m: Fraction, b_cpu: Fraction, b_mem: Fraction) -> Fraction:
    """§5: U(c,m)=max(c/B_cpu, m/B_mem)."""
    if b_cpu <= 0 or b_mem <= 0:
        raise Report1Error("B_cpu/B_mem must be positive")
    return max(c / b_cpu, m / b_mem)


def plan_pwu(c_e: Fraction, m_e: Fraction, b_cpu: Fraction, b_mem: Fraction) -> Fraction:
    """§5: plan_PWU = ceil9(U(c_e,m_e))."""
    return ceil9(u_pair(c_e, m_e, b_cpu, b_mem))


def ceil_to_block(n: int, block: int = DEFAULT_BLOCK) -> int:
    """§6: round byte count up to actual block size."""
    if n < 0 or block < 1:
        raise Report1Error("invalid n/block")
    return ceil_div(n, block) * block


def b_core_i(
    e_i: int,
    *,
    f_core: int = DEFAULT_F_CORE,
    h_times_r: int = DEFAULT_H_TIMES_R,
    block: int = DEFAULT_BLOCK,
) -> int:
    """§6: B_core_i = ceil_to_block(f_core*E_i + h*r)."""
    if e_i < 0 or f_core < 1 or h_times_r < 0:
        raise Report1Error("invalid B_core inputs")
    return ceil_to_block(f_core * e_i + h_times_r, block)


def t_i_base64_payload(e_i: int, m_record_i: int) -> int:
    """§6 E-TRANSPORT-1: T_i = 4*ceil(E_i/3) + M_record_i."""
    if e_i < 0 or m_record_i < 0:
        raise Report1Error("invalid T_i inputs")
    return 4 * ceil_div(e_i, 3) + m_record_i


def effective_uncertainty(factors: Iterable[Fraction]) -> Fraction:
    """U-STRICT-1: effective factor = max(1.2, all stricter applicable factors)."""
    eff = MIN_UNCERTAINTY
    for f in factors:
        if f < MIN_UNCERTAINTY:
            raise Report1Error("uncertainty factor below approved minimum 1.2")
        if f > eff:
            eff = f
    return eff


def binding_charge_bytes(max_bytes: int, u_e: Fraction) -> int:
    """§10/U-STRICT-1: charge_bytes = ceil(max_bytes * u_e); apply factor once."""
    if max_bytes < 0:
        raise Report1Error("max_bytes must be nonnegative")
    if u_e < MIN_UNCERTAINTY:
        raise Report1Error("u_e below 1.2")
    return ceil_ratio(Fraction(max_bytes) * u_e)


def core_bytes_equal_bindings(
    *,
    e_bytes: int,
    binding_count: int,
    a: int = 1,
    p_ms: int = DEFAULT_P_MS,
    h_core_ms: int = DEFAULT_H_CORE_MS,
    f_core: int = DEFAULT_F_CORE,
    h_times_r: int = DEFAULT_H_TIMES_R,
    block: int = DEFAULT_BLOCK,
    u_e: Fraction = MIN_UNCERTAINTY,
) -> dict[str, object]:
    """§3+§6 per-binding Core charge sum (catalogue rounding, not aggregate-once).

    core_bytes = sum_i A * N_i(H_core) * B_core_i, then each binding charged with
    ceil(A*N*B*u_e) and summed (Codex 7764884234 exact catalogue sum).
    """
    if binding_count < 1:
        raise Report1Error("binding_count must be >= 1")
    pm = p_min_ms(p_ms)
    n_core = n_i(h_core_ms, pm)
    b = b_core_i(e_bytes, f_core=f_core, h_times_r=h_times_r, block=block)
    # Per-binding: ceil(A * N_core * B * u_e)
    per = ceil_ratio(Fraction(a * n_core * b) * u_e)
    total = binding_count * per
    return {
        "stamp": STAMP,
        "p_min_ms": pm,
        "n_core": n_core,
        "b_core_bytes": b,
        "e_bytes": e_bytes,
        "per_binding_charge_bytes": per,
        "binding_count": binding_count,
        "core_bytes_total": total,
        "u_e": format_rational_exact(u_e.numerator, u_e.denominator),
        "formula_revision": "catalogue_v2.1_sections_3_6_plus_U-STRICT-1",
    }


def projected_u_strict1(
    *,
    used: int,
    reserve: int,
    binding_core_max: Sequence[int],
    binding_sensor_max: Sequence[int],
    u_used: Fraction,
    u_reserve: Fraction,
    u_bindings: Sequence[Fraction],
) -> dict[str, object]:
    """U-STRICT-1 projected = ceil(u_used*used + SUM(ceil(u_e*CoreMax)+ceil(u_e*SensorMax)) + u_reserve*reserve)."""
    if len(binding_core_max) != len(binding_sensor_max) or len(binding_core_max) != len(u_bindings):
        raise Report1Error("binding arrays length mismatch")
    u_used_e = effective_uncertainty([u_used])
    u_reserve_e = effective_uncertainty([u_reserve])
    binding_sum = 0
    charges: list[dict[str, object]] = []
    for core_max, sensor_max, u_raw in zip(binding_core_max, binding_sensor_max, u_bindings):
        u_e = effective_uncertainty([u_raw])
        c_ch = binding_charge_bytes(core_max, u_e)
        s_ch = binding_charge_bytes(sensor_max, u_e)
        binding_sum += c_ch + s_ch
        charges.append(
            {
                "u_e": format_rational_exact(u_e.numerator, u_e.denominator),
                "core_charge_bytes": c_ch,
                "sensor_charge_bytes": s_ch,
            }
        )
    projected = ceil_ratio(u_used_e * Fraction(used) + Fraction(binding_sum) + u_reserve_e * Fraction(reserve))
    return {
        "stamp": STAMP,
        "u_strict_label": U_STRICT_LABEL,
        "used_uncertainty_multiplier": format_rational_exact(u_used_e.numerator, u_used_e.denominator),
        "reserve_uncertainty_multiplier": format_rational_exact(u_reserve_e.numerator, u_reserve_e.denominator),
        "binding_charges": charges,
        "projected_bytes": projected,
    }


def route0_fs_compare(*, capacity_bytes: int, projected_bytes: int) -> dict[str, object]:
    """§7 / REPORT-1: left=5*projected, right=4*capacity; PASS iff left < right."""
    if capacity_bytes <= 0 or projected_bytes < 0:
        raise Report1Error("invalid capacity/projected")
    left = 5 * projected_bytes
    right = 4 * capacity_bytes
    result = "PASS" if left < right else "DENY"
    return {
        "stamp": STAMP,
        "capacity_bytes": capacity_bytes,
        "projected_bytes": projected_bytes,
        "comparison_left_bytes": left,
        "comparison_right_bytes": right,
        "result": result,
    }


def c7_fixture_verdict(capacity_bytes: int, combined_demand_bytes: int) -> str:
    """§7 C7: capacity 1000 with demand 799/800/801 → PASS/DENY/DENY."""
    return route0_fs_compare(capacity_bytes=capacity_bytes, projected_bytes=combined_demand_bytes)["result"]  # type: ignore[return-value]


def codex_capacity_vectors() -> list[dict[str, object]]:
    """Codex independent check 7764884234 exact catalogue sums (per-binding rounding)."""
    cases = [
        ("L=65536", DEFAULT_FRAMING_SUBTOTAL + 65536, 796_722_639_732),
        ("L=32768", DEFAULT_FRAMING_SUBTOTAL + 32768, 416_198_393_856),
        ("L=16384", DEFAULT_FRAMING_SUBTOTAL + 16384, 225_936_270_972),
        ("sample_27_5_KiB", 28160, 356_741_480_448),
    ]
    out: list[dict[str, object]] = []
    for label, e, want in cases:
        row = core_bytes_equal_bindings(e_bytes=e, binding_count=108, a=1, u_e=MIN_UNCERTAINTY)
        row["case"] = label
        row["expected_core_bytes"] = want
        row["match"] = row["core_bytes_total"] == want
        out.append(row)
    return out


def core_bytes_binding_groups(
    groups: Sequence[tuple[int, int]],
    *,
    a: int = 1,
    p_ms: int = DEFAULT_P_MS,
    h_core_ms: int = DEFAULT_H_CORE_MS,
    f_core: int = DEFAULT_F_CORE,
    h_times_r: int = DEFAULT_H_TIMES_R,
    block: int = DEFAULT_BLOCK,
    u_e: Fraction = MIN_UNCERTAINTY,
) -> dict[str, object]:
    """Per-binding catalogue rounding for mixed (count, E_i) groups.

    Same rounding as core_bytes_equal_bindings: each binding charged
    ceil(A * N_core * B_core_i * u_e), then summed. TEST_ONLY only.
    """
    if not groups:
        raise Report1Error("binding groups required")
    pm = p_min_ms(p_ms)
    n_core = n_i(h_core_ms, pm)
    rows: list[dict[str, object]] = []
    total = 0
    binding_count = 0
    for count, e_bytes in groups:
        if count < 1:
            raise Report1Error("group binding_count must be >= 1")
        b = b_core_i(e_bytes, f_core=f_core, h_times_r=h_times_r, block=block)
        per = ceil_ratio(Fraction(a * n_core * b) * u_e)
        subtotal = count * per
        total += subtotal
        binding_count += count
        rows.append(
            {
                "binding_count": count,
                "e_bytes": e_bytes,
                "b_core_bytes": b,
                "per_binding_charge_bytes": per,
                "group_core_bytes": subtotal,
            }
        )
    return {
        "stamp": STAMP,
        "p_min_ms": pm,
        "n_core": n_core,
        "binding_count": binding_count,
        "groups": rows,
        "core_bytes_total": total,
        "u_e": format_rational_exact(u_e.numerator, u_e.denominator),
        "formula_revision": "catalogue_v2.1_sections_3_6_plus_U-STRICT-1",
    }


def lead_planning_capacity_vector() -> dict[str, object]:
    """TEST_ONLY Lead Note 39 planning limits: 88 walks L=16384 + 20 GET/ICMP L=3072.

    Per binding E = limit + 347. Not a ceiling, coefficient, or governed artifact.
    """
    walk_limit = 16384
    get_icmp_limit = 3072
    walk_e = walk_limit + DEFAULT_FRAMING_SUBTOTAL
    get_icmp_e = get_icmp_limit + DEFAULT_FRAMING_SUBTOTAL
    row = core_bytes_binding_groups(
        ((88, walk_e), (20, get_icmp_e)),
        a=1,
        u_e=MIN_UNCERTAINTY,
    )
    row["case"] = "lead_planning_88x16384_20x3072"
    row["walk_limit_bytes"] = walk_limit
    row["get_icmp_limit_bytes"] = get_icmp_limit
    row["walk_e_bytes"] = walk_e
    row["get_icmp_e_bytes"] = get_icmp_e
    row["walk_bindings"] = 88
    row["get_icmp_bindings"] = 20
    # Lead Note 40 reference total (TEST_ONLY; not a ceiling or governed artifact).
    row["expected_core_bytes"] = 197_308_868_232
    row["match"] = row["core_bytes_total"] == 197_308_868_232
    return row


def parse_uncertainty_factor(s: str) -> Fraction:
    """Parse nonnegative decimal uncertainty string; enforce >= 1.2."""
    f = parse_decimal_string(s)
    if f < MIN_UNCERTAINTY:
        raise Report1Error("uncertainty below 1.2")
    return f


def floor9_str(num: Fraction) -> str:
    f = floor9(num)
    return format_rational_exact(f.numerator, f.denominator)


def ceil9_str(num: Fraction) -> str:
    c = ceil9(num)
    return format_rational_exact(c.numerator, c.denominator)
