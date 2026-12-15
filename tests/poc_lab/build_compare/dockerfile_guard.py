#!/usr/bin/env python3
"""Guard Dockerfile COPY lines: bind actual source/stage to the intended archive."""
from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

# Shell-form COPY/ADD with optional flags including --from=stage
SHELL_COPY_RE = re.compile(
    r"^\s*(COPY|ADD)\s+(?P<flags>(?:--\S+\s+)*)(?P<body>.+?)\s*$",
    re.IGNORECASE,
)
JSON_COPY_RE = re.compile(
    r"^\s*(COPY|ADD)\s+(?P<flags>(?:--\S+\s+)*)(?P<json>\[.+\])\s*$",
    re.IGNORECASE,
)
FROM_FLAG_RE = re.compile(r"--from=(\S+)", re.IGNORECASE)
VAR_RE = re.compile(r"\$\{[^}]+\}|\$[A-Za-z_][A-Za-z0-9_]*")


def _split_shell_tokens(body: str) -> List[str]:
    parts = re.findall(r"\"([^\"]+)\"|'([^']+)'|(\S+)", body)
    return [a or b or c for a, b, c in parts]


def _parse_copy_line(line: str) -> Optional[Dict[str, Any]]:
    """Parse one COPY/ADD instruction into structured form, or mark unsupported."""
    stripped = line.strip()
    if not stripped or stripped.startswith("#"):
        return None
    # JSON array form: COPY [--flags] ["src", "dest"]
    jm = JSON_COPY_RE.match(stripped)
    if jm:
        op = jm.group(1).upper()
        flags = jm.group("flags") or ""
        raw_json = jm.group("json")
        try:
            arr = json.loads(raw_json)
        except json.JSONDecodeError:
            return {
                "op": op,
                "form": "json",
                "unsupported": True,
                "detail": f"JSON COPY/ADD is not valid JSON: {raw_json}",
                "flags": flags.strip(),
                "sources": [],
                "dest": None,
                "from_stage": _from_stage(flags),
            }
        if not isinstance(arr, list) or len(arr) < 2 or not all(isinstance(x, str) for x in arr):
            return {
                "op": op,
                "form": "json",
                "unsupported": True,
                "detail": f"JSON COPY/ADD must be a string array with >=2 elements: {raw_json}",
                "flags": flags.strip(),
                "sources": [],
                "dest": None,
                "from_stage": _from_stage(flags),
            }
        return {
            "op": op,
            "form": "json",
            "unsupported": False,
            "flags": flags.strip(),
            "sources": list(arr[:-1]),
            "dest": arr[-1],
            "from_stage": _from_stage(flags),
            "raw": stripped,
        }

    sm = SHELL_COPY_RE.match(stripped)
    if not sm:
        return None
    op = sm.group(1).upper()
    flags = sm.group("flags") or ""
    body = sm.group("body")
    # If body starts with '[', JSON form should have matched; treat as ambiguous.
    if body.lstrip().startswith("["):
        return {
            "op": op,
            "form": "ambiguous",
            "unsupported": True,
            "detail": "COPY/ADD JSON form could not be parsed; fail closed",
            "flags": flags.strip(),
            "sources": [],
            "dest": None,
            "from_stage": _from_stage(flags),
            "raw": stripped,
        }
    tokens = _split_shell_tokens(body)
    if len(tokens) < 2:
        return {
            "op": op,
            "form": "shell",
            "unsupported": True,
            "detail": f"COPY/ADD needs source and dest: {stripped}",
            "flags": flags.strip(),
            "sources": [],
            "dest": None,
            "from_stage": _from_stage(flags),
            "raw": stripped,
        }
    return {
        "op": op,
        "form": "shell",
        "unsupported": False,
        "flags": flags.strip(),
        "sources": tokens[:-1],
        "dest": tokens[-1],
        "from_stage": _from_stage(flags),
        "raw": stripped,
    }


def _from_stage(flags: str) -> Optional[str]:
    m = FROM_FLAG_RE.search(flags or "")
    return m.group(1) if m else None


def _is_jar_path(src: str) -> bool:
    base = src.rstrip("/").split("/")[-1]
    return base.lower().endswith(".jar") or ".jar" in src.lower()


def find_jar_wildcard_copies(dockerfile_text: str) -> List[Dict[str, str]]:
    findings = []
    for lineno, line in enumerate(dockerfile_text.splitlines(), start=1):
        parsed = _parse_copy_line(line)
        if not parsed:
            continue
        for src in parsed.get("sources") or []:
            if any(ch in src for ch in "*?[") and (
                src.lower().endswith(".jar") or ".jar" in src.lower()
            ):
                findings.append({
                    "line": str(lineno),
                    "op": parsed["op"],
                    "source": src,
                    "dest": str(parsed.get("dest") or ""),
                    "detail": "Dockerfile COPY/ADD uses a JAR wildcard that can select lab or stale archives",
                })
    return findings


