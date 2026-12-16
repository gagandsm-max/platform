#!/usr/bin/env python3
"""Synthetic Spring Boot-like fat JARs for failing-first fixture controls (stdlib only)."""
from __future__ import annotations

import io
import zipfile
from pathlib import Path
from typing import Dict, Iterable, Mapping, Optional

from classfile import build_minimal_class

ENGINEERING_TYPE = "application/vnd.amrudai.licence.engineering.grant.v2+jws"


def write_jar(path: Path, entries: Mapping[str, bytes]) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in sorted(entries.items()):
            zf.writestr(name, data)
    return path


def bootish_entries(
    *,
    classes: Optional[Dict[str, bytes]] = None,
    resources: Optional[Dict[str, bytes]] = None,
    nested: Optional[Dict[str, bytes]] = None,
    spring_factories: Optional[str] = None,
    manifest_extra: Optional[Dict[str, str]] = None,
) -> Dict[str, bytes]:
    entries: Dict[str, bytes] = {}
    mf = [
        "Manifest-Version: 1.0",
        "Main-Class: org.springframework.boot.loader.JarLauncher",
        "Spring-Boot-Version: 3.3.4",
        "Spring-Boot-Classes: BOOT-INF/classes/",
        "Spring-Boot-Lib: BOOT-INF/lib/",
    ]
    if manifest_extra:
        for k, v in manifest_extra.items():
            mf.append(f"{k}: {v}")
    entries["META-INF/MANIFEST.MF"] = ("\n".join(mf) + "\n").encode("utf-8")
    entries["BOOT-INF/classpath.idx"] = b"- \"BOOT-INF/lib/dep-a.jar\"\n"
    entries["BOOT-INF/layers.idx"] = b"- \"dependencies\":\n  - \"BOOT-INF/lib/\"\n"

    for name, blob in (classes or {}).items():
        if not name.startswith("BOOT-INF/classes/"):
            name = "BOOT-INF/classes/" + name
        entries[name] = blob
    for name, blob in (resources or {}).items():
        entries[name] = blob
    for name, blob in (nested or {}).items():
        if not name.startswith("BOOT-INF/lib/"):
            name = "BOOT-INF/lib/" + name
        entries[name] = blob
    if "BOOT-INF/lib/dep-a.jar" not in entries:
        # tiny nested jar
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as nz:
            nz.writestr("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n")
        entries["BOOT-INF/lib/dep-a.jar"] = buf.getvalue()
    if spring_factories is not None:
        entries["BOOT-INF/classes/META-INF/spring.factories"] = spring_factories.encode("utf-8")
    return entries


def clean_release_lab_pair(tmp: Path) -> Dict[str, Path]:
    """Identical release pair + lab pair that differ only by reviewed lab-only class."""
    common_class = build_minimal_class(binary_name="com.platform.core.App")
    lab_only = build_minimal_class(
        binary_name="com.platform.core.licensing.EngineeringGrantParser",
        utf8_extras=["engineering-only"],
    )
    release_entries = bootish_entries(
        classes={"com/platform/core/App.class": common_class},
        spring_factories="org.springframework.boot.autoconfigure.EnableAutoConfiguration=com.platform.core.App\n",
    )
    lab_entries = dict(release_entries)
    lab_entries["BOOT-INF/classes/com/platform/core/licensing/EngineeringGrantParser.class"] = lab_only

    rel_a = write_jar(tmp / "release" / "platform-core.jar", release_entries)
    rel_b = write_jar(tmp / "release" / "platform-core-rebuild.jar", release_entries)
    lab_a = write_jar(tmp / "lab" / "platform-core-lab.jar", lab_entries)
    lab_b = write_jar(tmp / "lab" / "platform-core-lab-rebuild.jar", lab_entries)
    delta = {
        "schema": "POC_BUILD_COMPARE_DELTA_V1",
        "label": "POC / NOT_CERTIFIED",
        "release_artifact_role": "core-release",
        "lab_artifact_role": "core-lab",
        "forbidden_in_release": [
            "BOOT-INF/classes/com/platform/core/licensing/EngineeringGrantParser.class"
        ],
        "allowed": [
            {
                "path": "BOOT-INF/classes/com/platform/core/licensing/EngineeringGrantParser.class",
                "kind": "lab_only",
                "reason": "Engineering-only parser in lab flavour",
            }
        ],
        "notes": "synthetic fixture delta",
    }
    delta_path = tmp / "delta.json"
    delta_path.write_text(__import__("json").dumps(delta, indent=2), encoding="utf-8")
    approved_src = "/build/target/platform-core.jar"
    dockerfile = f"COPY --from=builder {approved_src} /app/app.jar\n"
    (tmp / "Dockerfile.exact").write_text(dockerfile, encoding="utf-8")
    copy_dir = tmp / "target"
    copy_dir.mkdir(parents=True, exist_ok=True)
    # place intended jar only
    (copy_dir / "platform-core.jar").write_bytes(rel_a.read_bytes())
    return {
        "release_a": rel_a,
        "release_b": rel_b,
        "lab_a": lab_a,
        "lab_b": lab_b,
        "delta": delta_path,
        "dockerfile": tmp / "Dockerfile.exact",
        "copy_dir": copy_dir,
        "intended_jar": "platform-core.jar",
        "expected_from_stage": "builder",
        "approved_container_source_path": approved_src,
    }


