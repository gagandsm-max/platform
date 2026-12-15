#!/usr/bin/env python3
"""Offline release-vs-lab Spring Boot fat JAR comparison (Stage A tooling).

POC / NOT_CERTIFIED. Live OFF. No product/licence/signer code.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from dockerfile_guard import guard_copy_directory
from inventory import inventory_jar, inventory_public, sha256_file
from seams import scan_release_seams

SCHEMA = "POC_BUILD_COMPARE_DELTA_V1"
LABEL = "POC / NOT_CERTIFIED"


def _load_delta(path: Optional[str]) -> Dict[str, Any]:
    if not path:
        return {
            "schema": SCHEMA,
            "label": LABEL,
            "release_artifact_role": "release",
            "lab_artifact_role": "lab",
            "allowed": [],
            "forbidden_in_release": [],
            "notes": "empty delta (flavours must be identical)",
        }
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if data.get("schema") != SCHEMA:
        raise ValueError(f"delta list schema must be {SCHEMA}")
    data.setdefault("allowed", [])
    data.setdefault("forbidden_in_release", [])
    return data


def _pair_identity(path_a: str, path_b: str, role: str) -> Dict[str, Any]:
    sa, sb = sha256_file(path_a), sha256_file(path_b)
    za, zb = Path(path_a).stat().st_size, Path(path_b).stat().st_size
    ok = sa == sb and za == zb
    return {
        "role": role,
        "a": {"path": path_a, "sha256": sa, "size": za},
        "b": {"path": path_b, "sha256": sb, "size": zb},
        "byte_identical": ok,
        "verdict": "PASS" if ok else "FAIL",
    }


def _diff_maps(release: Dict[str, str], lab: Dict[str, str]) -> Dict[str, List[str]]:
    rk, lk = set(release), set(lab)
    return {
        "release_only": sorted(rk - lk),
        "lab_only": sorted(lk - rk),
        "content_diff": sorted(k for k in (rk & lk) if release[k] != lab[k]),
    }


def compare_flavours(
    *,
    release_jar: str,
    lab_jar: str,
    delta: Dict[str, Any],
) -> Dict[str, Any]:
    rel = inventory_jar(release_jar)
    lab = inventory_jar(lab_jar)
    rel_map = {p: e.sha256 for p, e in rel.entry_map().items()}
    lab_map = {p: e.sha256 for p, e in lab.entry_map().items()}
    observed = _diff_maps(rel_map, lab_map)

    # Nested dependency digests
    nested_rel, nested_lab = rel.nested_jars, lab.nested_jars
    nested_obs = _diff_maps(nested_rel, nested_lab)

    checks: List[Dict[str, Any]] = []
    fails = 0

    def add(cid: str, ok: bool, detail: str, **extra: Any) -> None:
        nonlocal fails
        row = {"id": cid, "verdict": "PASS" if ok else "FAIL", "detail": detail, **extra}
        checks.append(row)
        if not ok:
            fails += 1

    # Allowed delta matching
    allowed = delta.get("allowed") or []
    used: Set[Tuple[str, str]] = set()
    allowed_keys = {(a["path"], a["kind"]) for a in allowed}
    if len(allowed_keys) != len(allowed):
        add("DELTA_DUPLICATE_ROWS", False, "duplicate path+kind rows in delta list")

    def explain(path: str, kind: str) -> bool:
        key = (path, kind)
        if key in allowed_keys:
            used.add(key)
            return True
        return False

    unexplained = []
    for p in observed["release_only"]:
        if not explain(p, "release_only"):
            unexplained.append(("release_only", p))
    for p in observed["lab_only"]:
        if not explain(p, "lab_only"):
            unexplained.append(("lab_only", p))
    for p in observed["content_diff"]:
        if not explain(p, "content_diff"):
            unexplained.append(("content_diff", p))
    for p in nested_obs["content_diff"] + nested_obs["release_only"] + nested_obs["lab_only"]:
        kind = (
            "nested_digest"
            if p in nested_rel and p in nested_lab
            else ("release_only" if p in nested_rel else "lab_only")
        )
        # normalize nested path key as NESTED:basename for allowlist convenience
        basename = Path(p).name
        if explain(p, "nested_digest") or explain(f"NESTED:{basename}", "nested_digest") or explain(p, kind):
            continue
        unexplained.append(("nested", p))

    add(
        "CROSS_FLAVOUR_DELTA",
        not unexplained,
        "all expanded differences explained by reviewed delta list"
        if not unexplained
        else f"unexplained differences: {unexplained}",
        unexplained=unexplained,
        observed=observed,
    )

    unused = [a for a in allowed if (a["path"], a["kind"]) not in used]
    add(
        "DELTA_UNUSED_ROWS",
        not unused,
        "all delta rows used" if not unused else f"unused delta rows: {unused}",
        unused=unused,
    )

    # Leftover / forbidden paths in release
    for forbid in delta.get("forbidden_in_release") or []:
        add(
            "FORBIDDEN_IN_RELEASE",
            forbid not in rel_map,
            f"forbidden path absent from release: {forbid}"
            if forbid not in rel_map
            else f"forbidden path present in release: {forbid}",
            path=forbid,
        )

    # Duplicate factory / seams on release
    seam_findings = scan_release_seams(rel)
    add(
        "RELEASE_SEAM_SCAN",
        not seam_findings,
        "no forbidden seams/resources/factories in release"
        if not seam_findings
        else f"seam findings: {seam_findings}",
        findings=seam_findings,
    )

    # Manifest / boot index presence recorded (informational PASS if parseable)
    add("RELEASE_MANIFEST_PRESENT", bool(rel.manifest), f"manifest keys={sorted(rel.manifest)}")
    add("LAB_MANIFEST_PRESENT", bool(lab.manifest), f"manifest keys={sorted(lab.manifest)}")

    return {
        "release": inventory_public(rel),
        "lab": inventory_public(lab),
        "checks": checks,
        "fail_count": fails,
        "verdict": "PASS" if fails == 0 else "FAIL",
    }


def run_comparison(
    *,
    release_a: str,
    release_b: str,
    lab_a: str,
    lab_b: str,
    delta_path: Optional[str] = None,
    dockerfile: Optional[str] = None,
    copy_dir: Optional[str] = None,
    intended_jar: Optional[str] = None,
) -> Dict[str, Any]:
    delta = _load_delta(delta_path)
    report: Dict[str, Any] = {
        "schema": "POC_BUILD_COMPARE_REPORT_V1",
        "label": LABEL,
        "liveMode": "OFF",
        "parentOutcome": "NOT_RUN",
        "pairs": [],
        "cross_flavour": None,
        "dockerfile_guard": None,
        "checks": [],
        "verdict": "FAIL",
    }

    pair_rel = _pair_identity(release_a, release_b, "release")
    pair_lab = _pair_identity(lab_a, lab_b, "lab")
    report["pairs"] = [pair_rel, pair_lab]
    report["checks"].append({
        "id": "RELEASE_PAIR_BYTE_IDENTICAL",
        "verdict": pair_rel["verdict"],
        "detail": pair_rel,
    })
    report["checks"].append({
        "id": "LAB_PAIR_BYTE_IDENTICAL",
        "verdict": pair_lab["verdict"],
        "detail": pair_lab,
    })

    # Cross-flavour uses first of each pair
    cross = compare_flavours(release_jar=release_a, lab_jar=lab_a, delta=delta)
    report["cross_flavour"] = cross
    report["checks"].extend(cross["checks"])

    if dockerfile is not None:
        text = Path(dockerfile).read_text(encoding="utf-8") if Path(dockerfile).is_file() else dockerfile
        if copy_dir is None or intended_jar is None:
            report["checks"].append({
                "id": "DOCKERFILE_GUARD_ARGS",
                "verdict": "FAIL",
                "detail": "--copy-dir and --intended-jar required with --dockerfile",
            })
        else:
            findings = guard_copy_directory(
                dockerfile_text=text,
                directory=copy_dir,
                intended_jar_name=intended_jar,
            )
            report["dockerfile_guard"] = findings
            report["checks"].append({
                "id": "DOCKERFILE_COPY_GUARD",
                "verdict": "PASS" if not findings else "FAIL",
                "detail": findings or "exact/non-wildcard copy constraints satisfied",
                "findings": findings,
            })

    fails = sum(1 for c in report["checks"] if c.get("verdict") == "FAIL")
    report["fail_count"] = fails
    report["pass_count"] = sum(1 for c in report["checks"] if c.get("verdict") == "PASS")
    report["verdict"] = "PASS" if fails == 0 else "FAIL"
    return report


def main(argv: Optional[List[str]] = None) -> int:
    p = argparse.ArgumentParser(description="POC offline release-vs-lab build compare")
    p.add_argument("--release-a", required=True)
    p.add_argument("--release-b", required=True)
    p.add_argument("--lab-a", required=True)
    p.add_argument("--lab-b", required=True)
    p.add_argument("--delta", default=None, help="POC_BUILD_COMPARE_DELTA_V1 JSON path")
    p.add_argument("--dockerfile", default=None, help="Dockerfile path or literal text")
    p.add_argument("--copy-dir", default=None, help="Directory Dockerfile would COPY jars from")
    p.add_argument("--intended-jar", default=None, help="Exact intended JAR filename")
    p.add_argument("--out", default=None, help="Write JSON report to path")
    args = p.parse_args(argv)

    report = run_comparison(
        release_a=args.release_a,
        release_b=args.release_b,
        lab_a=args.lab_a,
        lab_b=args.lab_b,
        delta_path=args.delta,
        dockerfile=args.dockerfile,
        copy_dir=args.copy_dir,
        intended_jar=args.intended_jar,
    )
    text = json.dumps(report, indent=2, sort_keys=True)
    if args.out:
        Path(args.out).write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0 if report["verdict"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
