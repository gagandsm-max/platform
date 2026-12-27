"""Freshness / aged-observation harness (controlled timestamps; no ClickHouse)."""
from __future__ import annotations

from datetime import datetime, timedelta
from typing import Iterable, Literal, NamedTuple, Optional

Freshness = Literal["FRESH", "STALE", "HISTORICAL", "MISSING"]
ObsState = Literal["OK", "STALE", "NO_DATA", "UNKNOWN", "MONITORING_DEGRADED"]


class Row(NamedTuple):
    sequence_id: str
    ts: datetime
    value: float
    quality: int = 1


def contradictory_stale_count(rows: Iterable[Row], now: datetime, window_minutes: int = 15) -> int:
    boundary = now - timedelta(minutes=window_minutes)
    return sum(1 for r in rows if r.ts <= boundary and r.ts > boundary)


def aged_count(rows: Iterable[Row], now: datetime, window_minutes: int = 15) -> int:
    boundary = now - timedelta(minutes=window_minutes)
    return sum(1 for r in rows if r.ts <= boundary)


def fresh_selection(rows: Iterable[Row], now: datetime, window_minutes: int = 15) -> Optional[Row]:
    boundary = now - timedelta(minutes=window_minutes)
    fresh = [r for r in rows if r.ts > boundary]
    if not fresh:
        return None
    return max(fresh, key=lambda r: r.ts)


def classify_core(
    rows: list[Row],
    *,
    evaluated_at: datetime,
    to_exclusive: datetime,
    freshness_threshold_seconds: int = 300,
) -> tuple[ObsState, Freshness]:
    threshold = timedelta(seconds=freshness_threshold_seconds)
    if not rows:
        return "NO_DATA", "MISSING"
    live_horizon_start = evaluated_at - threshold
    historical_window = to_exclusive <= live_horizon_start
    rows_sorted = sorted(rows, key=lambda r: r.ts)
    has_unknown = any(r.quality == 0 for r in rows_sorted)
    has_degraded = any(r.quality == 2 for r in rows_sorted)
    all_good = all(r.quality == 1 for r in rows_sorted)
    if historical_window:
        if has_degraded:
            return "MONITORING_DEGRADED", "HISTORICAL"
        if has_unknown:
            return "UNKNOWN", "HISTORICAL"
        return "OK", "HISTORICAL"
    newest = rows_sorted[-1].ts
    stale = (evaluated_at - newest) > threshold
    if stale and all_good:
        return "STALE", "STALE"
    if stale and has_degraded:
        return "MONITORING_DEGRADED", "STALE"
    if stale and has_unknown:
        return "UNKNOWN", "STALE"
    if has_degraded:
        return "MONITORING_DEGRADED", "FRESH"
    if has_unknown:
        return "UNKNOWN", "FRESH"
    return "OK", "FRESH"
