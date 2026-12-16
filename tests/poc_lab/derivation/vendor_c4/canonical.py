#!/usr/bin/env python3
"""POC_PROVISIONAL_CAPACITY_V1 canonical encoder + strict validator (stdlib only).

TEXT SOURCE: GitHub issue comments 7732057053 + 7732067281 only.
POC / NOT_CERTIFIED. No keys, signing, secrets, Core code, or concrete capacity values.
"""
from __future__ import annotations

import hashlib
import json
import re
import unicodedata
from dataclasses import dataclass
from typing import Any, Iterable, List, Mapping, Optional, Sequence, Tuple, Union

from .monitor_contract import (  # relative: package import from tests/poc_lab/derivation
    DIRECTIONS,
    SENSITIVITIES,
    STATUS_CONTRACT_VALID,
    STATUS_ENCODING_ONLY,
    STATUS_REJECT,
    PLAN_HASH_UNVERIFIED,
    PRODUCT_HEAD,
    ContractReject,
    ID_VALIDATORS,
    java_plan_hash_controls_pass,
    open_id_items,
    reference_plan_sha256,
    reject_wrong_claimed_plan_hash,
    validate_complete_monitor_template,
    validate_direction,
    validate_monitor_templates_complete,
    validate_sensitivity,
    validate_sensor_id,
    validate_text_provenance,
)

SCHEMA_LITERAL = "POC_PROVISIONAL_CAPACITY_V1"
TRUST_CLASS = "ENGINEERING_TRUST"
CALIBRATION_CLASS = "PROVISIONAL_CALIBRATION"
MEASUREMENT_STATUS = "UNMEASURED"
NOT_MEASURED = "NOT_MEASURED"
BUILD_VARIANT = "engineering"

MAX_ARTIFACT_BYTES = 262144
MAX_DEPTH = 16
MAX_ASSUMPTIONS = 128
MAX_COEFFICIENTS = 64
MAX_PLANS = 64
MIN_ENTITIES = 1
MAX_ENTITIES = 10
MIN_PLANS = 1
MIN_COEFFICIENTS = 1
MIN_ASSUMPTIONS = 1
MAX_APPROVAL_REF = 256
MAX_HUMAN = 2048
MAX_MODEL_ID = 64
LONG_MAX = 9223372036854775807
COEFF_FRAC_DIGITS = 9
COEFF_PRECISION_DIGITS = 30

MEASUREMENT_KEYS = (
    "hardwareProfile",
    "rttLoss",
    "metricEncodingRetention",
    "worstCaseRetries",
    "snmpSecurity",
    "workingSetRecovery",
    "nonRecurringWorkload",
)

COEFF_DIMENSIONS = frozenset(
    {
        "provisional_work_units",
        "provisional_work_units_per_active_job",
        "provisional_work_units_per_queued_job",
        "provisional_work_units_per_assignment",
        "core_bytes_per_retained_sample",
        "sensor_bytes_per_spooled_sample",
        "execution_capacity_provisional_work_units",
    }
)
# Formula role: demand/cost dimensions conserve by UP; supply/capacity by DOWN.
COST_ROLE_DIMENSIONS = frozenset(
    {
        "provisional_work_units",
        "provisional_work_units_per_active_job",
        "provisional_work_units_per_queued_job",
        "provisional_work_units_per_assignment",
        "core_bytes_per_retained_sample",
        "sensor_bytes_per_spooled_sample",
    }
)
SUPPLY_ROLE_DIMENSIONS = frozenset({"execution_capacity_provisional_work_units"})


def validate_direction_role(dimension: str, direction: str) -> None:
    """Deny directions inconsistent with dimension/formula role (CODEX #482).

    Cost/demand dimensions must conserve UP; supply/capacity must conserve DOWN.
    cost DOWN or supply UP cannot pass as conservative.
    """
    if dimension in COST_ROLE_DIMENSIONS and direction != "UP":
        raise ContractReject(
            "conservative_direction_role",
            f"cost/demand dimension {dimension!r} requires conservative_direction UP; got {direction!r}",
        )
    if dimension in SUPPLY_ROLE_DIMENSIONS and direction != "DOWN":
        raise ContractReject(
            "conservative_direction_role",
            f"supply/capacity dimension {dimension!r} requires conservative_direction DOWN; got {direction!r}",
        )


ARTIFACT_KEYS = (
    "schema",
    "trust_class",
    "calibration_class",
    "measurement_status",
    "model_id",
    "revision",
    "predecessor_sha256",
    "issued_at",
    "valid_from",
    "valid_until",
    "product",
    "scope",
    "resources",
    "assumptions",
    "measurements",
    "coefficients",
    "plans",
)

