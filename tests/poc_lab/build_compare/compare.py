#!/usr/bin/env python3
"""Offline release-vs-lab Spring Boot fat JAR comparison (Stage A tooling).

POC / NOT_CERTIFIED. Live OFF. No product/licence/signer code.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from dockerfile_guard import guard_copy_directory
from inventory import DuplicateArchiveEntryError, inventory_jar, inventory_public, sha256_file
from seams import scan_release_seams

SCHEMA = "POC_BUILD_COMPARE_DELTA_V1"
LABEL = "POC / NOT_CERTIFIED"
ALLOWED_KINDS = frozenset({
    "lab_only",
    "release_only",
    "content_diff",
    "manifest_attr",
    "boot_index",
    "layer",
    "nested_digest",
})
HEX64 = re.compile(r"^[0-9a-f]{64}$")


def _validate_delta(data: Dict[str, Any]) -> List[str]:
    """Return schema/validation error strings; empty means OK."""
    errs: List[str] = []
    if data.get("schema") != SCHEMA:
        errs.append(f"delta list schema must be {SCHEMA}")
    if data.get("label") not in (None, LABEL) and data.get("label") != LABEL:
        # label recommended; wrong label is a schema defect
        errs.append(f"label must be {LABEL!r} when present")
    if "allowed" not in data or not isinstance(data.get("allowed"), list):
        errs.append("allowed must be an array")
        return errs
    if "forbidden_in_release" in data and not isinstance(data["forbidden_in_release"], list):
        errs.append("forbidden_in_release must be an array of strings")
    for i, row in enumerate(data.get("allowed") or []):
        if not isinstance(row, dict):
            errs.append(f"allowed[{i}] must be an object")
            continue
        path = row.get("path")
        kind = row.get("kind")
        reason = row.get("reason")
        if not isinstance(path, str) or not path:
            errs.append(f"allowed[{i}].path must be a non-empty string")
        if kind not in ALLOWED_KINDS:
            errs.append(
                f"allowed[{i}].kind unsupported {kind!r}; "
                f"allowed kinds={sorted(ALLOWED_KINDS)}"
            )
        if not isinstance(reason, str) or not reason.strip():
            errs.append(f"allowed[{i}].reason must be a non-empty string")
        for pin_key in ("sha256_release", "sha256_lab"):
            if pin_key not in row:
                continue
            val = row[pin_key]
            if val is None:
                continue
            if not isinstance(val, str) or not HEX64.match(val):
                errs.append(
                    f"allowed[{i}].{pin_key} must be null or 64-hex lowercase SHA-256"
                )
    return errs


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
    errs = _validate_delta(data)
    if errs:
        raise ValueError("; ".join(errs))
    data.setdefault("allowed", [])
    data.setdefault("forbidden_in_release", [])
    data.setdefault("label", LABEL)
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
    checks: List[Dict[str, Any]] = []
    fails = 0

    def add(cid: str, ok: bool, detail: str, **extra: Any) -> None:
        nonlocal fails
        row = {"id": cid, "verdict": "PASS" if ok else "FAIL", "detail": detail, **extra}
        checks.append(row)
        if not ok:
            fails += 1

    # Schema validation (also for in-memory deltas from tests)
    schema_errs = _validate_delta(delta) if delta.get("schema") else [f"delta list schema must be {SCHEMA}"]
    if schema_errs:
        add("DELTA_SCHEMA", False, "; ".join(schema_errs), errors=schema_errs)
        return {
            "release": None,
            "lab": None,
            "checks": checks,
            "fail_count": fails,
            "verdict": "FAIL",
        }
    add("DELTA_SCHEMA", True, "delta schema/types/kinds OK")

    rel = inventory_jar(release_jar)
    lab = inventory_jar(lab_jar)

    if rel.duplicate_paths:
        add(
            "ARCHIVE_DUPLICATE_ENTRIES",
            False,
            f"release archive has duplicate non-directory paths: {rel.duplicate_paths}",
            paths=rel.duplicate_paths,
            archive="release",
        )
    if lab.duplicate_paths:
        add(
            "ARCHIVE_DUPLICATE_ENTRIES",
            False,
            f"lab archive has duplicate non-directory paths: {lab.duplicate_paths}",
            paths=lab.duplicate_paths,
            archive="lab",
        )
    if rel.duplicate_paths or lab.duplicate_paths:
        return {
            "release": inventory_public(rel),
            "lab": inventory_public(lab),
            "checks": checks,
            "fail_count": fails,
            "verdict": "FAIL",
        }

    try:
        rel_map = {p: e.sha256 for p, e in rel.entry_map().items()}
        lab_map = {p: e.sha256 for p, e in lab.entry_map().items()}
    except DuplicateArchiveEntryError as exc:
        add("ARCHIVE_DUPLICATE_ENTRIES", False, str(exc))
        return {
            "release": inventory_public(rel),
            "lab": inventory_public(lab),
            "checks": checks,
            "fail_count": fails,
            "verdict": "FAIL",
        }

    observed = _diff_maps(rel_map, lab_map)
    nested_rel, nested_lab = rel.nested_jars, lab.nested_jars
    nested_obs = _diff_maps(nested_rel, nested_lab)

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

    # Enforce supplied sha256_release / sha256_lab pins against real bytes.
    pin_failures = []
    for row in allowed:
        path = row["path"]
        kind = row["kind"]
        if path.startswith("NESTED:"):
            continue
        rel_hash = rel_map.get(path)
        lab_hash = lab_map.get(path)
        if "sha256_release" in row and row["sha256_release"] is not None:
            if rel_hash is None:
                pin_failures.append({
                    "path": path,
                    "pin": "sha256_release",
                    "expected": row["sha256_release"],
                    "actual": None,
                    "detail": "path absent from release",
                })
            elif rel_hash != row["sha256_release"]:
                pin_failures.append({
                    "path": path,
                    "pin": "sha256_release",
                    "expected": row["sha256_release"],
                    "actual": rel_hash,
                })
        if "sha256_lab" in row and row["sha256_lab"] is not None:
            if lab_hash is None:
                pin_failures.append({
                    "path": path,
                    "pin": "sha256_lab",
                    "expected": row["sha256_lab"],
                    "actual": None,
                    "detail": "path absent from lab",
                })
            elif lab_hash != row["sha256_lab"]:
                pin_failures.append({
                    "path": path,
                    "pin": "sha256_lab",
                    "expected": row["sha256_lab"],
                    "actual": lab_hash,
                })
        # content_diff without pins is allowed; pins when present must match.
        _ = kind  # kind already schema-validated
    add(
        "DELTA_DIGEST_PINS",
        not pin_failures,
        "supplied sha256_release/sha256_lab pins match archive bytes"
        if not pin_failures
        else f"delta digest pin mismatch: {pin_failures}",
        failures=pin_failures,
    )

    unused = [a for a in allowed if (a["path"], a["kind"]) not in used]
    add(
        "DELTA_UNUSED_ROWS",
        not unused,
        "all delta rows used" if not unused else f"unused delta rows: {unused}",
        unused=unused,
    )

    for forbid in delta.get("forbidden_in_release") or []:
        add(
            "FORBIDDEN_IN_RELEASE",
            forbid not in rel_map,
            f"forbidden path absent from release: {forbid}"
            if forbid not in rel_map
            else f"forbidden path present in release: {forbid}",
            path=forbid,
        )

    seam_findings = scan_release_seams(rel)
    add(
        "RELEASE_SEAM_SCAN",
        not seam_findings,
        "no forbidden seams/resources/factories in release"
        if not seam_findings
        else f"seam findings: {seam_findings}",
        findings=seam_findings,
    )

    add("RELEASE_MANIFEST_PRESENT", bool(rel.manifest), f"manifest keys={sorted(rel.manifest)}")
    add("LAB_MANIFEST_PRESENT", bool(lab.manifest), f"manifest keys={sorted(lab.manifest)}")

    return {
        "release": inventory_public(rel),
        "lab": inventory_public(lab),
        "checks": checks,
        "fail_count": fails,
        "verdict": "PASS" if fails == 0 else "FAIL",
    }


def _enforce_copy_digest_equals_release_pair(
    *,
    copy_dir: str,
    intended_jar: str,
    release_a: str,
    release_b: str,
    bindings: List[Dict[str, Any]],
) -> Dict[str, Any]:
    """BC477-05: copy-dir JAR SHA-256 must equal release_a and release_b.

    A mismatch is REJECT. Binding/recording without equality is not enough.
    Neighbours covered: release_b drift, differently-named sibling in copy-dir,
    and stale intended_sha256 values in bindings that disagree with live hashes.
    """
    detail: Dict[str, Any] = {
        "copy_dir": copy_dir,
        "intended_jar": intended_jar,
        "release_a": release_a,
        "release_b": release_b,
    }
    local_path = Path(copy_dir) / intended_jar
    if not local_path.is_file():
        return {
            "id": "COPY_DIGEST_EQUALS_RELEASE_PAIR",
            "verdict": "FAIL",
            "detail": {
                **detail,
                "reason": "intended copy-dir JAR missing; cannot bind digest to release pair",
                "local_path": str(local_path),
            },
        }

    copy_sha = sha256_file(str(local_path))
    rel_a_sha = sha256_file(release_a)
    rel_b_sha = sha256_file(release_b)
    detail.update(
        {
            "copy_sha256": copy_sha,
            "release_a_sha256": rel_a_sha,
            "release_b_sha256": rel_b_sha,
            "local_path": str(local_path),
        }
    )

    # Stale binding intended_sha256 must not disagree with the live copy-dir hash.
    stale_bindings = []
    for b in bindings:
        recorded = b.get("intended_sha256")
        if recorded is None:
            continue
        if not isinstance(recorded, str) or not HEX64.match(recorded):
            stale_bindings.append(
                {"reason": "intended_sha256 not 64-hex", "recorded": recorded, "binding": b}
            )
        elif recorded != copy_sha:
            stale_bindings.append(
                {
                    "reason": "binding intended_sha256 disagrees with live copy-dir hash",
                    "recorded": recorded,
                    "live_copy_sha256": copy_sha,
                    "binding": b,
                }
            )
    if stale_bindings:
        return {
            "id": "COPY_DIGEST_EQUALS_RELEASE_PAIR",
            "verdict": "FAIL",
            "detail": {**detail, "reason": "stale_or_invalid_intended_sha256", "stale": stale_bindings},
        }

    # Differently named sibling in copy-dir must not be treated as the release artifact.
    # Only the intended name is compared; siblings are ignored for PASS — but if the
    # intended bytes do not match the release pair, REJECT even when a sibling matches.
    siblings = []
    dir_path = Path(copy_dir)
    if dir_path.is_dir():
        for p in sorted(dir_path.iterdir()):
            if p.is_file() and p.suffix == ".jar" and p.name != intended_jar:
                siblings.append({"name": p.name, "sha256": sha256_file(str(p))})
    detail["sibling_jars"] = siblings

    if rel_a_sha != rel_b_sha:
        return {
            "id": "COPY_DIGEST_EQUALS_RELEASE_PAIR",
            "verdict": "FAIL",
            "detail": {
                **detail,
                "reason": "release_a/release_b pair digests differ; copy cannot bind to both",
            },
        }
    if copy_sha != rel_a_sha or copy_sha != rel_b_sha:
        sibling_matches_release = any(s["sha256"] == rel_a_sha for s in siblings)
        return {
            "id": "COPY_DIGEST_EQUALS_RELEASE_PAIR",
            "verdict": "FAIL",
            "detail": {
                **detail,
                "reason": (
                    "copy-dir intended JAR digest != compared release archive pair "
                    "(renamed lab/engineering bytes under the release filename are REJECT)"
                ),
                "sibling_matches_release_but_intended_does_not": sibling_matches_release,
            },
        }

    return {
        "id": "COPY_DIGEST_EQUALS_RELEASE_PAIR",
        "verdict": "PASS",
        "detail": {
            **detail,
            "reason": "copy-dir intended JAR SHA-256 equals release_a and release_b",
            "digest_bound": True,
        },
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
    expected_from_stage: Optional[str] = None,
    approved_container_source_path: Optional[str] = None,
) -> Dict[str, Any]:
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

    try:
        delta = _load_delta(delta_path)
    except ValueError as exc:
        report["checks"].append({
            "id": "DELTA_SCHEMA",
            "verdict": "FAIL",
            "detail": str(exc),
        })
        report["fail_count"] = 1
        report["pass_count"] = 0
        report["verdict"] = "FAIL"
        return report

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
            guard = guard_copy_directory(
                dockerfile_text=text,
                directory=copy_dir,
                intended_jar_name=intended_jar,
                expected_from_stage=expected_from_stage,
                approved_container_source_path=approved_container_source_path,
            )
            report["dockerfile_guard"] = guard
            status = guard.get("status") or ("PASS" if not guard.get("findings") else "FAIL")
            report["checks"].append({
                "id": "DOCKERFILE_COPY_GUARD",
                "verdict": status,
                "detail": (
                    guard.get("findings")
                    or "exact full-path/stage copy binding satisfied"
                ),
                "findings": guard.get("findings") or [],
                "bindings": guard.get("bindings") or [],
            })

            # BC477-05: copy-dir intended JAR bytes must equal BOTH compared release archives.
            # Recording intended_sha256 alone is not enforcement.
            digest_check = _enforce_copy_digest_equals_release_pair(
                copy_dir=copy_dir,
                intended_jar=intended_jar,
                release_a=release_a,
                release_b=release_b,
                bindings=guard.get("bindings") or [],
            )
            report["checks"].append(digest_check)

    # NOT_VERIFIED (missing/mismatched stage or unbound approved path) never certifies
    fails = sum(
        1 for c in report["checks"] if c.get("verdict") in ("FAIL", "NOT_VERIFIED")
    )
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
    p.add_argument(
        "--expected-from-stage",
        default=None,
        help="Mandatory --from stage for a certified COPY claim (absent → NOT_VERIFIED)",
    )
    p.add_argument(
        "--approved-container-source-path",
        default=None,
        help="Explicit approved full container COPY source path mapped to --copy-dir/--intended-jar",
    )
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
        expected_from_stage=args.expected_from_stage,
        approved_container_source_path=args.approved_container_source_path,
    )
    text = json.dumps(report, indent=2, sort_keys=True)
    if args.out:
        Path(args.out).write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0 if report["verdict"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
