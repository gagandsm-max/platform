#!/usr/bin/env python3
"""Forbidden release-seam detection via class-file structure (not word-grep alone)."""
from __future__ import annotations

from typing import Any, Dict, List, Set, Tuple

from classfile import ClassFileError, MethodInfo, parse_class_file
from inventory import JarInventory

# Exact public protected engineering type (must be absent from release callable surface).
ENGINEERING_PROTECTED_TYPE = "application/vnd.amrudai.licence.engineering.grant.v2+jws"

# Canonical binary names (actual product packages) + legacy short aliases.
SEAM_CLASSES: Dict[str, str] = {
    "com.platform.core.domain.licensing.EffectiveGrantVerifier": "EffectiveGrantVerifier",
    "com.platform.core.domain.provisioningprofile.QualifiedWorkloadModelService": "QualifiedWorkloadModelService",
    # Legacy paths kept so older fixtures still trip the seam scan.
    "com.platform.core.licensing.EffectiveGrantVerifier": "EffectiveGrantVerifier",
    "com.platform.core.domain.capacity.QualifiedWorkloadModelService": "QualifiedWorkloadModelService",
}

# Known engineering opt-in constructors: (simple_or_binary_hint, method_name, descriptor).
# Access flag is intentionally ignored — package-private/private/protected/public are all seams.
KNOWN_OPT_IN_CTORS: Dict[str, Set[Tuple[str, str]]] = {
    "EffectiveGrantVerifier": {
        ("<init>", "(Z)V"),
    },
    "QualifiedWorkloadModelService": {
        (
            "<init>",
            "(Lorg/springframework/jdbc/core/namedparam/NamedParameterJdbcTemplate;"
            "Lcom/fasterxml/jackson/databind/ObjectMapper;Z)V",
        ),
    },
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
    p = path
    for prefix in ("BOOT-INF/classes/", "WEB-INF/classes/", ""):
        if prefix and p.startswith(prefix):
            p = p[len(prefix) :]
            break
    if p.endswith(".class"):
        p = p[:-6]
    return p.replace("/", ".")


def _descriptor_has_boolean_param(desc: str) -> bool:
    """True when a method descriptor's parameter list contains a boolean (Z)."""
    if not desc.startswith("(") or ")" not in desc:
        return False
    params = desc[1 : desc.index(")")]
    i = 0
    while i < len(params):
        c = params[i]
        if c == "Z":
            return True
        if c in ("B", "C", "D", "F", "I", "J", "S"):
            i += 1
            continue
        if c == "L":
            end = params.find(";", i)
            if end < 0:
                return False
            i = end + 1
            continue
        if c == "[":
            i += 1
            continue
        return False
    return False


def _is_callable_equivalent(method: MethodInfo, forbidden: Set[Tuple[str, str]]) -> bool:
    """Match known (name, descriptor) ignoring access flags (callable equivalents)."""
    return (method.name, method.descriptor) in forbidden


def _seam_identity(binary: str) -> str | None:
    if binary in SEAM_CLASSES:
        return SEAM_CLASSES[binary]
    simple = binary.rsplit(".", 1)[-1]
    if simple in SEAM_CLASSES.values():
        return simple
    return None


def scan_release_seams(inv: JarInventory) -> List[Dict[str, Any]]:
    """Return list of findings; empty means release seam scan PASS."""
    findings: List[Dict[str, Any]] = []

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

        for marker in ENGINEERING_CLASS_MARKERS:
            if marker.lower() in binary.lower() or any(
                marker.lower() in cn.lower() for cn in info.class_names
            ):
                findings.append({
                    "id": "SEAM_ENGINEERING_CLASS",
                    "path": path,
                    "detail": f"engineering/provisional class marker {marker!r} in {binary}",
                })

        if any(ENGINEERING_PROTECTED_TYPE == u for u in info.utf8):
            findings.append({
                "id": "SEAM_PROTECTED_TYPE_LITERAL",
                "path": path,
                "detail": f"constant pool contains {ENGINEERING_PROTECTED_TYPE}",
            })

        seam_name = _seam_identity(binary)
        if seam_name is None:
            continue

        forbidden = KNOWN_OPT_IN_CTORS.get(seam_name, set())
        for method in info.methods:
            # Keep method-to-descriptor association: every method is considered.
            if _is_callable_equivalent(method, forbidden):
                findings.append({
                    "id": "SEAM_BOOLEAN_OPT_IN_CTOR",
                    "path": path,
                    "detail": (
                        f"{binary} exposes {method.access} {method.name}{method.descriptor} "
                        f"(known engineering opt-in seam / callable equivalent)"
                    ),
                    "method": method.name,
                    "descriptor": method.descriptor,
                    "access": method.access,
                    "access_flags": f"0x{method.access_flags:04x}",
                })
                continue
            # Additional callable-equivalent pattern for the workload multi-arg seam:
            # any <init> whose last parameter is boolean and earlier params are reference types.
            if (
                seam_name == "QualifiedWorkloadModelService"
                and method.name == "<init>"
                and method.descriptor.endswith("Z)V")
                and _descriptor_has_boolean_param(method.descriptor)
                and method.descriptor.count(";") >= 1
            ):
                findings.append({
                    "id": "SEAM_BOOLEAN_OPT_IN_CTOR",
                    "path": path,
                    "detail": (
                        f"{binary} exposes {method.access} {method.name}{method.descriptor} "
                        f"(multi-arg boolean opt-in callable equivalent)"
                    ),
                    "method": method.name,
                    "descriptor": method.descriptor,
                    "access": method.access,
                    "access_flags": f"0x{method.access_flags:04x}",
                })
            # EffectiveGrantVerifier: any access (Z)V <init> is the opt-in (already in forbidden set).
            # Also catch private constructors recorded for older fixtures.
            if info.private_constructors and seam_name == "EffectiveGrantVerifier":
                for ctor in info.private_constructors:
                    if ctor.get("descriptor") == "(Z)V" or (
                        ctor.get("descriptor", "").startswith("(")
                        and "Z" in ctor.get("descriptor", "")
                    ):
                        # May already be recorded via methods loop; avoid exact duplicate id+desc
                        if not any(
                            f.get("id") == "SEAM_BOOLEAN_OPT_IN_CTOR"
                            and f.get("descriptor") == ctor.get("descriptor")
                            and f.get("path") == path
                            for f in findings
                        ):
                            findings.append({
                                "id": "SEAM_BOOLEAN_OPT_IN_CTOR",
                                "path": path,
                                "detail": (
                                    f"{binary} exposes private boolean constructor "
                                    f"{ctor.get('descriptor')} (engineering opt-in seam)"
                                ),
                                "method": "<init>",
                                "descriptor": ctor.get("descriptor"),
                                "access": "private",
                            })

    return findings
