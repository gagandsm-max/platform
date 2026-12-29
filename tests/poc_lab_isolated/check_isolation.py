#!/usr/bin/env python3
"""Fail-closed stdlib-only static isolation checker for poc-lab compose files."""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import sys
from pathlib import Path
from typing import Any

DIGEST_RE = re.compile(r"^[^\s@]+@sha256:[0-9a-f]{64}$")
MEM_RE = re.compile(r"^([0-9]+(?:\.[0-9]+)?)\s*([kmgKMG](?:[iI]?[bB]?)?)?$")
MEM_MULTIPLIERS = {
    "": 1,
    "k": 1024,
    "kb": 1000,
    "ki": 1024,
    "kib": 1024,
    "m": 1024 ** 2,
    "mb": 1000 ** 2,
    "mi": 1024 ** 2,
    "mib": 1024 ** 2,
    "g": 1024 ** 3,
    "gb": 1000 ** 3,
    "gi": 1024 ** 3,
    "gib": 1024 ** 3,
}
ALLOWED_TOP_LEVEL_KEYS = {"name", "networks", "volumes", "services"}
ALLOWED_NETWORK_KEYS = {"name", "driver", "external", "ipam", "internal", "attachable", "labels"}
ALLOWED_VOLUME_KEYS = {"name", "external", "labels"}
ALLOWED_SERVICE_KEYS = {
    "image",
    "restart",
    "privileged",
    "read_only",
    "security_opt",
    "cap_drop",
    "environment",
    "ports",
    "volumes",
    "tmpfs",
    "networks",
    "depends_on",
    "entrypoint",
    "command",
    "healthcheck",
    "deploy",
}
ALLOWED_DEPLOY_KEYS = {"resources", "placement"}
ALLOWED_RESOURCE_KEYS = {"limits", "reservations"}
ALLOWED_RESOURCE_SPEC_KEYS = {"cpus", "memory"}


class ComposeParseError(ValueError):
    """Raised when the compose YAML subset cannot be parsed unambiguously."""


def _strip_comment(line: str) -> str:
    in_single = False
    in_double = False
    escaped = False
    for idx, ch in enumerate(line):
        if escaped:
            escaped = False
            continue
        if ch == "\\" and in_double:
            escaped = True
            continue
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            in_double = not in_double
        elif ch == "#" and not in_single and not in_double:
            if idx == 0 or line[idx - 1].isspace():
                return line[:idx].rstrip()
    return line.rstrip()


def _split_top_level(text: str, sep: str) -> list[str]:
    parts: list[str] = []
    cur: list[str] = []
    depth_sq = 0
    depth_cur = 0
    in_single = False
    in_double = False
    escaped = False
    for ch in text:
        if escaped:
            cur.append(ch)
            escaped = False
            continue
        if ch == "\\" and in_double:
            cur.append(ch)
            escaped = True
            continue
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            in_double = not in_double
        elif not in_single and not in_double:
            if ch == "[":
                depth_sq += 1
            elif ch == "]":
                depth_sq -= 1
            elif ch == "{":
                depth_cur += 1
            elif ch == "}":
                depth_cur -= 1
            elif ch == sep and depth_sq == 0 and depth_cur == 0:
                parts.append("".join(cur).strip())
                cur = []
                continue
        cur.append(ch)
    if depth_sq != 0 or depth_cur != 0 or in_single or in_double:
        raise ComposeParseError(f"Unbalanced delimiters in inline expression: {text}")
    tail = "".join(cur).strip()
    if tail:
        parts.append(tail)
    return parts


def _find_mapping_colon(text: str) -> int:
    in_single = False
    in_double = False
    escaped = False
    for idx, ch in enumerate(text):
        if escaped:
            escaped = False
            continue
        if ch == "\\" and in_double:
            escaped = True
            continue
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            in_double = not in_double
        elif ch == ":" and not in_single and not in_double:
            if idx + 1 == len(text) or text[idx + 1].isspace():
                return idx
    return -1


