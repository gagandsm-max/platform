#!/usr/bin/env python3
"""Offline soak accounting analyzer for SOK-01 / SOK-02 clauses (S478-01..04).

Each mandatory workbook clause prints PASS, FAIL or NOT_MEASURED independently.
Missing evidence → NOT_MEASURED (never PASS, never omitted). Parent outcomes stay NOT_RUN.
A caller boolean is never proof of fault eligibility.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import sys
from pathlib import Path
from typing import Any, Iterable

from constants import (
    ACKED_ACCOUNTING_REQUIRED,
    COMPLETENESS_MIN,
    CORE_OUTAGE_DURATION_S,
    CORE_OUTAGE_OFFSET_S,
    MEMORY_GROWTH_MAX,
    PEAK_MEMORY_MAX,
    SILENT_LOSS_MAX,
    SOAK_DURATION_S,
    VERDICT_FAIL,
    VERDICT_NOT_MEASURED,
    VERDICT_PASS,
)
from coverage_map import COVERAGE_MAP, PLANNING_ONLY_NOTE
from loader import SoakInputs, parse_utc

STATS_INTERVAL_S = 60
HOURLY_REQUIRED_HOURS = tuple(range(0, 25))


def _clause(
    outcome: str,
    clause_id: str,
    parent: str,
    detail: dict[str, Any] | None = None,
    message: str = "",
) -> dict[str, Any]:
    return {
        "id": clause_id,
        "parent": parent,
        "verdict": outcome,
        "message": message,
        "detail": detail or {},
    }


def _not_measured(clause_id: str, parent: str, message: str, **detail: Any) -> dict[str, Any]:
    return _clause(VERDICT_NOT_MEASURED, clause_id, parent, detail=detail or None, message=message)


def _fail(clause_id: str, parent: str, message: str, **detail: Any) -> dict[str, Any]:
    return _clause(VERDICT_FAIL, clause_id, parent, detail=detail or None, message=message)


def _pass(clause_id: str, parent: str, message: str, **detail: Any) -> dict[str, Any]:
    return _clause(VERDICT_PASS, clause_id, parent, detail=detail or None, message=message)


def _finite_nonneg(value: Any) -> float | None:
    try:
        x = float(value)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(x) or x < 0:
        return None
    return x


def _positive_limit(value: Any) -> float | None:
    x = _finite_nonneg(value)
    if x is None or x <= 0:
        return None
    return x


def _strict_nonneg_int(value: Any, *, allow_bool: bool = False) -> int | None:
    """Reject bool/str/float coercion; require exact int >= 0."""
    if isinstance(value, bool) and not allow_bool:
        return None
    if type(value) is not int:
        return None
    if value < 0:
        return None
    return value


def _strict_bool(value: Any) -> bool | None:
    if type(value) is not bool:
        return None
    return value


STORE_FIELD_SPECS: dict[str, dict[str, Any]] = {
    "physical_filesystems": {
        "schema": "POC_SOAK_PHYSICAL_FS_V1",
        "required_sample_keys": ("fs_id", "used_bytes", "total_bytes", "unit"),
        "sample_list_key": "filesystems",
        "extra_required": (),
    },
    "storage_headroom_abort": {
        "schema": "POC_SOAK_STORAGE_HEADROOM_V1",
        "required_sample_keys": (),
        "sample_list_key": None,
        "extra_required": ("capacity_bytes", "used_bytes", "abort_before_pct", "decision", "unit"),
    },
    "clickhouse": {
        "schema": "POC_SOAK_CLICKHOUSE_V1",
        "required_sample_keys": ("t", "raw_bytes", "canonical_bytes"),
        "sample_list_key": "samples",
        "extra_required": ("unit",),
    },
    "kafka": {
        "schema": "POC_SOAK_KAFKA_V1",
        "required_sample_keys": ("t", "topic_bytes", "consumer_lag"),
        "sample_list_key": "samples",
        "extra_required": ("unit",),
    },
    "postgres": {
        "schema": "POC_SOAK_POSTGRES_V1",
        "required_sample_keys": ("t", "db_bytes", "wal_bytes"),
        "sample_list_key": "samples",
        "extra_required": ("unit",),
    },
    "spool": {
        "schema": "POC_SOAK_SPOOL_V1",
        "required_sample_keys": (),
        "sample_list_key": None,
        "extra_required": ("pending_records", "pending_bytes", "oldest_age_s", "ack_watermark", "unit"),
    },
    "container_logs": {
        "schema": "POC_SOAK_CONTAINER_LOGS_V1",
        "required_sample_keys": ("container", "bytes", "rotated"),
        "sample_list_key": "containers",
        "extra_required": ("unit",),
    },
}


def _require_bytes_unit(field: str, unit: Any) -> str | None:
    """Bounded unit contract: only literal 'bytes' is accepted; never invent a unit."""
    if unit != "bytes":
        return f"{field} unit must be exact literal 'bytes' (got {unit!r})"
    return None


def _validate_store_block(field: str, block: Any) -> str | None:
    """Return None if structure validated; else reason (never invent PASS)."""
    spec = STORE_FIELD_SPECS[field]
    if not isinstance(block, dict) or not block:
        return f"{field} empty or non-object (no validated schema/time/source/unit)"
    if block.get("schema") != spec["schema"]:
        return f"{field} schema missing or not {spec['schema']}"
    captured = block.get("captured_at")
    if not isinstance(captured, str) or not captured.strip():
        return f"{field} captured_at missing"
    try:
        parse_utc(captured)
    except (ValueError, TypeError):
        return f"{field} captured_at not parseable UTC"
    source = block.get("source")
    if not isinstance(source, str) or not source.strip():
        return f"{field} source missing"
    list_key = spec["sample_list_key"]
    if list_key is not None:
        rows = block.get(list_key)
        if not isinstance(rows, list) or not rows:
            return f"{field}.{list_key} empty (no samples)"
        for row in rows:
            if not isinstance(row, dict):
                return f"{field}.{list_key} entry not object"
            for rk in spec["required_sample_keys"]:
                if rk not in row:
                    return f"{field} sample missing {rk}"
            if field == "physical_filesystems":
                if not isinstance(row.get("fs_id"), str) or not row["fs_id"].strip():
                    return f"{field} fs_id missing"
                if _strict_nonneg_int(row.get("used_bytes")) is None:
                    return f"{field} used_bytes invalid"
                if _strict_nonneg_int(row.get("total_bytes")) is None:
                    return f"{field} total_bytes invalid"
                unit_err = _require_bytes_unit(field, row.get("unit"))
                if unit_err:
                    return unit_err
            if field in ("clickhouse", "kafka", "postgres"):
                t = row.get("t")
                if not isinstance(t, str) or not t.strip():
                    return f"{field} sample t missing"
                try:
                    parse_utc(t)
                except (ValueError, TypeError):
                    return f"{field} sample t not parseable UTC"
                for bk in spec["required_sample_keys"]:
                    if bk == "t":
                        continue
                    if _strict_nonneg_int(row.get(bk)) is None:
                        return f"{field} sample {bk} invalid"
            if field == "container_logs":
                if not isinstance(row.get("container"), str) or not row["container"].strip():
                    return f"{field} container missing"
                if _strict_nonneg_int(row.get("bytes")) is None:
                    return f"{field} bytes invalid"
                if type(row.get("rotated")) is not bool:
                    return f"{field} rotated must be bool"
        if field in ("clickhouse", "kafka", "postgres", "container_logs"):
            unit_err = _require_bytes_unit(field, block.get("unit"))
            if unit_err:
                return unit_err
    if field == "storage_headroom_abort":
        unit_err = _require_bytes_unit(field, block.get("unit"))
        if unit_err:
            return unit_err
        for k in ("capacity_bytes", "used_bytes"):
            if _strict_nonneg_int(block.get(k)) is None:
                return f"{field}.{k} invalid"
        ab = block.get("abort_before_pct")
        if type(ab) is not int or isinstance(ab, bool) or not (0 < ab <= 100):
            return f"{field}.abort_before_pct invalid"
        if not isinstance(block.get("decision"), str) or not block["decision"].strip():
            return f"{field}.decision missing"
    if field == "spool":
        unit_err = _require_bytes_unit(field, block.get("unit"))
        if unit_err:
            return unit_err
        for k in ("pending_records", "pending_bytes", "oldest_age_s"):
            if _strict_nonneg_int(block.get(k)) is None:
                return f"{field}.{k} invalid"
        if not isinstance(block.get("ack_watermark"), str) or not block["ack_watermark"].strip():
            return f"{field}.ack_watermark missing"
    return None



def _fault_applies(
    *,
    offset_s: float,
    resource_id: str | None,
    faults: list[dict[str, Any]],
) -> bool:
    """True only when event time AND resource/device identity match a declared fault.

    Caller booleans are ignored. Empty/missing ``affects`` never excludes anything
    (unbound fault cannot prove eligibility).
    """
    if resource_id is None or resource_id == "":
        return False
    for f in faults:
        try:
            start = float(f.get("start_offset_s"))
            dur = float(f.get("duration_s"))
        except (TypeError, ValueError):
            continue
        if not (start <= offset_s < start + dur):
            continue
        affects = f.get("affects")
        if not isinstance(affects, list) or not affects:
            continue
        if resource_id in affects:
            return True
    return False


def _core_outage_windows(faults: list[dict[str, Any]]) -> list[tuple[float, float]]:
    out: list[tuple[float, float]] = []
    for f in faults:
        if f.get("kind") != "CORE_OUTAGE":
            continue
        try:
            start = float(f.get("start_offset_s"))
            dur = float(f.get("duration_s"))
        except (TypeError, ValueError):
            continue
        out.append((start, start + dur))
    return out


def _in_any_window(offset_s: float, windows: Iterable[tuple[float, float]]) -> bool:
    return any(a <= offset_s < b for a, b in windows)


# ---------------------------------------------------------------------------
# SOK-01 judges
# ---------------------------------------------------------------------------


def judge_manifest_declared_before_t0(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _not_measured("SOK01_MANIFEST_BEFORE_T0", "SOK-01", "soak_manifest.json missing")
    try:
        declared = parse_utc(inp.manifest["declared_at"])
        t0 = parse_utc(inp.manifest["t0"])
    except (KeyError, ValueError, TypeError) as exc:
        return _fail("SOK01_MANIFEST_BEFORE_T0", "SOK-01", f"manifest timestamp parse error: {exc}")
    if declared >= t0:
        return _fail(
            "SOK01_MANIFEST_BEFORE_T0",
            "SOK-01",
            "fault/manifest declared_at is not strictly before t0",
            declared_at=declared.isoformat(),
            t0=t0.isoformat(),
        )
    return _pass(
        "SOK01_MANIFEST_BEFORE_T0",
        "SOK-01",
        "manifest declared before t0",
        declared_at=declared.isoformat(),
        t0=t0.isoformat(),
    )


def judge_duration_24h(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _not_measured("SOK01_DURATION_P16", "SOK-01", "soak_manifest.json missing")
    try:
        t0 = parse_utc(inp.manifest["t0"])
        end = parse_utc(inp.manifest["end"])
    except (KeyError, ValueError, TypeError) as exc:
        return _fail("SOK01_DURATION_P16", "SOK-01", f"manifest t0/end parse error: {exc}")
    length = int((end - t0).total_seconds())
    if length != SOAK_DURATION_S:
        return _fail(
            "SOK01_DURATION_P16",
            "SOK-01",
            "soak length is not exactly P-16 (24 h)",
            length_s=length,
            required_s=SOAK_DURATION_S,
        )
    return _pass("SOK01_DURATION_P16", "SOK-01", "duration is P-16", length_s=length)


def judge_core_outage_schedule(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _not_measured("SOK01_CORE_OUTAGE_H12", "SOK-01", "soak_manifest.json missing")
    faults = list(inp.manifest.get("fault_schedule") or [])
    core = [f for f in faults if f.get("kind") == "CORE_OUTAGE"]
    if len(core) != 1:
        return _fail(
            "SOK01_CORE_OUTAGE_H12",
            "SOK-01",
            "exactly one CORE_OUTAGE required",
            core_outage_count=len(core),
        )
    f0 = core[0]
    try:
        offset = int(f0.get("start_offset_s"))
        dur = int(f0.get("duration_s"))
    except (TypeError, ValueError):
        return _fail("SOK01_CORE_OUTAGE_H12", "SOK-01", "CORE_OUTAGE offsets invalid")
    affects = f0.get("affects")
    if not isinstance(affects, list) or "core" not in affects:
        return _fail(
            "SOK01_CORE_OUTAGE_H12",
            "SOK-01",
            "CORE_OUTAGE must declare affects including 'core'",
            affects=affects,
        )
    if offset != CORE_OUTAGE_OFFSET_S or dur != CORE_OUTAGE_DURATION_S:
        return _fail(
            "SOK01_CORE_OUTAGE_H12",
            "SOK-01",
            "CORE_OUTAGE must be 120 s at hour 12 (offset 43200)",
            start_offset_s=offset,
            duration_s=dur,
        )
    return _pass(
        "SOK01_CORE_OUTAGE_H12",
        "SOK-01",
        "CORE_OUTAGE schedule OK",
        start_offset_s=offset,
        duration_s=dur,
    )


def judge_hourly_grid_binding(inp: SoakInputs) -> dict[str, Any]:
    """Explicit hourly grid + metric + time binding (not only hours 2/24)."""
    if inp.manifest is None:
        return _not_measured(
            "SOK01_HOURLY_GRID_BINDING", "SOK-01", "soak_manifest.json missing"
        )
    if inp.hourly is None:
        return _not_measured(
            "SOK01_HOURLY_GRID_BINDING", "SOK-01", "hourly_snapshots.json missing"
        )
    metric = inp.manifest.get("memory_metric")
    if not isinstance(metric, str) or not metric.strip():
        return _fail(
            "SOK01_HOURLY_GRID_BINDING",
            "SOK-01",
            "manifest memory_metric binding missing",
        )
    try:
        t0 = parse_utc(inp.manifest["t0"])
    except (KeyError, ValueError, TypeError) as exc:
        return _fail("SOK01_HOURLY_GRID_BINDING", "SOK-01", f"manifest t0 parse error: {exc}")

    snaps = list(inp.hourly.get("snapshots") or [])
    by_hour: dict[int, dict[str, Any]] = {}
    for s in snaps:
        try:
            hour = int(s["hour"])
        except (KeyError, TypeError, ValueError):
            return _fail("SOK01_HOURLY_GRID_BINDING", "SOK-01", "hourly snapshot hour invalid")
        if hour in by_hour:
            return _fail(
                "SOK01_HOURLY_GRID_BINDING",
                "SOK-01",
                f"duplicate hourly snapshot for hour {hour}",
            )
        by_hour[hour] = s

    missing_hours = [h for h in HOURLY_REQUIRED_HOURS if h not in by_hour]
    if missing_hours:
        return _not_measured(
            "SOK01_HOURLY_GRID_BINDING",
            "SOK-01",
            "hourly grid incomplete (all hours 0..24 required)",
            missing_hours=missing_hours,
            hours_present=sorted(by_hour),
        )

    for hour, s in by_hour.items():
        try:
            captured = parse_utc(s["captured_at"])
        except (KeyError, ValueError, TypeError) as exc:
            return _fail(
                "SOK01_HOURLY_GRID_BINDING",
                "SOK-01",
                f"hour {hour} captured_at parse error: {exc}",
            )
        expected = t0.timestamp() + hour * 3600
        if abs(captured.timestamp() - expected) > 1e-6:
            return _fail(
                "SOK01_HOURLY_GRID_BINDING",
                "SOK-01",
                f"hour {hour} captured_at not bound to t0+hour",
                captured_at=captured.isoformat(),
                expected_offset_s=hour * 3600,
            )
        if _finite_nonneg(s.get("core_memory_bytes")) is None:
            return _fail(
                "SOK01_HOURLY_GRID_BINDING",
                "SOK-01",
                f"hour {hour} core_memory_bytes not finite nonnegative",
            )
    return _pass(
        "SOK01_HOURLY_GRID_BINDING",
        "SOK-01",
        "hourly grid/metric/time binding OK",
        memory_metric=metric,
        hours=len(by_hour),
    )


def judge_completeness(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _not_measured(
            "SOK01_COMPLETENESS_P17",
            "SOK-01",
            "soak_manifest.json missing (needed for fault windows)",
        )
    if "scheduler_slots.jsonl" in inp.missing:
        return _not_measured(
            "SOK01_COMPLETENESS_P17", "SOK-01", "scheduler_slots.jsonl missing"
        )
    try:
        t0 = parse_utc(inp.manifest["t0"])
        end = parse_utc(inp.manifest["end"])
    except (KeyError, ValueError, TypeError) as exc:
        return _fail("SOK01_COMPLETENESS_P17", "SOK-01", f"manifest t0/end parse error: {exc}")
    if int((end - t0).total_seconds()) != SOAK_DURATION_S:
        return _fail(
            "SOK01_COMPLETENESS_P17",
            "SOK-01",
            "scheduler grid denominator unbound: manifest duration != 86400s",
        )

    faults = list(inp.manifest.get("fault_schedule") or [])
    expected = 0
    completed = 0
    unexplained_sensor_outage_slots = 0
    seen_ids: set[str] = set()

    for slot in inp.slots:
        try:
            slot_id = slot.get("slot_id")
            if not isinstance(slot_id, str) or not slot_id.strip():
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    "slot missing unique logical slot_id",
                )
            if slot_id in seen_ids:
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    f"duplicate slot_id {slot_id!r}",
                )
            seen_ids.add(slot_id)
            device_id = slot.get("device_id")
            if not isinstance(device_id, str) or not device_id.strip():
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    f"slot {slot_id!r} missing device_id",
                )
            scheduled = parse_utc(slot["scheduled_at"])
            offset = (scheduled - t0).total_seconds()
            if "sensor_up" not in slot:
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    f"slot {slot_id!r} sensor_up missing",
                )
            sensor_up = _strict_bool(slot.get("sensor_up"))
            if sensor_up is None:
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    f"slot {slot_id!r} sensor_up must be strict bool",
                )
            exp = _strict_nonneg_int(slot.get("expected"))
            comp = _strict_nonneg_int(slot.get("completed"))
            attempted = _strict_nonneg_int(slot.get("attempted"))
            failed = _strict_nonneg_int(slot.get("failed"))
            missed = _strict_nonneg_int(slot.get("missed"))
            if None in (exp, comp, attempted, failed, missed):
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    f"slot {slot_id!r} counters must be strict nonneg ints "
                    "(no bool/str/float coercion)",
                )
        except (KeyError, ValueError, TypeError) as exc:
            return _fail("SOK01_COMPLETENESS_P17", "SOK-01", f"slot parse error: {exc}")

        for name, val in (
            ("expected", exp),
            ("completed", comp),
            ("attempted", attempted),
            ("failed", failed),
            ("missed", missed),
        ):
            if val is None or val < 0:
                return _fail(
                    "SOK01_COMPLETENESS_P17",
                    "SOK-01",
                    f"slot {slot_id!r} {name} must be nonnegative",
                )
        if offset < 0 or offset >= SOAK_DURATION_S:
            return _fail(
                "SOK01_COMPLETENESS_P17",
                "SOK-01",
                f"slot {slot_id!r} scheduled_at outside [t0,end) grid",
                offset_s=offset,
            )
        # Bind scheduler denominator conservation on the completeness path too.
        if exp != comp + failed + missed or attempted != comp + failed:
            return _fail(
                "SOK01_COMPLETENESS_P17",
                "SOK-01",
                f"slot {slot_id!r} scheduler conservation/denominator binding failed",
                expected=exp,
                attempted=attempted,
                completed=comp,
                failed=failed,
                missed=missed,
            )
        if comp > exp:
            return _fail(
                "SOK01_COMPLETENESS_P17",
                "SOK-01",
                f"slot {slot_id!r} completed ({comp}) > expected ({exp})",
                slot_id=slot_id,
                completed=comp,
                expected=exp,
            )

        # Exclude ONLY when declared fault covers this device at this event time.
        if _fault_applies(offset_s=offset, resource_id=device_id, faults=faults):
            continue
        if not sensor_up:
            unexplained_sensor_outage_slots += 1
        expected += exp
        completed += comp

    if expected == 0:
        return _not_measured(
            "SOK01_COMPLETENESS_P17",
            "SOK-01",
            "no eligible expected samples",
            expected=0,
            completed=0,
        )
    ratio = completed / expected
    verdict = VERDICT_PASS if ratio >= COMPLETENESS_MIN else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK01_COMPLETENESS_P17",
        "SOK-01",
        detail={
            "expected": expected,
            "completed": completed,
            "ratio": ratio,
            "threshold": COMPLETENESS_MIN,
            "unexplained_sensor_outage_slots": unexplained_sensor_outage_slots,
        },
        message=(
            f"completeness {ratio:.6%} vs P-17 {COMPLETENESS_MIN:.1%}"
            + (
                f"; unexplained_sensor_outage_slots={unexplained_sensor_outage_slots}"
                if unexplained_sensor_outage_slots
                else ""
            )
        ),
    )


def judge_scheduler_counters(inp: SoakInputs) -> dict[str, Any]:
    if "scheduler_slots.jsonl" in inp.missing:
        return _not_measured(
            "SOK01_SCHEDULER_COUNTERS", "SOK-01", "scheduler_slots.jsonl missing"
        )
    if not inp.slots:
        return _not_measured(
            "SOK01_SCHEDULER_COUNTERS", "SOK-01", "scheduler_slots.jsonl empty"
        )
    required = ("expected", "attempted", "completed", "failed", "missed")
    for slot in inp.slots:
        vals: dict[str, int] = {}
        for key in required:
            if key not in slot:
                return _fail(
                    "SOK01_SCHEDULER_COUNTERS",
                    "SOK-01",
                    f"slot missing scheduler counter {key}",
                    slot_id=slot.get("slot_id"),
                )
            v = _strict_nonneg_int(slot[key])
            if v is None:
                return _fail(
                    "SOK01_SCHEDULER_COUNTERS",
                    "SOK-01",
                    f"slot {key} must be strict non-negative int (no bool/str/float coercion)",
                    slot_id=slot.get("slot_id"),
                    value=slot[key],
                )
            vals[key] = v
        # Conservation: expected == completed + failed + missed;
        # attempted == completed + failed (every attempt reaches a terminal non-miss state;
        # missed are non-attempts).
        if vals["expected"] != vals["completed"] + vals["failed"] + vals["missed"]:
            return _fail(
                "SOK01_SCHEDULER_COUNTERS",
                "SOK-01",
                "scheduler conservation failed: expected != completed+failed+missed",
                slot_id=slot.get("slot_id"),
                **vals,
            )
        if vals["attempted"] != vals["completed"] + vals["failed"]:
            return _fail(
                "SOK01_SCHEDULER_COUNTERS",
                "SOK-01",
                "scheduler conservation failed: attempted != completed+failed",
                slot_id=slot.get("slot_id"),
                **vals,
            )
    return _pass(
        "SOK01_SCHEDULER_COUNTERS",
        "SOK-01",
        "scheduler counters present and arithmetically conserved on all slots",
        slots=len(inp.slots),
    )


def judge_acked_accounting(inp: SoakInputs) -> dict[str, Any]:
    if "observations.jsonl" in inp.missing:
        return _not_measured(
            "SOK01_ACKED_ACCOUNTING_P27", "SOK-01", "observations.jsonl missing"
        )
    acked = [o for o in inp.observations if o.get("acked_for_deletion") is True]
    if not acked:
        return _pass(
            "SOK01_ACKED_ACCOUNTING_P27",
            "SOK-01",
            "no deletion-ACKed observations in fixture",
            acked=0,
            accounted=0,
            ratio=1.0,
        )
    bad_ids: list[Any] = []
    accounted = 0
    for o in acked:
        oid = o.get("obs_id")
        if not isinstance(oid, str) or not oid.strip():
            bad_ids.append(None)
            continue
        if o.get("accounted") is True:
            accounted += 1
        else:
            bad_ids.append(oid)
    if bad_ids:
        return _fail(
            "SOK01_ACKED_ACCOUNTING_P27",
            "SOK-01",
            "ACKed observation missing valid accounted identity",
            acked=len(acked),
            accounted=accounted,
            lost_obs_ids=bad_ids,
        )
    ratio = accounted / len(acked)
    verdict = VERDICT_PASS if ratio >= ACKED_ACCOUNTING_REQUIRED else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK01_ACKED_ACCOUNTING_P27",
        "SOK-01",
        detail={"acked": len(acked), "accounted": accounted, "ratio": ratio},
        message=f"ACKed accounted {accounted}/{len(acked)}",
    )


def judge_silent_loss(inp: SoakInputs) -> dict[str, Any]:
    if "observations.jsonl" in inp.missing:
        return _not_measured("SOK01_SILENT_LOSS_P28", "SOK-01", "observations.jsonl missing")

    lost_ids: list[str] = []
    invalid_identity = 0
    for o in inp.observations:
        accepted_loss = o.get("state") == "accepted" and o.get("accounted") is not True
        acked_loss = (
            o.get("acked_for_deletion") is True and o.get("accounted") is not True
        )
        if not (accepted_loss or acked_loss):
            continue
        oid = o.get("obs_id")
        if not isinstance(oid, str) or not oid.strip():
            # Known loss with missing/invalid identity must not disappear as count 0.
            invalid_identity += 1
            continue
        lost_ids.append(oid)

    if invalid_identity:
        return _fail(
            "SOK01_SILENT_LOSS_P28",
            "SOK-01",
            "accepted/ACKed loss with missing/invalid obs_id cannot be erased",
            silent_loss_count=len(lost_ids) + invalid_identity,
            invalid_identity_rows=invalid_identity,
            lost_obs_ids=sorted(set(lost_ids)),
        )

    all_lost = sorted(set(lost_ids))
    count = len(all_lost)
    verdict = VERDICT_PASS if count <= SILENT_LOSS_MAX else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK01_SILENT_LOSS_P28",
        "SOK-01",
        detail={"silent_loss_count": count, "lost_obs_ids": all_lost},
        message=f"silent/unexplained loss count={count}",
    )


def judge_obs_state_reconciliation(inp: SoakInputs) -> dict[str, Any]:
    if "observations.jsonl" in inp.missing:
        return _not_measured(
            "SOK01_OBS_STATE_RECONCILIATION", "SOK-01", "observations.jsonl missing"
        )
    if not inp.observations:
        return _not_measured(
            "SOK01_OBS_STATE_RECONCILIATION", "SOK-01", "observations.jsonl empty"
        )
    allowed = {"accepted", "pending", "persisted", "duplicate"}
    seen: set[str] = set()
    counts = {k: 0 for k in allowed}
    for o in inp.observations:
        oid = o.get("obs_id")
        if not isinstance(oid, str) or not oid.strip():
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                "observation missing unique logical obs_id",
            )
        if oid in seen:
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                f"duplicate obs_id {oid!r}",
            )
        seen.add(oid)
        state = o.get("state")
        if state not in allowed:
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                f"observation {oid!r} has invalid state {state!r}",
            )
        counts[str(state)] += 1
        if "raw_row_count" not in o:
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                f"observation {oid!r} raw_row_count missing",
            )
        raw = o.get("raw_row_count")
        if type(raw) is not int or isinstance(raw, bool):
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                f"observation {oid!r} raw_row_count invalid type (strict int required; 0 stays 0)",
            )
        if raw < 0:
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                f"observation {oid!r} raw_row_count negative",
            )
        # Preserve zero; do not coerce to 1. Zero raw rows cannot reconcile accepted identity.
        if state == "accepted" and raw < 1:
            return _fail(
                "SOK01_OBS_STATE_RECONCILIATION",
                "SOK-01",
                f"observation {oid!r} accepted with raw_row_count={raw} (0 stays 0; not coerced)",
            )
        # accepted+accounted+ACKed requires structured independent identity evidence.
        if (
            state == "accepted"
            and o.get("accounted") is True
            and o.get("acked_for_deletion") is True
        ):
            ident = o.get("identity_evidence")
            id_err = _validate_identity_evidence(oid, ident, inp.root)
            if id_err is not None:
                return _not_measured(
                    "SOK01_OBS_STATE_RECONCILIATION",
                    "SOK-01",
                    id_err,
                    obs_id=oid,
                )
    return _pass(
        "SOK01_OBS_STATE_RECONCILIATION",
        "SOK-01",
        "logical observation states reconciled",
        **counts,
        unique_ids=len(seen),
    )


def _validate_identity_evidence(obs_id: str, ident: Any, root: Path) -> str | None:
    """Structured identity evidence only when independently resolved under soak root.

    A bare string/label is not reconciliation. Self-asserted matching labels and
    all-zero digests without a resolvable producer artifact stay NOT_MEASURED.
    """
    if isinstance(ident, str):
        return (
            "identity_evidence must be a structured object with independent identity "
            "fields (bare string/label is not reconciliation)"
        )
    if not isinstance(ident, dict) or not ident:
        return "accepted+accounted+ACKed lacks structured identity_evidence; not PASS"
    required = (
        "schema",
        "obs_id",
        "persisted_identity",
        "accepted_identity",
        "source",
        "evidence_sha256",
    )
    missing = [k for k in required if k not in ident]
    if missing:
        return f"identity_evidence missing fields {missing}"
    if ident.get("schema") != "POC_SOAK_IDENTITY_EVIDENCE_V1":
        return "identity_evidence.schema must be POC_SOAK_IDENTITY_EVIDENCE_V1"
    if ident.get("obs_id") != obs_id:
        return "identity_evidence.obs_id must match observation obs_id"
    for k in ("persisted_identity", "accepted_identity", "source"):
        if not isinstance(ident.get(k), str) or not str(ident.get(k)).strip():
            return f"identity_evidence.{k} must be nonempty string"
    digest = ident.get("evidence_sha256")
    if (
        not isinstance(digest, str)
        or len(digest) != 64
        or any(c not in "0123456789abcdef" for c in digest)
    ):
        return "identity_evidence.evidence_sha256 must be 64-hex"
    if digest == ("0" * 64):
        return (
            "identity_evidence.evidence_sha256 all-zero is not an independent pin; "
            "not reconciled"
        )
    # Claimed identities must agree before producer resolution.
    if ident["persisted_identity"] != ident["accepted_identity"]:
        return (
            "identity_evidence persisted_identity and accepted_identity disagree; "
            "not reconciled"
        )
    source = str(ident["source"]).strip()
    source_path = Path(source)
    if source_path.is_absolute() or ".." in source_path.parts:
        return (
            "identity_evidence.source must be a relative path under the soak root "
            "(no absolute path or ..)"
        )
    try:
        root_resolved = Path(root).resolve()
    except OSError:
        return "identity_evidence soak root not resolvable"
    evidence_path = (root_resolved / source_path).resolve()
    try:
        evidence_path.relative_to(root_resolved)
    except ValueError:
        return "identity_evidence.source escapes soak root"
    if not evidence_path.is_file():
        return (
            f"identity_evidence source {source!r} not resolved under soak root "
            "(missing independent producer evidence)"
        )
    raw = evidence_path.read_bytes()
    actual = hashlib.sha256(raw).hexdigest()
    if actual != digest:
        return (
            "identity_evidence.evidence_sha256 does not match resolved producer "
            "evidence bytes"
        )
    try:
        payload = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return "identity_evidence producer file is not JSON identity payload"
    if not isinstance(payload, dict):
        return "identity_evidence producer payload must be a JSON object"
    if payload.get("obs_id") != obs_id:
        return "identity_evidence producer obs_id does not match observation"
    if payload.get("persisted_identity") != ident["persisted_identity"]:
        return "identity_evidence producer persisted_identity does not match claim"
    if payload.get("accepted_identity") != ident["accepted_identity"]:
        return "identity_evidence producer accepted_identity does not match claim"
    return None


def judge_logical_duplicates(inp: SoakInputs) -> dict[str, Any]:
    if "observations.jsonl" in inp.missing:
        return _not_measured(
            "SOK01_LOGICAL_DUPLICATE_RULE", "SOK-01", "observations.jsonl missing"
        )
    false_logical = []
    raw_extras = 0
    logical_dupes = 0
    for o in inp.observations:
        if "raw_row_count" not in o:
            return _fail(
                "SOK01_LOGICAL_DUPLICATE_RULE",
                "SOK-01",
                "raw_row_count missing",
                obs_id=o.get("obs_id"),
            )
        raw = o.get("raw_row_count")
        if type(raw) is not int or isinstance(raw, bool) or raw < 0:
            return _fail(
                "SOK01_LOGICAL_DUPLICATE_RULE",
                "SOK-01",
                "raw_row_count invalid (strict nonneg int; 0 stays 0; no or-1)",
                obs_id=o.get("obs_id"),
                value=raw,
            )
        if raw > 1:
            raw_extras += raw - 1
        if o.get("state") == "duplicate":
            logical_dupes += 1
        if (
            raw > 1
            and o.get("state") != "duplicate"
            and o.get("counted_as_logical_duplicate") is True
        ):
            false_logical.append(o.get("obs_id"))
    if false_logical:
        return _fail(
            "SOK01_LOGICAL_DUPLICATE_RULE",
            "SOK-01",
            "raw duplicate rows counted as logical duplicates",
            false_logical_duplicate_ids=false_logical,
            raw_extra_rows=raw_extras,
            logical_duplicates=logical_dupes,
        )
    return _pass(
        "SOK01_LOGICAL_DUPLICATE_RULE",
        "SOK-01",
        "raw duplicate rows are not logical duplicates",
        raw_extra_rows=raw_extras,
        logical_duplicates=logical_dupes,
        false_logical_duplicate_ids=[],
    )


def judge_restarts_oom(inp: SoakInputs) -> dict[str, Any]:
    if inp.restart_oom is None:
        return _not_measured("SOK01_RESTART_OOM", "SOK-01", "restart_oom.json missing")
    if inp.manifest is None:
        return _not_measured(
            "SOK01_RESTART_OOM",
            "SOK-01",
            "soak_manifest.json missing (needed to bind fault time/identity)",
        )
    try:
        t0 = parse_utc(inp.manifest["t0"])
    except (KeyError, ValueError, TypeError) as exc:
        return _fail("SOK01_RESTART_OOM", "SOK-01", f"manifest t0 parse error: {exc}")
    faults = list(inp.manifest.get("fault_schedule") or [])

    def _bad_events(rows: list[dict[str, Any]], label: str) -> list[dict[str, Any]]:
        bad: list[dict[str, Any]] = []
        for e in rows:
            try:
                count = int(e.get("count") or 0)
            except (TypeError, ValueError):
                bad.append({**e, "_reason": f"{label} count invalid"})
                continue
            if count <= 0:
                continue
            container = e.get("container")
            if not isinstance(container, str) or not container.strip():
                bad.append({**e, "_reason": f"{label} missing container identity"})
                continue
            try:
                at = parse_utc(e["at"])
            except (KeyError, ValueError, TypeError):
                bad.append({**e, "_reason": f"{label} missing/invalid event time"})
                continue
            offset = (at - t0).total_seconds()
            # Derive eligibility from declared fault only — ignore caller boolean.
            if not _fault_applies(offset_s=offset, resource_id=container, faults=faults):
                bad.append(
                    {
                        **e,
                        "_reason": (
                            f"{label} outside declared fault for container/time "
                            f"(inside_declared_fault={e.get('inside_declared_fault')!r} ignored)"
                        ),
                        "_offset_s": offset,
                    }
                )
        return bad

    bad_restarts = _bad_events(list(inp.restart_oom.get("restarts") or []), "restart")
    bad_oom = _bad_events(list(inp.restart_oom.get("oom_kills") or []), "oom")
    if bad_restarts or bad_oom:
        return _fail(
            "SOK01_RESTART_OOM",
            "SOK-01",
            "restart or OOM outside injected fault window/identity",
            bad_restarts=bad_restarts,
            bad_oom=bad_oom,
        )
    return _pass(
        "SOK01_RESTART_OOM",
        "SOK-01",
        "restarts/OOM bound to declared fault time+identity",
        restarts=inp.restart_oom.get("restarts") or [],
        oom_kills=inp.restart_oom.get("oom_kills") or [],
    )


def judge_error_signatures(inp: SoakInputs) -> dict[str, Any]:
    if inp.error_signatures is None:
        return _not_measured(
            "SOK01_ERROR_SIGNATURES", "SOK-01", "error_signatures.json missing"
        )
    unexplained = [
        s
        for s in (inp.error_signatures.get("signatures") or [])
        if s.get("explained") is not True
    ]
    if unexplained:
        return _fail(
            "SOK01_ERROR_SIGNATURES",
            "SOK-01",
            f"unexplained ERROR signatures={len(unexplained)}",
            unexplained=unexplained,
        )
    return _pass(
        "SOK01_ERROR_SIGNATURES",
        "SOK-01",
        "no unexplained ERROR signatures",
        unexplained_count=0,
    )


def judge_memory_growth(inp: SoakInputs) -> dict[str, Any]:
    # Fail-closed scope: growth PASS requires a VALID complete hourly grid binding.
    # Invalid/incomplete grid => NOT_MEASURED (never PASS independently of grid validity).
    grid = judge_hourly_grid_binding(inp)
    if grid["verdict"] != VERDICT_PASS:
        return _not_measured(
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            "memory growth NOT_MEASURED until hourly grid binding is PASS "
            f"(grid_verdict={grid['verdict']}: {grid.get('message')})",
            grid_verdict=grid["verdict"],
            grid_message=grid.get("message"),
        )
    if inp.hourly is None:
        return _not_measured(
            "SOK01_MEMORY_GROWTH_P18", "SOK-01", "hourly_snapshots.json missing"
        )
    snaps = {}
    for s in inp.hourly.get("snapshots") or []:
        hour = _strict_nonneg_int(s.get("hour"))
        if hour is None:
            return _not_measured(
                "SOK01_MEMORY_GROWTH_P18",
                "SOK-01",
                "hour not strict int under grid-gated growth",
            )
        snaps[hour] = s
    if 2 not in snaps or 24 not in snaps:
        return _not_measured(
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            "hour 2 or hour 24 snapshot missing",
            hours_present=sorted(snaps),
        )
    m2 = _finite_nonneg(snaps[2].get("core_memory_bytes"))
    m24 = _finite_nonneg(snaps[24].get("core_memory_bytes"))
    if m2 is None or m24 is None:
        return _not_measured(
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            "core_memory_bytes missing/invalid at hour 2 or 24",
        )
    if m2 <= 0:
        return _not_measured(
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            "hour-2 core_memory_bytes must be > 0",
        )
    growth = (m24 - m2) / m2
    verdict = VERDICT_PASS if growth <= MEMORY_GROWTH_MAX else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK01_MEMORY_GROWTH_P18",
        "SOK-01",
        detail={"m2": m2, "m24": m24, "growth": growth, "threshold": MEMORY_GROWTH_MAX},
        message=f"memory growth {growth:.6%} vs P-18 {MEMORY_GROWTH_MAX:.1%}",
    )


def _bind_store_captured_at(
    inp: SoakInputs, field: str, block: dict[str, Any]
) -> str | None:
    """Require store captured_at inside the declared soak run; stale snapshots ≠ evidence."""
    if inp.manifest is None:
        return (
            f"{field} captured_at not bound to declared run "
            "(soak_manifest.json missing; schema alone is not PASS)"
        )
    try:
        t0 = parse_utc(inp.manifest["t0"])
        end = parse_utc(inp.manifest["end"])
        captured = parse_utc(block["captured_at"])
    except (KeyError, TypeError, ValueError) as exc:
        return f"{field} cannot bind captured_at to declared run: {exc}"
    if not (t0 <= captured <= end):
        return (
            f"{field} captured_at outside declared run [t0,end] "
            "(stale or foreign snapshot is not this soak's evidence)"
        )
    return None


def _store_block_or_nm(
    inp: SoakInputs, clause_id: str, field: str, missing_message: str
) -> tuple[dict[str, Any] | None, dict[str, Any] | None]:
    """Return (block, None) when structure OK; else (None, NOT_MEASURED clause)."""
    if inp.store_metrics is None:
        return None, _not_measured(clause_id, "SOK-01", "store_metrics.json missing")
    block = inp.store_metrics.get(field)
    if block is None:
        return None, _not_measured(clause_id, "SOK-01", missing_message)
    reason = _validate_store_block(field, block)
    if reason is not None:
        return None, _not_measured(clause_id, "SOK-01", reason, field=field)
    bind_err = _bind_store_captured_at(inp, field, block)
    if bind_err is not None:
        return None, _not_measured(clause_id, "SOK-01", bind_err, field=field)
    return block, None


def judge_physical_fs_usage(inp: SoakInputs) -> dict[str, Any]:
    block, nm = _store_block_or_nm(
        inp,
        "SOK01_PHYSICAL_FS_USAGE",
        "physical_filesystems",
        "physical_filesystems evidence missing (per-backing-FS, no double count)",
    )
    if nm is not None:
        return nm
    assert block is not None
    rows = block["filesystems"]
    seen: set[str] = set()
    for row in rows:
        fs_id = row["fs_id"]
        if fs_id in seen:
            return _fail(
                "SOK01_PHYSICAL_FS_USAGE",
                "SOK-01",
                "duplicate physical fs_id (backing FS must be unique; no double count)",
                fs_id=fs_id,
            )
        seen.add(fs_id)
        used = row["used_bytes"]
        total = row["total_bytes"]
        if total <= 0:
            return _fail(
                "SOK01_PHYSICAL_FS_USAGE",
                "SOK-01",
                "total_bytes must be > 0",
                fs_id=fs_id,
                total_bytes=total,
            )
        if used > total:
            return _fail(
                "SOK01_PHYSICAL_FS_USAGE",
                "SOK-01",
                "used_bytes must not exceed total_bytes",
                fs_id=fs_id,
                used_bytes=used,
                total_bytes=total,
            )
    return _pass(
        "SOK01_PHYSICAL_FS_USAGE",
        "SOK-01",
        "unique physical filesystems with used<=total",
        filesystem_count=len(seen),
    )


def judge_storage_headroom_abort(inp: SoakInputs) -> dict[str, Any]:
    block, nm = _store_block_or_nm(
        inp,
        "SOK01_STORAGE_HEADROOM_ABORT",
        "storage_headroom_abort",
        "capacity headroom / abort-before-80% evidence missing",
    )
    if nm is not None:
        return nm
    assert block is not None
    capacity = block["capacity_bytes"]
    used = block["used_bytes"]
    abort_before_pct = block["abort_before_pct"]
    decision = block["decision"].strip().upper()
    if capacity <= 0:
        return _fail(
            "SOK01_STORAGE_HEADROOM_ABORT",
            "SOK-01",
            "capacity_bytes must be > 0",
            capacity_bytes=capacity,
        )
    if used > capacity:
        return _fail(
            "SOK01_STORAGE_HEADROOM_ABORT",
            "SOK-01",
            "used_bytes exceeds capacity_bytes",
            used_bytes=used,
            capacity_bytes=capacity,
        )
    used_pct = (used * 100.0) / capacity
    # Real <80% headroom oracle (SOK / Lead NOTE 22): usage at or above 80% fails.
    if used_pct >= 80.0:
        return _fail(
            "SOK01_STORAGE_HEADROOM_ABORT",
            "SOK-01",
            "used/capacity must stay below 80% safety headroom",
            used_pct=used_pct,
            used_bytes=used,
            capacity_bytes=capacity,
        )
    # Abort threshold itself must be at or below the 80% safety line.
    if abort_before_pct > 80:
        return _fail(
            "SOK01_STORAGE_HEADROOM_ABORT",
            "SOK-01",
            "abort_before_pct must be <= 80 (abort-before-80% semantics)",
            abort_before_pct=abort_before_pct,
        )
    if decision not in ("ABORT", "CONTINUE"):
        return _fail(
            "SOK01_STORAGE_HEADROOM_ABORT",
            "SOK-01",
            "decision must be ABORT or CONTINUE",
            decision=block["decision"],
        )
    # CONTINUE is only honest while usage remains below the declared abort threshold.
    if decision == "CONTINUE" and used_pct >= float(abort_before_pct):
        return _fail(
            "SOK01_STORAGE_HEADROOM_ABORT",
            "SOK-01",
            "CONTINUE decision contradicts abort_before_pct vs measured usage",
            used_pct=used_pct,
            abort_before_pct=abort_before_pct,
            decision=decision,
        )
    return _pass(
        "SOK01_STORAGE_HEADROOM_ABORT",
        "SOK-01",
        "below-80% headroom and abort decision semantics validated",
        used_pct=used_pct,
        abort_before_pct=abort_before_pct,
        decision=decision,
    )


def _growth_store_not_measured(
    inp: SoakInputs, clause_id: str, field: str, missing: str
) -> dict[str, Any]:
    """Structure may validate; growth measurement stays NOT_MEASURED (no invented PASS)."""
    block, nm = _store_block_or_nm(inp, clause_id, field, missing)
    if nm is not None:
        return nm
    return _not_measured(
        clause_id,
        "SOK-01",
        f"{field} structure present but growth/oracle measurement not established "
        "(schema presence is not PASS)",
        field=field,
    )


def judge_clickhouse_growth(inp: SoakInputs) -> dict[str, Any]:
    return _growth_store_not_measured(
        inp,
        "SOK01_CLICKHOUSE_GROWTH",
        "clickhouse",
        "ClickHouse raw/canonical growth evidence missing",
    )


def judge_kafka_growth(inp: SoakInputs) -> dict[str, Any]:
    return _growth_store_not_measured(
        inp,
        "SOK01_KAFKA_GROWTH",
        "kafka",
        "Kafka growth/lag/retention evidence missing",
    )


def judge_postgres_wal_growth(inp: SoakInputs) -> dict[str, Any]:
    return _growth_store_not_measured(
        inp,
        "SOK01_POSTGRES_WAL_GROWTH",
        "postgres",
        "PostgreSQL DB/WAL growth evidence missing",
    )


def judge_spool_watermark(inp: SoakInputs) -> dict[str, Any]:
    return _growth_store_not_measured(
        inp,
        "SOK01_SPOOL_WATERMARK",
        "spool",
        "Sensor spool pending/bytes/age/ACK watermark evidence missing",
    )


def judge_log_rotation_disk(inp: SoakInputs) -> dict[str, Any]:
    return _growth_store_not_measured(
        inp,
        "SOK01_LOG_ROTATION_DISK",
        "container_logs",
        "container log rotation/disk evidence missing",
    )


def judge_frozen_scope(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _not_measured("SOK01_FROZEN_SCOPE", "SOK-01", "soak_manifest.json missing")
    frozen = inp.manifest.get("frozen_candidate_sha")
    devices = inp.manifest.get("devices_in_scope")
    scenario = inp.manifest.get("scenario_id")
    missing = []
    if not isinstance(frozen, str) or len(frozen) != 40 or any(
        c not in "0123456789abcdef" for c in frozen
    ):
        missing.append("frozen_candidate_sha")
    if not isinstance(devices, list) or len(devices) != 10:
        missing.append("devices_in_scope(10)")
    elif not all(isinstance(d, str) and d.strip() for d in devices):
        missing.append("devices_in_scope(identity)")
    elif len(set(devices)) != len(devices):
        return _fail(
            "SOK01_FROZEN_SCOPE",
            "SOK-01",
            "devices_in_scope must be unique (length alone is insufficient)",
            devices=devices,
        )
    if not isinstance(scenario, str) or not scenario.strip():
        missing.append("scenario_id")
    if missing:
        return _not_measured(
            "SOK01_FROZEN_SCOPE",
            "SOK-01",
            "frozen SHA / 10-device / scenario coverage not established",
            missing_fields=missing,
        )
    return _pass(
        "SOK01_FROZEN_SCOPE",
        "SOK-01",
        "frozen scope declared with unique devices",
        frozen_candidate_sha=frozen,
        devices=len(devices),
        scenario_id=scenario,
    )


def judge_fault_execution_evidence(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _not_measured(
            "SOK01_FAULT_EXECUTION_EVIDENCE", "SOK-01", "soak_manifest.json missing"
        )
    if inp.fault_execution is None:
        return _not_measured(
            "SOK01_FAULT_EXECUTION_EVIDENCE",
            "SOK-01",
            "fault_execution.json missing (actual fault execution vs declared schedule)",
        )
    declared_list = list(inp.manifest.get("fault_schedule") or [])
    if not declared_list:
        return _not_measured(
            "SOK01_FAULT_EXECUTION_EVIDENCE",
            "SOK-01",
            "manifest fault_schedule empty",
        )
    declared_by_id: dict[str, dict[str, Any]] = {}
    for f in declared_list:
        fid = f.get("id")
        if not isinstance(fid, str) or not fid.strip():
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "declared fault missing id",
            )
        if fid in declared_by_id:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                f"duplicate declared fault_id {fid!r}",
            )
        declared_by_id[fid] = f
    executed = inp.fault_execution.get("executed")
    if not isinstance(executed, list) or not executed:
        return _not_measured(
            "SOK01_FAULT_EXECUTION_EVIDENCE",
            "SOK-01",
            "fault_execution.executed empty",
        )
    seen: set[str] = set()
    for ev in executed:
        if not isinstance(ev, dict):
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "executed entry not an object",
            )
        fid = ev.get("fault_id")
        if fid not in declared_by_id:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "executed fault_id not in declared schedule",
                fault_id=fid,
            )
        if fid in seen:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                f"duplicate executed fault_id {fid!r}",
            )
        seen.add(fid)
        decl = declared_by_id[fid]
        actual_start = _strict_nonneg_int(ev.get("actual_start_offset_s"))
        actual_dur = _strict_nonneg_int(ev.get("actual_duration_s"))
        if actual_start is None or actual_dur is None:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "executed fault missing strict actual_start_offset_s/actual_duration_s",
                fault_id=fid,
            )
        decl_start = _strict_nonneg_int(decl.get("start_offset_s"))
        decl_dur = _strict_nonneg_int(decl.get("duration_s"))
        if decl_start is None or decl_dur is None:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "declared fault start/duration not strict ints",
                fault_id=fid,
            )
        if actual_start != decl_start or actual_dur != decl_dur:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "executed fault start/duration does not match declared required execution",
                fault_id=fid,
                actual_start_offset_s=actual_start,
                actual_duration_s=actual_dur,
                declared_start_offset_s=decl_start,
                declared_duration_s=decl_dur,
            )
        outcome = ev.get("outcome")
        exit_code = ev.get("exit_code")
        if outcome not in ("COMPLETED", "SUCCESS"):
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "executed fault outcome must be COMPLETED or SUCCESS",
                fault_id=fid,
                outcome=outcome,
            )
        if type(exit_code) is not int or isinstance(exit_code, bool) or exit_code != 0:
            return _fail(
                "SOK01_FAULT_EXECUTION_EVIDENCE",
                "SOK-01",
                "executed fault exit_code must be strict int 0",
                fault_id=fid,
                exit_code=exit_code,
            )
    missing = sorted(set(declared_by_id) - seen)
    if missing:
        return _fail(
            "SOK01_FAULT_EXECUTION_EVIDENCE",
            "SOK-01",
            "not all declared required executions present in fault_execution",
            missing_fault_ids=missing,
        )
    return _pass(
        "SOK01_FAULT_EXECUTION_EVIDENCE",
        "SOK-01",
        "fault execution proves start/duration/outcome for all declared required executions",
        executed_count=len(executed),
    )


# ---------------------------------------------------------------------------
# SOK-02 judges — 60s coverage mandatory before peak/throttle can PASS
# ---------------------------------------------------------------------------


def _stats_coverage_state(inp: SoakInputs) -> dict[str, Any]:
    """Shared 60s / window / manifest-container coverage assessment."""
    if inp.manifest is None:
        return {"ok": False, "verdict": VERDICT_NOT_MEASURED, "message": "soak_manifest.json missing"}
    if "docker_stats.jsonl" in inp.missing:
        return {"ok": False, "verdict": VERDICT_NOT_MEASURED, "message": "docker_stats.jsonl missing"}
    if not inp.docker_stats:
        return {"ok": False, "verdict": VERDICT_NOT_MEASURED, "message": "docker_stats.jsonl empty"}

    containers = inp.manifest.get("containers_in_scope")
    if not isinstance(containers, list) or not containers or not all(
        isinstance(c, str) and c for c in containers
    ):
        return {
            "ok": False,
            "verdict": VERDICT_FAIL,
            "message": "manifest containers_in_scope missing/invalid",
        }
    containers = list(containers)

    try:
        t0 = parse_utc(inp.manifest["t0"])
        end = parse_utc(inp.manifest["end"])
    except (KeyError, ValueError, TypeError) as exc:
        return {"ok": False, "verdict": VERDICT_FAIL, "message": f"manifest t0/end parse error: {exc}"}

    length = int((end - t0).total_seconds())
    if length != SOAK_DURATION_S:
        return {
            "ok": False,
            "verdict": VERDICT_FAIL,
            "message": "stats coverage requires declared P-16 window",
            "length_s": length,
        }

    faults = list(inp.manifest.get("fault_schedule") or [])
    core_windows = _core_outage_windows(faults)
    # Expected tick offsets: 0,60,...,86400 inclusive → 1441 ticks
    expected_offsets = list(range(0, SOAK_DURATION_S + 1, STATS_INTERVAL_S))

    # Map (container, offset) → row
    by_key: dict[tuple[str, int], dict[str, Any]] = {}
    parse_errors: list[str] = []
    for i, row in enumerate(inp.docker_stats):
        c = row.get("container")
        if not isinstance(c, str) or not c:
            parse_errors.append(f"row {i}: missing container")
            continue
        try:
            captured = parse_utc(row["captured_at"])
        except (KeyError, ValueError, TypeError):
            parse_errors.append(f"row {i}: bad captured_at")
            continue
        offset = int(round((captured - t0).total_seconds()))
        if offset < 0 or offset > SOAK_DURATION_S:
            parse_errors.append(f"row {i}: captured_at outside declared window")
            continue
        if offset % STATS_INTERVAL_S != 0:
            parse_errors.append(f"row {i}: offset {offset} not on 60s grid")
            continue
        key = (c, offset)
        if key in by_key:
            parse_errors.append(f"row {i}: duplicate sample {c}@{offset}")
            continue
        by_key[key] = row

    if parse_errors:
        return {
            "ok": False,
            "verdict": VERDICT_FAIL,
            "message": "docker_stats schema/time binding errors",
            "errors": parse_errors[:40],
        }

    missing: list[str] = []
    for c in containers:
        for off in expected_offsets:
            if (c, off) in by_key:
                continue
            # Planned stopped-Core interval: core samples may be absent only inside CORE_OUTAGE.
            if c == "core" and _in_any_window(float(off), core_windows):
                continue
            missing.append(f"{c}@{off}")

    if missing:
        return {
            "ok": False,
            "verdict": VERDICT_NOT_MEASURED,
            "message": (
                "incomplete 60s stats coverage for declared window/manifest containers "
                f"(missing {len(missing)} samples; two-tick files cannot measure 24h)"
            ),
            "missing_sample_count": len(missing),
            "missing_samples_head": missing[:20],
            "containers_in_scope": containers,
            "expected_ticks_per_container": len(expected_offsets),
        }

    # Validate usage/limit on every present sample for in-scope containers.
    bad_limits: list[str] = []
    for c in containers:
        for off in expected_offsets:
            row = by_key.get((c, off))
            if row is None:
                continue  # planned core outage gap
            usage = _finite_nonneg(row.get("memory_usage_bytes"))
            limit = _positive_limit(row.get("memory_limit_bytes"))
            if usage is None:
                bad_limits.append(f"{c}@{off}: usage not finite nonnegative")
            if limit is None:
                bad_limits.append(f"{c}@{off}: limit not finite positive")
    if bad_limits:
        return {
            "ok": False,
            "verdict": VERDICT_FAIL,
            "message": "in-scope container stats have invalid usage/limit",
            "bad": bad_limits[:40],
        }

    return {
        "ok": True,
        "verdict": VERDICT_PASS,
        "message": "60s coverage complete for declared window and containers",
        "containers_in_scope": containers,
        "ticks": len(expected_offsets),
        "by_key": by_key,
        "t0": t0,
        "core_windows": core_windows,
    }


def judge_stats_coverage_60s(inp: SoakInputs) -> dict[str, Any]:
    state = _stats_coverage_state(inp)
    detail = {k: v for k, v in state.items() if k not in ("by_key", "t0", "ok")}
    return _clause(
        state["verdict"],
        "SOK02_STATS_COVERAGE_60S",
        "SOK-02",
        detail=detail,
        message=state["message"],
    )


def judge_peak_memory(inp: SoakInputs) -> dict[str, Any]:
    state = _stats_coverage_state(inp)
    if not state.get("ok"):
        # Incomplete coverage cannot assert a full-run peak.
        return _clause(
            state["verdict"],
            "SOK02_PEAK_MEMORY_P19",
            "SOK-02",
            detail={k: v for k, v in state.items() if k not in ("by_key", "t0", "ok")},
            message=f"peak clause blocked: {state['message']}",
        )
    by_key: dict[tuple[str, int], dict[str, Any]] = state["by_key"]
    containers: list[str] = state["containers_in_scope"]
    peaks: dict[str, float] = {}
    for c in containers:
        peak = 0.0
        any_sample = False
        for (cc, _off), row in by_key.items():
            if cc != c:
                continue
            any_sample = True
            usage = float(row["memory_usage_bytes"])
            limit = float(row["memory_limit_bytes"])
            peak = max(peak, usage / limit)
        if not any_sample:
            # Only possible for core if entire window is outage — still fail closed.
            return _fail(
                "SOK02_PEAK_MEMORY_P19",
                "SOK-02",
                f"no memory samples for in-scope container {c}",
            )
        peaks[c] = peak
    offenders = {c: r for c, r in peaks.items() if r > PEAK_MEMORY_MAX}
    verdict = VERDICT_PASS if not offenders else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK02_PEAK_MEMORY_P19",
        "SOK-02",
        detail={"peaks": peaks, "threshold": PEAK_MEMORY_MAX, "offenders": offenders},
        message=(
            "all container peaks ≤ P-19"
            if not offenders
            else f"peak exceeds P-19: {offenders}"
        ),
    )


def judge_cpu_throttling_recorded(inp: SoakInputs) -> dict[str, Any]:
    state = _stats_coverage_state(inp)
    if not state.get("ok"):
        return _clause(
            state["verdict"],
            "SOK02_CPU_THROTTLING_RECORDED",
            "SOK-02",
            detail={k: v for k, v in state.items() if k not in ("by_key", "t0", "ok")},
            message=f"throttle clause blocked: {state['message']}",
        )
    by_key: dict[tuple[str, int], dict[str, Any]] = state["by_key"]
    # Prefer explicit throttled counter; do not `or` with a different field as fallback
    # that would invent values. Require one canonical field present; zero is valid.
    missing: list[str] = []
    total_throttled = 0
    prev_by_container: dict[str, int] = {}
    reset_events = 0
    for (c, off) in sorted(by_key.keys(), key=lambda x: (x[0], x[1])):
        row = by_key[(c, off)]
        if "cpu_throttled_periods" not in row:
            missing.append(f"{c}@{off}")
            continue
        try:
            # Zero is valid; do not use `or` fallback that replaces 0.
            val = int(row["cpu_throttled_periods"])
        except (TypeError, ValueError):
            return _fail(
                "SOK02_CPU_THROTTLING_RECORDED",
                "SOK-02",
                "cpu_throttled_periods not an integer",
                container=c,
                offset_s=off,
            )
        if val < 0:
            return _fail(
                "SOK02_CPU_THROTTLING_RECORDED",
                "SOK-02",
                "cpu_throttled_periods negative",
                container=c,
                offset_s=off,
            )
        # Distinguish cumulative counter resets from totals.
        prev = prev_by_container.get(c)
        if prev is not None and val < prev:
            reset_events += 1
            delta = val  # treat post-reset reading as new cumulative base contribution
        else:
            delta = val if prev is None else val - prev
        prev_by_container[c] = val
        total_throttled += max(delta, 0)

    if missing:
        return _not_measured(
            "SOK02_CPU_THROTTLING_RECORDED",
            "SOK-02",
            "cpu_throttled_periods absent on some covered samples",
            rows_missing_throttle_field=missing[:20],
        )
    return _pass(
        "SOK02_CPU_THROTTLING_RECORDED",
        "SOK-02",
        "CPU throttling events recorded (zero valid; cumulative deltas distinguished)",
        throttle_events_delta_sum=total_throttled,
        cumulative_reset_events=reset_events,
        samples=len(by_key),
    )


CLAUSE_JUDGES = [
    judge_manifest_declared_before_t0,
    judge_duration_24h,
    judge_core_outage_schedule,
    judge_hourly_grid_binding,
    judge_completeness,
    judge_scheduler_counters,
    judge_acked_accounting,
    judge_silent_loss,
    judge_obs_state_reconciliation,
    judge_logical_duplicates,
    judge_restarts_oom,
    judge_error_signatures,
    judge_memory_growth,
    judge_physical_fs_usage,
    judge_storage_headroom_abort,
    judge_clickhouse_growth,
    judge_kafka_growth,
    judge_postgres_wal_growth,
    judge_spool_watermark,
    judge_log_rotation_disk,
    judge_frozen_scope,
    judge_fault_execution_evidence,
    judge_stats_coverage_60s,
    judge_peak_memory,
    judge_cpu_throttling_recorded,
]


def analyze(root: Path) -> dict[str, Any]:
    inp = SoakInputs.from_dir(Path(root))
    clauses = [fn(inp) for fn in CLAUSE_JUDGES]
    # Ensure every coverage-map judge id appears exactly once.
    present = {c["id"] for c in clauses}
    expected = {row["judge"] for row in COVERAGE_MAP}
    for missing_id in sorted(expected - present):
        clauses.append(
            _not_measured(
                missing_id,
                "SOK-01" if missing_id.startswith("SOK01_") else "SOK-02",
                f"coverage-map judge {missing_id} not implemented",
            )
        )

    by_parent: dict[str, list[dict[str, Any]]] = {"SOK-01": [], "SOK-02": []}
    for c in clauses:
        by_parent.setdefault(c["parent"], []).append(c)

    def summarize(parent: str) -> dict[str, Any]:
        items = by_parent.get(parent, [])
        counts = {
            VERDICT_PASS: sum(1 for c in items if c["verdict"] == VERDICT_PASS),
            VERDICT_FAIL: sum(1 for c in items if c["verdict"] == VERDICT_FAIL),
            VERDICT_NOT_MEASURED: sum(
                1 for c in items if c["verdict"] == VERDICT_NOT_MEASURED
            ),
        }
        return {
            "parent": parent,
            "parent_outcome": "NOT_RUN",
            "clause_counts": counts,
            "clauses": items,
        }

    report = {
        "schema": "POC_SOAK_ANALYZER_REPORT_V1",
        "root": str(root),
        "missing_inputs": list(inp.missing),
        "live": "OFF",
        "planning_only_note": PLANNING_ONLY_NOTE,
        "coverage_map": COVERAGE_MAP,
        "parent_outcomes": {"SOK-01": "NOT_RUN", "SOK-02": "NOT_RUN"},
        "SOK-01": summarize("SOK-01"),
        "SOK-02": summarize("SOK-02"),
        "clauses": clauses,
    }
    return report


def print_human(report: dict[str, Any]) -> None:
    print("POC soak analyzer — live OFF; parents NOT_RUN; fixture ≠ parent credit")
    print(f"root: {report['root']}")
    if report["missing_inputs"]:
        print(f"missing_inputs: {', '.join(report['missing_inputs'])}")
    for c in report["clauses"]:
        print(f"{c['verdict']:13} {c['parent']:6} {c['id']}: {c['message']}")
    print(
        "parents: SOK-01=NOT_RUN SOK-02=NOT_RUN "
        f"(clause PASS={sum(1 for c in report['clauses'] if c['verdict']=='PASS')} "
        f"FAIL={sum(1 for c in report['clauses'] if c['verdict']=='FAIL')} "
        f"NOT_MEASURED={sum(1 for c in report['clauses'] if c['verdict']=='NOT_MEASURED')})"
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Offline soak SOK-01/SOK-02 analyzer")
    parser.add_argument("fixture_dir", type=Path, help="Directory of offline soak fixtures")
    parser.add_argument("--json-out", type=Path, default=None, help="Optional JSON report path")
    args = parser.parse_args(argv)
    report = analyze(args.fixture_dir)
    print_human(report)
    if args.json_out:
        args.json_out.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    # Exit 0 means report emitted only — NOT a soak assertion PASS (Codex S478).
    return 0


if __name__ == "__main__":
    sys.exit(main())