ENVELOPE_KEYS = ("artifact", "artifact_sha256", "approval_reference")

PRODUCT_KEYS = ("commit", "tree", "core_jar_sha256", "build_variant")
SCOPE_KEYS = ("run_id", "deployment_uuid", "tenant_uuid", "sensor_id", "entity_ids")
RESOURCE_ROOT_KEYS = ("snapshot_sha256", "core", "sensor")
RESOURCE_NODE_KEYS = (
    "cpu_millicores",
    "memory_bytes",
    "storage_resource_id",
    "storage_total_bytes",
    "storage_available_bytes",
)
ASSUMPTION_KEYS = (
    "id",
    "statement",
    "source_reference",
    "conservative_direction",
    "sensitivity",
)
COEFFICIENT_KEYS = (
    "id",
    "dimension",
    "value",
    "assumption_id",
    "conservative_direction",
    "sensitivity",
)
PLAN_KEYS = (
    "plan_sha256",
    "monitor_templates",
    "core_resource_id",
    "sensor_storage_resource_id",
    "desired_control_checksum",
    "desired_recurring_checksum",
    "demand",
    "coefficient_ids",
    "assumption_ids",
)
DEMAND_KEYS = ("core_bytes", "sensor_bytes", "sensor_work_units")

HEX64 = re.compile(r"^[0-9a-f]{64}$")
HEX40 = re.compile(r"^[0-9a-f]{40}$")
MODEL_ID_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,63}$")
UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$")
UUID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
)
# sensor_id bound to AgentControlService.requireSensorId; run_id remains OPEN.
PROVISIONAL_ID_RE = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")  # run_id only until product validator found
PRINTABLE_ASCII_RE = re.compile(r"^[\x20-\x7E]+$")
# Nonnegative decimal string: 0 or [1-9][0-9]* with optional fraction without trailing zeros.
NONNEG_INT_STR = re.compile(r"^(0|[1-9][0-9]*)$")
POS_INT_STR = re.compile(r"^[1-9][0-9]*$")
# General nonnegative decimal with fraction; trailing fractional zeros forbidden by WO vector policy.
NONNEG_DEC_STR = re.compile(r"^(0|[1-9][0-9]*)(\.[0-9]*[1-9])?$")
POS_DEC_STR = re.compile(r"^([1-9][0-9]*)(\.[0-9]*[1-9])?$|^0\.[0-9]*[1-9]$")


@dataclass(frozen=True)
class C4Violation:
    rule: str
    message: str

    def __str__(self) -> str:
        return f"{self.rule}: {self.message}"


class C4Error(ValueError):
    def __init__(self, rule: str, message: str):
        super().__init__(f"{rule}: {message}")
        self.rule = rule
        self.message = message


def _reject(rule: str, message: str) -> None:
    raise C4Error(rule, message)


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _is_printable_ascii(s: str, *, min_len: int = 1, max_len: int = MAX_HUMAN) -> bool:
    if not isinstance(s, str):
        return False
    if not (min_len <= len(s) <= max_len):
        return False
    if not PRINTABLE_ASCII_RE.match(s):
        return False
    # Unicode normalisation trap: reject if NFKC/NFC would change (non-ASCII already rejected).
    if unicodedata.normalize("NFC", s) != s or unicodedata.normalize("NFKC", s) != s:
        return False
    return True


def _require_printable(rule: str, s: Any, *, min_len: int = 1, max_len: int = MAX_HUMAN) -> str:
    if not _is_printable_ascii(s, min_len=min_len, max_len=max_len):
        _reject(rule, f"printable ASCII string length {min_len}..{max_len} required")
    assert isinstance(s, str)
    return s


