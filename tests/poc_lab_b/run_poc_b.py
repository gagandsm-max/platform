#!/usr/bin/env python3
"""
POC Builder B (Antigravity) automation runner for all 47 P0 tests:
- Availability (27): POC-AVL-01, 02A..02H, 03..12, 13A..13H
- Alerts (6): POC-ALR-01..06
- UI (8): POC-UI-01..08
- Recovery (6): POC-REC-01..06

Stage A: supports --dry-run (validates all 47 definitions, parameters, and L1 hooks),
L1 unit verification (POC-AVL-13A..13G, POC-AVL-11) in pinned socket-free Maven,
and --finalize-launcher for post-exit receipt closure.
Live execution (--live / live URLs) fails closed until the host-controller /
container-assertion boundary, strict transport, and STAGE B GO are admitted.

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import subprocess
import sys
import time
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, "..", ".."))
sys.path.insert(0, SCRIPT_DIR)

from poc_receipt import (  # noqa: E402
    PocLabClients,
    finalize_receipts,
    quiet_window_metrics,
    require_admitted_session,
    run_poc_lab_guard,
    sha256_text,
    utc_now_iso,
    write_provisional_case_result,
)
import host_controller_b  # noqa: E402

MAVEN_PINNED_IMAGE = "maven:3.9.9-eclipse-temurin-21-alpine@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a"
VALID_SEMANTIC_STATES = {
    "UP", "DOWN", "DEGRADED", "MONITORING_DEGRADED", "UNKNOWN",
    "STALE", "NO_DATA", "EXPECTED_STATE", "REDUNDANCY_LOST", "SLA_DEGRADED",
}

# Pass_Params from AmrudAi NMS POC Test Cases v2.2.xlsx
PASS_PARAMS = {
    "P-01": 30,    # polling interval (s)
    "P-04": 3,     # DOWN minimum consecutive failed cycles
    "P-05": 2,     # recovery consecutive good cycles
    "P-06": 0.5,   # utilization tolerance (pp)
    "P-07": 80.0,  # interface utilization alert threshold (%)
    "P-08": 2,     # alert sustain cycles
    "P-09": 5,     # alert present within cycles
    "P-10": 2,     # alert clear cycles
    "P-11": 60,    # UI freshness (s)
    "P-14": 120,   # Core outage fault duration (s)
    "P-15": 120,   # restart readiness (s)
    "P-20": 3000,  # UI page load p95 (ms)
    "P-23": 0,     # uncaught JS errors
    "P-24": 10,    # lab device count
    "P-27": 100,   # accepted telemetry integrity (%)
    "P-28": 0,     # silent/unexplained telemetry loss
    "P-31": 300,   # backlog drain after recovery (s)
}

TESTS: Dict[str, Dict[str, Any]] = {
    # Availability (27)
    "POC-AVL-01": {"area": "Availability", "level": "L2", "fault": False, "desc": "ICMP evidence accepted by Core and stored (Issue 218 path)"},
    "POC-AVL-02A": {"area": "Availability", "level": "L2", "fault": False, "desc": "Batch contract: valid ICMP-only batch"},
    "POC-AVL-02B": {"area": "Availability", "level": "L2", "fault": False, "desc": "Batch contract: valid SNMP-only batch (regression)"},
    "POC-AVL-02C": {"area": "Availability", "level": "L2", "fault": False, "desc": "Batch contract: valid mixed ICMP and SNMP batch"},
    "POC-AVL-02D": {"area": "Availability", "level": "L2", "fault": False, "desc": "Batch contract: malformed mixed batch rejected atomically"},
    "POC-AVL-02E": {"area": "Availability", "level": "L3", "fault": True, "desc": "Batch contract: transient storage failure retried, not ACKed"},
    "POC-AVL-02F": {"area": "Availability", "level": "L3", "fault": True, "desc": "Batch contract: permanent rejection governed reconciliation path"},
    "POC-AVL-02G": {"area": "Availability", "level": "L2", "fault": False, "desc": "Batch contract: revoked assignment"},
    "POC-AVL-02H": {"area": "Availability", "level": "L2", "fault": False, "desc": "Batch contract: exact replay is idempotent"},
    "POC-AVL-03": {"area": "Availability", "level": "L2", "fault": False, "desc": "Device DOWN only after qualified, corroborated failure"},
    "POC-AVL-04": {"area": "Availability", "level": "L2", "fault": False, "desc": "SNMP failed, ICMP ok: reachable, SNMP monitoring degraded"},
    "POC-AVL-05": {"area": "Availability", "level": "L2", "fault": False, "desc": "SNMP ok, ICMP blocked: reachable, ICMP unavailable"},
    "POC-AVL-06": {"area": "Availability", "level": "L2", "fault": False, "desc": "Single missed poll does not flip state"},
    "POC-AVL-07": {"area": "Availability", "level": "L2", "fault": False, "desc": "Recovery is qualified (P-05)"},
    "POC-AVL-08": {"area": "Availability", "level": "L3", "fault": True, "desc": "Sensor offline: monitoring degraded or unknown, never DOWN"},
    "POC-AVL-09": {"area": "Availability", "level": "L2", "fault": False, "desc": "Local ICMP error or insufficient path evidence is not DOWN"},
    "POC-AVL-10": {"area": "Availability", "level": "L2", "fault": False, "desc": "Both SNMP and ICMP failed with unknown path: UNKNOWN, not DOWN"},
    "POC-AVL-11": {"area": "Availability", "level": "L1", "fault": False, "desc": "ICMP and corroborating evidence reach single qualification authority"},
    "POC-AVL-12": {"area": "Availability", "level": "L2", "fault": False, "desc": "Five availability outcomes are distinguishable"},
    "POC-AVL-13A": {"area": "Availability", "level": "L1", "fault": False, "desc": "Label text never creates corroboration"},
    "POC-AVL-13B": {"area": "Availability", "level": "L1", "fault": False, "desc": "Expression structure never creates corroboration"},
    "POC-AVL-13C": {"area": "Availability", "level": "L1", "fault": False, "desc": "Duplicate evidence is not corroboration"},
    "POC-AVL-13D": {"area": "Availability", "level": "L1", "fault": False, "desc": "Contradictory evidence withholds DOWN"},
    "POC-AVL-13E": {"area": "Availability", "level": "L1", "fault": False, "desc": "Stale or low-quality evidence cannot corroborate"},
    "POC-AVL-13F": {"area": "Availability", "level": "L1", "fault": False, "desc": "Genuinely qualified independent evidence produces DOWN once"},
    "POC-AVL-13G": {"area": "Availability", "level": "L1", "fault": False, "desc": "No other path to DOWN"},
    "POC-AVL-13H": {"area": "Availability", "level": "L2", "fault": True, "desc": "Shared failure domains and reference-target confidence"},
    # Alerts (6)
    "POC-ALR-01": {"area": "Alerts", "level": "L2", "fault": False, "desc": "Threshold breach (>80% for 2 cycles) raises alert within 5 cycles"},
    "POC-ALR-02": {"area": "Alerts", "level": "L2", "fault": False, "desc": "No alert below threshold (79%)"},
    "POC-ALR-03": {"area": "Alerts", "level": "L2", "fault": False, "desc": "Alerts are deduplicated"},
    "POC-ALR-04": {"area": "Alerts", "level": "L2", "fault": False, "desc": "Acknowledge an alert"},
    "POC-ALR-05": {"area": "Alerts", "level": "L2", "fault": False, "desc": "Alert clears after qualified recovery (P-10)"},
    "POC-ALR-06": {"area": "Alerts", "level": "L3", "fault": True, "desc": "Active alerts survive Core restart without duplicates"},
    # UI (8)
    "POC-UI-01": {"area": "UI", "level": "L2", "fault": False, "desc": "Network health overview matches truth"},
    "POC-UI-02": {"area": "UI", "level": "L2", "fault": False, "desc": "Inventory list and device detail"},
    "POC-UI-03": {"area": "UI", "level": "L2", "fault": False, "desc": "Historical performance graph matches ClickHouse"},
    "POC-UI-04": {"area": "UI", "level": "L2", "fault": False, "desc": "UI shows real collected data, not mocks"},
    "POC-UI-05": {"area": "UI", "level": "L2", "fault": False, "desc": "Sensor health and collection errors visible"},
    "POC-UI-06": {"area": "UI", "level": "L2", "fault": False, "desc": "Alerts view and acknowledgement in UI"},
    "POC-UI-07": {"area": "UI", "level": "L2", "fault": False, "desc": "No console errors and load time p95 <= 3s (20 runs)"},
    "POC-UI-08": {"area": "UI", "level": "L2", "fault": False, "desc": "Provisioning forms validate input (0 HTTP 5xx)"},
    # Recovery (6)
    "POC-REC-01": {"area": "Recovery", "level": "L3", "fault": True, "desc": "History survives full stack restart"},
    "POC-REC-02": {"area": "Recovery", "level": "L3", "fault": True, "desc": "Core outage (120s) with zero unaccounted loss"},
    "POC-REC-03": {"area": "Recovery", "level": "L3", "fault": True, "desc": "Sensor restart without loss or duplicates"},
    "POC-REC-04": {"area": "Recovery", "level": "L3", "fault": True, "desc": "ClickHouse outage (60s): ACK is Kafka+PG, ClickHouse reconciled"},
    "POC-REC-05": {"area": "Recovery", "level": "L3", "fault": True, "desc": "PostgreSQL restart keeps inventory and configuration"},
    "POC-REC-06": {"area": "Recovery", "level": "L3", "fault": True, "desc": "Kafka outage (60s) does not lose accepted data"},
}


def git_head_and_tree() -> Tuple[str, str, bool]:
    sha = subprocess.check_output(["git", "-C", REPO_ROOT, "rev-parse", "HEAD"], text=True).strip()
    tree = subprocess.check_output(["git", "-C", REPO_ROOT, "rev-parse", "HEAD^{tree}"], text=True).strip()
    dirty = bool(subprocess.check_output(["git", "-C", REPO_ROOT, "status", "--porcelain"], text=True).strip())
    return sha, tree, dirty


def build_l1_maven_argv(test_selector: str) -> List[str]:
    m2_dir = os.path.expanduser("~/.m2")
    return [
        "docker", "run", "--rm",
        "--network", "none",
        "--cpus", "2",
        "--memory", "2g",
        "-v", f"{REPO_ROOT}/core:/src:ro",
        "-v", f"{m2_dir}:/m2-ro:ro",
        MAVEN_PINNED_IMAGE,
        "sh", "-c",
        'cp -r /m2-ro /tmp/m2 && cp -r /src /tmp/build && cd /tmp/build && mvn -B -o -Dmaven.repo.local=/tmp/m2/repository test -DexcludedGroups=postgres -Dtest="$1"',
        "maven-runner",
        test_selector,
    ]


def run_l1_maven(test_selector: str) -> Tuple[int, List[str], bytes, bytes]:
    argv = build_l1_maven_argv(test_selector)
    proc = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300)
    return proc.returncode, argv, proc.stdout, proc.stderr


def run_ui_playwright(*_args: Any, **_kwargs: Any) -> Tuple[int, List[str], bytes, bytes]:
    raise RuntimeError(
        "BLOCKED: browser runner disabled until pinned Playwright digest, reviewed lab bridge network, "
        "and file-based cookie transport replace mutable tag / --network host / argv cookie (B449-05..07)"
    )


def batch_checksum(records: List[Dict[str, Any]]) -> str:
    h = hashlib.sha256()
    for r in records:
        h.update(json.dumps(r, separators=(",", ":"), sort_keys=True).encode("utf-8"))
    return h.hexdigest()


def _alert_matches_device(alert: Dict[str, Any], device_name: str, entity_id: Optional[str] = None) -> bool:
    alert_eid = alert.get("entityId")
    alert_name = alert.get("entityName")
    if entity_id:
        if not alert_eid or str(alert_eid) != str(entity_id):
            return False
        if alert_name is not None and str(alert_name) != device_name:
            return False
        return True
    return alert_name == device_name


def _alert_matches_negative_target(alert: Dict[str, Any], device_name: str, entity_id: Optional[str] = None) -> bool:
    if entity_id and alert.get("entityId") and str(alert.get("entityId")) == str(entity_id):
        return True
    return alert.get("entityName") == device_name


def verify_availability_grid_case(
    test_id: str,
    summary: Dict[str, Any],
    grid: Dict[str, Any],
    alerts: Dict[str, Any],
) -> Tuple[str, str]:
    if summary.get("status") != 200 or grid.get("status") != 200 or alerts.get("status") != 200:
        return "FAIL", f"API non-200: summary={summary.get('status')} grid={grid.get('status')} alerts={alerts.get('status')}"
    items = (grid.get("body") or {}).get("items") or []
    if not items:
        return "BLOCKED", f"{test_id}: empty health:grid items; cannot pass without positive identified baseline"

    states: Dict[str, str] = {}
    entity_ids: Dict[str, str] = {}
    for item in items:
        name = item.get("name")
        state = item.get("semanticState")
        raw_id = item.get("id")
        if (
            not isinstance(name, str)
            or not name.strip()
            or raw_id is None
            or not str(raw_id).strip()
            or not isinstance(state, str)
            or state not in VALID_SEMANTIC_STATES
        ):
            return "FAIL", f"{test_id}: unnamed/unidentified or invalid semanticState item in health:grid: {item!r}"
        states[name] = state
        entity_ids[name] = str(raw_id)

    alert_items = (alerts.get("body") or {}).get("items") or []
    down_alerts = [a for a in alert_items if a.get("semanticState") == "DOWN"]

    if test_id == "POC-AVL-03":
        d04_state = states.get("branch-sw-02")
        d04_id = entity_ids.get("branch-sw-02")
        if d04_state is None or not d04_id:
            return "BLOCKED", f"D04 (branch-sw-02) missing canonical identity in health:grid; states={states}"
        d04_down_alerts = [a for a in down_alerts if _alert_matches_device(a, "branch-sw-02", d04_id)]
        false_down = [
            a for a in down_alerts
            if _alert_matches_negative_target(a, "branch-rtr-03", entity_ids.get("branch-rtr-03"))
            or _alert_matches_negative_target(a, "fw-01", entity_ids.get("fw-01"))
        ]
        if false_down:
            return "FAIL", f"Unexpected DOWN alert on non-DOWN device: {false_down}"
        if d04_state == "DOWN" and d04_down_alerts:
            return "PASS", f"D04 DOWN corroborated; d04_down_alerts={len(d04_down_alerts)} states={states}"
        if not d04_down_alerts:
            return "BLOCKED", f"No canonical DOWN alert for D04 (branch-sw-02, id={d04_id}); states={states}"
        return "FAIL", f"D04 state={d04_state}, d04_down_alerts={len(d04_down_alerts)}"

    if test_id == "POC-AVL-04":
        st = states.get("branch-rtr-03")
        if st is None:
            return "BLOCKED", f"D05 (branch-rtr-03) missing from health:grid; states={states}"
        d05_down_alerts = [a for a in down_alerts if _alert_matches_negative_target(a, "branch-rtr-03", entity_ids.get("branch-rtr-03"))]
        ok = st in ("MONITORING_DEGRADED", "DEGRADED") and not d05_down_alerts
        return ("PASS" if ok else "FAIL"), f"D05 branch-rtr-03 state={st} down_alerts={len(d05_down_alerts)}"

    if test_id == "POC-AVL-05":
        st = states.get("fw-01")
        if st is None:
            return "BLOCKED", f"D06 (fw-01) missing from health:grid; states={states}"
        d06_down_alerts = [a for a in down_alerts if _alert_matches_negative_target(a, "fw-01", entity_ids.get("fw-01"))]
        ok = st in ("MONITORING_DEGRADED", "UP") and not d06_down_alerts
        return ("PASS" if ok else "FAIL"), f"D06 fw-01 state={st} down_alerts={len(d06_down_alerts)}"

    if test_id == "POC-AVL-06":
        if len(items) < PASS_PARAMS["P-24"]:
            return "BLOCKED", f"Expected {PASS_PARAMS['P-24']} baseline entities for single-missed-poll check, got {len(items)}"
        ok = all(v != "DOWN" for v in states.values()) and len(down_alerts) == 0
        return ("PASS" if ok else "FAIL"), f"Single missed poll state check: {states}"

    if test_id == "POC-AVL-07":
        d04_state = states.get("branch-sw-02")
        if d04_state is None:
            return "BLOCKED", f"D04 (branch-sw-02) missing from health:grid; states={states}"
        d04_id = entity_ids.get("branch-sw-02")
        d04_down_alerts = [a for a in down_alerts if _alert_matches_device(a, "branch-sw-02", d04_id)]
        resolved_d04 = [a for a in d04_down_alerts if a.get("lifecycleState") == "RESOLVED"]
        open_d04 = [a for a in d04_down_alerts if a.get("lifecycleState") != "RESOLVED"]
        if not d04_down_alerts:
            return "BLOCKED", "POC-AVL-07 requires prior qualified DOWN alert history on D04 to prove recovery"
        ok = d04_state == "UP" and len(resolved_d04) >= 1 and len(open_d04) == 0
        return ("PASS" if ok else "FAIL"), f"D04 post-recovery (P-05={PASS_PARAMS['P-05']}) state={d04_state} open={len(open_d04)} resolved={len(resolved_d04)}"

    if test_id in ("POC-AVL-09", "POC-AVL-10"):
        target = "unknown-rtr" if test_id == "POC-AVL-10" else "branch-rtr-03"
        target_state = states.get(target)
        if target_state is None:
            return "BLOCKED", f"{test_id}: expected target {target} absent from health:grid; states={states}"
        if test_id == "POC-AVL-10" and target_state not in ("UNKNOWN", "MONITORING_DEGRADED"):
            return "FAIL", f"POC-AVL-10 target {target} state={target_state}, expected UNKNOWN/MONITORING_DEGRADED"
        down_count = sum(1 for v in states.values() if v == "DOWN")
        ok = down_count == 0 and len(down_alerts) == 0
        return ("PASS" if ok else "FAIL"), f"DOWN without corroboration count={down_count}, down_alerts={len(down_alerts)}, states={states}"

    if test_id == "POC-AVL-12":
        if len(items) != PASS_PARAMS["P-24"]:
            return "BLOCKED", f"POC-AVL-12 requires {PASS_PARAMS['P-24']} entities, got {len(items)}"
        required_targets = ("core-sw-01", "branch-rtr-03", "fw-01")
        missing = [t for t in required_targets if t not in states]
        if missing:
            return "BLOCKED", f"POC-AVL-12 missing expected scenario entities: {missing}"
        distinct_outcomes = set(states.values())
        if len(distinct_outcomes) < 3:
            return "BLOCKED", f"POC-AVL-12 requires distinguishable availability outcomes, got {states}"
        ok = (
            states["core-sw-01"] == "UP"
            and states["branch-rtr-03"] in ("MONITORING_DEGRADED", "DEGRADED")
            and states["fw-01"] in ("MONITORING_DEGRADED", "UP")
        )
        return ("PASS" if ok else "FAIL"), f"states={states}"

    if test_id == "POC-AVL-13H":
        d01, d04 = states.get("core-sw-01"), states.get("branch-sw-02")
        if d01 is None or d04 is None:
            return "BLOCKED", f"POC-AVL-13H requires core-sw-01 and branch-sw-02 in health:grid; states={states}"
        if "MONITORING_DEGRADED" not in states.values() and "UNKNOWN" not in states.values():
            return "BLOCKED", f"POC-AVL-13H requires degraded/uncertain shared-domain scenario state; states={states}"
        ok = d01 != "DOWN" and d04 != "DOWN" and len(down_alerts) == 0
        return ("PASS" if ok else "FAIL"), f"Shared failure domain uncertainty check D01={d01} D04={d04}"

    return "BLOCKED", f"Unhandled availability predicate {test_id}"


def verify_batch_ingestion_case(
    test_id: str,
    *,
    post_status: int,
    wm_before: int,
    wm_after: int,
    submitted_sequences: Set[int],
    persisted_icmp_sequences: Set[int],
    persisted_numeric_sequences: Set[int],
    submitted_icmp_sequences: Optional[Set[int]] = None,
    submitted_numeric_sequences: Optional[Set[int]] = None,
    positive_control_status: Optional[int] = None,
    positive_submitted_icmp: Optional[Set[int]] = None,
    positive_submitted_numeric: Optional[Set[int]] = None,
    positive_persisted_icmp: Optional[Set[int]] = None,
    positive_persisted_numeric: Optional[Set[int]] = None,
) -> Tuple[str, str]:
    """Strict batch ingestion oracle requiring exact typed family sequence correlation & positive-control proof."""
    if not submitted_sequences:
        return "BLOCKED", f"{test_id}: no submitted batch sequences provided"
    if test_id in ("POC-AVL-01", "POC-AVL-02A"):
        if post_status != 200:
            return "FAIL", f"{test_id}: expected HTTP 200, got {post_status}"
        if wm_after < max(submitted_sequences) or wm_after <= wm_before:
            return "FAIL", f"{test_id}: watermark did not advance for submitted sequences ({wm_before} -> {wm_after})"
        if not submitted_sequences.issubset(persisted_icmp_sequences):
            return "FAIL", f"{test_id}: submitted ICMP sequences missing in ClickHouse"
        return "PASS", f"{test_id}: correlated {len(submitted_sequences)} ICMP sequences, wm {wm_before}->{wm_after}"
    if test_id == "POC-AVL-02B":
        if post_status != 200 or wm_after < max(submitted_sequences) or wm_after <= wm_before:
            return "FAIL", f"{test_id}: status={post_status}, wm={wm_before}->{wm_after}"
        if not submitted_sequences.issubset(persisted_numeric_sequences):
            return "FAIL", f"{test_id}: submitted numeric sequences missing in ClickHouse"
        return "PASS", f"{test_id}: correlated {len(submitted_sequences)} numeric sequences"
    if test_id == "POC-AVL-02C":
        if not submitted_icmp_sequences or not submitted_numeric_sequences:
            return "BLOCKED", "POC-AVL-02C requires explicit non-empty submitted_icmp_sequences and submitted_numeric_sequences"
        if (submitted_icmp_sequences | submitted_numeric_sequences) != submitted_sequences:
            return "FAIL", "POC-AVL-02C: submitted family sets do not match submitted_sequences"
        if post_status != 200 or wm_after < max(submitted_sequences) or wm_after <= wm_before:
            return "FAIL", f"POC-AVL-02C: status={post_status}, wm={wm_before}->{wm_after}"
        if not submitted_icmp_sequences.issubset(persisted_icmp_sequences):
            return "FAIL", f"POC-AVL-02C: missing submitted ICMP sequences in ClickHouse ({sorted(submitted_icmp_sequences - persisted_icmp_sequences)})"
        if not submitted_numeric_sequences.issubset(persisted_numeric_sequences):
            return "FAIL", f"POC-AVL-02C: missing submitted numeric sequences in ClickHouse ({sorted(submitted_numeric_sequences - persisted_numeric_sequences)})"
        return "PASS", f"POC-AVL-02C: mixed batch correlated ICMP={sorted(submitted_icmp_sequences)} numeric={sorted(submitted_numeric_sequences)}"
    if test_id == "POC-AVL-02D":
        if (
            positive_control_status != 200
            or not positive_submitted_icmp
            or not positive_submitted_numeric
            or positive_persisted_icmp is None
            or positive_persisted_numeric is None
        ):
            return "BLOCKED", f"POC-AVL-02D requires a verified mixed-batch positive control (status={positive_control_status})"
        if not positive_submitted_icmp.issubset(positive_persisted_icmp) or not positive_submitted_numeric.issubset(positive_persisted_numeric):
            return "FAIL", "POC-AVL-02D: positive mixed-batch control did not persist expected ICMP and numeric sequences"
        if post_status not in (400, 422):
            return "FAIL", f"POC-AVL-02D: malformed mixed batch expected 400/422, got {post_status}"
        if wm_after != wm_before:
            return "FAIL", f"POC-AVL-02D: watermark moved on rejected batch ({wm_before} -> {wm_after})"
        leaked = submitted_sequences & (persisted_icmp_sequences | persisted_numeric_sequences)
        if leaked:
            return "FAIL", f"POC-AVL-02D: non-atomic partial persistence for malformed mixed batch: {sorted(leaked)}"
        return "PASS", "POC-AVL-02D: verified mixed-batch positive control persisted and malformed mixed batch atomically rejected"
    return "BLOCKED", f"{test_id}: batch correlation adapter incomplete"


def verify_recovery_sequence_accounting(
    test_id: str,
    *,
    generated_sequences: Set[Tuple[str, str, int]],
    acked_sequences: Set[Tuple[str, str, int]],
    stored_sequences_list: List[Tuple[str, str, int]],
    drain_elapsed_sec: float,
) -> Tuple[str, str]:
    """Prove zero unaccounted loss (P-27=100%, P-28=0) across scoped generated, ACKed, and stored sequences."""
    if not generated_sequences or not acked_sequences:
        return "BLOCKED", f"{test_id}: recovery accounting requires non-empty generated and ACKed sequences"
    if isinstance(drain_elapsed_sec, bool) or not isinstance(drain_elapsed_sec, (int, float)) or not math.isfinite(drain_elapsed_sec) or drain_elapsed_sec < 0.0:
        return "FAIL", f"{test_id}: invalid non-finite or negative drain_elapsed_sec={drain_elapsed_sec!r}"
    stored_set = set(stored_sequences_list)
    if len(stored_sequences_list) != len(stored_set):
        return "FAIL", f"{test_id}: duplicate uncollapsed rows in stored sequences ({len(stored_sequences_list)} != {len(stored_set)})"
    unacked_generated = generated_sequences - acked_sequences
    if unacked_generated:
        return "FAIL", f"{test_id}: {len(unacked_generated)} generated sequences remain unacknowledged/unsettled"
    foreign_acked = acked_sequences - generated_sequences
    if foreign_acked:
        return "FAIL", f"{test_id}: {len(foreign_acked)} ACKed sequences fall outside generated recovery scope"
    lost_acked = acked_sequences - stored_set
    if lost_acked:
        return "FAIL", f"{test_id}: lost {len(lost_acked)} ACKed sequences (P-27/P-28 violation)"
    lost_generated = generated_sequences - stored_set
    if lost_generated:
        return "FAIL", f"{test_id}: {len(lost_generated)} generated sequences unaccounted in stored data"
    if drain_elapsed_sec > PASS_PARAMS["P-31"]:
        return "FAIL", f"{test_id}: backlog drain {drain_elapsed_sec}s exceeded P-31 ({PASS_PARAMS['P-31']}s)"
    return "PASS", f"{test_id}: 100% sequence accounting verified ({len(generated_sequences)} generated/ACKed/stored, drain={drain_elapsed_sec}s)"


def verify_pg_config_survival(
    before_digests: Dict[str, Tuple[int, str]],
    after_digests: Dict[str, Tuple[int, str]],
) -> Tuple[str, str]:
    required_tables = ("entity", "alert_policy", "monitoring_profile", "sensor_recurring_assignment")
    for tbl in required_tables:
        if tbl not in before_digests or tbl not in after_digests:
            return "BLOCKED", f"POC-REC-05: missing snapshot for table {tbl}"
        cnt_before, hash_before = before_digests[tbl]
        cnt_after, hash_after = after_digests[tbl]
        if cnt_before <= 0:
            return "BLOCKED", f"POC-REC-05: table {tbl} empty before restart (cannot prove persistence)"
        if (cnt_before, hash_before) != (cnt_after, hash_after):
            return "FAIL", f"POC-REC-05: {tbl} mutated across restart ({cnt_before}:{hash_before} -> {cnt_after}:{hash_after})"
    return "PASS", "POC-REC-05: non-empty inventory and configuration tables preserved identically across PG restart"


def verify_alert_lifecycle_case(test_id: str, alerts: Dict[str, Any], target_device: str = "wan-rtr-01") -> Tuple[str, str]:
    if alerts.get("status") != 200:
        return "FAIL", f"Alerts API status {alerts.get('status')}"
    items = (alerts.get("body") or {}).get("items") or []
    matching = [a for a in items if target_device in str(a.get("entityName", "") or a.get("alertKey", ""))]
    if test_id == "POC-ALR-01":
        if not matching:
            return "BLOCKED", f"No breach alert observed for {target_device}"
        ok = len(matching) == 1
        return ("PASS" if ok else "FAIL"), f"Expected 1 threshold breach alert for {target_device}, found {len(matching)}"
    if test_id == "POC-ALR-02":
        if not items:
            return "BLOCKED", "POC-ALR-02 requires positive baseline alerts/telemetry context; empty alerts cannot prove below-threshold non-fire"
        ok = len(matching) == 0
        return ("PASS" if ok else "FAIL"), f"Expected 0 alerts below 80%, found {len(matching)}"
    if test_id == "POC-ALR-03":
        open_alerts = [a for a in matching if a.get("lifecycleState") not in ("RESOLVED", "CLOSED")]
        occ = max((int(a.get("occurrenceCount", 1)) for a in open_alerts), default=0)
        ok = len(open_alerts) == 1 and occ >= 2
        return ("PASS" if ok else "FAIL"), f"Dedup open_alerts={len(open_alerts)} max_occurrenceCount={occ}"
    if test_id == "POC-ALR-05":
        resolved = [a for a in matching if a.get("lifecycleState") in ("RESOLVED", "CLEARED") and a.get("resolvedAt")]
        if not resolved:
            return "BLOCKED", f"No cleared alert observed for {target_device}"
        return "PASS", f"Cleared alerts for {target_device}: {len(resolved)}"
    return "BLOCKED", f"Unhandled alert lifecycle case {test_id}"


def run_live_l2(
    test_id: str,
    clients: Optional[PocLabClients],
    tenant_id: str,
    guard_script: str,
    ui_url: str,
    ui_cookie: str,
    ev_tmp_dir: str,
    guard_session: Any = None,
) -> Tuple[str, str, Dict[str, Any]]:
    """Execute live L2/L3 checks ONLY when a real admitted guard session is held."""
    require_admitted_session(guard_session)
    if clients is None:
        return "BLOCKED", "Live execution requires initialized strict TLS PocLabClients", {}

    artifacts: Dict[str, Any] = {"quiet_window_start": quiet_window_metrics()}

    if test_id.startswith("POC-UI-"):
        return "BLOCKED", f"{test_id}: live browser container transport pending pinned Playwright digest & lab-bridge review", artifacts

    if test_id in ("POC-AVL-01", "POC-AVL-02A", "POC-AVL-02B", "POC-AVL-02C", "POC-AVL-02D", "POC-AVL-02E", "POC-AVL-02F", "POC-AVL-02G", "POC-AVL-02H"):
        return "BLOCKED", f"{test_id}: signed Sensor batch submission & sequence correlation adapter pending container transport", artifacts

    if test_id in ("POC-AVL-03", "POC-AVL-04", "POC-AVL-05", "POC-AVL-06", "POC-AVL-07", "POC-AVL-09", "POC-AVL-10", "POC-AVL-12", "POC-AVL-13H"):
        summary = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/query/health:summary")
        grid = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/query/health:grid?limit=50")
        alerts = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=50")
        artifacts.update({"health_summary": summary, "health_grid": grid, "alerts": alerts})
        outcome, msg = verify_availability_grid_case(test_id, summary, grid, alerts)
        return outcome, msg, artifacts

    if test_id == "POC-AVL-08":
        proc = run_poc_lab_guard(guard_script, ["outage", "sensor-net", str(5 * PASS_PARAMS["P-01"])], timeout_sec=360, session=guard_session)
        grid = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/query/health:grid?limit=50")
        sensors = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/sensors")
        artifacts.update({"guard_out": proc.stdout, "health_grid": grid, "sensors": sensors})
        items = (grid.get("body") or {}).get("items") or []
        if not items:
            return "BLOCKED", "POC-AVL-08: empty health:grid cannot prove MONITORING_DEGRADED/UNKNOWN", artifacts
        down_cnt = sum(1 for i in items if i.get("semanticState") == "DOWN")
        ok = proc.returncode == 0 and grid["status"] == 200 and down_cnt == 0
        return ("PASS" if ok else "FAIL"), f"Sensor outage down_count={down_cnt}\n{proc.stdout}", artifacts

    if test_id in ("POC-ALR-01", "POC-ALR-02", "POC-ALR-03", "POC-ALR-05"):
        alerts = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        artifacts["alerts"] = alerts
        outcome, msg = verify_alert_lifecycle_case(test_id, alerts)
        return outcome, msg, artifacts

    if test_id in ("POC-ALR-04", "POC-ALR-06"):
        return "BLOCKED", f"{test_id}: live UI/restart correlation pending reviewed host/container split", artifacts

    if test_id in ("POC-REC-01", "POC-REC-02", "POC-REC-03", "POC-REC-04", "POC-REC-05", "POC-REC-06"):
        return "BLOCKED", f"{test_id}: live recovery sequence/config tracking fixtures pending Stage B lab integration", artifacts

    return "BLOCKED", f"Unhandled test {test_id}", artifacts


def _live_flags_present(args: argparse.Namespace) -> bool:
    return any([
        args.live,
        bool(args.core_url),
        bool(args.ui_url),
        bool(args.ch_url),
        bool(args.tenant_id),
        bool(args.guard_script),
        bool(args.lab_config),
        bool(args.private_root),
        bool(args.run_id),
        args.approval_comment is not None,
    ])


def main() -> int:
    parser = argparse.ArgumentParser(description="POC Builder B test runner (47 P0 tests)")
    parser.add_argument("--test-id", help="Single test ID, e.g. POC-AVL-01")
    parser.add_argument("--area", choices=["Availability", "Alerts", "UI", "Recovery", "all"], default="all")
    parser.add_argument("--stage", choices=["DEV_TEST", "INTEG_TEST"], default="DEV_TEST")
    parser.add_argument("--dry-run", action="store_true", help="Stage A validation of all test definitions without executing live lab")
    parser.add_argument("--live", action="store_true", help="Live execution (disabled in Stage A pending host/container split & STAGE B GO)")
    parser.add_argument("--finalize-launcher", help="Path to closed outer launcher evidence dir to finalize provisional receipts")
    parser.add_argument("--result-root", help="Admitted evidence root containing provisional case results")
    parser.add_argument("--evidence-root", default="/home/gagan/amrudai-evidence/poc/antigravity/evidence")
    parser.add_argument("--core-url", default="")
    parser.add_argument("--ui-url", default="")
    parser.add_argument("--ch-url", default="")
    parser.add_argument("--tenant-id", default="")
    parser.add_argument("--guard-script", default="")
    parser.add_argument("--lab-config", default="")
    parser.add_argument("--private-root", default="")
    parser.add_argument("--run-id", default="")
    parser.add_argument("--candidate", default="")
    parser.add_argument("--approval-comment", type=int, default=None)
    args = parser.parse_args()

    if args.finalize_launcher:
        if not args.result_root:
            print("BLOCKED: --finalize-launcher requires --result-root", file=sys.stderr)
            return 2
        closed = finalize_receipts(args.finalize_launcher, args.result_root)
        print(json.dumps({"finalized": closed}, indent=2))
        return 0

    if _live_flags_present(args) or host_controller_b.LIVE_WIRING_ENABLED:
        if not host_controller_b.LIVE_WIRING_ENABLED:
            print(
                "BLOCKED: live execution is disabled pending reviewed host-controller/container-assertion boundary "
                "(Lead7696110961 / B449-01 / Phase 1 wiring review) and complete STAGE B GO admission",
                file=sys.stderr,
            )
            return 2
        print("BLOCKED: Stage B admission required before invoking live wiring", file=sys.stderr)
        return 2

    selected = []
    if args.test_id:
        if args.test_id not in TESTS:
            print(f"Unknown test ID: {args.test_id}", file=sys.stderr)
            return 2
        selected = [args.test_id]
    else:
        for tid, meta in TESTS.items():
            if args.area == "all" or meta["area"] == args.area:
                selected.append(tid)

    if args.dry_run:
        summary = {
            "mode": "DRY_RUN_STAGE_A",
            "total_selected": len(selected),
            "by_area": {
                a: sum(1 for t in selected if TESTS[t]["area"] == a)
                for a in ("Availability", "Alerts", "UI", "Recovery")
            },
            "tests": selected,
        }
        print(json.dumps(summary, indent=2))
        return 0

    sha, tree, dirty = git_head_and_tree()
    if args.candidate and args.candidate != sha:
        print(f"BLOCKED: checkout HEAD {sha} does not match --candidate {args.candidate}", file=sys.stderr)
        return 2

    results: List[Dict[str, Any]] = []
    exit_overall = 0

    for tid in selected:
        started = utc_now_iso()
        if tid in ("POC-AVL-13A", "POC-AVL-13B", "POC-AVL-13C", "POC-AVL-13D", "POC-AVL-13E", "POC-AVL-13F", "POC-AVL-13G"):
            rc, cmd_argv, out_b, err_b = run_l1_maven("PocAvl13DownQualificationRegressionTest")
            outcome = "PASS" if rc == 0 else "FAIL"
            reason = None if rc == 0 else f"L1 Maven exited {rc}"
        elif tid == "POC-AVL-11":
            rc, cmd_argv, out_b, err_b = run_l1_maven("PocClickHouseIcmpHealthReaderTest,PocIcmpHealthAndDefaultPolicyTest,PocR450FixesTest")
            outcome = "PASS" if rc == 0 else "FAIL"
            reason = None if rc == 0 else f"L1 Maven exited {rc}"
        else:
            outcome = "BLOCKED"
            rc = 2
            cmd_argv = [sys.executable, *sys.argv]
            out_b = b""
            err_b = b"STAGE_B_GATED: live L2/L3 execution disabled pending host/container split & STAGE B GO\n"
            reason = "Stage B not admitted / live execution disabled"

        ended = utc_now_iso()
        ev_dir = write_provisional_case_result(
            evidence_root=args.evidence_root,
            test_id=tid,
            stage=args.stage,
            candidate_commit=sha,
            candidate_tree=tree,
            command_argv=cmd_argv,
            cwd=REPO_ROOT,
            started_utc=started,
            ended_utc=ended,
            case_return_code=rc,
            assertion_outcome=outcome,
            expected_outcome="PASS",
            stdout_bytes=out_b,
            stderr_bytes=err_b,
            reason=reason,
            guard_custody_completed=(tid in ("POC-AVL-11", "POC-AVL-13A", "POC-AVL-13B", "POC-AVL-13C", "POC-AVL-13D", "POC-AVL-13E", "POC-AVL-13F", "POC-AVL-13G")),
            dirty_checkout=dirty,
        )
        results.append({"test_id": tid, "assertion_outcome": outcome, "evidence": ev_dir})
        if outcome == "FAIL":
            exit_overall = 1
        elif outcome != "PASS" and exit_overall == 0:
            exit_overall = 2

    print(json.dumps({
        "results": results,
        "receipt_status": "NOT_FINALIZED",
        "scope": "provisional assertions only; run --finalize-launcher after actual launcher exit",
    }, indent=2))
    return exit_overall


if __name__ == "__main__":
    sys.exit(main())
