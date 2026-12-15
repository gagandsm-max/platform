"""Load offline soak fixture files (stdlib only)."""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


def parse_utc(value: str) -> datetime:
    if value.endswith("Z"):
        value = value[:-1] + "+00:00"
    dt = datetime.fromisoformat(value)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def load_json(path: Path) -> Any:
    with path.open("r", encoding="utf-8") as fh:
        return json.load(fh)


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for line_no, line in enumerate(fh, 1):
            text = line.strip()
            if not text:
                continue
            try:
                obj = json.loads(text)
            except json.JSONDecodeError as exc:
                raise ValueError(f"{path}:{line_no}: invalid JSONL: {exc}") from exc
            if not isinstance(obj, dict):
                raise ValueError(f"{path}:{line_no}: expected object")
            rows.append(obj)
    return rows


@dataclass
class SoakInputs:
    root: Path
    manifest: dict[str, Any] | None = None
    hourly: dict[str, Any] | None = None
    slots: list[dict[str, Any]] = field(default_factory=list)
    observations: list[dict[str, Any]] = field(default_factory=list)
    docker_stats: list[dict[str, Any]] = field(default_factory=list)
    restart_oom: dict[str, Any] | None = None
    error_signatures: dict[str, Any] | None = None
    missing: list[str] = field(default_factory=list)

    @classmethod
    def from_dir(cls, root: Path) -> "SoakInputs":
        root = Path(root)
        missing: list[str] = []
        manifest = None
        hourly = None
        slots: list[dict[str, Any]] = []
        observations: list[dict[str, Any]] = []
        docker_stats: list[dict[str, Any]] = []
        restart_oom = None
        error_signatures = None

        def optional_json(name: str) -> dict[str, Any] | None:
            p = root / name
            if not p.is_file():
                missing.append(name)
                return None
            return load_json(p)

        def optional_jsonl(name: str) -> list[dict[str, Any]]:
            p = root / name
            if not p.is_file():
                missing.append(name)
                return []
            return load_jsonl(p)

        manifest = optional_json("soak_manifest.json")
        hourly = optional_json("hourly_snapshots.json")
        slots = optional_jsonl("scheduler_slots.jsonl")
        observations = optional_jsonl("observations.jsonl")
        docker_stats = optional_jsonl("docker_stats.jsonl")
        restart_oom = optional_json("restart_oom.json")
        error_signatures = optional_json("error_signatures.json")

        return cls(
            root=root,
            manifest=manifest,
            hourly=hourly,
            slots=slots,
            observations=observations,
            docker_stats=docker_stats,
            restart_oom=restart_oom,
            error_signatures=error_signatures,
            missing=missing,
        )
