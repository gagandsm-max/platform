#!/usr/bin/env python3
"""Offline soak accounting analyzer for SOK-01 / SOK-02 clauses.

Each clause prints PASS, FAIL or NOT_MEASURED independently.
Missing input → NOT_MEASURED (never PASS). Parent outcomes stay NOT_RUN.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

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
from loader import SoakInputs, parse_utc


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


def _in_fault_window(offset_s: float, faults: list[dict[str, Any]]) -> bool:
    for f in faults:
        start = float(f.get("start_offset_s", -1))
        dur = float(f.get("duration_s", 0))
        if start <= offset_s < start + dur:
            return True
    return False


def judge_manifest_declared_before_t0(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_MANIFEST_BEFORE_T0",
            "SOK-01",
            message="soak_manifest.json missing",
        )
    try:
        declared = parse_utc(inp.manifest["declared_at"])
        t0 = parse_utc(inp.manifest["t0"])
    except (KeyError, ValueError, TypeError) as exc:
        return _clause(
            VERDICT_FAIL,
            "SOK01_MANIFEST_BEFORE_T0",
            "SOK-01",
            message=f"manifest timestamp parse error: {exc}",
        )
    if declared >= t0:
        return _clause(
            VERDICT_FAIL,
            "SOK01_MANIFEST_BEFORE_T0",
            "SOK-01",
            detail={"declared_at": declared.isoformat(), "t0": t0.isoformat()},
            message="fault/manifest declared_at is not strictly before t0",
        )
    return _clause(
        VERDICT_PASS,
        "SOK01_MANIFEST_BEFORE_T0",
        "SOK-01",
        detail={"declared_at": declared.isoformat(), "t0": t0.isoformat()},
    )


def judge_duration_24h(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_DURATION_P16",
            "SOK-01",
            message="soak_manifest.json missing",
        )
    try:
        t0 = parse_utc(inp.manifest["t0"])
        end = parse_utc(inp.manifest["end"])
    except (KeyError, ValueError, TypeError) as exc:
        return _clause(
            VERDICT_FAIL,
            "SOK01_DURATION_P16",
            "SOK-01",
            message=f"manifest t0/end parse error: {exc}",
        )
    length = int((end - t0).total_seconds())
    if length != SOAK_DURATION_S:
        return _clause(
            VERDICT_FAIL,
            "SOK01_DURATION_P16",
            "SOK-01",
            detail={"length_s": length, "required_s": SOAK_DURATION_S},
            message="soak length is not exactly P-16 (24 h)",
        )
    return _clause(
        VERDICT_PASS,
        "SOK01_DURATION_P16",
        "SOK-01",
        detail={"length_s": length},
    )


def judge_core_outage_schedule(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_CORE_OUTAGE_H12",
            "SOK-01",
            message="soak_manifest.json missing",
        )
    faults = list(inp.manifest.get("fault_schedule") or [])
    core = [f for f in faults if f.get("kind") == "CORE_OUTAGE"]
    if len(core) != 1:
        return _clause(
            VERDICT_FAIL,
            "SOK01_CORE_OUTAGE_H12",
            "SOK-01",
            detail={"core_outage_count": len(core)},
            message="exactly one CORE_OUTAGE required",
        )
    f0 = core[0]
    offset = int(f0.get("start_offset_s", -1))
    dur = int(f0.get("duration_s", -1))
    if offset != CORE_OUTAGE_OFFSET_S or dur != CORE_OUTAGE_DURATION_S:
        return _clause(
            VERDICT_FAIL,
            "SOK01_CORE_OUTAGE_H12",
            "SOK-01",
            detail={"start_offset_s": offset, "duration_s": dur},
            message="CORE_OUTAGE must be 120 s at hour 12 (offset 43200)",
        )
    return _clause(
        VERDICT_PASS,
        "SOK01_CORE_OUTAGE_H12",
        "SOK-01",
        detail={"start_offset_s": offset, "duration_s": dur},
    )


def judge_completeness(inp: SoakInputs) -> dict[str, Any]:
    if inp.manifest is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_COMPLETENESS_P17",
            "SOK-01",
            message="soak_manifest.json missing (needed for fault windows)",
        )
    if "scheduler_slots.jsonl" in inp.missing or not inp.slots:
        # empty slots file that exists still measures 0/0 → FAIL vs threshold;
        # missing file → NOT_MEASURED
        if "scheduler_slots.jsonl" in inp.missing:
            return _clause(
                VERDICT_NOT_MEASURED,
                "SOK01_COMPLETENESS_P17",
                "SOK-01",
                message="scheduler_slots.jsonl missing",
            )
    try:
        t0 = parse_utc(inp.manifest["t0"])
    except (KeyError, ValueError, TypeError) as exc:
        return _clause(
            VERDICT_FAIL,
            "SOK01_COMPLETENESS_P17",
            "SOK-01",
            message=f"manifest t0 parse error: {exc}",
        )
    faults = list(inp.manifest.get("fault_schedule") or [])
    expected = 0
    completed = 0
    unexplained_sensor_outage_slots = 0
    for slot in inp.slots:
        try:
            scheduled = parse_utc(slot["scheduled_at"])
            offset = (scheduled - t0).total_seconds()
            sensor_up = bool(slot.get("sensor_up", True))
            exp = int(slot.get("expected", 0))
            comp = int(slot.get("completed", 0))
        except (KeyError, ValueError, TypeError) as exc:
            return _clause(
                VERDICT_FAIL,
                "SOK01_COMPLETENESS_P17",
                "SOK-01",
                message=f"slot parse error: {exc}",
            )
        in_fault = _in_fault_window(offset, faults)
        # Eligible: poll scheduled while Sensor up and not inside documented fault.
        # Unexplained Sensor outage is NOT excluded — those slots stay eligible.
        if in_fault:
            continue
        if not sensor_up:
            unexplained_sensor_outage_slots += 1
            # still eligible — incomplete cycles count against completeness
        expected += exp
        completed += comp
    if expected == 0:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_COMPLETENESS_P17",
            "SOK-01",
            detail={"expected": 0, "completed": 0},
            message="no eligible expected samples",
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


def judge_acked_accounting(inp: SoakInputs) -> dict[str, Any]:
    if "observations.jsonl" in inp.missing:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_ACKED_ACCOUNTING_P27",
            "SOK-01",
            message="observations.jsonl missing",
        )
    acked = [o for o in inp.observations if o.get("acked_for_deletion") is True]
    if not acked:
        # present file with zero ACKed rows is measurable: 100% of empty set
        return _clause(
            VERDICT_PASS,
            "SOK01_ACKED_ACCOUNTING_P27",
            "SOK-01",
            detail={"acked": 0, "accounted": 0, "ratio": 1.0},
            message="no deletion-ACKed observations in fixture",
        )
    accounted = sum(1 for o in acked if o.get("accounted") is True)
    ratio = accounted / len(acked)
    lost = [o.get("obs_id") for o in acked if o.get("accounted") is not True]
    verdict = VERDICT_PASS if ratio >= ACKED_ACCOUNTING_REQUIRED and not lost else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK01_ACKED_ACCOUNTING_P27",
        "SOK-01",
        detail={
            "acked": len(acked),
            "accounted": accounted,
            "ratio": ratio,
            "lost_obs_ids": lost,
        },
        message=f"ACKed accounted {accounted}/{len(acked)}",
    )


def judge_silent_loss(inp: SoakInputs) -> dict[str, Any]:
    if "observations.jsonl" in inp.missing:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_SILENT_LOSS_P28",
            "SOK-01",
            message="observations.jsonl missing",
        )
    # Accepted observations that are not accounted = silent/unexplained loss.
    # 99.5% never permits losing an accepted observation.
    lost = [
        o.get("obs_id")
        for o in inp.observations
        if o.get("state") == "accepted" and o.get("accounted") is not True
    ]
    # Also treat unrecoverable loss of deletion-ACKed as silent loss signal.
    acked_lost = [
        o.get("obs_id")
        for o in inp.observations
        if o.get("acked_for_deletion") is True and o.get("accounted") is not True
    ]
    all_lost = sorted({x for x in lost + acked_lost if x is not None})
    count = len(all_lost)
    verdict = VERDICT_PASS if count <= SILENT_LOSS_MAX else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK01_SILENT_LOSS_P28",
        "SOK-01",
        detail={"silent_loss_count": count, "lost_obs_ids": all_lost},
        message=f"silent/unexplained loss count={count}",
    )


def judge_logical_duplicates(inp: SoakInputs) -> dict[str, Any]:
    """Report-only integrity: raw_row_count > 1 must not invent logical duplicates."""
    if "observations.jsonl" in inp.missing:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_LOGICAL_DUPLICATE_RULE",
            "SOK-01",
            message="observations.jsonl missing",
        )
    false_logical = []
    raw_extras = 0
    logical_dupes = 0
    for o in inp.observations:
        raw = int(o.get("raw_row_count") or 1)
        if raw > 1:
            raw_extras += raw - 1
        if o.get("state") == "duplicate":
            logical_dupes += 1
        # Mis-marked: raw extras labelled as logical duplicate without state=duplicate
        # is fine; the anti-pattern is counting raw extras AS logical duplicates in
        # accounting. Analyzer records both and PASSes when no accepted identity was
        # collapsed solely because raw_row_count > 1 without state=duplicate.
        if raw > 1 and o.get("state") != "duplicate" and o.get("counted_as_logical_duplicate") is True:
            false_logical.append(o.get("obs_id"))
    if false_logical:
        return _clause(
            VERDICT_FAIL,
            "SOK01_LOGICAL_DUPLICATE_RULE",
            "SOK-01",
            detail={
                "false_logical_duplicate_ids": false_logical,
                "raw_extra_rows": raw_extras,
                "logical_duplicates": logical_dupes,
            },
            message="raw duplicate rows counted as logical duplicates",
        )
    return _clause(
        VERDICT_PASS,
        "SOK01_LOGICAL_DUPLICATE_RULE",
        "SOK-01",
        detail={
            "raw_extra_rows": raw_extras,
            "logical_duplicates": logical_dupes,
            "false_logical_duplicate_ids": [],
        },
        message="raw duplicate rows are not logical duplicates",
    )


def judge_restarts_oom(inp: SoakInputs) -> dict[str, Any]:
    if inp.restart_oom is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_RESTART_OOM",
            "SOK-01",
            message="restart_oom.json missing",
        )
    bad_restarts = [
        e
        for e in (inp.restart_oom.get("restarts") or [])
        if e.get("inside_declared_fault") is not True and int(e.get("count") or 0) > 0
    ]
    bad_oom = [
        e
        for e in (inp.restart_oom.get("oom_kills") or [])
        if e.get("inside_declared_fault") is not True and int(e.get("count") or 0) > 0
    ]
    if bad_restarts or bad_oom:
        return _clause(
            VERDICT_FAIL,
            "SOK01_RESTART_OOM",
            "SOK-01",
            detail={"bad_restarts": bad_restarts, "bad_oom": bad_oom},
            message="restart or OOM outside injected fault window",
        )
    return _clause(
        VERDICT_PASS,
        "SOK01_RESTART_OOM",
        "SOK-01",
        detail={
            "restarts": inp.restart_oom.get("restarts") or [],
            "oom_kills": inp.restart_oom.get("oom_kills") or [],
        },
    )


def judge_error_signatures(inp: SoakInputs) -> dict[str, Any]:
    if inp.error_signatures is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_ERROR_SIGNATURES",
            "SOK-01",
            message="error_signatures.json missing",
        )
    unexplained = [
        s
        for s in (inp.error_signatures.get("signatures") or [])
        if s.get("explained") is not True
    ]
    if unexplained:
        return _clause(
            VERDICT_FAIL,
            "SOK01_ERROR_SIGNATURES",
            "SOK-01",
            detail={"unexplained": unexplained},
            message=f"unexplained ERROR signatures={len(unexplained)}",
        )
    return _clause(
        VERDICT_PASS,
        "SOK01_ERROR_SIGNATURES",
        "SOK-01",
        detail={"unexplained_count": 0},
    )


def judge_memory_growth(inp: SoakInputs) -> dict[str, Any]:
    if inp.hourly is None:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            message="hourly_snapshots.json missing",
        )
    snaps = {int(s["hour"]): s for s in (inp.hourly.get("snapshots") or []) if "hour" in s}
    if 2 not in snaps or 24 not in snaps:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            detail={"hours_present": sorted(snaps)},
            message="hour 2 or hour 24 snapshot missing",
        )
    try:
        m2 = float(snaps[2]["core_memory_bytes"])
        m24 = float(snaps[24]["core_memory_bytes"])
    except (KeyError, TypeError, ValueError) as exc:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            message=f"core_memory_bytes missing/invalid: {exc}",
        )
    if m2 <= 0:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK01_MEMORY_GROWTH_P18",
            "SOK-01",
            message="hour-2 core_memory_bytes must be > 0",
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


def judge_peak_memory(inp: SoakInputs) -> dict[str, Any]:
    if "docker_stats.jsonl" in inp.missing:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK02_PEAK_MEMORY_P19",
            "SOK-02",
            message="docker_stats.jsonl missing",
        )
    if not inp.docker_stats:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK02_PEAK_MEMORY_P19",
            "SOK-02",
            message="docker_stats.jsonl empty",
        )
    peaks: dict[str, float] = {}
    missing_limit: list[str] = []
    for row in inp.docker_stats:
        c = str(row.get("container", ""))
        try:
            usage = float(row["memory_usage_bytes"])
            limit = float(row["memory_limit_bytes"])
        except (KeyError, TypeError, ValueError):
            missing_limit.append(c or "?")
            continue
        if limit <= 0:
            missing_limit.append(c or "?")
            continue
        ratio = usage / limit
        peaks[c] = max(peaks.get(c, 0.0), ratio)
    if missing_limit and not peaks:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK02_PEAK_MEMORY_P19",
            "SOK-02",
            detail={"missing_limit_samples": missing_limit},
            message="no usable memory_limit_bytes samples",
        )
    offenders = {c: r for c, r in peaks.items() if r > PEAK_MEMORY_MAX}
    verdict = VERDICT_PASS if not offenders else VERDICT_FAIL
    return _clause(
        verdict,
        "SOK02_PEAK_MEMORY_P19",
        "SOK-02",
        detail={
            "peaks": peaks,
            "threshold": PEAK_MEMORY_MAX,
            "offenders": offenders,
            "missing_limit_samples": missing_limit,
        },
        message=(
            "all container peaks ≤ P-19"
            if not offenders
            else f"peak exceeds P-19: {offenders}"
        ),
    )


def judge_cpu_throttling_recorded(inp: SoakInputs) -> dict[str, Any]:
    if "docker_stats.jsonl" in inp.missing:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK02_CPU_THROTTLING_RECORDED",
            "SOK-02",
            message="docker_stats.jsonl missing",
        )
    if not inp.docker_stats:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK02_CPU_THROTTLING_RECORDED",
            "SOK-02",
            message="docker_stats.jsonl empty",
        )
    missing_field = [
        i
        for i, row in enumerate(inp.docker_stats)
        if "cpu_throttled_periods" not in row and "cpu_throttling_periods" not in row
    ]
    if missing_field:
        return _clause(
            VERDICT_NOT_MEASURED,
            "SOK02_CPU_THROTTLING_RECORDED",
            "SOK-02",
            detail={"rows_missing_throttle_field": missing_field[:20]},
            message="cpu throttling field absent on some samples",
        )
    # Presence is enough; zero is a valid recorded value.
    total = 0
    for row in inp.docker_stats:
        total += int(row.get("cpu_throttled_periods") or row.get("cpu_throttling_periods") or 0)
    return _clause(
        VERDICT_PASS,
        "SOK02_CPU_THROTTLING_RECORDED",
        "SOK-02",
        detail={"throttle_events_sum": total, "samples": len(inp.docker_stats)},
        message="CPU throttling events recorded",
    )


CLAUSE_JUDGES = [
    judge_manifest_declared_before_t0,
    judge_duration_24h,
    judge_core_outage_schedule,
    judge_completeness,
    judge_acked_accounting,
    judge_silent_loss,
    judge_logical_duplicates,
    judge_restarts_oom,
    judge_error_signatures,
    judge_memory_growth,
    judge_peak_memory,
    judge_cpu_throttling_recorded,
]


def analyze(root: Path) -> dict[str, Any]:
    inp = SoakInputs.from_dir(Path(root))
    clauses = [fn(inp) for fn in CLAUSE_JUDGES]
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
    # Exit 0 always for tooling; tests assert clause verdicts. Non-zero only on crash.
    return 0


if __name__ == "__main__":
    sys.exit(main())
