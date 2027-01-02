"""Live soak collectors — interfaces only.

No docker, psql, ClickHouse or network call is implemented here.
Stage B / later work orders may provide concrete adapters that write the
offline fixture formats defined in FORMATS.md.
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from pathlib import Path
from typing import Any


class SoakLiveAdapter(ABC):
    """Abstract producer of offline soak evidence files from a live lab."""

    @abstractmethod
    def collect_manifest(self, out: Path) -> None:
        """Write soak_manifest.json (must be declared before t0)."""

    @abstractmethod
    def collect_hourly_snapshots(self, out: Path) -> None:
        """Write hourly_snapshots.json."""

    @abstractmethod
    def collect_scheduler_slots(self, out: Path) -> None:
        """Write scheduler_slots.jsonl."""

    @abstractmethod
    def collect_observations(self, out: Path) -> None:
        """Write observations.jsonl."""

    @abstractmethod
    def collect_docker_stats(self, out: Path) -> None:
        """Write docker_stats.jsonl (60 s samples)."""

    @abstractmethod
    def collect_restart_oom(self, out: Path) -> None:
        """Write restart_oom.json."""

    @abstractmethod
    def collect_error_signatures(self, out: Path) -> None:
        """Write error_signatures.json."""


class LiveDisabledAdapter(SoakLiveAdapter):
    """Default Stage A adapter: refuses live collection."""

    def _refuse(self, *_a: Any, **_k: Any) -> None:
        raise RuntimeError(
            "live soak collection is OFF in Stage A; use offline fixtures only"
        )

    collect_manifest = _refuse  # type: ignore[assignment]
    collect_hourly_snapshots = _refuse  # type: ignore[assignment]
    collect_scheduler_slots = _refuse  # type: ignore[assignment]
    collect_observations = _refuse  # type: ignore[assignment]
    collect_docker_stats = _refuse  # type: ignore[assignment]
    collect_restart_oom = _refuse  # type: ignore[assignment]
    collect_error_signatures = _refuse  # type: ignore[assignment]
