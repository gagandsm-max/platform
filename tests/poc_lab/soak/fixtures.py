"""Synthetic offline soak fixtures for failing-first / boundary controls."""

from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

from constants import CORE_OUTAGE_DURATION_S, CORE_OUTAGE_OFFSET_S, SOAK_DURATION_S

UTC = timezone.utc
T0 = datetime(2026, 12, 27, 1, 0, 0, tzinfo=UTC)
DECLARED = T0 - timedelta(hours=1)
END = T0 + timedelta(seconds=SOAK_DURATION_S)


def _iso(dt: datetime) -> str:
    return dt.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def _write_json(path: Path, obj: Any) -> None:
    path.write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def _write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    with path.open("w", encoding="utf-8") as fh:
        for row in rows:
            fh.write(json.dumps(row, sort_keys=True) + "\n")


def base_manifest(
    *,
    declared_at: datetime = DECLARED,
    t0: datetime = T0,
    end: datetime = END,
    faults: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    if faults is None:
        faults = [
            {
                "id": "core-outage-h12",
                "kind": "CORE_OUTAGE",
                "start_offset_s": CORE_OUTAGE_OFFSET_S,
                "duration_s": CORE_OUTAGE_DURATION_S,
                "affects": ["core"],
            }
        ]
    return {
        "schema": "POC_SOAK_MANIFEST_V1",
        "declared_at": _iso(declared_at),
        "t0": _iso(t0),
        "end": _iso(end),
        "fault_schedule": faults,
        "memory_metric": "cgroup_memory_current_bytes",
        "containers_in_scope": ["core", "sensor"],
    }


def base_hourly(
    *,
    m2: int = 1_000_000_000,
    m24: int | None = None,
    skip_hours: set[int] | None = None,
) -> dict[str, Any]:
    if m24 is None:
        m24 = m2  # 0% growth
    skip = skip_hours or set()
    snaps = []
    for hour in range(0, 25):
        if hour in skip:
            continue
        mem = m2 if hour < 24 else m24
        if hour == 2:
            mem = m2
        if hour == 24:
            mem = m24
        # linear-ish for other hours (unused by growth clause)
        if hour not in (2, 24):
            mem = m2
        snaps.append(
            {
                "hour": hour,
                "captured_at": _iso(T0 + timedelta(hours=hour)),
                "core_memory_bytes": mem,
                "container_restarts": {"core": 0, "sensor": 0},
                "oom_kills": {"core": 0, "sensor": 0},
                "sensor_up": True,
            }
        )
    return {"schema": "POC_SOAK_HOURLY_V1", "snapshots": snaps}


def slots_for_completeness(
    *,
    expected: int,
    completed: int,
    unexplained_sensor_down_missed: int = 0,
) -> list[dict[str, Any]]:
    """Build eligible slots yielding completed/expected ratio.

    All slots outside the hour-12 fault window. Optionally append Sensor-down
    slots that remain eligible (unexplained outage).
    """
    rows: list[dict[str, Any]] = []
    # Place samples at hour 1 (well before fault) — one expected each.
    # Use enough slots to express the ratio exactly.
    for i in range(expected):
        rows.append(
            {
                "slot_id": f"d01-{i:06d}",
                "device_id": "D01",
                "scheduled_at": _iso(T0 + timedelta(seconds=3600 + i)),
                "sensor_up": True,
                "expected": 1,
                "attempted": 1 if i < completed else 0,
                "completed": 1 if i < completed else 0,
                "failed": 0,
                "missed": 0 if i < completed else 1,
            }
        )
    for j in range(unexplained_sensor_down_missed):
        idx = expected + j
        rows.append(
            {
                "slot_id": f"d01-down-{j:06d}",
                "device_id": "D01",
                "scheduled_at": _iso(T0 + timedelta(seconds=7200 + j)),
                "sensor_up": False,
                "expected": 1,
                "attempted": 0,
                "completed": 0,
                "failed": 0,
                "missed": 1,
            }
        )
    return rows


def base_observations(
    *,
    lost_acked: int = 0,
    raw_dup_rows: int = 0,
    mark_raw_as_logical_dup: bool = False,
) -> list[dict[str, Any]]:
    rows = [
        {
            "obs_id": "obs-0001",
            "state": "accepted",
            "acked_for_deletion": True,
            "accounted": True,
            "raw_row_count": 1,
        },
        {
            "obs_id": "obs-0002",
            "state": "persisted",
            "acked_for_deletion": True,
            "accounted": True,
            "raw_row_count": 1,
        },
        {
            "obs_id": "obs-0003",
            "state": "pending",
            "acked_for_deletion": False,
            "accounted": True,
            "raw_row_count": 1,
        },
    ]
    if lost_acked:
        rows.append(
            {
                "obs_id": "obs-lost-acked",
                "state": "accepted",
                "acked_for_deletion": True,
                "accounted": False,
                "raw_row_count": 1,
            }
        )
    if raw_dup_rows:
        row = {
            "obs_id": "obs-raw-dup",
            "state": "accepted",
            "acked_for_deletion": True,
            "accounted": True,
            "raw_row_count": raw_dup_rows,
        }
        if mark_raw_as_logical_dup:
            row["counted_as_logical_duplicate"] = True
        rows.append(row)
    return rows


def base_docker_stats(
    *,
    peak_ratio: float = 0.50,
    include_throttle: bool = True,
    containers: tuple[str, ...] = ("core", "sensor"),
    dense_60s: bool = False,
    skip_core_during_outage: bool = True,
) -> list[dict[str, Any]]:
    """Sparse (2-tick) by default — cannot PASS full-run peak/throttle.

    Set dense_60s=True for a complete 0..86400 / 60s grid (SOK-02 PASS path).
    """
    rows: list[dict[str, Any]] = []
    limit = 1_000_000_000
    usage = int(limit * peak_ratio)
    if dense_60s:
        offsets = list(range(0, SOAK_DURATION_S + 1, 60))
    else:
        offsets = [0, 60]
    outage_start = CORE_OUTAGE_OFFSET_S
    outage_end = CORE_OUTAGE_OFFSET_S + CORE_OUTAGE_DURATION_S
    for off in offsets:
        for c in containers:
            if (
                dense_60s
                and skip_core_during_outage
                and c == "core"
                and outage_start <= off < outage_end
            ):
                continue
            row: dict[str, Any] = {
                "captured_at": _iso(T0 + timedelta(seconds=off)),
                "container": c,
                "memory_usage_bytes": usage,
                "memory_limit_bytes": limit,
            }
            if include_throttle:
                # Canonical cumulative counter; zero is valid (no `or` fallback).
                row["cpu_throttled_periods"] = 0
            rows.append(row)
    return rows


def base_restart_oom(
    *,
    restart_outside_fault: bool = False,
    restart_inside_fault: bool = False,
) -> dict[str, Any]:
    restarts: list[dict[str, Any]] = []
    if restart_inside_fault:
        restarts.append(
            {
                "container": "core",
                "count": 1,
                "at": _iso(T0 + timedelta(seconds=CORE_OUTAGE_OFFSET_S + 5)),
                "inside_declared_fault": True,
            }
        )
    if restart_outside_fault:
        restarts.append(
            {
                "container": "sensor",
                "count": 1,
                "at": _iso(T0 + timedelta(hours=3)),
                "inside_declared_fault": False,
            }
        )
    return {
        "schema": "POC_SOAK_RESTART_OOM_V1",
        "restarts": restarts,
        "oom_kills": [],
    }


def base_errors(*, unexplained: int = 0) -> dict[str, Any]:
    sigs = []
    if unexplained:
        for i in range(unexplained):
            sigs.append(
                {
                    "id": f"E-UNEX-{i}",
                    "count": 1,
                    "explained": False,
                }
            )
    else:
        sigs.append(
            {
                "id": "E-CORE-TIMEOUT",
                "count": 2,
                "explained": True,
                "explanation": "inside hour-12 outage",
            }
        )
    return {"schema": "POC_SOAK_ERROR_SIG_V1", "signatures": sigs}


def write_bundle(
    root: Path,
    *,
    manifest: dict[str, Any] | None = None,
    hourly: dict[str, Any] | None = None,
    slots: list[dict[str, Any]] | None = None,
    observations: list[dict[str, Any]] | None = None,
    docker_stats: list[dict[str, Any]] | None = None,
    restart_oom: dict[str, Any] | None = None,
    errors: dict[str, Any] | None = None,
    store_metrics: dict[str, Any] | None = None,
    fault_execution: dict[str, Any] | None = None,
    omit: set[str] | None = None,
) -> Path:
    root.mkdir(parents=True, exist_ok=True)
    omit = omit or set()
    if "soak_manifest.json" not in omit:
        _write_json(root / "soak_manifest.json", manifest if manifest is not None else base_manifest())
    if "hourly_snapshots.json" not in omit:
        _write_json(root / "hourly_snapshots.json", hourly if hourly is not None else base_hourly())
    if "scheduler_slots.jsonl" not in omit:
        # default: 1000/1000 = 100%
        _write_jsonl(
            root / "scheduler_slots.jsonl",
            slots if slots is not None else slots_for_completeness(expected=1000, completed=1000),
        )
    if "observations.jsonl" not in omit:
        _write_jsonl(
            root / "observations.jsonl",
            observations if observations is not None else base_observations(),
        )
    if "docker_stats.jsonl" not in omit:
        _write_jsonl(
            root / "docker_stats.jsonl",
            docker_stats if docker_stats is not None else base_docker_stats(),
        )
    if "restart_oom.json" not in omit:
        _write_json(
            root / "restart_oom.json",
            restart_oom if restart_oom is not None else base_restart_oom(),
        )
    if "error_signatures.json" not in omit:
        _write_json(
            root / "error_signatures.json",
            errors if errors is not None else base_errors(),
        )
    if "store_metrics.json" not in omit and store_metrics is not None:
        _write_json(root / "store_metrics.json", store_metrics)
    if "fault_execution.json" not in omit and fault_execution is not None:
        _write_json(root / "fault_execution.json", fault_execution)
    return root


# --- named fixture factories used by tests ---


def fixture_green(root: Path) -> Path:
    """Implemented arithmetic clauses PASS; missing store/scope evidence → NOT_MEASURED.

    Sparse 2-tick stats intentionally cannot PASS full-run SOK-02 peak/throttle.
    Parents remain NOT_RUN. Fixture PASS ≠ parent workbook credit.
    """
    # 995/1000 = 99.5% exact boundary pass
    return write_bundle(
        root,
        slots=slots_for_completeness(expected=1000, completed=995),
        hourly=base_hourly(m2=1_000_000_000, m24=1_200_000_000),  # exactly 20.0%
        docker_stats=base_docker_stats(peak_ratio=0.90),  # sparse — NOT_MEASURED for peaks
        restart_oom=base_restart_oom(restart_inside_fault=True),
        observations=base_observations(raw_dup_rows=3),  # raw extras, not logical
    )


def fixture_completeness_995_pass(root: Path) -> Path:
    return write_bundle(root, slots=slots_for_completeness(expected=1000, completed=995))


def fixture_completeness_9949_fail(root: Path) -> Path:
    # 9949/10000 = 99.49%
    return write_bundle(root, slots=slots_for_completeness(expected=10000, completed=9949))


def fixture_memory_growth_20_pass(root: Path) -> Path:
    return write_bundle(root, hourly=base_hourly(m2=1_000_000_000, m24=1_200_000_000))


def fixture_memory_growth_201_fail(root: Path) -> Path:
    # 20.1% = 1_000_000_000 * 1.201
    return write_bundle(root, hourly=base_hourly(m2=1_000_000_000, m24=1_201_000_000))


def fixture_peak_90_pass(root: Path) -> Path:
    return write_bundle(
        root, docker_stats=base_docker_stats(peak_ratio=0.90, dense_60s=True)
    )


def fixture_peak_901_fail(root: Path) -> Path:
    return write_bundle(
        root, docker_stats=base_docker_stats(peak_ratio=0.901, dense_60s=True)
    )


def fixture_lost_acked_fail(root: Path) -> Path:
    return write_bundle(root, observations=base_observations(lost_acked=1))


def fixture_manifest_after_t0_fail(root: Path) -> Path:
    return write_bundle(
        root,
        manifest=base_manifest(declared_at=T0 + timedelta(seconds=1)),
    )


def fixture_extra_outage_fail(root: Path) -> Path:
    faults = base_manifest()["fault_schedule"] + [
        {
            "id": "core-outage-extra",
            "kind": "CORE_OUTAGE",
            "start_offset_s": 50000,
            "duration_s": 60,
            "affects": ["core"],
        }
    ]
    return write_bundle(root, manifest=base_manifest(faults=faults))


def fixture_longer_outage_fail(root: Path) -> Path:
    faults = [
        {
            "id": "core-outage-h12",
            "kind": "CORE_OUTAGE",
            "start_offset_s": CORE_OUTAGE_OFFSET_S,
            "duration_s": 180,
            "affects": ["core"],
        }
    ]
    return write_bundle(root, manifest=base_manifest(faults=faults))


def fixture_missing_hourly_not_measured(root: Path) -> Path:
    return write_bundle(root, omit={"hourly_snapshots.json"})


def fixture_unexplained_sensor_outage(root: Path) -> Path:
    # 995 completed of 1000 up + 5 sensor-down missed → 995/1005 < 99.5%
    return write_bundle(
        root,
        slots=slots_for_completeness(
            expected=1000, completed=995, unexplained_sensor_down_missed=5
        ),
    )


def fixture_restart_outside_fault_fail(root: Path) -> Path:
    return write_bundle(root, restart_oom=base_restart_oom(restart_outside_fault=True))


def fixture_raw_dup_not_logical(root: Path) -> Path:
    return write_bundle(root, observations=base_observations(raw_dup_rows=5))


def fixture_raw_dup_falsely_logical_fail(root: Path) -> Path:
    return write_bundle(
        root,
        observations=base_observations(raw_dup_rows=5, mark_raw_as_logical_dup=True),
    )