def _parse_scalar(raw: str) -> Any:
    val = raw.strip()
    if not val or val in ("null", "~", "Null", "NULL"):
        return None
    if val in ("true", "True", "TRUE"):
        return True
    if val in ("false", "False", "FALSE"):
        return False
    if (val.startswith('"') and val.endswith('"')) or (val.startswith("'") and val.endswith("'")):
        if len(val) < 2:
            raise ComposeParseError(f"Malformed quoted scalar: {val}")
        inner = val[1:-1]
        if val.startswith('"'):
            inner = inner.replace('\\"', '"').replace("\\\\", "\\")
        else:
            inner = inner.replace("''", "'")
        return inner
    if val.startswith("&") or val.startswith("*"):
        raise ComposeParseError(f"YAML anchors/aliases are not permitted: {val}")
    if val.startswith("[") and val.endswith("]"):
        inner = val[1:-1].strip()
        if not inner:
            return []
        return [_parse_scalar(item) for item in _split_top_level(inner, ",")]
    if val.startswith("{") and val.endswith("}"):
        inner = val[1:-1].strip()
        if not inner:
            return {}
        out: dict[str, Any] = {}
        for item in _split_top_level(inner, ","):
            colon = _find_mapping_colon(item)
            if colon <= 0:
                raise ComposeParseError(f"Malformed inline mapping entry: {item}")
            k = str(_parse_scalar(item[:colon]))
            if k in out:
                raise ComposeParseError(f"Duplicate key in inline mapping: {k}")
            out[k] = _parse_scalar(item[colon + 1 :])
        return out
    if re.fullmatch(r"-?[0-9]+", val):
        return int(val)
    if re.fullmatch(r"-?[0-9]+\.[0-9]+", val):
        return float(val)
    return val