def bind_copy_to_intended(
    *,
    dockerfile_text: str,
    intended_jar_name: str,
    expected_from_stage: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Bind each JAR-bearing COPY source to the intended archive name.

    Fail closed on: wrong exact archive, variable expansion, stage/path mismatch,
    multi-source shell/JSON jar copies, unsupported/ambiguous forms.
    """
    findings: List[Dict[str, Any]] = []
    jar_copies = 0
    for lineno, line in enumerate(dockerfile_text.splitlines(), start=1):
        parsed = _parse_copy_line(line)
        if not parsed:
            continue
        if parsed.get("unsupported"):
            # Only fail closed when the instruction looks jar-related or is wholly ambiguous
            raw = parsed.get("raw") or line
            if ".jar" in raw.lower() or parsed.get("form") in ("ambiguous", "json"):
                findings.append({
                    "id": "DOCKERFILE_COPY_UNSUPPORTED",
                    "line": lineno,
                    "detail": parsed.get("detail") or "unsupported COPY/ADD form",
                    "raw": raw,
                })
            continue

        sources: List[str] = list(parsed["sources"] or [])
        jar_sources = [s for s in sources if _is_jar_path(s)]
        if not jar_sources and not any(".jar" in (parsed.get("dest") or "").lower() for _ in [0]):
            # Non-jar COPY — ignore for archive binding
            if not any(".jar" in s.lower() for s in sources):
                continue

        jar_copies += 1
        # Variables in source or dest → fail closed
        for s in sources + [parsed.get("dest") or ""]:
            if s and VAR_RE.search(s):
                findings.append({
                    "id": "DOCKERFILE_COPY_VARIABLE",
                    "line": lineno,
                    "detail": f"variable/expansion in COPY path is ambiguous: {s}",
                    "source": s,
                })

        # Multiple jar sources into one dest is ambiguous
        if len(jar_sources) > 1 or (len(sources) > 1 and jar_sources):
            findings.append({
                "id": "DOCKERFILE_COPY_MULTI_SOURCE",
                "line": lineno,
                "detail": f"multi-source JAR COPY is ambiguous: {sources}",
                "sources": sources,
            })

        # Stage binding
        stage = parsed.get("from_stage")
        if expected_from_stage is not None:
            if stage is None:
                findings.append({
                    "id": "DOCKERFILE_COPY_STAGE_MISSING",
                    "line": lineno,
                    "detail": (
                        f"expected --from={expected_from_stage} but COPY has no stage"
                    ),
                })
            elif stage != expected_from_stage:
                findings.append({
                    "id": "DOCKERFILE_COPY_STAGE_MISMATCH",
                    "line": lineno,
                    "detail": f"COPY --from={stage} does not match expected {expected_from_stage}",
                    "from_stage": stage,
                })

        for src in jar_sources or sources:
            if any(ch in src for ch in "*?["):
                findings.append({
                    "id": "DOCKERFILE_JAR_WILDCARD",
                    "line": lineno,
                    "detail": f"JAR wildcard COPY forbidden: {src}",
                    "source": src,
                })
                continue
            base = src.rstrip("/").split("/")[-1]
            if base != intended_jar_name:
                findings.append({
                    "id": "DOCKERFILE_COPY_WRONG_ARCHIVE",
                    "line": lineno,
                    "detail": (
                        f"COPY source archive {base!r} does not bind to intended "
                        f"{intended_jar_name!r} (full source={src})"
                    ),
                    "source": src,
                    "source_basename": base,
                    "intended": intended_jar_name,
                    "from_stage": stage,
                    "form": parsed.get("form"),
                })
            # Path must end with the intended name (no trailing surprise)
            if not src.replace("\\", "/").endswith(intended_jar_name):
                # already covered by basename mismatch unless path is weird
                if base == intended_jar_name and "/" in src:
                    pass  # basename matched — path OK
                elif base == intended_jar_name:
                    pass

    if jar_copies == 0:
        findings.append({
            "id": "DOCKERFILE_COPY_NO_JAR",
            "detail": f"no JAR COPY/ADD found to bind to intended {intended_jar_name!r}",
        })
    return findings


def guard_copy_directory(
    *,
    dockerfile_text: str,
    directory: str,
    intended_jar_name: str,
    expected_from_stage: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Fail when COPY does not bind the intended archive, or wildcards/stale jars exist."""
    findings: List[Dict[str, Any]] = []
    findings.extend(find_jar_wildcard_copies(dockerfile_text))
    # Upgrade wildcard rows with id
    findings = [
        ({"id": "DOCKERFILE_JAR_WILDCARD", **w} if "id" not in w else w)
        for w in findings
    ]

    findings.extend(
        bind_copy_to_intended(
            dockerfile_text=dockerfile_text,
            intended_jar_name=intended_jar_name,
            expected_from_stage=expected_from_stage,
        )
    )

    dir_path = Path(directory)
    if not dir_path.is_dir():
        findings.append({
            "id": "DOCKERFILE_COPY_DIR_MISSING",
            "detail": f"copy directory missing: {directory}",
        })
        return _dedupe(findings)

    jars = sorted([p.name for p in dir_path.iterdir() if p.is_file() and p.suffix == ".jar"])
    if intended_jar_name not in jars:
        findings.append({
            "id": "DOCKERFILE_INTENDED_JAR_MISSING",
            "detail": f"intended jar {intended_jar_name!r} not in {directory}; found={jars}",
        })
    extras = [j for j in jars if j != intended_jar_name]
    wild = [f for f in findings if f.get("id") == "DOCKERFILE_JAR_WILDCARD"]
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
        findings.append({
            "id": "DOCKERFILE_JAR_WILDCARD_LATENT",
            "detail": (
                "JAR wildcard COPY is forbidden even when only one JAR currently matches; "
                "use an exact filename allowlist"
            ),
        })
    return _dedupe(findings)


def _dedupe(findings: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    seen: set = set()
    out = []
    for f in findings:
        key = (f.get("id"), f.get("line"), f.get("source"), f.get("detail"))
        if key in seen:
            continue
        seen.add(key)
        out.append(f)
    return out


def prefer_exact_copy_ok(dockerfile_text: str, exact_name: str) -> bool:
    if find_jar_wildcard_copies(dockerfile_text):
        return False
    binds = bind_copy_to_intended(dockerfile_text=dockerfile_text, intended_jar_name=exact_name)
    return not binds
