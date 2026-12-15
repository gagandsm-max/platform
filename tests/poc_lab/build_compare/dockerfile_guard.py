#!/usr/bin/env python3
"""Guard Dockerfile COPY lines against wildcards that can select lab/stale JARs."""
from __future__ import annotations

import os
import re
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence

# COPY/ADD with a glob in the source that targets jars.
COPY_RE = re.compile(
    r"^\s*(COPY|ADD)\s+(?:--\S+\s+)*(.+?)\s+(\S+)\s*$",
    re.IGNORECASE,
)


def _split_sources(src_field: str) -> List[str]:
    # Rough Dockerfile JSON-or-shell form: prefer whitespace split; strip quotes.
    parts = re.findall(r"\"([^\"]+)\"|'([^']+)'|(\S+)", src_field)
    out = []
    for a, b, c in parts:
        out.append(a or b or c)
    return out


def find_jar_wildcard_copies(dockerfile_text: str) -> List[Dict[str, str]]:
    findings = []
    for lineno, line in enumerate(dockerfile_text.splitlines(), start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        m = COPY_RE.match(stripped)
        if not m:
            continue
        op, src_field, dest = m.group(1), m.group(2), m.group(3)
        sources = _split_sources(src_field)
        # last token may be dest duplicated when shell form has many sources; COPY_RE already took dest
        for src in sources:
            if any(ch in src for ch in "*?[" ) and src.lower().endswith(".jar") or (
                any(ch in src for ch in "*?[") and ".jar" in src.lower()
            ):
                findings.append({
                    "line": str(lineno),
                    "op": op.upper(),
                    "source": src,
                    "dest": dest,
                    "detail": "Dockerfile COPY/ADD uses a JAR wildcard that can select lab or stale archives",
                })
    return findings


def guard_copy_directory(
    *,
    dockerfile_text: str,
    directory: str,
    intended_jar_name: str,
) -> List[Dict[str, Any]]:
    """Fail when a wildcard COPY could pick a non-intended JAR present beside the real one."""
    findings: List[Dict[str, Any]] = []
    wild = find_jar_wildcard_copies(dockerfile_text)
    findings.extend({"id": "DOCKERFILE_JAR_WILDCARD", **w} for w in wild)

    dir_path = Path(directory)
    if not dir_path.is_dir():
        findings.append({
            "id": "DOCKERFILE_COPY_DIR_MISSING",
            "detail": f"copy directory missing: {directory}",
        })
        return findings

    jars = sorted([p.name for p in dir_path.iterdir() if p.is_file() and p.suffix == ".jar"])
    if intended_jar_name not in jars:
        findings.append({
            "id": "DOCKERFILE_INTENDED_JAR_MISSING",
            "detail": f"intended jar {intended_jar_name!r} not in {directory}; found={jars}",
        })
    extras = [j for j in jars if j != intended_jar_name]
    if wild and extras:
        findings.append({
            "id": "DOCKERFILE_STALE_OR_LAB_JAR_BESIDE",
            "detail": (
                f"wildcard COPY present and extra jars beside intended "
                f"{intended_jar_name!r}: {extras}"
            ),
            "extras": extras,
        })
    if wild and not extras and intended_jar_name in jars:
        # Still a latent hazard: wildcard with only one current match remains FAIL per WO
        # (exact allowlists required). Record as FAIL.
        findings.append({
            "id": "DOCKERFILE_JAR_WILDCARD_LATENT",
            "detail": (
                "JAR wildcard COPY is forbidden even when only one JAR currently matches; "
                "use an exact filename allowlist"
            ),
        })
    return findings


def prefer_exact_copy_ok(dockerfile_text: str, exact_name: str) -> bool:
    """True when Dockerfile copies the exact jar name without globs."""
    if find_jar_wildcard_copies(dockerfile_text):
        return False
    return exact_name in dockerfile_text