def _parse_decimal_string(
    rule: str,
    s: Any,
    *,
    allow_zero: bool,
    require_positive: bool,
    max_frac: Optional[int] = None,
    max_precision: Optional[int] = None,
    max_value: Optional[int] = None,
) -> str:
    if not isinstance(s, str):
        _reject(rule, "decimal value must be a JSON string, not a JSON number/other")
    if any(c in s for c in "+eE"):
        _reject(rule, "exponent forms and leading '+' are forbidden")
    if s.startswith("-"):
        _reject(rule, "negative values are forbidden in this field")
    if s in ("",) or s == "-0" or s.startswith(".") or s.endswith("."):
        _reject(rule, "malformed decimal string")
    # Trailing fractional zeros / leading zeros.
    if re.search(r"\.[0-9]*0$", s) or re.search(r"\.[0-9]*0+([eE]|$)", s):
        _reject("decimal_trailing_fraction_zeros", f"trailing fractional zeros forbidden: {s!r}")
    if require_positive:
        if not POS_DEC_STR.match(s) and not (max_frac == 0 and POS_INT_STR.match(s)):
            # integer-only positive
            if max_frac == 0:
                if not POS_INT_STR.match(s):
                    _reject(rule, f"positive integer decimal string required: {s!r}")
            elif not POS_DEC_STR.match(s):
                _reject(rule, f"positive decimal string required: {s!r}")
    elif allow_zero:
        if max_frac == 0:
            if not NONNEG_INT_STR.match(s):
                _reject(rule, f"nonnegative integer decimal string required: {s!r}")
        elif not NONNEG_DEC_STR.match(s):
            _reject(rule, f"nonnegative decimal string required: {s!r}")
    if max_frac is not None and "." in s:
        frac = s.split(".", 1)[1]
        if len(frac) > max_frac:
            _reject(rule, f"more than {max_frac} fractional digits")
    digits = s.replace(".", "")
    if max_precision is not None and len(digits) > max_precision:
        _reject(rule, f"more than {max_precision} significant digits")
    if max_value is not None:
        # Compare as integer when no fraction; otherwise scale check via int of digits.
        if "." in s:
            whole, frac = s.split(".", 1)
            # value <= max_value as rational
            num = int(whole) * (10 ** len(frac)) + int(frac)
            den = 10 ** len(frac)
            if num > max_value * den:
                _reject(rule, "value exceeds Long.MAX_VALUE bound")
        else:
            if int(s) > max_value:
                _reject(rule, "value exceeds Long.MAX_VALUE bound")
    return s


def _require_hex(rule: str, s: Any, n: int) -> str:
    if not isinstance(s, str) or not re.fullmatch(rf"[0-9a-f]{{{n}}}", s):
        _reject(rule, f"expected {n} lowercase hex chars")
    return s


def _sorted_unique_strings(rule: str, values: Sequence[Any], *, key_name: str) -> List[str]:
    if not isinstance(values, list):
        _reject(rule, f"{key_name} must be an array")
    out: List[str] = []
    seen = set()
    for v in values:
        if not isinstance(v, str):
            _reject(rule, f"{key_name} entries must be strings")
        if v in seen:
            _reject(rule, f"duplicate {key_name} entry {v!r}")
        seen.add(v)
        out.append(v)
    if out != sorted(out):
        _reject(rule, f"{key_name} must be sorted ascending by ASCII/Unicode code point")
    return out


def _object_keys_exact(rule: str, obj: Mapping[str, Any], expected: Sequence[str]) -> None:
    if not isinstance(obj, dict):
        _reject(rule, "object required")
    keys = list(obj.keys())
    if len(keys) != len(set(keys)):
        _reject("duplicate_keys", "duplicate object keys")
    if set(keys) != set(expected):
        _reject(rule, f"exact keys {list(expected)} required; got {keys}")
    # Canonical form also requires sorted key order in bytes; structural validation
    # of parsed objects does not see order — encoder enforces order.


def _depth_of(value: Any, depth: int = 1) -> int:
    if depth > MAX_DEPTH:
        return depth
    if isinstance(value, dict):
        if not value:
            return depth
        return max(_depth_of(v, depth + 1) for v in value.values())
    if isinstance(value, list):
        if not value:
            return depth
        return max(_depth_of(v, depth + 1) for v in value)
    return depth


def canonical_dumps(value: Any) -> bytes:
    """Emit canonical UTF-8 compact JSON bytes (sorted keys, no whitespace)."""

    def default(o: Any) -> Any:
        raise TypeError(f"unencodable type {type(o)!r}")

    text = json.dumps(
        value,
        ensure_ascii=False,
        separators=(",", ":"),
        sort_keys=True,
        allow_nan=False,
        default=default,
    )
    data = text.encode("utf-8")
    if data.startswith(b"\xef\xbb\xbf"):
        _reject("bom_forbidden", "BOM forbidden")
    if b" " in data or b"\n" in data or b"\r" in data or b"\t" in data:
        # compact mode should not introduce these outside strings; strings may contain spaces.
        pass
    return data


