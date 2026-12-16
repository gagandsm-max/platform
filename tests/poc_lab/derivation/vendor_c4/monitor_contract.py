#!/usr/bin/env python3
"""Complete MonitorTemplate + plan_sha256 port from product head de25af59.

Source pins (file:line at de25af591b50813aff31f8fd2465034cf59d570c):
- MonitoringProfileService.MonitorTemplate / validate: MonitoringProfileService.java:25-27,81-109
- MonitoringProfileService.text: :110
- QualifiedWorkloadModelService.planSha256: QualifiedWorkloadModelService.java:72-76
- RecurringScheduleBounds constants/validators: RecurringScheduleBounds.java:24-156,230+
- IcmpParams bounds: IcmpParams.java:8-22
- AgentControlService.requireSensorId: AgentControlService.java:616-622

POC / NOT_CERTIFIED. Plan-hash INPUT serialization matches Jackson
ORDER_MAP_ENTRIES_BY_KEYS for Maps and declaration order for Records
(MonitorTemplate / SnmpTemplate / IcmpTemplate / SnmpLimits). C4 artifact
canonical key ordering is a different contract and is unchanged.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
from typing import Any, Mapping, Sequence

PRODUCT_HEAD = "de25af591b50813aff31f8fd2465034cf59d570c"
JAVA_GOLDEN_PATH = Path(__file__).resolve().parent / "fixtures" / "C4_JAVA_GOLDEN.json"
JAVA_GOLDEN_SHA256 = "e954009cc98b6350be60751c460a54e38af0b54318c555721fe1bd4d32e62b6f"

# Closed literals — Lead NOTE 21 §3.1
DIRECTIONS = frozenset({"UP", "DOWN"})
SENSITIVITIES = frozenset({"LOW", "MEDIUM", "HIGH"})

# RecurringScheduleBounds.java:47-66
SCHEDULING_CLASSES = frozenset(
    {
        "LIVENESS",
        "OPERATIONAL_CRITICAL",
        "OPERATIONAL_DETAIL",
        "STATE_TOPOLOGY",
        "INVENTORY",
        "LIFECYCLE",
        "EVENT_STREAM",
        "INVESTIGATION",
    }
)
EXECUTION_CLASSES = frozenset(
    {
        "NETWORK_POLL",
        "STREAMING",
        "INFRA",
        "DISCOVERY",
        "NCM",
        "SYNTHETIC",
    }
)

MAX_ASSIGNMENTS = 512  # RecurringScheduleBounds.java:24
MAX_ID_LEN = 128  # :26
MAX_CLASS_LEN = 64  # :27
MAX_OIDS = 128  # :30
MAX_STRING_LEN = 256  # :25
MIN_CADENCE_MS = 1_000  # :33
MAX_CADENCE_MS = 24 * 60 * 60 * 1_000  # :34
MIN_FRESHNESS_MS = 1  # :35
MAX_FRESHNESS_MS = 24 * 60 * 60 * 1_000  # :36
MIN_EXECUTION_TIMEOUT_MS = 1  # :37
MAX_EXECUTION_TIMEOUT_MS = 60 * 60 * 1_000  # :38
MIN_SNMP_TIMEOUT_MS = 1  # :39
MAX_SNMP_TIMEOUT_MS = 60 * 1_000  # :40
MIN_PORT = 1  # :41
MAX_PORT = 65_535  # :42
MIN_PHASE_VERSION = 1  # :43
# Native Java type ceilings (MonitoringProfileService.phaseVersion int;
# SnmpParams maxOids/maxWalkEntries/maxResults/maxResultBytes int;
# maxBulkRepetitions long). Codex C4-NATIVE-01 / native probe.
JAVA_INT_MAX = 2_147_483_647
JAVA_LONG_MAX = 9_223_372_036_854_775_807
SNMP_OPS = frozenset({"GET", "GETNEXT", "GETBULK", "WALK", "BULKWALK"})
SNMP_VERSIONS = frozenset({"1", "2c", "3"})
SNMP_LIMIT_NATIVE_MAX = {
    "maxOids": JAVA_INT_MAX,
    "maxWalkEntries": JAVA_INT_MAX,
    "maxBulkRepetitions": JAVA_LONG_MAX,
    "maxResults": JAVA_INT_MAX,
    "maxResultBytes": JAVA_INT_MAX,
}

MONITOR_TEMPLATE_KEYS = (
    "monitorDefinitionId",
    "schedulingClass",
    "executionClass",
    "cadenceMs",
    "freshnessMs",
    "phaseVersion",
    "executionTimeoutMs",
    "protocol",
    "snmp",
    "icmp",
)
ICMP_KEYS = ("ipVersion", "samples", "timeoutMs")
SNMP_KEYS = ("port", "version", "operation", "oids", "timeoutMs", "limits")
SNMP_LIMIT_KEYS = (
    "maxOids",
    "maxWalkEntries",
    "maxBulkRepetitions",
    "maxResults",
    "maxResultBytes",
)

STATUS_CONTRACT_VALID = "CONTRACT_VALID"
STATUS_ENCODING_ONLY = "ENCODING_ONLY_NOT_VALIDATED"
STATUS_REJECT = "REJECT"

PLAN_HASH_UNVERIFIED = "PLAN_HASH_UNVERIFIED_AGAINST_JAVA"

# ID validators found / OPEN
ID_VALIDATORS = {
    "monitorDefinitionId": "RecurringScheduleBounds.requireId :84-89 (max 128, nonblank)",
    "schedulingClass": "RecurringScheduleBounds.requireClass + SCHEDULING_CLASSES :92-100,:47-56",
    "executionClass": "RecurringScheduleBounds.requireClass + EXECUTION_CLASSES :92-100,:58-66; NETWORK_POLL required MonitoringProfileService.java:90",
    "coreResourceId": "MonitoringProfileService.text :110 (nonblank, len<=256)",
    "sensorStorageResourceId": "MonitoringProfileService.text :110",
    "storage_resource_id": "MonitoringProfileService.text :110 (same provenance text bound)",
    "sensor_id": "AgentControlService.requireSensorId :616-622 (nonblank, len<=128)",
    "run_id": "OPEN — no product validator found at de25af59 for C4 scope.run_id",
}


class ContractReject(ValueError):
    def __init__(self, rule: str, message: str):
        super().__init__(f"{rule}: {message}")
        self.rule = rule
        self.message = message


def _strict_int(value: Any) -> int:
    if type(value) is not int or isinstance(value, bool):
        raise ContractReject("monitor_templates_int", "strict JSON integer required (no bool/float)")
    return value


def _require_native_int(field: str, value: Any, *, minimum: int, maximum: int) -> int:
    """Strict int within a native Java int/long inclusive range (C4-NATIVE-01)."""
    v = _strict_int(value)
    if v < minimum or v > maximum:
        raise ContractReject(
            field,
            f"{field} out of native range [{minimum}..{maximum}]",
        )
    return v


def _require_str(field: str, value: Any, *, max_len: int) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ContractReject(field, f"{field} required nonblank string")
    if len(value) > max_len:
        raise ContractReject(field, f"{field} exceeds max length {max_len}")
    return value


def validate_direction(value: Any) -> None:
    if value not in DIRECTIONS:
        raise ContractReject(
            "conservative_direction",
            f"must be one of {sorted(DIRECTIONS)} (Lead NOTE 21); got {value!r}",
        )


def validate_sensitivity(value: Any) -> None:
    if value not in SENSITIVITIES:
        raise ContractReject(
            "sensitivity",
            f"must be one of {sorted(SENSITIVITIES)} (Lead NOTE 21); got {value!r}",
        )


def validate_text_provenance(field: str, value: Any) -> str:
    """MonitoringProfileService.text :110."""
    if not isinstance(value, str) or not value.strip() or len(value) > 256:
        raise ContractReject(field, "Bounded nonblank provenance required (text :110)")
    return value


def validate_sensor_id(value: Any) -> str:
    """AgentControlService.requireSensorId :616-622."""
    if not isinstance(value, str) or not value.strip() or len(value) > 128:
        raise ContractReject("sensor_id", "sensorId must be 1..128 characters (:616-622)")
    return value


def validate_complete_monitor_template(tmpl: Any) -> dict[str, Any]:
    """Port of MonitoringProfileService.validate monitor loop :85-103."""
    if not isinstance(tmpl, dict):
        raise ContractReject("monitor_templates_type", "each monitor template must be object")
    missing = [k for k in MONITOR_TEMPLATE_KEYS if k not in tmpl]
    extra = [k for k in tmpl if k not in MONITOR_TEMPLATE_KEYS]
    if missing or extra:
        raise ContractReject(
            "monitor_template_incomplete",
            f"complete MonitorTemplate required; missing={missing} extra={extra}",
        )
    ordered = {k: tmpl[k] for k in MONITOR_TEMPLATE_KEYS}

    mid = _require_str("monitorDefinitionId", ordered["monitorDefinitionId"], max_len=MAX_ID_LEN)
    sched = _require_str("schedulingClass", ordered["schedulingClass"], max_len=MAX_CLASS_LEN)
    if sched not in SCHEDULING_CLASSES:
        raise ContractReject("schedulingClass", f"invalid schedulingClass {sched!r}")
    execution_class = _require_str(
        "executionClass", ordered["executionClass"], max_len=MAX_CLASS_LEN
    )
    if execution_class not in EXECUTION_CLASSES:
        raise ContractReject(
            "executionClass", f"invalid executionClass {execution_class!r}"
        )
    if execution_class != "NETWORK_POLL":
        raise ContractReject(
            "executionClass", "Recurring network polling execution required (:90)"
        )

    cadence = _strict_int(ordered["cadenceMs"])
    if not (MIN_CADENCE_MS <= cadence <= MAX_CADENCE_MS):
        raise ContractReject("cadenceMs", "cadenceMs out of bounds")
    freshness = _strict_int(ordered["freshnessMs"])
    if not (MIN_FRESHNESS_MS <= freshness <= MAX_FRESHNESS_MS):
        raise ContractReject("freshnessMs", "freshnessMs out of bounds")
    phase = _require_native_int(
        "phaseVersion",
        ordered["phaseVersion"],
        minimum=MIN_PHASE_VERSION,
        maximum=JAVA_INT_MAX,
    )
    timeout = _strict_int(ordered["executionTimeoutMs"])
    if not (MIN_EXECUTION_TIMEOUT_MS <= timeout <= MAX_EXECUTION_TIMEOUT_MS):
        raise ContractReject("executionTimeoutMs", "executionTimeoutMs out of bounds")
    if timeout > cadence:
        raise ContractReject("executionTimeoutMs", "Execution must fit cadence (:93)")

    protocol = _require_str("protocol", ordered["protocol"], max_len=32)
    if protocol not in ("ICMP", "SNMP"):
        raise ContractReject("protocol", "unsupported protocol")

    snmp = ordered["snmp"]
    icmp = ordered["icmp"]
    if protocol == "SNMP":
        if snmp is None or icmp is not None:
            raise ContractReject("snmp", "SNMP-only parameters required (:96)")
        ordered["snmp"] = _validate_snmp(snmp, execution_timeout_ms=timeout)
        ordered["icmp"] = None
    else:
        if icmp is None or snmp is not None:
            raise ContractReject("icmp", "ICMP-only parameters required (:100)")
        ordered["icmp"] = _validate_icmp(icmp, execution_timeout_ms=timeout)
        ordered["snmp"] = None
    # silence unused
    _ = mid
    return ordered


def _validate_icmp(icmp: Any, *, execution_timeout_ms: int) -> dict[str, Any]:
    """IcmpTemplate + IcmpParams bounds (no target in template). IcmpParams.java:8-22."""
    if not isinstance(icmp, dict):
        raise ContractReject("icmp", "icmp must be object")
    missing = [k for k in ICMP_KEYS if k not in icmp]
    extra = [k for k in icmp if k not in ICMP_KEYS]
    if missing or extra:
        raise ContractReject("icmp", f"icmp keys must be exactly {ICMP_KEYS}; missing={missing} extra={extra}")
    ip_version = _strict_int(icmp["ipVersion"])
    if ip_version not in (4, 6):
        raise ContractReject("icmp.ipVersion", "ipVersion must be 4 or 6")
    samples = _strict_int(icmp["samples"])
    if not (1 <= samples <= 8):
        raise ContractReject("icmp.samples", "samples must be 1..8 (IcmpParams.java:13)")
    timeout_ms = _strict_int(icmp["timeoutMs"])
    if not (1 <= timeout_ms <= 10_000):
        raise ContractReject("icmp.timeoutMs", "timeoutMs must be 1..10000")
    if samples * timeout_ms > execution_timeout_ms:
        raise ContractReject("icmp", "ICMP sample budget exceeds execution timeout (:102)")
    return {"ipVersion": ip_version, "samples": samples, "timeoutMs": timeout_ms}


def _validate_snmp(snmp: Any, *, execution_timeout_ms: int) -> dict[str, Any]:
    """SnmpTemplate + requireSnmp (RecurringScheduleBounds.java:230+)."""
    if not isinstance(snmp, dict):
        raise ContractReject("snmp", "snmp must be object")
    missing = [k for k in SNMP_KEYS if k not in snmp]
    extra = [k for k in snmp if k not in SNMP_KEYS]
    if missing or extra:
        raise ContractReject("snmp", f"snmp keys must be exactly {SNMP_KEYS}; missing={missing} extra={extra}")
    port = _strict_int(snmp["port"])
    if not (MIN_PORT <= port <= MAX_PORT):
        raise ContractReject("snmp.port", "snmp.port out of bounds")
    version = _require_str("snmp.version", snmp["version"], max_len=32)
    if version not in SNMP_VERSIONS:
        raise ContractReject("snmp.version", "unsupported snmp.version")
    operation = _require_str("snmp.operation", snmp["operation"], max_len=32)
    if operation.upper() not in SNMP_OPS:
        raise ContractReject("snmp.operation", "Bounded read-only SNMP operation required (:98)")
    oids = snmp["oids"]
    if not isinstance(oids, list) or not oids:
        raise ContractReject("snmp.oids", "snmp.oids is required")
    if len(oids) > MAX_OIDS:
        raise ContractReject("snmp.oids", f"snmp.oids exceeds max {MAX_OIDS}")
    clean_oids = []
    for oid in oids:
        clean_oids.append(_require_str("snmp.oids[]", oid, max_len=MAX_STRING_LEN))
    timeout_ms = _strict_int(snmp["timeoutMs"])
    if not (MIN_SNMP_TIMEOUT_MS <= timeout_ms <= MAX_SNMP_TIMEOUT_MS):
        raise ContractReject("snmp.timeoutMs", "snmp.timeoutMs out of bounds")
    if timeout_ms > execution_timeout_ms:
        raise ContractReject("snmp.timeoutMs", "SNMP timeout exceeds execution timeout (:98)")
    limits = snmp["limits"]
    if not isinstance(limits, dict):
        raise ContractReject("snmp.limits", "snmp.limits is required")
    missing_l = [k for k in SNMP_LIMIT_KEYS if k not in limits]
    extra_l = [k for k in limits if k not in SNMP_LIMIT_KEYS]
    if missing_l or extra_l:
        raise ContractReject(
            "snmp.limits",
            f"limits keys must be exactly {SNMP_LIMIT_KEYS}; missing={missing_l} extra={extra_l}",
        )
    clean_limits = {}
    for k in SNMP_LIMIT_KEYS:
        # Positive and within native Java int32/int64 (C4-NATIVE-01); do not accept max+1.
        v = _require_native_int(
            f"snmp.limits.{k}",
            limits[k],
            minimum=1,
            maximum=SNMP_LIMIT_NATIVE_MAX[k],
        )
        clean_limits[k] = v
    return {
        "port": port,
        "version": version,
        "operation": operation,
        "oids": clean_oids,
        "timeoutMs": timeout_ms,
        "limits": clean_limits,
    }


def validate_monitor_templates_complete(templates: Any) -> list[dict[str, Any]]:
    if not isinstance(templates, list) or not templates:
        raise ContractReject("monitor_templates_empty", "monitor_templates must be nonempty")
    if len(templates) > MAX_ASSIGNMENTS:
        raise ContractReject("monitor_templates_count", "exceeds MAX_ASSIGNMENTS 512")
    ids: set[str] = set()
    out: list[dict[str, Any]] = []
    for tmpl in templates:
        validated = validate_complete_monitor_template(tmpl)
        mid = validated["monitorDefinitionId"]
        if mid in ids:
            raise ContractReject("monitorDefinitionId", "Distinct monitor identities required (:86)")
        ids.add(mid)
        out.append(validated)
    return out


def _snmp_limits_record(limits: Mapping[str, Any]) -> dict[str, Any]:
    return {k: limits[k] for k in SNMP_LIMIT_KEYS}


def _snmp_record(snmp: Mapping[str, Any] | None) -> dict[str, Any] | None:
    if snmp is None:
        return None
    return {
        "port": snmp["port"],
        "version": snmp["version"],
        "operation": snmp["operation"],
        "oids": list(snmp["oids"]),
        "timeoutMs": snmp["timeoutMs"],
        "limits": _snmp_limits_record(snmp["limits"]),
    }


def _icmp_record(icmp: Mapping[str, Any] | None) -> dict[str, Any] | None:
    if icmp is None:
        return None
    return {k: icmp[k] for k in ICMP_KEYS}


def _monitor_record(monitor: Mapping[str, Any]) -> dict[str, Any]:
    """MonitorTemplate record fields in Java declaration order (not map-sorted)."""
    return {
        "monitorDefinitionId": monitor["monitorDefinitionId"],
        "schedulingClass": monitor["schedulingClass"],
        "executionClass": monitor["executionClass"],
        "cadenceMs": monitor["cadenceMs"],
        "freshnessMs": monitor["freshnessMs"],
        "phaseVersion": monitor["phaseVersion"],
        "executionTimeoutMs": monitor["executionTimeoutMs"],
        "protocol": monitor["protocol"],
        "snmp": _snmp_record(monitor.get("snmp")),
        "icmp": _icmp_record(monitor.get("icmp")),
    }


def serialize_plan_hash_input(
    monitors: Sequence[Mapping[str, Any]],
    core_resource_id: str,
    sensor_storage_resource_id: str,
) -> bytes:
    """Exact plan-hash INPUT bytes for QualifiedWorkloadModelService.planSha256.

    Top-level object is a Map → keys sorted (Jackson ORDER_MAP_ENTRIES_BY_KEYS).
    Nested MonitorTemplate / SnmpTemplate / IcmpTemplate / limits are Records →
    declaration order only. Do not use recursive sort_keys.
    """
    # Map.of payload: sort map entries by key; leave record bodies declaration-ordered.
    payload = {
        "coreResourceId": core_resource_id,
        "monitors": [_monitor_record(m) for m in monitors],
        "schema": 1,
        "sensorStorageResourceId": sensor_storage_resource_id,
    }
    ordered_map = {k: payload[k] for k in sorted(payload.keys())}
    return json.dumps(
        ordered_map, ensure_ascii=False, separators=(",", ":"), sort_keys=False
    ).encode("utf-8")


def reference_plan_sha256(
    monitors: Sequence[Mapping[str, Any]],
    core_resource_id: str,
    sensor_storage_resource_id: str,
) -> tuple[str, str | None]:
    """SHA-256 of plan-hash INPUT matching QualifiedWorkloadModelService.planSha256 :72-76.

    Second return is PLAN_HASH_UNVERIFIED_AGAINST_JAVA when Java golden equality
    or wrong-claimed-hash negatives fail; otherwise None.
    """
    raw = serialize_plan_hash_input(monitors, core_resource_id, sensor_storage_resource_id)
    digest = hashlib.sha256(raw).hexdigest()
    flag = None if java_plan_hash_controls_pass() else PLAN_HASH_UNVERIFIED
    return digest, flag


def load_java_golden() -> dict[str, Any]:
    raw = JAVA_GOLDEN_PATH.read_bytes()
    digest = hashlib.sha256(raw).hexdigest()
    if digest != JAVA_GOLDEN_SHA256:
        raise ContractReject(
            "java_golden_digest",
            f"C4_JAVA_GOLDEN.json SHA-256 {digest} != pinned {JAVA_GOLDEN_SHA256}",
        )
    if len(digest) != 64:
        raise ContractReject("java_golden_digest", "digest length must be 64 hex")
    return json.loads(raw.decode("utf-8"))


def java_plan_hash_equality_ok() -> bool:
    """True iff every pinned golden case's exact UTF-8 bytes and SHA match reference."""
    try:
        data = load_java_golden()
    except (OSError, ContractReject, json.JSONDecodeError, UnicodeDecodeError):
        return False
    cases = data.get("cases")
    if not isinstance(cases, list) or len(cases) != 6:
        return False
    for case in cases:
        monitors = case["monitor_templates"]
        raw = serialize_plan_hash_input(
            monitors, case["core_resource_id"], case["sensor_storage_resource_id"]
        )
        java_raw = case["java_plan_hash_input_utf8"].encode("utf-8")
        if raw != java_raw:
            return False
        digest = hashlib.sha256(raw).hexdigest()
        if digest != case["plan_sha256"] or len(digest) != 64:
            return False
    return True


