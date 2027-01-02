"""Nested REPORT-1 encoder for receipts and full documents.

POC / NOT_CERTIFIED. Extends #488 flat encode_report1 (45f50efd…) for nested
dicts/arrays and receipt int/bool exceptions (Antigravity non-blocking notes).
"""
from __future__ import annotations

from typing import Any, Mapping, Sequence

from vendor_report1.report1 import Report1Error, _encode_string, _require_printable_ascii


def format_rational_exact(n: int, d: int) -> str:
    """Integer-only format of n/d with at most 9 fractional digits; no Decimal context.

    Refuses non-10^-9-aligned rationals (AG #488 note 3).
    """
    if d <= 0:
        raise Report1Error("denominator must be positive")
    if (n * 10**9) % d != 0:
        raise Report1Error("rational not aligned to 10^-9")
    scaled = (n * 10**9) // d
    neg = scaled < 0
    if neg:
        scaled = -scaled
    whole, frac = divmod(scaled, 10**9)
    s_frac = f"{frac:09d}".rstrip("0")
    body = str(whole) if not s_frac else f"{whole}.{s_frac}"
    return ("-" if neg else "") + body


def encode_nested(value: Any, *, depth: int = 0, max_depth: int = 16, receipt_mode: bool = False) -> bytes:
    """Canonical nested JSON under REPORT-1 string rules + receipt int/bool exceptions."""
    if depth > max_depth:
        raise Report1Error("max depth exceeded")
    if value is None:
        raise Report1Error("null forbidden")
    if isinstance(value, bool):
        if not receipt_mode:
            raise Report1Error("bool only allowed in receipt_mode")
        return b"true" if value else b"false"
    if isinstance(value, int) and not isinstance(value, bool):
        if not receipt_mode:
            raise Report1Error("int only allowed in receipt_mode")
        if value < 0 or value > 255:
            raise Report1Error("receipt exit_code int out of range")
        return str(value).encode("ascii")
    if isinstance(value, str):
        return _encode_string(value).encode("utf-8")
    if isinstance(value, Mapping):
        keys = list(value.keys())
        for k in keys:
            if not isinstance(k, str):
                raise Report1Error("object keys must be strings")
            _require_printable_ascii(k, where=f"key:{k!r}")
        parts: list[bytes] = [b"{"]
        first = True
        for k in sorted(keys):
            if not first:
                parts.append(b",")
            first = False
            parts.append(_encode_string(k).encode("utf-8"))
            parts.append(b":")
            parts.append(encode_nested(value[k], depth=depth + 1, max_depth=max_depth, receipt_mode=receipt_mode))
        parts.append(b"}")
        return b"".join(parts)
    if isinstance(value, Sequence) and not isinstance(value, (str, bytes, bytearray)):
        parts = [b"["]
        first = True
        for item in value:
            if not first:
                parts.append(b",")
            first = False
            parts.append(encode_nested(item, depth=depth + 1, max_depth=max_depth, receipt_mode=receipt_mode))
        parts.append(b"]")
        return b"".join(parts)
    raise Report1Error(f"unsupported type {type(value).__name__}")


def _reject_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    """object_pairs_hook: refuse duplicate object keys (AG #490 finding 2)."""
    out: dict[str, Any] = {}
    for k, v in pairs:
        if k in out:
            raise Report1Error(f"duplicate object key {k!r}")
        out[k] = v
    return out


def _reject_nonfinite_constant(name: str) -> Any:
    """parse_constant hook: refuse JSON NaN / Infinity / -Infinity (#490-21-03)."""
    raise Report1Error(f"non-finite JSON constant {name} forbidden")


def json_loads_strict(raw: bytes) -> Any:
    import json

    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as e:
        raise Report1Error(f"utf-8 decode failed: {e}") from e
    try:
        return json.loads(
            text,
            object_pairs_hook=_reject_duplicate_keys,
            parse_constant=_reject_nonfinite_constant,
        )
    except Report1Error:
        raise
    except json.JSONDecodeError as e:
        raise Report1Error(f"JSON decode failed: {e}") from e


def assert_canonical_roundtrip(value: Any, *, receipt_mode: bool = False) -> bytes:
    """Encode then re-parse under REPORT-1 rules from raw bytes; refuse non-canonical forms."""
    encoded = encode_nested(value, receipt_mode=receipt_mode)
    try:
        decoded = json_loads_strict(encoded)
    except Report1Error:
        raise
    except Exception as e:  # noqa: BLE001
        raise Report1Error(f"nested decode failed: {e}") from e
    again = encode_nested(decoded, receipt_mode=receipt_mode)
    if again != encoded:
        raise Report1Error("nested canonical roundtrip mismatch")
    return encoded


def assert_canonical_roundtrip_raw(raw: bytes, *, receipt_mode: bool = False) -> bytes:
    """Canonical round trip starting from raw bytes (AG #490 finding 2)."""
    decoded = json_loads_strict(raw)
    again = encode_nested(decoded, receipt_mode=receipt_mode)
    if again != raw:
        raise Report1Error("raw-bytes canonical roundtrip mismatch")
    # Second pass via decoded object must also be stable.
    return assert_canonical_roundtrip(decoded, receipt_mode=receipt_mode)


HAS_NESTED_ROUNDTRIP = True