def parse_compose_yaml(text: str) -> dict[str, Any]:
    """Parse a strict YAML subset sufficient for Compose files without external deps."""
    stripped = text.lstrip()
    if stripped.startswith("{"):
        loaded = json.loads(stripped)
        if not isinstance(loaded, dict):
            raise ComposeParseError("Top-level compose JSON must be an object")
        return loaded

    tokens: list[tuple[int, int, str]] = []
    for lineno, raw_line in enumerate(text.splitlines(), 1):
        if "\t" in raw_line[: len(raw_line) - len(raw_line.lstrip(" \t"))]:
            raise ComposeParseError(f"Line {lineno}: tabs are not permitted in indentation")
        cleaned = _strip_comment(raw_line)
        if not cleaned.strip():
            continue
        if cleaned.strip() in ("---", "..."):
            continue
        indent = len(cleaned) - len(cleaned.lstrip(" "))
        content = cleaned[indent:]
        if content.startswith("<<:"):
            raise ComposeParseError(f"Line {lineno}: YAML merge keys are not permitted")
        tokens.append((lineno, indent, content))

    if not tokens:
        raise ComposeParseError("Empty compose file")

    def parse_block(index: int, expected_indent: int) -> tuple[Any, int]:
        if index >= len(tokens):
            return {}, index
        lineno, indent, content = tokens[index]
        if indent != expected_indent:
            raise ComposeParseError(f"Line {lineno}: unexpected indent {indent}, expected {expected_indent}")
        if content == "-" or content.startswith("- "):
            return parse_seq(index, expected_indent)
        return parse_map(index, expected_indent)

    def parse_seq(index: int, expected_indent: int) -> tuple[list[Any], int]:
        items: list[Any] = []
        while index < len(tokens):
            lineno, indent, content = tokens[index]
            if indent < expected_indent:
                break
            if indent != expected_indent or not (content == "-" or content.startswith("- ")):
                break
            rest = content[1:].strip() if len(content) > 1 else ""
            index += 1
            if not rest:
                if index < len(tokens) and tokens[index][1] > expected_indent:
                    child, index = parse_block(index, tokens[index][1])
                    items.append(child)
                else:
                    items.append(None)
                continue
            colon = _find_mapping_colon(rest)
            if colon > 0:
                key = str(_parse_scalar(rest[:colon]))
                val_raw = rest[colon + 1 :].strip()
                item_map: dict[str, Any] = {}
                item_indent = expected_indent + 2
                if val_raw:
                    item_map[key] = _parse_scalar(val_raw)
                elif index < len(tokens) and tokens[index][1] > expected_indent:
                    item_map[key], index = parse_block(index, tokens[index][1])
                else:
                    item_map[key] = {}
                if index < len(tokens) and tokens[index][1] == item_indent and not tokens[index][2].startswith("-"):
                    extra, index = parse_map(index, item_indent)
                    for ek, ev in extra.items():
                        if ek in item_map:
                            raise ComposeParseError(f"Line {lineno}: duplicate key {ek}")
                        item_map[ek] = ev
                items.append(item_map)
            else:
                items.append(_parse_scalar(rest))
        return items, index

    def parse_map(index: int, expected_indent: int) -> tuple[dict[str, Any], int]:
        mapping: dict[str, Any] = {}
        while index < len(tokens):
            lineno, indent, content = tokens[index]
            if indent < expected_indent:
                break
            if indent != expected_indent:
                raise ComposeParseError(f"Line {lineno}: unexpected indent {indent}, expected {expected_indent}")
            if content == "-" or content.startswith("- "):
                break
            colon = _find_mapping_colon(content)
            if colon <= 0:
                raise ComposeParseError(f"Line {lineno}: expected mapping key: value, got {content!r}")
            key = str(_parse_scalar(content[:colon]))
            if key in mapping:
                raise ComposeParseError(f"Line {lineno}: duplicate key {key!r}")
            val_raw = content[colon + 1 :].strip()
            index += 1
            if val_raw:
                mapping[key] = _parse_scalar(val_raw)
            elif index < len(tokens) and tokens[index][1] > expected_indent:
                mapping[key], index = parse_block(index, tokens[index][1])
            else:
                mapping[key] = {}
        return mapping, index

    parsed, next_idx = parse_block(0, tokens[0][1])
    if next_idx != len(tokens):
        raise ComposeParseError(f"Line {tokens[next_idx][0]}: trailing unparsed content")
    if not isinstance(parsed, dict):
        raise ComposeParseError("Top-level compose document must be a mapping")
    return parsed


def parse_memory_bytes(raw: Any) -> int:
    if isinstance(raw, (int, float)) and not isinstance(raw, bool):
        val = int(raw)
        if val <= 0:
            raise ValueError("memory must be positive")
        return val
    if not isinstance(raw, str):
        raise ValueError(f"invalid memory value: {raw!r}")
    match = MEM_RE.fullmatch(raw.strip())
    if not match:
        raise ValueError(f"invalid memory format: {raw!r}")
    num = float(match.group(1))
    unit = (match.group(2) or "").lower()
    if unit not in MEM_MULTIPLIERS:
        raise ValueError(f"unsupported memory unit: {unit!r}")
    result = int(num * MEM_MULTIPLIERS[unit])
    if result <= 0:
        raise ValueError("memory must be positive")
    return result


def parse_cpus(raw: Any) -> float:
    if isinstance(raw, bool):
        raise ValueError("cpus cannot be boolean")
    val = float(raw)
    if not math.isfinite(val) or val <= 0:
        raise ValueError("cpus must be finite and positive")
    return val