def _loads_reject_duplicates(data: bytes) -> Any:
    if data.startswith(b"\xef\xbb\xbf"):
        _reject("bom_forbidden", "UTF-8 BOM forbidden")
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as exc:
        _reject("utf8_invalid", str(exc))
    if not text:
        _reject("empty_input", "empty input")

    def pairs_hook(pairs: List[Tuple[str, Any]]) -> dict:
        out = {}
        for k, v in pairs:
            if k in out:
                _reject("duplicate_keys", f"duplicate key {k!r}")
            out[k] = v
        return out

    decoder = json.JSONDecoder(object_pairs_hook=pairs_hook, parse_constant=_forbid_constant)
    try:
        obj, idx = decoder.raw_decode(text)
    except json.JSONDecodeError as exc:
        _reject("json_syntax", str(exc))
    trailing = text[idx:].strip()
    if trailing:
        _reject("trailing_tokens", f"trailing tokens after JSON value: {trailing[:40]!r}")
    # Reject non-canonical whitespace-only differences by requiring exact canonical re-encode
    # for envelope validation after semantic checks.
    return obj


def _forbid_constant(c: str) -> Any:
    _reject("json_nonfinite", f"JSON constant {c!r} forbidden")


def _scan_forbidden_number_tokens(text: str) -> None:
    """Reject JSON number tokens outside monitor_templates (clarification exception).

    Walks the text with a string-aware scanner. When a number token appears, checks
    whether the current object-key path includes 'monitor_templates'.
    """
    i = 0
    n = len(text)
    # stack of context frames: ('obj'|'arr', last_key_or_None, expecting_key)
    stack: List[Tuple[str, Optional[str], bool]] = []
    last_key: Optional[str] = None
    expecting_key = False
    in_monitor = 0

    def at_monitor() -> bool:
        return in_monitor > 0

    while i < n:
        ch = text[i]
        if ch.isspace():
            i += 1
            continue
        if ch == '"':
            # parse string
            j = i + 1
            esc = False
            while j < n:
                c = text[j]
                if esc:
                    esc = False
                    j += 1
                    continue
                if c == "\\":
                    esc = True
                    j += 1
                    continue
                if c == '"':
                    j += 1
                    break
                j += 1
            s = text[i + 1 : j - 1]
            # unescape minimally for key compare
            key = bytes(s, "utf-8").decode("unicode_escape") if "\\" in s else s
            i = j
            # next non-space
            while i < n and text[i].isspace():
                i += 1
            if i < n and text[i] == ":":
                last_key = key
                if key == "monitor_templates":
                    # value follows
                    pass
                expecting_key = False
                i += 1
                continue
            # string value
            last_key = None
            continue
        if ch in "-0123456789":
            # number token
            j = i + 1
            while j < n and text[j] in "0123456789.eE+-":
                j += 1
            tok = text[i:j]
            if not at_monitor():
                _reject(
                    "json_number_token_forbidden",
                    f"JSON number token {tok!r} outside monitor_templates",
                )
            # inside monitor_templates: still forbid floats / exponents alternate spellings later
            if any(c in tok for c in ".eE"):
                _reject(
                    "monitor_template_number_not_integer",
                    f"monitor_templates allow integers only, not {tok!r}",
                )
            if tok.startswith("+") or (tok.startswith("0") and len(tok) > 1 and tok[1].isdigit()):
                _reject("monitor_template_integer_spelling", f"alternate integer spelling {tok!r}")
            i = j
            continue
        if ch == "{":
            stack.append(("obj", last_key, True))
            if last_key == "monitor_templates":
                # monitor_templates value should be array; object start under wrong shape caught later
                pass
            # entering object under monitor_templates array elements
            if stack and any(
                fr[0] == "arr" and fr[1] == "monitor_templates" for fr in stack
            ):
                in_monitor += 0  # element object still inside monitor
            last_key = None
            expecting_key = True
            i += 1
            continue
        if ch == "[":
            stack.append(("arr", last_key, False))
            if last_key == "monitor_templates":
                in_monitor += 1
            last_key = None
            i += 1
            continue
        if ch == "}":
            if not stack or stack[-1][0] != "obj":
                _reject("json_syntax", "unbalanced brace")
            stack.pop()
            last_key = None
            i += 1
            continue
        if ch == "]":
            if not stack or stack[-1][0] != "arr":
                _reject("json_syntax", "unbalanced bracket")
            kind, key, _ = stack.pop()
            if key == "monitor_templates":
                in_monitor = max(0, in_monitor - 1)
            last_key = None
            i += 1
            continue
        if ch in ",:":
            i += 1
            continue
        if text.startswith("true", i):
            i += 4
            continue
        if text.startswith("false", i):
            i += 5
            continue
        if text.startswith("null", i):
            i += 4
            continue
        _reject("json_syntax", f"unexpected character {ch!r} at {i}")


def _validate_monitor_templates(templates: Any) -> list:
    """Complete MonitorTemplate contract from de25af59 (NOTE 21 / CODEX #482)."""
    try:
        return validate_monitor_templates_complete(templates)
    except ContractReject as exc:
        _reject(exc.rule, exc.message)


