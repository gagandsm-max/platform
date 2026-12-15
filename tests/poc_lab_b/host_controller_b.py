#!/usr/bin/env python3
"""Thin Builder B adapter into #467's single first-session launcher (Stage A, live OFF).

There is ONE launcher (#467: tests/poc_lab_a/first_session.py + runtime.admitted_session).
This module never acquires CanonicalLock, never runs docker compose, and never
duplicates #467's network/consumer/cleanup/transport custody logic. It delegates
session verification, source re-attestation, bridge attestation, and helper cleanup
directly to #467's tests/poc_lab_a/host_controller.py and clients.py.
"""
from __future__ import annotations

import os
from pathlib import Path
import sys
from typing import Any, Dict, List

POC_LAB_A = Path(__file__).resolve().parents[1] / "poc_lab_a"
POC_LAB = Path(__file__).resolve().parents[1] / "poc_lab"
for _p in (str(POC_LAB), str(POC_LAB_A)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from clients import Blocked, private_file  # noqa: E402
from guard import OWNER, PROJECT, RUN, Refused, require_run, validate_output_dir  # noqa: E402
import host_controller as launcher_host  # noqa: E402

LIVE_WIRING_ENABLED = False
PINNED_PLAYWRIGHT_IMAGE = (
    "mcr.microsoft.com/playwright@sha256:"
    "55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d"
)


class LiveWiringBlocked(Blocked):
    """Raised whenever Stage A / #467 custody invariants fail closed."""


def _attest_transport_network_and_ca(session: Any, ca_file: Path) -> tuple[str, Path]:
    """Reuse #467's exact session, source, CA-only, and bridge-consumer custody checks."""
    launcher_host.require_session(session)
    run = session.run
    require_run(run)
    binding = getattr(session, "source_binding", None)
    if binding is None:
        raise LiveWiringBlocked("BLOCKED: #467 source_binding required on admitted session")
    binding.verify()
    if binding.harness_root != launcher_host.REPO:
        raise LiveWiringBlocked("BLOCKED: assertion source differs from pinned #467 harness")

    ca = Path(ca_file)
    expected_ca = getattr(session, "private_root", Path("/invalid")) / "certs/ca.crt"
    if ca.resolve() != expected_ca:
        raise LiveWiringBlocked("BLOCKED: transport CA must be the admitted run's canonical CA")
    private_file(ca)

    network = session.config.get("networks", {}).get("platform_net", {}).get("name")
    if not isinstance(network, str) or not network.startswith(f"{PROJECT}-{run}-"):
        raise LiveWiringBlocked("BLOCKED: fixed run-owned bridge network required")
    rows = [r for r in session.backend.inventory() if r.get("kind") == "network" and r.get("name") == network]
    if len(rows) != 1 or any(
        rows[0].get("labels", {}).get(k) != v
        for k, v in ((OWNER, PROJECT), (RUN, run), ("com.docker.compose.project", PROJECT))
    ):
        raise LiveWiringBlocked("BLOCKED: transport network ownership not positively established")
    consumers = rows[0].get("consumers")
    if not isinstance(consumers, list) or any(
        any(
            c.get("labels", {}).get(k) != v
            for k, v in ((OWNER, PROJECT), (RUN, run), ("com.docker.compose.project", PROJECT))
        )
        for c in consumers
    ):
        raise LiveWiringBlocked("BLOCKED: transport network has foreign or unknown consumers")
    return network, ca


def validate_session_output_dir(session: Any) -> Path:
    """Validate and return the fixed, approved #467 session output directory with positive custody."""
    launcher_host.require_session(session)
    require_run(session.run)
    binding = getattr(session, "source_binding", None)
    if binding is None:
        raise LiveWiringBlocked("BLOCKED: #467 source_binding required on admitted session")
    binding.verify()
    if binding.harness_root != launcher_host.REPO:
        raise LiveWiringBlocked("BLOCKED: assertion source differs from pinned #467 harness")

    raw_out = getattr(session, "output_dir", None)
    custody = getattr(session, "output_custody", None)
    if raw_out is None or not isinstance(custody, dict):
        raise LiveWiringBlocked("BLOCKED: fixed #467 session output_dir and custody required")
    if (
        custody.get("owner") != PROJECT
        or custody.get("run") != session.run
        or custody.get("path") != str(raw_out)
    ):
        raise LiveWiringBlocked("BLOCKED: session output custody does not match active run")
    private_root = getattr(session, "private_root", None)
    if private_root is None:
        raise LiveWiringBlocked("BLOCKED: admitted session private_root required")
    try:
        safe_out = validate_output_dir(
            raw_out,
            session.run,
            private_root,
            binding.product_root,
            harness_root=binding.harness_root,
        )
    except Refused as exc:
        raise LiveWiringBlocked(f"BLOCKED: {exc}") from exc
    return safe_out


def build_playwright_argv(
    *,
    session: Any,
    ca_file: Path,
    name: str,
) -> List[str]:
    """Build hardened Playwright child argv using #467's fixed session output path (no caller out_dir)."""
    network, ca = _attest_transport_network_and_ca(session, ca_file)
    safe_out = validate_session_output_dir(session)

    # Derive the hardened container prefix directly from #467's host_controller.argv.
    base = launcher_host.argv(launcher_host.REPO, name, session.run)
    base[base.index("--network") + 1] = network
    base[base.index("--cpus") + 1] = "2"
    base[base.index("--memory") + 1] = "1536m"
    base[base.index("--pids-limit") + 1] = "128"
    img_idx = base.index(launcher_host.IMAGE)
    cmd = base[:img_idx] + [
        "--volume", f"{ca}:/poc/ca.crt:ro",
        "--volume", f"{safe_out}:/run/poc/out:rw",
        "--workdir", "/src/tests/poc_lab_b",
        "--env", "HTTP_PROXY=",
        "--env", "HTTPS_PROXY=",
        "--env", "ALL_PROXY=",
        PINNED_PLAYWRIGHT_IMAGE,
        "node", "/src/tests/poc_lab_b/playwright_ui_poc.mjs",
        "--out-dir", "/run/poc/out",
        "--bridge-ui-host", "ui",
        "--bridge-idp-host", "keycloak-proxy",
    ]
    return cmd


def run_phase1_live_case(
    *,
    session: Any,
    test_id: str,
    private_root: Path,
) -> Dict[str, Any]:
    """Stage A hard-off boundary; Stage B successor runs inside #467 session via assert_in_container."""
    launcher_host.require_session(session)
    binding = getattr(session, "source_binding", None)
    if binding is not None:
        binding.verify()
    if not LIVE_WIRING_ENABLED:
        raise LiveWiringBlocked(
            "BLOCKED: Builder B live wiring stays disabled in Stage A pending #466 review and STAGE B GO; "
            f"test_id={test_id} private_root={Path(private_root).name}"
        )
    raise LiveWiringBlocked("BLOCKED: Phase 1 does not execute live tests")