def fixture_release_with_seam(tmp: Path) -> Dict[str, Path]:
    """Legacy private-(Z)V fixture (still must FAIL)."""
    seam = build_minimal_class(
        binary_name="com.platform.core.licensing.EffectiveGrantVerifier",
        private_bool_ctor=True,
        utf8_extras=[ENGINEERING_TYPE],
    )
    app = build_minimal_class(binary_name="com.platform.core.App")
    entries = bootish_entries(
        classes={
            "com/platform/core/App.class": app,
            "com/platform/core/licensing/EffectiveGrantVerifier.class": seam,
        }
    )
    rel = write_jar(tmp / "bad-release" / "platform-core.jar", entries)
    lab = write_jar(tmp / "bad-release" / "platform-core-lab.jar", entries)
    return {"release_a": rel, "release_b": rel, "lab_a": lab, "lab_b": lab, "delta": None}


def _lookalike_class(rel: str) -> bytes:
    root = Path(__file__).resolve().parent / "fixtures" / "seam_lookalikes" / "classes"
    return (root / rel).read_bytes()


def fixture_javac_package_private_seams(tmp: Path) -> Dict[str, Path]:
    """Release JAR containing javac --release 21 look-alikes of both real opt-in ctors."""
    app = build_minimal_class(binary_name="com.platform.core.App")
    entries = bootish_entries(
        classes={
            "com/platform/core/App.class": app,
            "com/platform/core/domain/licensing/EffectiveGrantVerifier.class": _lookalike_class(
                "com/platform/core/domain/licensing/EffectiveGrantVerifier.class"
            ),
            "com/platform/core/domain/provisioningprofile/QualifiedWorkloadModelService.class": _lookalike_class(
                "com/platform/core/domain/provisioningprofile/QualifiedWorkloadModelService.class"
            ),
        }
    )
    rel = write_jar(tmp / "javac-seam" / "platform-core.jar", entries)
    return {"release_a": rel, "release_b": rel, "lab_a": rel, "lab_b": rel, "delta": None}


def fixture_exact_copy_wrong_archive(tmp: Path) -> Dict[str, Path]:
    paths = clean_release_lab_pair(tmp / "base")
    copy_dir = paths["copy_dir"]
    (copy_dir / "lab.jar").write_bytes(paths["lab_a"].read_bytes())
    (copy_dir / "release.jar").write_bytes(paths["release_a"].read_bytes())
    df = tmp / "Dockerfile.wrong-exact"
    df.write_text(
        "COPY --from=builder /build/target/lab.jar /app/core.jar\n",
        encoding="utf-8",
    )
    paths["dockerfile"] = df
    paths["intended_jar"] = "release.jar"
    paths["copy_dir"] = copy_dir
    return paths


def fixture_duplicate_archive_entries(tmp: Path) -> Dict[str, Path]:
    """ZIP with duplicate non-directory path in release (Codex BC477-03 red case)."""
    import zipfile as zfmod

    rel = tmp / "dup-entry" / "release.jar"
    lab = tmp / "dup-entry" / "lab.jar"
    rel.parent.mkdir(parents=True, exist_ok=True)
    with zfmod.ZipFile(rel, "w") as z:
        z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        z.writestr("application.properties", "ordinary=true\n")
        z.writestr("application.properties", "ordinary=true\n")
    with zfmod.ZipFile(lab, "w") as z:
        z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        z.writestr("application.properties", "ordinary=true\n")
    return {"release_a": rel, "release_b": rel, "lab_a": lab, "lab_b": lab, "delta": None}