def validate_artifact_object(artifact: Mapping[str, Any]) -> None:
    _object_keys_exact("artifact_keys", artifact, ARTIFACT_KEYS)
    if artifact["schema"] != SCHEMA_LITERAL:
        _reject("schema_literal", f"schema must be {SCHEMA_LITERAL}")
    if artifact["trust_class"] != TRUST_CLASS:
        _reject("trust_class", f"trust_class must be {TRUST_CLASS}")
    if artifact["calibration_class"] != CALIBRATION_CLASS:
        _reject("calibration_class", f"calibration_class must be {CALIBRATION_CLASS}")
    if artifact["measurement_status"] != MEASUREMENT_STATUS:
        _reject("measurement_status", f"measurement_status must be {MEASUREMENT_STATUS}")

    # NOTE 21 depth: root=1; every nested value (scalars included) adds one; max 16.
    # Checked early so depth_exceeded is not masked by later field-type rules.
    depth_early = _depth_of(artifact, 1)
    if depth_early > MAX_DEPTH:
        _reject("depth_exceeded", f"artifact depth {depth_early} exceeds {MAX_DEPTH}")

    model_id = artifact["model_id"]
    if not isinstance(model_id, str) or not MODEL_ID_RE.match(model_id):
        _reject("model_id", "model_id failed ASCII pattern")

    revision = _parse_decimal_string(
        "revision",
        artifact["revision"],
        allow_zero=False,
        require_positive=True,
        max_frac=0,
        max_value=LONG_MAX,
    )
    rev_i = int(revision)
    pred = artifact["predecessor_sha256"]
    if rev_i == 1:
        if pred is not None:
            _reject("predecessor_sha256", "predecessor_sha256 must be null at revision 1")
    else:
        _require_hex("predecessor_sha256", pred, 64)

    for k in ("issued_at", "valid_from", "valid_until"):
        v = artifact[k]
        if not isinstance(v, str) or not UTC_RE.match(v):
            _reject(k, "exact UTC YYYY-MM-DDTHH:mm:ss.SSSZ required")
    if not (artifact["valid_from"] <= artifact["issued_at"] < artifact["valid_until"]):
        _reject("validity_order", "require valid_from<=issued_at<valid_until")

    product = artifact["product"]
    _object_keys_exact("product_keys", product, PRODUCT_KEYS)
    _require_hex("product.commit", product["commit"], 40)
    _require_hex("product.tree", product["tree"], 40)
    _require_hex("product.core_jar_sha256", product["core_jar_sha256"], 64)
    if product["build_variant"] != BUILD_VARIANT:
        _reject("build_variant", f"build_variant must be {BUILD_VARIANT}")

    scope = artifact["scope"]
    _object_keys_exact("scope_keys", scope, SCOPE_KEYS)
    # sensor_id: AgentControlService.requireSensorId :616-622 at de25af59
    try:
        validate_sensor_id(scope["sensor_id"])
    except ContractReject as exc:
        _reject(exc.rule, exc.message)
    # run_id: OPEN — no product validator found; keep provisional shape for encoding only
    if not isinstance(scope["run_id"], str) or not PROVISIONAL_ID_RE.match(scope["run_id"]):
        _reject("run_id", "provisional ID pattern failed; product validator OPEN")
    for k in ("deployment_uuid", "tenant_uuid"):
        if not isinstance(scope[k], str) or not UUID_RE.match(scope[k]):
            _reject(k, "lowercase UUID required")
    entity_ids = _sorted_unique_strings("entity_ids", scope["entity_ids"], key_name="entity_ids")
    if not (MIN_ENTITIES <= len(entity_ids) <= MAX_ENTITIES):
        _reject("entity_ids_count", f"entity_ids length must be {MIN_ENTITIES}..{MAX_ENTITIES}")
    for e in entity_ids:
        if not UUID_RE.match(e):
            _reject("entity_ids", f"entity id not lowercase UUID: {e}")

    resources = artifact["resources"]
    _object_keys_exact("resources_keys", resources, RESOURCE_ROOT_KEYS)
    _require_hex("resources.snapshot_sha256", resources["snapshot_sha256"], 64)
    for node_name in ("core", "sensor"):
        node = resources[node_name]
        _object_keys_exact(f"resources.{node_name}", node, RESOURCE_NODE_KEYS)
        cpu = _parse_decimal_string(
            f"resources.{node_name}.cpu_millicores",
            node["cpu_millicores"],
            allow_zero=False,
            require_positive=True,
            max_frac=0,
            max_value=LONG_MAX,
        )
        mem = _parse_decimal_string(
            f"resources.{node_name}.memory_bytes",
            node["memory_bytes"],
            allow_zero=False,
            require_positive=True,
            max_frac=0,
            max_value=LONG_MAX,
        )
        total = _parse_decimal_string(
            f"resources.{node_name}.storage_total_bytes",
            node["storage_total_bytes"],
            allow_zero=False,
            require_positive=True,
            max_frac=0,
            max_value=LONG_MAX,
        )
        avail = _parse_decimal_string(
            f"resources.{node_name}.storage_available_bytes",
            node["storage_available_bytes"],
            allow_zero=True,
            require_positive=False,
            max_frac=0,
            max_value=LONG_MAX,
        )
        if int(avail) > int(total):
            _reject(
                f"resources.{node_name}.storage_available_bytes",
                "available must be <= total",
            )
        try:
            validate_text_provenance(
                f"resources.{node_name}.storage_resource_id",
                node["storage_resource_id"],
            )
        except ContractReject as exc:
            _reject(exc.rule, exc.message)
        del cpu, mem

    assumptions = artifact["assumptions"]
    if not isinstance(assumptions, list):
        _reject("assumptions_type", "assumptions must be array")
    if not (MIN_ASSUMPTIONS <= len(assumptions) <= MAX_ASSUMPTIONS):
        _reject("assumptions_count", f"assumptions length {MIN_ASSUMPTIONS}..{MAX_ASSUMPTIONS}")
    assumption_ids: List[str] = []
    for a in assumptions:
        _object_keys_exact("assumption_keys", a, ASSUMPTION_KEYS)
        aid = _require_printable("assumption.id", a["id"], max_len=128)
        assumption_ids.append(aid)
        _require_printable("assumption.statement", a["statement"])
        _require_printable("assumption.source_reference", a["source_reference"])
        try:
            validate_direction(a["conservative_direction"])
            validate_sensitivity(a["sensitivity"])
        except ContractReject as exc:
            _reject(exc.rule, exc.message)
    if assumption_ids != sorted(assumption_ids):
        _reject("assumptions_order", "assumptions must be sorted unique by id")
    if len(set(assumption_ids)) != len(assumption_ids):
        _reject("assumptions_unique", "assumption ids must be unique")

    measurements = artifact["measurements"]
    _object_keys_exact("measurements_keys", measurements, MEASUREMENT_KEYS)
    for k in MEASUREMENT_KEYS:
        if measurements[k] != NOT_MEASURED:
            _reject(
                "measurement_not_measured",
                f"measurements.{k} must be exactly NOT_MEASURED",
            )

    coefficients = artifact["coefficients"]
    if not isinstance(coefficients, list):
        _reject("coefficients_type", "coefficients must be array")
    if not (MIN_COEFFICIENTS <= len(coefficients) <= MAX_COEFFICIENTS):
        _reject("coefficients_count", f"coefficients length {MIN_COEFFICIENTS}..{MAX_COEFFICIENTS}")
    coeff_ids: List[str] = []
    for c in coefficients:
        _object_keys_exact("coefficient_keys", c, COEFFICIENT_KEYS)
        cid = _require_printable("coefficient.id", c["id"], max_len=128)
        coeff_ids.append(cid)
        if c["dimension"] not in COEFF_DIMENSIONS:
            _reject("coefficient.dimension", f"unknown dimension {c['dimension']!r}")
        _parse_decimal_string(
            "coefficient.value",
            c["value"],
            allow_zero=False,
            require_positive=True,
            max_frac=COEFF_FRAC_DIGITS,
            max_precision=COEFF_PRECISION_DIGITS,
            max_value=LONG_MAX,
        )
        if c["assumption_id"] not in assumption_ids:
            _reject("coefficient.assumption_id", "unknown assumption_id")
        try:
            validate_direction(c["conservative_direction"])
            validate_sensitivity(c["sensitivity"])
            validate_direction_role(c["dimension"], c["conservative_direction"])
        except ContractReject as exc:
            _reject(exc.rule, exc.message)
    if coeff_ids != sorted(coeff_ids) or len(set(coeff_ids)) != len(coeff_ids):
        _reject("coefficients_order", "coefficients must be sorted unique by id")

    plans = artifact["plans"]
    if not isinstance(plans, list):
        _reject("plans_type", "plans must be array")
    if not (MIN_PLANS <= len(plans) <= MAX_PLANS):
        _reject("plans_count", f"plans length {MIN_PLANS}..{MAX_PLANS}")
    plan_hashes: List[str] = []
    for p in plans:
        _object_keys_exact("plan_keys", p, PLAN_KEYS)
        ph = _require_hex("plan.plan_sha256", p["plan_sha256"], 64)
        plan_hashes.append(ph)
        monitors = _validate_monitor_templates(p["monitor_templates"])
        try:
            validate_text_provenance("plan.core_resource_id", p["core_resource_id"])
            validate_text_provenance(
                "plan.sensor_storage_resource_id", p["sensor_storage_resource_id"]
            )
        except ContractReject as exc:
            _reject(exc.rule, exc.message)
        ref_hash, unverified = reference_plan_sha256(
            monitors, p["core_resource_id"], p["sensor_storage_resource_id"]
        )
        # Once Java golden equality + claimed-hash negatives pass, wrong claims REJECT.
        if unverified is None and reject_wrong_claimed_plan_hash(ref_hash, ph):
            _reject(
                "plan_sha256_mismatch",
                "claimed plan_sha256 does not match reference plan-hash INPUT bytes",
            )
        _require_hex("plan.desired_control_checksum", p["desired_control_checksum"], 64)
        _require_hex("plan.desired_recurring_checksum", p["desired_recurring_checksum"], 64)
        demand = p["demand"]
        _object_keys_exact("demand_keys", demand, DEMAND_KEYS)
        _parse_decimal_string(
            "demand.core_bytes",
            demand["core_bytes"],
            allow_zero=True,
            require_positive=False,
            max_frac=0,
            max_value=LONG_MAX,
        )
        _parse_decimal_string(
            "demand.sensor_bytes",
            demand["sensor_bytes"],
            allow_zero=True,
            require_positive=False,
            max_frac=0,
            max_value=LONG_MAX,
        )
        _parse_decimal_string(
            "demand.sensor_work_units",
            demand["sensor_work_units"],
            allow_zero=False,
            require_positive=True,
            max_frac=COEFF_FRAC_DIGITS,
            max_precision=COEFF_PRECISION_DIGITS,
            max_value=LONG_MAX,
        )
        cids = _sorted_unique_strings(
            "plan.coefficient_ids", p["coefficient_ids"], key_name="coefficient_ids"
        )
        aids = _sorted_unique_strings(
            "plan.assumption_ids", p["assumption_ids"], key_name="assumption_ids"
        )
        for cid in cids:
            if cid not in coeff_ids:
                _reject("plan.coefficient_ids", f"unknown coefficient id {cid}")
        for aid in aids:
            if aid not in assumption_ids:
                _reject("plan.assumption_ids", f"unknown assumption id {aid}")
        if not cids or not aids:
            _reject("plan.refs_empty", "coefficient_ids and assumption_ids must be nonempty")
    if plan_hashes != sorted(plan_hashes) or len(set(plan_hashes)) != len(plan_hashes):
        _reject("plans_order", "plans must be sorted unique by plan_sha256")

    # depth already enforced early (NOTE 21)