def reject_wrong_claimed_plan_hash(computed: str, claimed: str) -> bool:
    """Return True when a claimed hash must be rejected (mismatch)."""
    if (
        not isinstance(computed, str)
        or not isinstance(claimed, str)
        or len(computed) != 64
        or len(claimed) != 64
        or any(c not in "0123456789abcdef" for c in computed + claimed)
    ):
        return True
    return computed != claimed


def java_claimed_hash_negatives_ok() -> bool:
    """Wrong claimed hashes must be rejected; matching claim must not be rejected."""
    if not java_plan_hash_equality_ok():
        return False
    data = load_java_golden()
    for case in data["cases"]:
        raw = serialize_plan_hash_input(
            case["monitor_templates"],
            case["core_resource_id"],
            case["sensor_storage_resource_id"],
        )
        digest = hashlib.sha256(raw).hexdigest()
        wrong = "0" * 64
        flipped = ("0" if digest[0] == "f" else "f") + digest[1:]
        if not reject_wrong_claimed_plan_hash(digest, wrong):
            return False
        if not reject_wrong_claimed_plan_hash(digest, flipped):
            return False
        if reject_wrong_claimed_plan_hash(digest, digest):
            return False
    return True


_JAVA_CONTROLS_CACHE: bool | None = None


def java_plan_hash_controls_pass() -> bool:
    global _JAVA_CONTROLS_CACHE
    if _JAVA_CONTROLS_CACHE is None:
        _JAVA_CONTROLS_CACHE = java_plan_hash_equality_ok() and java_claimed_hash_negatives_ok()
    return _JAVA_CONTROLS_CACHE


def open_id_items() -> list[str]:
    return [k for k, v in ID_VALIDATORS.items() if v.startswith("OPEN")]
