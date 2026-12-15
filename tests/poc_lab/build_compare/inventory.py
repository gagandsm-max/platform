#!/usr/bin/env python3
"""Expand a Spring Boot fat JAR into a structured inventory (stdlib only)."""
from __future__ import annotations

import hashlib
import io
import zipfile
from dataclasses import asdict, dataclass, field
from typing import Any, Dict, List, Optional


class DuplicateArchiveEntryError(ValueError):
    """Raised when a non-directory entry path appears more than once."""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


@dataclass
class EntryInfo:
    path: str
    size: int
    sha256: str
    compress_type: int
    is_dir: bool


@dataclass
class JarInventory:
    path: str
    size: int
    sha256: str
    entries: List[EntryInfo] = field(default_factory=list)
    classes: List[str] = field(default_factory=list)
    resources: List[str] = field(default_factory=list)
    manifest: Dict[str, str] = field(default_factory=dict)
    boot_index: List[str] = field(default_factory=list)
    layers: List[str] = field(default_factory=list)
    nested_jars: Dict[str, str] = field(default_factory=dict)  # path -> sha256
    spring_factories: Dict[str, List[str]] = field(default_factory=dict)
    auto_config_imports: List[str] = field(default_factory=list)
    class_blobs: Dict[str, bytes] = field(default_factory=dict)
    duplicate_paths: List[str] = field(default_factory=list)

    def entry_map(self) -> Dict[str, EntryInfo]:
        if self.duplicate_paths:
            raise DuplicateArchiveEntryError(
                f"duplicate non-directory entry paths: {self.duplicate_paths}"
            )
        return {e.path: e for e in self.entries if not e.is_dir}


def _parse_manifest(text: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    key = None
    for line in text.splitlines():
        if not line:
            key = None
            continue
        if line.startswith(" ") and key:
            out[key] += line[1:]
            continue
        if ":" in line:
            k, v = line.split(":", 1)
            key = k.strip()
            out[key] = v.strip()
    return out


def _parse_spring_factories(text: str) -> Dict[str, List[str]]:
    out: Dict[str, List[str]] = {}
    key = None
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" in line:
            k, v = line.split("=", 1)
            key = k.strip()
            vals = [x.strip() for x in v.split(",") if x.strip()]
            out.setdefault(key, []).extend(vals)
        elif key:
            out.setdefault(key, []).extend([x.strip() for x in line.split(",") if x.strip()])
    return out


def inventory_jar(path: str, *, keep_class_bytes: bool = True) -> JarInventory:
    with open(path, "rb") as fh:
        raw = fh.read()
    inv = JarInventory(path=path, size=len(raw), sha256=sha256_bytes(raw))
    seen_paths: Dict[str, int] = {}
    with zipfile.ZipFile(io.BytesIO(raw)) as zf:
        # Reject duplicate non-directory entry paths before indexing.
        for info in zf.infolist():
            name = info.filename
            if name.endswith("/"):
                continue
            seen_paths[name] = seen_paths.get(name, 0) + 1
        inv.duplicate_paths = sorted(p for p, n in seen_paths.items() if n > 1)
        if inv.duplicate_paths:
            # Still record entry metadata for evidence, but do not populate maps that fold.
            for info in zf.infolist():
                name = info.filename
                if name.endswith("/"):
                    inv.entries.append(EntryInfo(name, 0, "", info.compress_type, True))
                    continue
                data = zf.read(info)
                inv.entries.append(
                    EntryInfo(name, len(data), sha256_bytes(data), info.compress_type, False)
                )
            return inv

        for info in zf.infolist():
            name = info.filename
            if name.endswith("/"):
                inv.entries.append(EntryInfo(name, 0, "", info.compress_type, True))
                continue
            data = zf.read(info)
            digest = sha256_bytes(data)
            inv.entries.append(EntryInfo(name, len(data), digest, info.compress_type, False))

            if name == "META-INF/MANIFEST.MF":
                inv.manifest = _parse_manifest(data.decode("utf-8", errors="replace"))
            elif name in ("BOOT-INF/classpath.idx", "BOOT-INF/layers.idx"):
                lines = [
                    ln.strip()
                    for ln in data.decode("utf-8", errors="replace").splitlines()
                    if ln.strip()
                ]
                if name.endswith("classpath.idx"):
                    inv.boot_index = lines
                else:
                    inv.layers = lines
            elif name.endswith(".class"):
                inv.classes.append(name)
                if keep_class_bytes:
                    inv.class_blobs[name] = data
            elif name.endswith(".jar") and name.startswith("BOOT-INF/lib/"):
                inv.nested_jars[name] = digest
            else:
                inv.resources.append(name)

            if name.endswith("META-INF/spring.factories") or name.endswith(
                "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"
            ):
                text = data.decode("utf-8", errors="replace")
                if name.endswith("spring.factories"):
                    factories = _parse_spring_factories(text)
                    for k, vals in factories.items():
                        inv.spring_factories.setdefault(k, []).extend(vals)
                else:
                    inv.auto_config_imports.extend(
                        [
                            ln.strip()
                            for ln in text.splitlines()
                            if ln.strip() and not ln.strip().startswith("#")
                        ]
                    )
    return inv


def inventory_public(inv: JarInventory) -> Dict[str, Any]:
    """JSON-serializable view without class blobs."""
    d = asdict(inv)
    d.pop("class_blobs", None)
    return d