def encode_artifact(artifact: Mapping[str, Any]) -> Tuple[bytes, str]:
    """Validate semantic artifact, return (canonical_bytes, sha256_hex)."""
    validate_artifact_object(artifact)
    raw = canonical_dumps(artifact)
    if len(raw) > MAX_ARTIFACT_BYTES:
        _reject("artifact_size", f"canonical artifact {len(raw)} exceeds {MAX_ARTIFACT_BYTES}")
    # Round-trip: re-parse and ensure canonical fixed point.
    loaded = _loads_reject_duplicates(raw)
    again = canonical_dumps(loaded)
    if again != raw:
        _reject("canonical_fixed_point", "canonical encoding not stable")
    digest = sha256_hex(raw)
    return raw, digest


def encode_envelope(
    artifact: Mapping[str, Any],
    approval_reference: str,
) -> Tuple[bytes, str, str]:
    """Return (envelope_bytes, artifact_sha256, envelope_sha256)."""
    art_bytes, art_sha = encode_artifact(artifact)
    _require_printable("approval_reference", approval_reference, max_len=MAX_APPROVAL_REF)
    if not re.fullmatch(r"[\x20-\x7E]+", approval_reference):
        _reject("approval_reference", "nonempty ASCII up to 256")
    envelope = {
        "approval_reference": approval_reference,
        "artifact": artifact,
        "artifact_sha256": art_sha,
    }
    # Ensure key order via canonical_dumps sort_keys.
    env_bytes = canonical_dumps(envelope)
    return env_bytes, art_sha, sha256_hex(env_bytes)


