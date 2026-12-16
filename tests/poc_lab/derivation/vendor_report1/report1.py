"""REPORT-1 canonical encoder + exact rational helpers (stdlib only).

POC / NOT_CERTIFIED. Catalogue v2.1 amendment. No formula / derivation / aggregate-fit.
"""
from __future__ import annotations

from fractions import Fraction
from typing import Any, Mapping

PRINTABLE_MIN = 0x20
PRINTABLE_MAX = 0x7E


class Report1Error(ValueError):
    """REPORT-1 refusal."""


def _require_printable_ascii(s: str, *, where: str) -> None:
    for i, ch in enumerate(s):
        o = ord(ch)
        if o < PRINTABLE_MIN or o > PRINTABLE_MAX:
            raise Report1Error(f"{where}: non-printable/non-ASCII at index {i} ord={o}")


def _encode_string(s: str) -> str:
    _require_printable_ascii(s, where="string")
    out: list[str] = ['"']
    for ch in s:
        if ch == '"':
            out.append('\\"')
        elif ch == '\\':
            out.append('\\\\')
        else:
            # solidus and <>& emit verbatim (no HTML/Unicode/solidus escapes)
            out.append(ch)
    out.append('"')
    return "".join(out)


def encode_report1(obj: Mapping[str, str]) -> bytes:
    """Encode a string→string object under REPORT-1 rules.

    - Sorted ASCII object keys
    - No whitespace / BOM / trailing LF
    - Strings: printable 0x20..0x7E; only quote and backslash escaped
    - Values must be strings (REPORT-1 quantity surface for this library)
    """
    if not isinstance(obj, Mapping):
        raise Report1Error("root must be a mapping")
    for k, v in obj.items():
        if not isinstance(k, str) or not isinstance(v, str):
            raise Report1Error("REPORT-1 fragment objects are string keys and string values only")
        _require_printable_ascii(k, where=f"key:{k!r}")
        # value checked inside _encode_string

    keys = list(obj.keys())
    if keys != sorted(keys):
        # Canonical form sorts; callers may pass unsorted — we sort for encoding.
        pass
    parts: list[str] = ["{"]
    first = True
    for k in sorted(keys):
        if not first:
            parts.append(",")
        first = False
        parts.append(_encode_string(k))
        parts.append(":")
        parts.append(_encode_string(obj[k]))
    parts.append("}")
    raw = "".join(parts).encode("utf-8")
    if raw.startswith(b"\xef\xbb\xbf"):
        raise Report1Error("BOM forbidden")
    if raw.endswith(b"\n") or raw.endswith(b"\r"):
        raise Report1Error("trailing newline forbidden")
    return raw


def assert_canonical_roundtrip(report_bytes: bytes) -> None:
    """Captured report bytes must equal canonical re-encoding of parsed string map."""
    # Minimal parser for flat string-object only (stdlib json is fine for verify shape,
    # then re-encode with REPORT-1 and compare bytes).
    import json

    data = json.loads(report_bytes.decode("utf-8"))
    if not isinstance(data, dict) or any(not isinstance(k, str) or not isinstance(v, str) for k, v in data.items()):
        raise Report1Error("roundtrip requires flat string object")
    again = encode_report1(data)
    if again != report_bytes:
        raise Report1Error("captured bytes are not REPORT-1 canonical")


def parse_decimal_string(s: str) -> Fraction:
    """Parse a positive decimal string with at most 9 fractional digits; exact Fraction.

    Refuses: >9 fractional digits, redundant trailing fractional zero, leading zero
    (except integer 0), sign, exponent, empty.
    """
    if not isinstance(s, str) or not s:
        raise Report1Error("decimal string required")
    _require_printable_ascii(s, where="decimal")
    if any(ch in s for ch in "+-eE"):
        raise Report1Error("sign/exponent forbidden in supplied decimal")
    if s.startswith("0") and s != "0" and not s.startswith("0."):
        raise Report1Error("leading zero forbidden")
    if "." in s:
        whole, frac = s.split(".", 1)
        if whole == "" or frac == "":
            raise Report1Error("malformed decimal")
        if not whole.isdigit() or not frac.isdigit():
            raise Report1Error("non-digit in decimal")
        if len(frac) > 9:
            raise Report1Error(">9 fractional digits forbidden")
        if frac.endswith("0"):
            raise Report1Error("redundant trailing fractional zero forbidden")
        scale = 10 ** len(frac)
        return Fraction(int(whole) * scale + int(frac), scale)
    if not s.isdigit():
        raise Report1Error("non-digit integer")
    return Fraction(int(s), 1)


def ceil_div(a: int, b: int) -> int:
    """For a>=0, b>0: ceil(a/b) = (a+b-1)//b."""
    if a < 0 or b <= 0:
        raise Report1Error("ceil_div requires a>=0 and b>0")
    return (a + b - 1) // b


def ceil_ratio(num: Fraction) -> int:
    """ceil of a non-negative Fraction."""
    if num < 0:
        raise Report1Error("ceil_ratio requires non-negative")
    return ceil_div(num.numerator, num.denominator)


def ceil9(num: Fraction) -> Fraction:
    """ceil9(a/b) = ceil(a*10^9/b) / 10^9."""
    if num < 0:
        raise Report1Error("ceil9 requires non-negative")
    scaled = num * Fraction(10**9, 1)
    c = ceil_div(scaled.numerator, scaled.denominator)
    return Fraction(c, 10**9)


def floor9(num: Fraction) -> Fraction:
    """floor9(a/b) = floor(a*10^9/b) / 10^9."""
    if num < 0:
        raise Report1Error("floor9 requires non-negative")
    scaled = num * Fraction(10**9, 1)
    f = scaled.numerator // scaled.denominator
    return Fraction(f, 10**9)


def format_strip_derived_trailing_zeros(x: Fraction) -> str:
    """Format rational with at most 9 fractional digits; strip only DERIVED trailing zeros."""
    # Represent with denominator power of 10 when possible after floor/ceil9.
    n, d = x.numerator, x.denominator
    # x = n/d; emit fixed 9 places then strip derived zeros for ceil9/floor9 results.
    # General path: decimal expansion with exact denominator dividing 10^k.
    from decimal import Decimal, getcontext

    getcontext().prec = 50
    dec = Decimal(n) / Decimal(d)
    s = f"{dec:.9f}"
    if "." in s:
        whole, frac = s.split(".", 1)
        frac = frac.rstrip("0")
        if not frac:
            return whole
        return f"{whole}.{frac}"
    return s


# Golden fragment (normative)
GOLDEN_OBJ = {
    "a": "1.2",
    "b": 'quote" slash/ backslash\\',
    "c": "bytes",
}
GOLDEN_HEX = (
    "7b2261223a22312e32222c2262223a2271756f74655c2220736c6173682f206261636b736c6173685c5c222c2263223a226279746573227d"
)
GOLDEN_SHA256 = "2dd84114d2b7184a9809fe8fb1e1e9033aef93cf1dee7564c7effb4b0ba5066d"
