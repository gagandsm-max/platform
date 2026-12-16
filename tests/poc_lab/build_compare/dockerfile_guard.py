#!/usr/bin/env python3
"""Guard Dockerfile COPY lines: bind full container source path + stage to inspected artifact.

BC477-02: basename match alone is never enough. An explicit approved container source
path must map to the inspected local directory/file; stage binding is mandatory for a
COPY claim (absent/mismatch → NOT_VERIFIED, never certified).
"""
from __future__ import annotations

import hashlib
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


def _from_stage(flags: str) -> Optional[str]:
    m = FROM_FLAG_RE.search(flags or "")
    return m.group(1) if m else None


def normalize_container_path(path: str) -> Tuple[Optional[str], Optional[str]]:
    """Normalize a container path for exact compare.

    Rejects: empty, variables, globs, traversal (..), unresolved forms.
    Returns (normalized_path, None) or (None, error_detail).
    Absolute vs relative form is preserved (leading slash).
    """
    if path is None:
        return None, "path is None"
    raw = str(path)
    if not raw.strip():
        return None, "empty path"
    if VAR_RE.search(raw):
        return None, f"variable/expansion in path is unresolvable: {raw}"
    if any(ch in raw for ch in "*?["):
        return None, f"glob/metacharacter in path is unresolvable: {raw}"
    # Reject Windows drive / UNC style as unresolvable in container context
    if re.match(r"^[A-Za-z]:", raw) or raw.startswith("//") or raw.startswith("\\\\"):
        return None, f"unsupported path form: {raw}"

    p = raw.replace("\\", "/")
    is_abs = p.startswith("/")
    parts: List[str] = []
    for seg in p.split("/"):
        if seg == "" or seg == ".":
            continue
        if seg == "..":
            return None, f"path traversal rejected: {raw}"
        if VAR_RE.search(seg) or any(ch in seg for ch in "*?["):
            return None, f"unresolvable path segment: {seg}"
        parts.append(seg)

    if not parts:
        return None, f"empty after normalize: {raw}"

    norm = ("/" if is_abs else "") + "/".join(parts)
    return norm, None