def _parse_port_entry(entry: Any) -> tuple[str | None, int]:
    if isinstance(entry, dict):
        host_ip = entry.get("host_ip")
        published = entry.get("published")
        if published is None:
            raise ValueError("port mapping missing published port")
        return (None if host_ip is None else str(host_ip), int(published))
    if isinstance(entry, int):
        return (None, entry)
    if not isinstance(entry, str):
        raise ValueError(f"unsupported port entry: {entry!r}")
    spec = entry.split("/", 1)[0].strip()
    parts = spec.split(":")
    if len(parts) == 1:
        return (None, int(parts[0]))
    if len(parts) == 2:
        # HOST_PORT:CONTAINER_PORT without explicit host IP
        return (None, int(parts[0]))
    if len(parts) == 3:
        host_ip, host_port, _ = parts
        return (host_ip or None, int(host_port))
    raise ValueError(f"unsupported port specification: {entry!r}")


def _parse_volume_entry(entry: Any) -> tuple[str, str, str, bool]:
    """Return (kind, source, target, read_only) for a compose volume mount."""
    if isinstance(entry, dict):
        vtype = str(entry.get("type", "")).strip() or "volume"
        source = str(entry.get("source", "")).strip()
        target = str(entry.get("target", "")).strip()
        read_only = entry.get("read_only") is True
        return (vtype, source, target, read_only)
    if isinstance(entry, str):
        parts = entry.split(":")
        if len(parts) == 1:
            return ("anonymous", "", parts[0].strip(), False)
        source = parts[0].strip()
        target = parts[1].strip()
        opts = [opt.strip().lower() for opt in parts[2].split(",") if opt.strip()] if len(parts) >= 3 else []
        read_only = ("ro" in opts) and ("rw" not in opts)
        vtype = "bind" if (source.startswith("/") or source.startswith("./") or source.startswith("../")) else "volume"
        return (vtype, source, target, read_only)
    raise ValueError(f"unsupported volume entry: {entry!r}")


def _normalize_bind_source(source: str, compose_dir: Path, repo_root: Path) -> str | None:
    """Resolve a bind mount source and return its repo-relative POSIX path, or None if outside repo_root."""
    if not source:
        return None
    src_path = Path(source)
    candidate = src_path if src_path.is_absolute() else (compose_dir / src_path)
    resolved = candidate.resolve(strict=False)
    try:
        return resolved.relative_to(repo_root).as_posix()
    except ValueError:
        return None


def _is_external_enabled(resource: dict[str, Any]) -> bool:
    ext = resource.get("external")
    if isinstance(ext, bool):
        return ext
    if isinstance(ext, dict):
        return True
    if isinstance(ext, str):
        return ext.lower() not in ("false", "no", "0", "")
    return bool(ext)