def validate_envelope_bytes(data: bytes) -> Tuple[Any, str]:
    """Strict-validate envelope bytes; return (envelope_obj, artifact_sha256)."""
    if data.startswith(b"\xef\xbb\xbf"):
        _reject("bom_forbidden", "UTF-8 BOM forbidden")
    _scan_forbidden_number_tokens(data.decode("utf-8"))
    obj = _loads_reject_duplicates(data)
    if not isinstance(obj, dict):
        _reject("envelope_type", "envelope must be object")
    _object_keys_exact("envelope_keys", obj, ENVELOPE_KEYS)
    _require_printable("approval_reference", obj["approval_reference"], max_len=MAX_APPROVAL_REF)
    artifact = obj["artifact"]
    validate_artifact_object(artifact)
    art_bytes, art_sha = encode_artifact(artifact)
    claimed = obj["artifact_sha256"]
    _require_hex("artifact_sha256", claimed, 64)
    if claimed != art_sha:
        _reject("artifact_sha256_mismatch", "artifact_sha256 does not match canonical artifact")
    # Full envelope must itself be canonical.
    canonical = canonical_dumps(obj)
    if canonical != data:
        _reject("envelope_noncanonical", "input bytes are not canonical UTF-8 compact JSON")
    if len(art_bytes) > MAX_ARTIFACT_BYTES:
        _reject("artifact_size", "artifact too large")
    return obj, art_sha