def _is_jar_path(src: str) -> bool:
    base = src.rstrip("/").split("/")[-1]
    return base.lower().endswith(".jar") or ".jar" in src.lower()


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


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
    approved_container_source_path: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Bind each JAR-bearing COPY source to the approved full container path + stage.

    Fail closed on: wrong basename, full-path mismatch vs approved mapping, variable
    expansion, traversal, abs/rel ambiguity, multi-source, unsupported forms.
    Stage absence or mismatch yields NOT_VERIFIED-class findings (never certified).
    """
    findings: List[Dict[str, Any]] = []
    jar_copies = 0

    approved_norm: Optional[str] = None
    approved_abs: Optional[bool] = None
    if approved_container_source_path is None:
        findings.append({
            "id": "DOCKERFILE_APPROVED_SOURCE_MISSING",
            "detail": (
                "explicit approved_container_source_path is required to map the "
                "container COPY source to the inspected local artifact"
            ),
            "severity": "NOT_VERIFIED",
        })
    else:
        approved_norm, approved_err = normalize_container_path(approved_container_source_path)
        if approved_err or not approved_norm:
            findings.append({
                "id": "DOCKERFILE_APPROVED_SOURCE_UNRESOLVABLE",
                "detail": approved_err or "approved path unresolvable",
                "approved_raw": approved_container_source_path,
            })
            approved_norm = None
        else:
            approved_abs = approved_norm.startswith("/")
            approved_base = approved_norm.rstrip("/").split("/")[-1]
            if approved_base != intended_jar_name:
                findings.append({
                    "id": "DOCKERFILE_APPROVED_SOURCE_BASENAME",
                    "detail": (
                        f"approved container source basename {approved_base!r} does not "
                        f"match intended {intended_jar_name!r}"
                    ),
                    "approved_normalized": approved_norm,
                    "intended": intended_jar_name,
                })

    if expected_from_stage is None:
        findings.append({
            "id": "DOCKERFILE_COPY_STAGE_REQUIRED",
            "detail": (
                "stage binding is mandatory for a COPY claim; expected_from_stage was "
                "not declared — result is NOT_VERIFIED, never certified"
            ),
            "severity": "NOT_VERIFIED",
        })

    for lineno, line in enumerate(dockerfile_text.splitlines(), start=1):
        parsed = _parse_copy_line(line)
        if not parsed:
            continue
        if parsed.get("unsupported"):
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

        # Stage binding — mandatory; absent or mismatch → NOT_VERIFIED (never certified)
        stage = parsed.get("from_stage")
        if expected_from_stage is not None:
            if stage is None:
                findings.append({
                    "id": "DOCKERFILE_COPY_STAGE_MISSING",
                    "line": lineno,
                    "detail": (
                        f"expected --from={expected_from_stage} but COPY has no stage; "
                        "NOT_VERIFIED, never certified"
                    ),
                    "severity": "NOT_VERIFIED",
                })
            elif stage != expected_from_stage:
                findings.append({
                    "id": "DOCKERFILE_COPY_STAGE_MISMATCH",
                    "line": lineno,
                    "detail": (
                        f"COPY --from={stage} does not match expected {expected_from_stage}; "
                        "NOT_VERIFIED, never certified"
                    ),
                    "from_stage": stage,
                    "severity": "NOT_VERIFIED",
                })
        elif stage is None:
            # Declared stage also absent on the instruction
            findings.append({
                "id": "DOCKERFILE_COPY_STAGE_MISSING",
                "line": lineno,
                "detail": (
                    "COPY has no --from stage and no expected_from_stage was declared; "
                    "NOT_VERIFIED, never certified"
                ),
                "severity": "NOT_VERIFIED",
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

            src_norm, src_err = normalize_container_path(src)
            if src_err or not src_norm:
                findings.append({
                    "id": "DOCKERFILE_COPY_SOURCE_UNRESOLVABLE",
                    "line": lineno,
                    "detail": src_err or "source path unresolvable",
                    "source": src,
                })
                continue

            base = src_norm.rstrip("/").split("/")[-1]
            if base != intended_jar_name:
                findings.append({
                    "id": "DOCKERFILE_COPY_WRONG_ARCHIVE",
                    "line": lineno,
                    "detail": (
                        f"COPY source archive {base!r} does not bind to intended "
                        f"{intended_jar_name!r} (full source={src_norm})"
                    ),
                    "source": src,
                    "source_normalized": src_norm,
                    "source_basename": base,
                    "intended": intended_jar_name,
                    "from_stage": stage,
                    "form": parsed.get("form"),
                })

            # Full-path binding against explicit approved mapping (not basename)
            if approved_norm is not None:
                src_abs = src_norm.startswith("/")
                if approved_abs is not None and src_abs != approved_abs:
                    findings.append({
                        "id": "DOCKERFILE_COPY_ABS_REL_AMBIGUITY",
                        "line": lineno,
                        "detail": (
                            f"absolute-vs-relative mismatch: COPY source {src_norm!r} "
                            f"vs approved {approved_norm!r}"
                        ),
                        "source_normalized": src_norm,
                        "approved_normalized": approved_norm,
                    })
                elif src_norm != approved_norm:
                    findings.append({
                        "id": "DOCKERFILE_COPY_SOURCE_MISMATCH",
                        "line": lineno,
                        "detail": (
                            f"COPY source path {src_norm!r} does not match approved "
                            f"container source {approved_norm!r}; basename match is not "
                            "sufficient (inspected local artifact may differ)"
                        ),
                        "source": src,
                        "source_normalized": src_norm,
                        "approved_normalized": approved_norm,
                        "from_stage": stage,
                        "dest": parsed.get("dest"),
                    })

    if jar_copies == 0:
        findings.append({
            "id": "DOCKERFILE_COPY_NO_JAR",
            "detail": f"no JAR COPY/ADD found to bind to intended {intended_jar_name!r}",
        })
    return findings


def _status_from_findings(findings: List[Dict[str, Any]]) -> str:
    if not findings:
        return "PASS"
    if any(f.get("severity") == "NOT_VERIFIED" for f in findings):
        # Stage/approved gaps never certify; other hard failures still surface as FAIL
        hard = [
            f for f in findings
            if f.get("severity") != "NOT_VERIFIED"
            and f.get("id") not in (
                "DOCKERFILE_APPROVED_SOURCE_MISSING",
                "DOCKERFILE_COPY_STAGE_REQUIRED",
                "DOCKERFILE_COPY_STAGE_MISSING",
                "DOCKERFILE_COPY_STAGE_MISMATCH",
            )
        ]
        if hard:
            return "FAIL"
        return "NOT_VERIFIED"
    return "FAIL"


def guard_copy_directory(
    *,
    dockerfile_text: str,
    directory: str,
    intended_jar_name: str,
    expected_from_stage: Optional[str] = None,
    approved_container_source_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Fail when COPY does not bind the approved full source path + stage to the local jar.

    Returns:
      {
        "findings": [...],
        "bindings": [{stage, source_normalized, dest, intended_sha256, ...}],
        "status": "PASS" | "FAIL" | "NOT_VERIFIED",
      }

    Truthiness for simple probes: prefer ``result["findings"]`` (list). Codex BC477-02
    counterexample ``COPY --from=builder /stale/engineering/release.jar`` must yield
    non-empty findings even when the local directory contains ``release.jar``.
    """
    findings: List[Dict[str, Any]] = []
    bindings: List[Dict[str, Any]] = []

    findings.extend(find_jar_wildcard_copies(dockerfile_text))
    findings = [
        ({"id": "DOCKERFILE_JAR_WILDCARD", **w} if "id" not in w else w)
        for w in findings
    ]

    findings.extend(
        bind_copy_to_intended(
            dockerfile_text=dockerfile_text,
            intended_jar_name=intended_jar_name,
            expected_from_stage=expected_from_stage,
            approved_container_source_path=approved_container_source_path,
        )
    )

    dir_path = Path(directory)
    local_sha: Optional[str] = None
    local_jar: Optional[Path] = None
    if not dir_path.is_dir():
        findings.append({
            "id": "DOCKERFILE_COPY_DIR_MISSING",
            "detail": f"copy directory missing: {directory}",
        })
    else:
        jars = sorted([p.name for p in dir_path.iterdir() if p.is_file() and p.suffix == ".jar"])
        if intended_jar_name not in jars:
            findings.append({
                "id": "DOCKERFILE_INTENDED_JAR_MISSING",
                "detail": f"intended jar {intended_jar_name!r} not in {directory}; found={jars}",
            })
        else:
            local_jar = dir_path / intended_jar_name
            local_sha = _sha256_file(local_jar)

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

    # Record attempted/observed bindings from JAR COPY lines (for the report)
    approved_norm, _ = (
        normalize_container_path(approved_container_source_path)
        if approved_container_source_path
        else (None, "missing")
    )
    for lineno, line in enumerate(dockerfile_text.splitlines(), start=1):
        parsed = _parse_copy_line(line)
        if not parsed or parsed.get("unsupported"):
            continue
        sources = list(parsed.get("sources") or [])
        jar_sources = [s for s in sources if _is_jar_path(s)]
        if not jar_sources:
            continue
        for src in jar_sources:
            src_norm, _err = normalize_container_path(src)
            bindings.append({
                "line": lineno,
                "stage": parsed.get("from_stage"),
                "expected_from_stage": expected_from_stage,
                "source_raw": src,
                "source_normalized": src_norm,
                "approved_container_source_path": approved_norm,
                "dest": parsed.get("dest"),
                "intended_jar_name": intended_jar_name,
                "local_directory": str(dir_path),
                "local_jar": str(local_jar) if local_jar else None,
                "intended_sha256": local_sha,
                "path_bound": bool(
                    src_norm
                    and approved_norm
                    and src_norm == approved_norm
                    and parsed.get("from_stage") is not None
                    and expected_from_stage is not None
                    and parsed.get("from_stage") == expected_from_stage
                ),
            })

    findings = _dedupe(findings)
    status = _status_from_findings(findings)
    return {
        "findings": findings,
        "bindings": bindings,
        "status": status,
    }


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


def prefer_exact_copy_ok(
    dockerfile_text: str,
    exact_name: str,
    *,
    expected_from_stage: Optional[str] = None,
    approved_container_source_path: Optional[str] = None,
) -> bool:
    if find_jar_wildcard_copies(dockerfile_text):
        return False
    binds = bind_copy_to_intended(
        dockerfile_text=dockerfile_text,
        intended_jar_name=exact_name,
        expected_from_stage=expected_from_stage,
        approved_container_source_path=approved_container_source_path,
    )
    return not binds