def check_isolation(
    compose_data: dict[str, Any],
    protected: dict[str, Any],
    *,
    compose_dir: Path | None = None,
    repo_root: Path | None = None,
    effective_project: str | None = None,
    require_sensor_separation: bool = True,
) -> list[str]:
    """Return a list of violation strings; empty list means all checks passed."""
    errors: list[str] = []

    resolved_repo_root = (repo_root or Path(__file__).resolve().parents[2]).resolve()
    resolved_compose_dir = (compose_dir or Path(__file__).resolve().parent).resolve()

    protected_projects = set(protected.get("project_names", []))
    protected_containers = set(protected.get("container_names", []))
    protected_volumes = set(protected.get("volume_names", []))
    protected_networks = set(protected.get("network_names", []))
    protected_ports = {int(p) for p in protected.get("protected_ports", [])}
    allowed_binds = {str(p).strip("/") for p in protected.get("allowed_readonly_bind_paths", [])}
    budget = protected.get("host_capacity_budget", {})
    max_cpu_sum = float(budget.get("max_cpu_limit_sum", 7.5))
    max_mem_sum = int(budget.get("max_memory_limit_sum_bytes", 21474836480))

    for top_key in compose_data:
        if top_key not in ALLOWED_TOP_LEVEL_KEYS:
            errors.append(f"FORBIDDEN_TOP_LEVEL_KEY: top-level key {top_key!r} is not allowlisted")

    project_name = compose_data.get("name")
    if project_name != "poc-lab":
        errors.append(f"PROJECT_NAME: top-level name must be 'poc-lab', got {project_name!r}")
    if isinstance(project_name, str) and project_name in protected_projects:
        errors.append(f"COLLISION_PROJECT: top-level name {project_name!r} collides with protected stack")
    if effective_project is not None and effective_project != "":
        eff = effective_project.strip()
        if eff != "poc-lab":
            errors.append(f"EFFECTIVE_PROJECT_NAME: effective compose project must be 'poc-lab', got {eff!r}")
        if eff in protected_projects:
            errors.append(f"COLLISION_PROJECT: effective compose project {eff!r} collides with protected stack")

    networks = compose_data.get("networks")
    if not isinstance(networks, dict) or not networks:
        errors.append("NETWORK_MISSING: top-level networks mapping is required")
        networks = {}
    for net_key, net_cfg in networks.items():
        if not isinstance(net_cfg, dict):
            errors.append(f"NETWORK_INVALID: network {net_key!r} must be a mapping")
            continue
        if "driver_opts" in net_cfg:
            errors.append(f"NETWORK_DRIVER_OPTS: network {net_key!r} must not set driver_opts")
        for nk in net_cfg:
            if nk != "driver_opts" and nk not in ALLOWED_NETWORK_KEYS:
                errors.append(f"FORBIDDEN_NETWORK_KEY: network {net_key!r} uses non-allowlisted key {nk!r}")
        if _is_external_enabled(net_cfg):
            errors.append(f"EXTERNAL_NETWORK: network {net_key!r} must be project-local (external forbidden)")
        if not str(net_key).startswith("poc-lab"):
            errors.append(f"NETWORK_PREFIX: network key {net_key!r} must start with 'poc-lab'")
        explicit_name = net_cfg.get("name")
        if explicit_name is not None and not str(explicit_name).startswith("poc-lab"):
            errors.append(f"NETWORK_PREFIX: network name {explicit_name!r} must start with 'poc-lab'")
        if net_key in protected_networks or explicit_name in protected_networks:
            errors.append(f"COLLISION_NETWORK: network {net_key!r} collides with protected stack")

    volumes = compose_data.get("volumes") or {}
    if not isinstance(volumes, dict):
        errors.append("VOLUME_INVALID: top-level volumes must be a mapping")
        volumes = {}
    for vol_key, vol_cfg in volumes.items():
        if vol_cfg is None:
            vol_cfg = {}
        if not isinstance(vol_cfg, dict):
            errors.append(f"VOLUME_INVALID: volume {vol_key!r} must be a mapping")
            continue
        if "driver" in vol_cfg:
            errors.append(f"VOLUME_DRIVER: volume {vol_key!r} must not set custom driver")
        if "driver_opts" in vol_cfg:
            errors.append(f"VOLUME_DRIVER_OPTS: volume {vol_key!r} must not set driver_opts")
        for vk in vol_cfg:
            if vk not in ("driver", "driver_opts") and vk not in ALLOWED_VOLUME_KEYS:
                errors.append(f"FORBIDDEN_VOLUME_KEY: volume {vol_key!r} uses non-allowlisted key {vk!r}")
        if _is_external_enabled(vol_cfg):
            errors.append(f"EXTERNAL_VOLUME: volume {vol_key!r} must be project-local (external forbidden)")
        if not str(vol_key).startswith("poc-lab"):
            errors.append(f"VOLUME_PREFIX: volume key {vol_key!r} must start with 'poc-lab'")
        explicit_name = vol_cfg.get("name")
        if explicit_name is not None and not str(explicit_name).startswith("poc-lab"):
            errors.append(f"VOLUME_PREFIX: volume name {explicit_name!r} must start with 'poc-lab'")
        if vol_key in protected_volumes or explicit_name in protected_volumes:
            errors.append(f"COLLISION_VOLUME: volume {vol_key!r} collides with protected stack")

    services = compose_data.get("services")
    if not isinstance(services, dict) or not services:
        errors.append("SERVICES_MISSING: top-level services mapping is required")
        return errors

    seen_ports: set[int] = set()
    seen_spools: set[str] = set()
    total_cpu_limit = 0.0
    total_mem_limit = 0
    sensor_services: dict[str, set[str]] = {}
    simulator_nets: set[str] = set()

    for svc_name, svc in services.items():
        if not isinstance(svc, dict):
            errors.append(f"SERVICE_INVALID: {svc_name!r} must be a mapping")
            continue

        if "container_name" in svc:
            cname = svc.get("container_name")
            errors.append(f"FIXED_CONTAINER_NAME: service {svc_name!r} sets forbidden container_name {cname!r}")
            if cname in protected_containers:
                errors.append(f"COLLISION_CONTAINER: container_name {cname!r} collides with protected stack")

        restart = svc.get("restart")
        if restart != "no":
            errors.append(f"RESTART_POLICY: service {svc_name!r} must set restart: 'no', got {restart!r}")

        if "privileged" in svc and svc.get("privileged") is not False:
            errors.append(f"PRIVILEGED: service {svc_name!r} must set privileged: false or omit it, got {svc.get('privileged')!r}")
        if svc.get("read_only") is not True:
            errors.append(f"READ_ONLY_REQUIRED: service {svc_name!r} must set read_only: true, got {svc.get('read_only')!r}")
        if svc.get("network_mode"):
            errors.append(f"HOST_NETWORK: service {svc_name!r} must not set network_mode ({svc.get('network_mode')!r})")
        priv_escape_keys = ("pid", "ipc", "uts", "userns_mode", "cap_add", "devices", "volumes_from", "external_links")
        for forbidden_key in priv_escape_keys:
            if forbidden_key in svc and svc.get(forbidden_key) is not None:
                errors.append(f"PRIVILEGE_ESCAPE: service {svc_name!r} sets forbidden {forbidden_key}")
        for svc_key in svc:
            if svc_key in ("container_name", "network_mode", *priv_escape_keys):
                continue
            if svc_key not in ALLOWED_SERVICE_KEYS:
                errors.append(f"FORBIDDEN_SERVICE_KEY: service {svc_name!r} uses non-allowlisted key {svc_key!r}")
        for opt in svc.get("security_opt") or []:
            if "unconfined" in str(opt).lower():
                errors.append(f"UNCONFINED_SECURITY: service {svc_name!r} uses unconfined security_opt")

        image = svc.get("image")
        if not isinstance(image, str) or not image.strip() or image.strip() == "NOT_PINNED":
            errors.append(f"MISSING_DIGEST_PIN: service {svc_name!r} image is {image!r} (no @sha256 digest pin)")
        elif not DIGEST_RE.fullmatch(image.strip()):
            errors.append(f"MISSING_DIGEST_PIN: service {svc_name!r} image {image!r} is missing @sha256:<64-hex> digest pin")

        svc_nets_raw = svc.get("networks")
        if isinstance(svc_nets_raw, list):
            svc_nets = [str(n) for n in svc_nets_raw]
        elif isinstance(svc_nets_raw, dict):
            svc_nets = list(svc_nets_raw.keys())
        else:
            svc_nets = []
        if not svc_nets:
            errors.append(f"IMPLICIT_NETWORK: service {svc_name!r} must attach explicitly to a poc-lab network")
        for net_ref in svc_nets:
            if net_ref not in networks:
                errors.append(f"UNDECLARED_NETWORK: service {svc_name!r} references undeclared network {net_ref!r}")
            if net_ref in protected_networks:
                errors.append(f"COLLISION_NETWORK: service {svc_name!r} references protected network {net_ref!r}")
        if svc_name.startswith("sensor"):
            sensor_services[svc_name] = set(svc_nets)
        if svc_name == "simulator":
            simulator_nets.update(svc_nets)

        for port_entry in svc.get("ports") or []:
            try:
                host_ip, pub_port = _parse_port_entry(port_entry)
            except ValueError as exc:
                errors.append(f"PORT_INVALID: service {svc_name!r} invalid port {port_entry!r}: {exc}")
                continue
            if host_ip != "127.0.0.1":
                errors.append(f"PORT_BIND_NOT_LOOPBACK: service {svc_name!r} port {port_entry!r} must bind 127.0.0.1 (got {host_ip!r})")
            if not 1024 <= pub_port <= 65535:
                errors.append(f"PORT_RANGE: service {svc_name!r} port {pub_port} outside 1024..65535")
            if pub_port in protected_ports:
                errors.append(f"COLLISION_PORT: service {svc_name!r} port {pub_port} collides with protected stack")
            if pub_port in seen_ports:
                errors.append(f"DUPLICATE_PORT: service {svc_name!r} duplicates published port {pub_port}")
            seen_ports.add(pub_port)

        for vol_entry in svc.get("volumes") or []:
            try:
                vtype, source, target, read_only = _parse_volume_entry(vol_entry)
            except ValueError as exc:
                errors.append(f"VOLUME_MOUNT_INVALID: service {svc_name!r} mount {vol_entry!r}: {exc}")
                continue
            if "docker.sock" in source or "docker.sock" in target:
                errors.append(f"DOCKER_SOCKET_MOUNT: service {svc_name!r} mounts docker.sock")
            if vtype == "tmpfs":
                continue
            if vtype == "anonymous":
                errors.append(f"ANONYMOUS_VOLUME: service {svc_name!r} uses anonymous volume for {target!r}")
            elif vtype == "bind":
                if not read_only:
                    errors.append(f"WRITABLE_BIND_MOUNT: service {svc_name!r} bind mount {source!r} must be read-only (:ro)")
                rel_source = _normalize_bind_source(source, resolved_compose_dir, resolved_repo_root)
                if rel_source is None or rel_source not in allowed_binds:
                    errors.append(f"FORBIDDEN_BIND_MOUNT: service {svc_name!r} bind mount {source!r} is not an allowlisted read-only repo path")
            elif vtype == "volume":
                if source not in volumes:
                    errors.append(f"UNDECLARED_VOLUME: service {svc_name!r} mounts undeclared volume {source!r}")
                if source in protected_volumes:
                    errors.append(f"COLLISION_VOLUME: service {svc_name!r} mounts protected volume {source!r}")
                if target == "/var/lib/platform/sensor/spool":
                    if source in seen_spools:
                        errors.append(f"SHARED_SPOOL: service {svc_name!r} shares sensor spool {source!r}")
                    seen_spools.add(source)
            else:
                errors.append(f"VOLUME_MOUNT_INVALID: service {svc_name!r} unsupported volume type {vtype!r}")

        deploy = svc.get("deploy")
        if isinstance(deploy, dict):
            for dk in deploy:
                if dk not in ALLOWED_DEPLOY_KEYS:
                    errors.append(f"FORBIDDEN_DEPLOY_KEY: service {svc_name!r} sets forbidden deploy.{dk}")
        resources = ((deploy or {}).get("resources") or {}) if isinstance(deploy, dict) else {}
        if isinstance(resources, dict):
            for rk in resources:
                if rk not in ALLOWED_RESOURCE_KEYS:
                    errors.append(f"FORBIDDEN_RESOURCE_KEY: service {svc_name!r} sets forbidden deploy.resources.{rk}")
        limits = resources.get("limits") if isinstance(resources, dict) else None
        reservations = resources.get("reservations") if isinstance(resources, dict) else None
        if not isinstance(limits, dict) or not isinstance(reservations, dict):
            errors.append(f"RESOURCES_MISSING: service {svc_name!r} must define deploy.resources.limits and reservations")
            continue
        if "devices" in reservations:
            errors.append(
                f"DEVICE_RESERVATION_FORBIDDEN: service {svc_name!r} must not set deploy.resources.reservations.devices"
            )
        for lk in limits:
            if lk not in ALLOWED_RESOURCE_SPEC_KEYS:
                errors.append(f"FORBIDDEN_RESOURCE_KEY: service {svc_name!r} sets forbidden deploy.resources.limits.{lk}")
        for rk in reservations:
            if rk != "devices" and rk not in ALLOWED_RESOURCE_SPEC_KEYS:
                errors.append(
                    f"FORBIDDEN_RESOURCE_KEY: service {svc_name!r} sets forbidden deploy.resources.reservations.{rk}"
                )
        try:
            lim_cpu = parse_cpus(limits.get("cpus"))
            lim_mem = parse_memory_bytes(limits.get("memory"))
            res_cpu = parse_cpus(reservations.get("cpus"))
            res_mem = parse_memory_bytes(reservations.get("memory"))
        except (TypeError, ValueError) as exc:
            errors.append(f"RESOURCES_INVALID: service {svc_name!r} invalid resource value: {exc}")
            continue
        if res_cpu > lim_cpu or res_mem > lim_mem:
            errors.append(f"RESERVATION_EXCEEDS_LIMIT: service {svc_name!r} reservation exceeds limit")
        total_cpu_limit += lim_cpu
        total_mem_limit += lim_mem

    if total_cpu_limit > max_cpu_sum:
        errors.append(f"CPU_BUDGET_EXCEEDED: sum of CPU limits {total_cpu_limit:.2f} > budget {max_cpu_sum:.2f}")
    if total_mem_limit > max_mem_sum:
        errors.append(f"MEMORY_BUDGET_EXCEEDED: sum of memory limits {total_mem_limit} B > budget {max_mem_sum} B")

    if require_sensor_separation:
        if not sensor_services or not simulator_nets:
            errors.append("SENSOR_SIMULATOR_SEPARATION: separate sensor-* and simulator services must share a poc-lab network")
        else:
            for sensor_name, s_nets in sensor_services.items():
                if not (s_nets & simulator_nets):
                    errors.append(
                        f"SENSOR_SIMULATOR_SEPARATION: sensor service {sensor_name!r} shares no poc-lab network with simulator"
                    )

    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--compose",
        type=Path,
        default=Path(__file__).resolve().parent / "compose.poc-lab.yaml",
        help="Path to the compose YAML or rendered JSON file to check",
    )
    parser.add_argument(
        "--protected",
        type=Path,
        default=Path(__file__).resolve().parent / "protected_stack.json",
        help="Path to protected_stack.json",
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository root used to validate allowlisted relative/rendered bind mounts",
    )
    parser.add_argument(
        "--project-name",
        default=os.environ.get("COMPOSE_PROJECT_NAME"),
        help="Effective Compose project name (defaults to COMPOSE_PROJECT_NAME; must be 'poc-lab' when set)",
    )
    parser.add_argument(
        "--targets-only",
        action="store_true",
        help="Validate a standalone target-only compose file without requiring sensor-* services",
    )
    args = parser.parse_args(argv)
    try:
        protected = json.loads(args.protected.read_text(encoding="utf-8"))
        compose_data = parse_compose_yaml(args.compose.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError, ComposeParseError) as exc:
        print(f"FAIL: parse error: {exc}", file=sys.stderr)
        return 2
    errors = check_isolation(
        compose_data,
        protected,
        compose_dir=args.compose.resolve().parent,
        repo_root=args.repo_root.resolve(),
        effective_project=args.project_name,
        require_sensor_separation=not args.targets_only,
    )
    if errors:
        for err in errors:
            print(f"FAIL: {err}", file=sys.stderr)
        return 1
    print("PASS: all isolation, pin, port, volume, network, safety, and budget checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