def fixture_delta_wrong_pins(tmp: Path) -> Dict[str, Path]:
    """content_diff explained by delta but sha256 pins are zeros (Codex BC477-04)."""
    import json as _json

    app = build_minimal_class(binary_name="com.platform.core.App")
    rel = write_jar(
        tmp / "pins" / "release.jar",
        bootish_entries(
            classes={"com/platform/core/App.class": app},
            resources={"application.properties": b"release"},
        ),
    )
    lab = write_jar(
        tmp / "pins" / "lab.jar",
        bootish_entries(
            classes={"com/platform/core/App.class": app},
            resources={"application.properties": b"lab"},
        ),
    )
    delta = {
        "schema": "POC_BUILD_COMPARE_DELTA_V1",
        "label": "POC / NOT_CERTIFIED",
        "release_artifact_role": "core-release",
        "lab_artifact_role": "core-lab",
        "forbidden_in_release": [],
        "allowed": [
            {
                "path": "application.properties",
                "kind": "content_diff",
                "reason": "test pinned delta",
                "sha256_release": "0" * 64,
                "sha256_lab": "0" * 64,
            }
        ],
        "notes": "BC477-04 red fixture",
    }
    delta_path = tmp / "pins" / "delta.json"
    delta_path.write_text(_json.dumps(delta, indent=2), encoding="utf-8")
    return {
        "release_a": rel,
        "release_b": rel,
        "lab_a": lab,
        "lab_b": lab,
        "delta": delta_path,
    }


def fixture_extra_class_in_release(tmp: Path) -> Dict[str, Path]:
    app = build_minimal_class(binary_name="com.platform.core.App")
    extra = build_minimal_class(binary_name="com.platform.core.Leftover")
    rel_entries = bootish_entries(
        classes={
            "com/platform/core/App.class": app,
            "com/platform/core/Leftover.class": extra,
        }
    )
    lab_entries = bootish_entries(classes={"com/platform/core/App.class": app})
    rel = write_jar(tmp / "extra" / "release.jar", rel_entries)
    lab = write_jar(tmp / "extra" / "lab.jar", lab_entries)
    return {"release_a": rel, "release_b": rel, "lab_a": lab, "lab_b": lab, "delta": None}


def fixture_duplicate_factory(tmp: Path) -> Dict[str, Path]:
    app = build_minimal_class(binary_name="com.platform.core.App")
    factories = (
        "org.springframework.boot.autoconfigure.EnableAutoConfiguration="
        "com.platform.core.App,com.platform.core.App\n"
    )
    entries = bootish_entries(
        classes={"com/platform/core/App.class": app},
        spring_factories=factories,
    )
    rel = write_jar(tmp / "dup" / "release.jar", entries)
    return {"release_a": rel, "release_b": rel, "lab_a": rel, "lab_b": rel, "delta": None}


def fixture_unexplained_drift(tmp: Path) -> Dict[str, Path]:
    app = build_minimal_class(binary_name="com.platform.core.App")
    app2 = build_minimal_class(binary_name="com.platform.core.App", utf8_extras=["drift"])
    rel = write_jar(tmp / "drift" / "release.jar", bootish_entries(classes={"com/platform/core/App.class": app}))
    lab = write_jar(tmp / "drift" / "lab.jar", bootish_entries(classes={"com/platform/core/App.class": app2}))
    # empty delta => unexplained content_diff
    return {"release_a": rel, "release_b": rel, "lab_a": lab, "lab_b": lab, "delta": None}


def fixture_pair_mismatch(tmp: Path) -> Dict[str, Path]:
    app = build_minimal_class(binary_name="com.platform.core.App")
    other = build_minimal_class(binary_name="com.platform.core.App", utf8_extras=["other-build"])
    rel_a = write_jar(tmp / "pair" / "release-a.jar", bootish_entries(classes={"com/platform/core/App.class": app}))
    rel_b = write_jar(tmp / "pair" / "release-b.jar", bootish_entries(classes={"com/platform/core/App.class": other}))
    lab = write_jar(tmp / "pair" / "lab.jar", bootish_entries(classes={"com/platform/core/App.class": app}))
    return {"release_a": rel_a, "release_b": rel_b, "lab_a": lab, "lab_b": lab, "delta": None}


def fixture_stale_jar_wildcard(tmp: Path) -> Dict[str, Path]:
    paths = clean_release_lab_pair(tmp / "base")
    # Add stale/lab jar beside intended and a wildcard Dockerfile
    copy_dir = paths["copy_dir"]
    (copy_dir / "platform-core-lab.jar").write_bytes(paths["lab_a"].read_bytes())
    (copy_dir / "platform-core-OLD.jar").write_bytes(b"stale-bytes")
    wild = tmp / "Dockerfile.wild"
    wild.write_text("COPY target/*.jar /app/app.jar\n", encoding="utf-8")
    paths["dockerfile"] = wild
    return paths