def validate_artifact_bytes(data: bytes) -> Tuple[Any, str]:
    if data.startswith(b"\xef\xbb\xbf"):
        _reject("bom_forbidden", "UTF-8 BOM forbidden")
    _scan_forbidden_number_tokens(data.decode("utf-8"))
    obj = _loads_reject_duplicates(data)
    validate_artifact_object(obj)
    raw, digest = encode_artifact(obj)
    if raw != data:
        _reject("artifact_noncanonical", "input bytes are not canonical")
    return obj, digest


def assess_contract(artifact: Mapping[str, Any]) -> dict[str, Any]:
    """Return CONTRACT_VALID | ENCODING_ONLY_NOT_VALIDATED | REJECT with reasons.

    Any unresolved item (OPEN ID validator, PLAN_HASH_UNVERIFIED_AGAINST_JAVA,
    incomplete template caught as encoding-only path) forces ENCODING_ONLY.
    Structural/literal violations REJECT.
    """
    open_items = list(open_id_items())
    notes: list[str] = [
        f"product_head={PRODUCT_HEAD}",
        "MonitorTemplate/validate: MonitoringProfileService.java:25-27,81-109",
        "planSha256: QualifiedWorkloadModelService.java:72-76",
        f"ID_VALIDATORS={ID_VALIDATORS}",
    ]
    try:
        # Mutating plan annotations happen inside validate; use a shallow-safe path:
        import copy

        art = copy.deepcopy(dict(artifact))
        validate_artifact_object(art)
        raw, digest = encode_artifact(art)
        if len(raw) > MAX_ARTIFACT_BYTES:
            return {
                "status": STATUS_REJECT,
                "rule": "artifact_size",
                "message": f"canonical artifact {len(raw)} exceeds {MAX_ARTIFACT_BYTES}",
                "notes": notes,
            }
    except C4Error as exc:
        return {
            "status": STATUS_REJECT,
            "rule": exc.rule,
            "message": exc.message,
            "notes": notes,
        }

    # Encoding succeeded. Unresolved items force ENCODING_ONLY.
    unresolved = list(open_items)
    java_ok = java_plan_hash_controls_pass()
    if not java_ok:
        unresolved.append(PLAN_HASH_UNVERIFIED)
    # run_id stays OPEN — no product validator; do not invent one (NOTE 21/23).
    notes.append("run_id validator OPEN — no product validator at de25af59")
    plan_refs = []
    for p in art.get("plans") or []:
        ref_hash, flag = reference_plan_sha256(
            p["monitor_templates"],
            p["core_resource_id"],
            p["sensor_storage_resource_id"],
        )
        plan_refs.append(
            {
                "claimed": p.get("plan_sha256"),
                "python_ref": ref_hash,
                "status": flag,
                "matches_python_ref": p.get("plan_sha256") == ref_hash,
            }
        )
    # OPEN run_id (and any other unresolved item) forces ENCODING_ONLY; never CONTRACT_VALID here.
    out: dict[str, Any] = {
        "status": STATUS_ENCODING_ONLY,
        "artifact_sha256": digest,
        "unresolved": unresolved,
        "plan_hash_refs": plan_refs,
        "notes": notes,
        "java_plan_hash_controls_pass": java_ok,
    }
    if not java_ok:
        out["PLAN_HASH_UNVERIFIED_AGAINST_JAVA"] = PLAN_HASH_UNVERIFIED
    # STATUS_CONTRACT_VALID reserved; unreachable while run_id remains OPEN.
    _ = STATUS_CONTRACT_VALID
    return out
