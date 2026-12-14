#!/usr/bin/env python3
"""Builder B Phase 1 host controller (stdlib-only; Stage A preparation, live OFF).

Owns canonical guard/lock custody on the host and constructs hardened Docker
invocations for contained bridge API assertions and Playwright UI runs.
Docker socket and canonical lock are NEVER mounted inside child containers.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys
from typing import Any, Dict, List, Optional
import uuid

POC_A_LAB = Path(__file__).resolve().parents[1] / "poc_lab"
if str(POC_A_LAB) not in sys.path:
    sys.path.insert(0, str(POC_A_LAB))

from guard import OWNER, PROJECT, RUN, require_run  # noqa: E402

LIVE_WIRING_ENABLED = False
PINNED_NODE_IMAGE = "node@sha256:8f693eaa7e0a8e71560c9a82b55fd54c2ae920a2ba5d2cde28bac7d1c01c9ba5"
PINNED_PLAYWRIGHT_IMAGE = "mcr.microsoft.com/playwright@sha256:55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d"
FORBIDDEN_PROTECTED_PREFIXES = (
    Path("/home/gagan/nms"),
    Path("/home/gagan/amrudai-evidence/runtime"),
)
MAX_ASSERTION_IO_BYTES = 64 * 1024


class LiveWiringBlocked(RuntimeError):
    """Raised whenever Stage A / ownership / custody invariants fail closed."""


def _require_valid_session(session: Any) -> str:
    if session is None:
        raise LiveWiringBlocked("BLOCKED: admitted guard Session required")
    run = getattr(session, "run", None)
    if not isinstance(run, str) or not run:
        raise LiveWiringBlocked("BLOCKED: session run identity missing")
    try:
        require_run(run)
    except Exception as exc:
        raise LiveWiringBlocked(f"BLOCKED: invalid session run identity: {exc}") from None
    return run


def _reject_protected_host_path(path: Path, label: str) -> Path:
    resolved = Path(path).resolve()
    for protected in FORBIDDEN_PROTECTED_PREFIXES:
        if resolved == protected or resolved.is_relative_to(protected):
            raise LiveWiringBlocked(f"BLOCKED: {label} cannot expose protected path {protected}")
    return resolved


def _require_bridge_name(network_name: str, run: str) -> str:
    expected_prefix = f"{PROJECT}-{run}-"
    if (
        not isinstance(network_name, str)
        or not network_name.startswith(expected_prefix)
        or network_name == "host"
        or " " in network_name
    ):
        raise LiveWiringBlocked("BLOCKED: invalid poc-lab bridge network name")
    return network_name


def _base_hardened_docker_prefix(
    *,
    name: str,
    run: str,
    network_name: str,
    role: str,
    cpus: str,
    memory: str,
    pids: str,
) -> List[str]:
    return [
        "docker", "run", "--rm", "--interactive",
        "--name", name,
        "--label", f"{OWNER}={PROJECT}",
        "--label", f"{RUN}={run}",
        "--label", f"com.docker.compose.project={PROJECT}",
        "--label", f"poc.lab.role={role}",
        "--network", network_name,
        "--read-only",
        "--cap-drop", "ALL",
        "--security-opt", "no-new-privileges:true",
        "--user", f"{os.getuid()}:{os.getgid()}",
        "--cpus", cpus,
        "--memory", memory,
        "--pids-limit", pids,
        "--tmpfs", "/tmp:rw,nosuid,nodev,size=64m,mode=1777",
    ]


def build_container_argv(
    *,
    repo: Path,
    private_root: Path,
    out_dir: Path,
    name: str,
    run: str,
    network_name: str,
) -> List[str]:
    require_run(run)
    safe_repo = _reject_protected_host_path(repo, "repo")
    safe_priv = _reject_protected_host_path(private_root, "private_root")
    safe_out = _reject_protected_host_path(out_dir, "out_dir")
    safe_net = _require_bridge_name(network_name, run)
    argv = _base_hardened_docker_prefix(
        name=name,
        run=run,
        network_name=safe_net,
        role="assertions-b",
        cpus="1",
        memory="512m",
        pids="64",
    )
    argv.extend([
        "--volume", f"{safe_repo}:/src:ro",
        "--volume", f"{safe_priv}:/run/poc/private:ro",
        "--volume", f"{safe_out}:/run/poc/out:rw",
        "--workdir", "/src/tests/poc_lab_b",
        "--env", "PYTHONDONTWRITEBYTECODE=1",
        "--env", "HTTP_PROXY=",
        "--env", "HTTPS_PROXY=",
        "--env", "ALL_PROXY=",
        "--env", "http_proxy=",
        "--env", "https_proxy=",
        "--env", "all_proxy=",
        PINNED_NODE_IMAGE,
        "python3", "-m", "container_transport_b",
    ])
    return argv


def build_playwright_argv(
    *,
    repo: Path,
    private_root: Path,
    out_dir: Path,
    name: str,
    run: str,
    network_name: str,
) -> List[str]:
    require_run(run)
    safe_repo = _reject_protected_host_path(repo, "repo")
    safe_priv = _reject_protected_host_path(private_root, "private_root")
    safe_out = _reject_protected_host_path(out_dir, "out_dir")
    safe_net = _require_bridge_name(network_name, run)
    argv = _base_hardened_docker_prefix(
        name=name,
        run=run,
        network_name=safe_net,
        role="playwright-b",
        cpus="2",
        memory="1536m",
        pids="128",
    )
    argv.extend([
        "--volume", f"{safe_repo}:/src:ro",
        "--volume", f"{safe_priv}:/run/poc/private:ro",
        "--volume", f"{safe_out}:/run/poc/out:rw",
        "--workdir", "/src/tests/poc_lab_b",
        "--env", "HTTP_PROXY=",
        "--env", "HTTPS_PROXY=",
        PINNED_PLAYWRIGHT_IMAGE,
        "node", "/src/tests/poc_lab_b/playwright_ui_poc.mjs",
        "--bridge-ui-host", "ui",
        "--bridge-idp-host", "keycloak-proxy",
    ])
    return argv


def verify_bridge_network(session: Any, network_name: str) -> Dict[str, Any]:
    run = _require_valid_session(session)
    safe_net = _require_bridge_name(network_name, run)
    inspected = subprocess.run(
        ["docker", "network", "inspect", "--format", "{{json .}}", safe_net],
        capture_output=True, text=True, timeout=10,
    )
    if inspected.returncode != 0:
        raise LiveWiringBlocked(f"BLOCKED: poc-lab bridge network {safe_net} unavailable")
    try:
        meta = json.loads(inspected.stdout)
    except json.JSONDecodeError:
        raise LiveWiringBlocked("BLOCKED: malformed docker network inspect metadata") from None
    driver = meta.get("Driver")
    labels = meta.get("Labels") if isinstance(meta.get("Labels"), dict) else {}
    if driver != "bridge":
        raise LiveWiringBlocked(f"BLOCKED: network driver must be bridge, got {driver}")
    required_labels = {
        OWNER: PROJECT,
        RUN: run,
        "com.docker.compose.project": PROJECT,
    }
    for key, val in required_labels.items():
        if labels.get(key) != val:
            raise LiveWiringBlocked(f"BLOCKED: network {safe_net} failed label custody check ({key})")
    return meta


def remove_helper(session: Any, container_name: str, run: str) -> None:
    _require_valid_session(session)
    require_run(run)
    inspected = subprocess.run(
        ["docker", "container", "inspect", "--format", "{{json .Config.Labels}}", container_name],
        capture_output=True, text=True, timeout=10,
    )
    if inspected.returncode != 0:
        listed = subprocess.run(
            ["docker", "ps", "-aq", "--filter", f"name=^{container_name}$"],
            capture_output=True, text=True, timeout=10,
        )
        if listed.returncode != 0 or listed.stdout.strip():
            raise LiveWiringBlocked("BLOCKED: helper custody unresolved during cleanup")
        return
    try:
        labels = json.loads(inspected.stdout)
    except json.JSONDecodeError:
        raise LiveWiringBlocked("BLOCKED: malformed container labels during helper cleanup") from None
    if not isinstance(labels, dict) or labels.get(OWNER) != PROJECT or labels.get(RUN) != run:
        raise LiveWiringBlocked("BLOCKED: helper ownership mismatch; container untouched")
    removed = subprocess.run(
        ["docker", "container", "rm", "--force", container_name],
        capture_output=True, text=True, timeout=10,
    )
    if removed.returncode != 0:
        raise LiveWiringBlocked(f"BLOCKED: failed to remove owned helper {container_name}")


def launch_contained(
    *,
    session: Any,
    argv: List[str],
    container_name: str,
    network_name: str,
    payload: bytes,
    timeout_sec: int = 30,
) -> subprocess.CompletedProcess[bytes]:
    run = _require_valid_session(session)
    verify_bridge_network(session, network_name)
    try:
        return subprocess.run(argv, input=payload, capture_output=True, timeout=timeout_sec)
    except subprocess.TimeoutExpired:
        raise LiveWiringBlocked(f"BLOCKED: contained assertion helper {container_name} timed out") from None
    finally:
        remove_helper(session, container_name, run)


def run_phase1_live_case(
    *,
    session: Any,
    test_id: str,
    network_name: str,
    private_root: Path,
    repo: Optional[Path] = None,
) -> Dict[str, Any]:
    _require_valid_session(session)
    if not LIVE_WIRING_ENABLED:
        raise LiveWiringBlocked(
            "BLOCKED: Builder B live wiring stays disabled in Stage A pending Phase 1 review and STAGE B GO"
        )
    raise LiveWiringBlocked("BLOCKED: Phase 1 does not execute live tests")
