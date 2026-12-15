#!/usr/bin/env python3
"""Forbidden release-seam detection via class-file structure (not word-grep alone)."""
from __future__ import annotations

from typing import Any, Dict, List

from classfile import ClassFileError, parse_class_file
from inventory import JarInventory

# Exact public protected engineering type (must be absent from release callable surface).
ENGINEERING_PROTECTED_TYPE = "application/vnd.amrudai.licence.engineering.grant.v2+jws"

# Binary names of known boolean engineering opt-in seams (v2.3 §4 / Lead C2).
SEAM_CLASSES = {
    "com.platform.core.licensing.EffectiveGrantVerifier": "EffectiveGrantVerifier",
    "com.platform.core.domain.capacity.QualifiedWorkloadModelService": "QualifiedWorkloadModelService",
    # Also accept short path variants under BOOT-INF/classes
}

ENGINEERING_CLASS_MARKERS = (
    "EngineeringGrant",
    "EngineeringTrust",
    "EngineeringLicence",
    "ProvisionalCalibration",
    "ProvisionalCapacity",
    "poc.engineering",
    "poc_engineering",
)

ENGINEERING_RESOURCE_MARKERS = (
    "poc-engineering",
    "engineering.grant",
    "provisional-calibration",
    "provisional_capacity",
    "ENGINEERING_TRUST",
    "PROVISIONAL_CALIBRATION",
)


def _class_path_to_binary(path: str) -> str:
    # BOOT-INF/classes/com/foo/Bar.class -> com.foo.Bar
    p = path
    for prefix in ("BOOT-INF/classes/", "WEB-INF/classes/", ""):
        if prefix and p.startswith(prefix):
            p = p[len(prefix) :]
            break
    if p.endswith(".class"):
        p = p[:-6]
    return p.replace("/", ".")


def scan_release_seams(inv: JarInventory) -> List[Dict[str, Any]]:
    """Return list of findings; empty means release seam scan PASS."""
    findings: List[Dict[str, Any]] = []

    # Resource / Spring bean surface
    for res in inv.resources:
        low = res.lower()
        for marker in ENGINEERING_RESOURCE_MARKERS:
            if marker.lower() in low:
                findings.append({
                    "id": "SEAM_RESOURCE",
                    "path": res,
                    "detail": f"release resource name contains forbidden marker {marker!r}",
                })
    for key, vals in inv.spring_factories.items():
        joined = key + " " + " ".join(vals)
        for marker in ENGINEERING_RESOURCE_MARKERS + ENGINEERING_CLASS_MARKERS:
            if marker.lower() in joined.lower():
                findings.append({
                    "id": "SEAM_SPRING_FACTORIES",
                    "path": "META-INF/spring.factories",
                    "detail": f"factory key/values reference {marker!r}: {key}={vals}",
                })
    for row in inv.auto_config_imports:
        for marker in ENGINEERING_CLASS_MARKERS:
            if marker.lower() in row.lower():
                findings.append({
                    "id": "SEAM_AUTOCONFIG",
                    "path": "AutoConfiguration.imports",
                    "detail": f"auto-config import {row!r} matches {marker!r}",
                })

    # Duplicate factory detection (same implementation listed twice)
    for key, vals in inv.spring_factories.items():
        seen = set()
        for v in vals:
            if v in seen:
                findings.append({
                    "id": "DUPLICATE_FACTORY",
                    "path": "META-INF/spring.factories",
                    "detail": f"duplicate factory implementation {v!r} under {key!r}",
                })
            seen.add(v)

    # Class-file constant pool / private boolean constructors
    for path, blob in inv.class_blobs.items():
        binary = _class_path_to_binary(path)
        try:
            info = parse_class_file(blob)
        except ClassFileError as exc:
            findings.append({
                "id": "CLASS_PARSE_FAIL",
                "path": path,
                "detail": str(exc),
            })
            continue

        # Engineering / provisional class naming
        for marker in ENGINEERING_CLASS_MARKERS:
            if marker.lower() in binary.lower() or any(marker.lower() in u.lower() for u in info.utf8):
                # Avoid flagging the word alone in unrelated UTF8 unless class identity matches
                if marker.lower() in binary.lower() or any(
                    marker.lower() in cn.lower() for cn in info.class_names
                ):
                    findings.append({
                        "id": "SEAM_ENGINEERING_CLASS",
                        "path": path,
                        "detail": f"engineering/provisional class marker {marker!r} in {binary}",
                    })

        # Protected engineering type literal in constant pool
        if any(ENGINEERING_PROTECTED_TYPE == u for u in info.utf8):
            findings.append({
                "id": "SEAM_PROTECTED_TYPE_LITERAL",
                "path": path,
                "detail": f"constant pool contains {ENGINEERING_PROTECTED_TYPE}",
            })

        # Known seam classes: private boolean constructor is the opt-in seam
        simple = binary.rsplit(".", 1)[-1]
        if binary in SEAM_CLASSES or simple in SEAM_CLASSES.values():
            if info.private_constructors:
                for ctor in info.private_constructors:
                    if ctor.get("descriptor") == "(Z)V" or (
                        ctor.get("descriptor", "").startswith("(") and "Z" in ctor.get("descriptor", "")
                    ):
                        findings.append({
                            "id": "SEAM_BOOLEAN_OPT_IN_CTOR",
                            "path": path,
                            "detail": (
                                f"{binary} exposes private boolean constructor "
                                f"{ctor.get('descriptor')} (engineering opt-in seam)"
                            ),
                        })
            # Also fail if seam class present at all in release inventory when marked engineering
            # Presence of the class with any Z-bearing <init> is enough for fixture control.
            if any("Z" in d for d in info.descriptors if "<init>" in info.method_names or True):
                # Narrower: only when private_constructors already recorded OR utf8 has engineering
                if info.private_constructors or any("engineering" == u.lower() for u in info.utf8):
                    pass  # already recorded above when private
                elif any(d == "(Z)V" for d in info.descriptors):
                    findings.append({
                        "id": "SEAM_BOOLEAN_DESCRIPTOR",
                        "path": path,
                        "detail": f"{binary} has boolean constructor descriptor (Z)V",
                    })

    return findings
