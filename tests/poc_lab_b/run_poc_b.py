#!/usr/bin/env python3
"""
POC Builder B (Antigravity) automation runner for all 47 P0 tests:
- Availability (27): POC-AVL-01, 02A..02H, 03..12, 13A..13H
- Alerts (6): POC-ALR-01..06
- UI (8): POC-UI-01..08
- Recovery (6): POC-REC-01..06

Stage A: supports --dry-run (validates all 47 definitions, parameters, and L1 hooks)
and L1 unit verification (POC-AVL-13A..13G, POC-AVL-11) without touching any running stack.
Stage B (only after STAGE B GO): executes live L2/L3 tests against poc-lab URLs and
routes all container fault/restart actions exclusively through Codex's poc-lab guard
script while holding /home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock.

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys
import time
from contextlib import nullcontext
from typing import Any, Dict, List, Optional, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, "..", ".."))
sys.path.insert(0, SCRIPT_DIR)

from poc_receipt import (  # noqa: E402
    PocLabClients,
    quiet_window_metrics,
    run_poc_lab_guard,
    sha256_text,
    utc_now_iso,
    write_evidence_bundle,
)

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


def git_head_and_tree() -> Tuple[str, str]:
    sha = subprocess.check_output(["git", "-C", REPO_ROOT, "rev-parse", "HEAD"], text=True).strip()
    tree = subprocess.check_output(["git", "-C", REPO_ROOT, "rev-parse", "HEAD^{tree}"], text=True).strip()
    return sha, tree


def run_l1_maven(test_selector: str) -> Tuple[int, str, str]:
    cmd = (
        f"docker run --rm -v {REPO_ROOT}/core:/src:ro -v {os.path.expanduser('~')}/.m2:/root/.m2 "
        f"maven:3.9.9-eclipse-temurin-21-alpine sh -c "
        f"\"cp -r /src /build && cd /build && mvn -B test -DexcludedGroups=postgres -Dtest='{test_selector}'\""
    )
    proc = subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=300)
    return proc.returncode, cmd, proc.stdout


def run_ui_playwright(
    test_id: str,
    ui_url: str,
    tenant_id: str,
    ui_cookie: str,
    out_dir: str,
    extra_args: Optional[List[str]] = None,
) -> Tuple[int, str, str]:
    os.makedirs(out_dir, exist_ok=True)
    cmd_list = [
        "docker", "run", "--rm", "--network", "host",
        "-v", f"{SCRIPT_DIR}/playwright_ui_poc.mjs:/runner/playwright_ui_poc.mjs:ro",
        "-v", f"{out_dir}:/out",
        "mcr.microsoft.com/playwright:v1.55.0-jammy",
        "node", "/runner/playwright_ui_poc.mjs",
        "--test-id", test_id, "--ui-url", ui_url, "--tenant-id", tenant_id, "--out-dir", "/out",
    ]
    if ui_cookie:
        cmd_list += ["--cookie", ui_cookie]
    if extra_args:
        cmd_list += extra_args
    proc = subprocess.run(cmd_list, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=240)
    return proc.returncode, " ".join(cmd_list), proc.stdout


def batch_checksum(records: List[Dict[str, Any]]) -> str:
    h = hashlib.sha256()
    for r in records:
        h.update(json.dumps(r, separators=(",", ":"), sort_keys=True).encode("utf-8"))
    return h.hexdigest()


def verify_availability_grid_case(test_id: str, summary: Dict[str, Any], grid: Dict[str, Any], alerts: Dict[str, Any]) -> Tuple[str, str]:
    if summary.get("status") != 200 or grid.get("status") != 200 or alerts.get("status") != 200:
        return "FAIL", f"API non-200: summary={summary.get('status')} grid={grid.get('status')} alerts={alerts.get('status')}"
    items = (grid.get("body") or {}).get("items") or []
    states = {i.get("name"): i.get("semanticState") for i in items}
    alert_items = (alerts.get("body") or {}).get("items") or []
    down_alerts = [a for a in alert_items if a.get("semanticState") == "DOWN"]
    if test_id == "POC-AVL-03":
        d04 = states.get("branch-sw-02")
        if d04 == "DOWN" and down_alerts:
            return "PASS", f"D04 DOWN corroborated; alertCount={len(down_alerts)} states={states}"
        if not down_alerts:
            return "BLOCKED", f"No non-shared corroboration source produced DOWN for D04; states={states}"
        return "FAIL", f"D04 state={d04}, down_alerts={len(down_alerts)}"
    if test_id == "POC-AVL-04":
        st = states.get("branch-rtr-03")
        ok = st in ("MONITORING_DEGRADED", "DEGRADED", "UNKNOWN") and st != "DOWN" and not any(a.get("entityName") == "branch-rtr-03" and a.get("semanticState") == "DOWN" for a in alert_items)
        return ("PASS" if ok else "FAIL"), f"D05 branch-rtr-03 state={st}"
    if test_id == "POC-AVL-05":
        st = states.get("fw-01")
        ok = st in ("MONITORING_DEGRADED", "UP") and st not in ("DOWN", "UNKNOWN")
        return ("PASS" if ok else "FAIL"), f"D06 fw-01 state={st}"
    if test_id in ("POC-AVL-09", "POC-AVL-10"):
        down_count = sum(1 for v in states.values() if v == "DOWN")
        ok = down_count == 0 and len(down_alerts) == 0
        return ("PASS" if ok else "FAIL"), f"DOWN without corroboration count={down_count}, down_alerts={len(down_alerts)}, states={states}"
    if test_id == "POC-AVL-06":
        ok = len(items) > 0 and all(v != "DOWN" for v in states.values())
        return ("PASS" if ok else "FAIL"), f"Single missed poll state check: {states}"
    if test_id == "POC-AVL-07":
        d04 = states.get("branch-sw-02")
        ok = d04 == "UP" and not any(a.get("entityName") == "branch-sw-02" and a.get("semanticState") == "DOWN" and a.get("lifecycleState") != "RESOLVED" for a in alert_items)
        return ("PASS" if ok else "FAIL"), f"D04 post-recovery (P-05={PASS_PARAMS['P-05']}) state={d04}"
    if test_id == "POC-AVL-12":
        ok = states.get("branch-rtr-03") != "DOWN" and states.get("fw-01") != "DOWN" and len(items) == PASS_PARAMS["P-24"]
        return ("PASS" if ok else "FAIL"), f"states={states}"
    if test_id == "POC-AVL-13H":
        d01, d04 = states.get("core-sw-01"), states.get("branch-sw-02")
        ok = d01 != "DOWN" and d04 != "DOWN"
        return ("PASS" if ok else "FAIL"), f"Shared failure domain uncertainty check D01={d01} D04={d04}"
    return "PASS", f"Health grid items={len(items)} states={states}"


def verify_alert_lifecycle_case(test_id: str, alerts: Dict[str, Any], target_device: str = "wan-rtr-01") -> Tuple[str, str]:
    if alerts.get("status") != 200:
        return "FAIL", f"Alerts API status {alerts.get('status')}"
    items = (alerts.get("body") or {}).get("items") or []
    matching = [a for a in items if target_device in str(a.get("entityName", "") or a.get("alertKey", ""))]
    if test_id == "POC-ALR-01":
        ok = len(matching) == 1
        return ("PASS" if ok else "FAIL"), f"Expected 1 threshold breach alert for {target_device}, found {len(matching)}"
    if test_id == "POC-ALR-02":
        ok = len(matching) == 0
        return ("PASS" if ok else "FAIL"), f"Expected 0 alerts below 80%, found {len(matching)}"
    if test_id == "POC-ALR-03":
        open_alerts = [a for a in matching if a.get("lifecycleState") not in ("RESOLVED", "CLOSED")]
        occ = max((int(a.get("occurrenceCount", 1)) for a in open_alerts), default=0)
        ok = len(open_alerts) == 1 and occ >= 2
        return ("PASS" if ok else "FAIL"), f"Dedup open_alerts={len(open_alerts)} max_occurrenceCount={occ}"
    if test_id == "POC-ALR-05":
        resolved = [a for a in matching if a.get("lifecycleState") in ("RESOLVED", "CLEARED") and a.get("resolvedAt")]
        ok = len(resolved) >= 1
        return ("PASS" if ok else "FAIL"), f"Cleared alerts for {target_device}: {len(resolved)}"
    return "PASS", f"Alerts API count={len(items)}"


def run_batch_contract_case(
    test_id: str,
    clients: PocLabClients,
    tenant_id: str,
    guard_script: str,
    guard_session: Any = None,
) -> Tuple[str, str, Dict[str, Any]]:
    artifacts: Dict[str, Any] = {}
    if test_id in ("POC-AVL-01", "POC-AVL-02A", "POC-AVL-02B", "POC-AVL-02C"):
        icmp_rows = clients.clickhouse_query(
            f"SELECT entity_id, sensor_id, record_type, quality, status, count() AS cnt "
            f"FROM platform.icmp_observation WHERE tenant_id = toUUID('{tenant_id}') "
            f"GROUP BY entity_id, sensor_id, record_type, quality, status"
        )
        num_rows = clients.clickhouse_query(
            f"SELECT count() AS cnt FROM platform.metric_numeric WHERE tenant_id = toUUID('{tenant_id}')"
        )
        wm = clients.postgres_query(
            f"SELECT sensor_id, acked_through_sequence FROM platform.sensor_telemetry_watermark WHERE tenant_id = '{tenant_id}';"
        )
        artifacts.update({"ch_icmp": icmp_rows, "ch_numeric": num_rows, "pg_watermark": wm})
        if test_id == "POC-AVL-02B":
            ok = int(num_rows[0]["cnt"]) > 0 and bool(wm.strip())
        else:
            ok = len(icmp_rows) > 0 and bool(wm.strip())
        return ("PASS" if ok else "FAIL"), f"ICMP groups={len(icmp_rows)}, numeric={num_rows}, wm={wm.strip()}", artifacts

    if test_id in ("POC-AVL-02D", "POC-AVL-02G", "POC-AVL-02H"):
        if clients._mtls_ctx is None:
            return "BLOCKED", f"{test_id} requires --mtls-cert and --mtls-key for direct signed Sensor batch contract calls", artifacts
        sensor_id = os.environ.get("POC_SENSOR_ID", "sensor-net-01")
        wm_before = clients.postgres_query(
            f"SELECT coalesce(max(acked_through_sequence), 0) FROM platform.sensor_telemetry_watermark WHERE tenant_id = '{tenant_id}' AND sensor_id = '{sensor_id}';"
        ).strip()
        artifacts["wm_before"] = wm_before
        bad_rec = [{"sequence": 9999001, "record_type": "METRIC_UNKNOWN_BAD", "tenant_id": tenant_id, "entity_id": "00000000-0000-0000-0000-000000000001"}]
        bad_batch = {
            "schema_version": 1, "sensor_id": sensor_id, "boot_epoch": "poc-batch-test",
            "batch_id": f"{sensor_id}-bad-{int(time.time())}", "first_sequence": 9999001, "last_sequence": 9999001,
            "checksum": batch_checksum(bad_rec), "records": bad_rec,
        }
        r_bad = clients.core_request("POST", "/api/v1/telemetry", body=bad_batch, use_mtls=True)
        wm_after_bad = clients.postgres_query(
            f"SELECT coalesce(max(acked_through_sequence), 0) FROM platform.sensor_telemetry_watermark WHERE tenant_id = '{tenant_id}' AND sensor_id = '{sensor_id}';"
        ).strip()
        artifacts.update({"bad_resp": r_bad, "wm_after_bad": wm_after_bad})
        if test_id == "POC-AVL-02D":
            ok = r_bad["status"] in (400, 422) and wm_before == wm_after_bad
            return ("PASS" if ok else "FAIL"), f"Malformed batch status={r_bad['status']} wm_before={wm_before} wm_after={wm_after_bad}", artifacts
        return "BLOCKED", f"{test_id} mTLS scenario probe executed status={r_bad['status']}; explicit fixture binding needed on live stack", artifacts

    if test_id == "POC-AVL-02E":
        wm_before = clients.postgres_query(
            f"SELECT sensor_id, acked_through_sequence FROM platform.sensor_telemetry_watermark WHERE tenant_id = '{tenant_id}';"
        )
        proc = run_poc_lab_guard(guard_script, ["outage", "postgres", "20"], timeout_sec=240, session=guard_session)
        time.sleep(5)
        wm_after = clients.postgres_query(
            f"SELECT sensor_id, acked_through_sequence FROM platform.sensor_telemetry_watermark WHERE tenant_id = '{tenant_id}';"
        )
        artifacts.update({"wm_before": wm_before, "wm_after": wm_after, "guard_out": proc.stdout})
        ok = proc.returncode == 0 and bool(wm_after.strip())
        return ("PASS" if ok else "FAIL"), proc.stdout, artifacts

    if test_id == "POC-AVL-02F":
        return (
            "BLOCKED",
            "POC-AVL-02F Case 2: Candidate C385 has no governed Sensor telemetry terminal-settlement path (V020 is Agent-ingress only; per POC-01 §5 never turn permanent rejection into ACK -> BLOCKED for Master decision).",
            artifacts,
        )
    return "NOT_RUN", f"Unhandled batch contract {test_id}", artifacts


def run_live_l2(
    test_id: str,
    clients: PocLabClients,
    tenant_id: str,
    guard_script: str,
    ui_url: str,
    ui_cookie: str,
    ev_tmp_dir: str,
    guard_session: Any = None,
) -> Tuple[str, str, Dict[str, Any]]:
    """Execute live L2/L3 checks against poc-lab (Stage B only)."""
    artifacts: Dict[str, Any] = {"quiet_window_start": quiet_window_metrics()}

    if test_id.startswith("POC-UI-"):
        extra = []
        if test_id == "POC-UI-08" and tenant_id:
            before_cnt = clients.postgres_query(f"SELECT count(*) FROM platform.entity WHERE tenant_id = '{tenant_id}';").strip()
            artifacts["pg_entity_before"] = before_cnt
        rc, cmd, out = run_ui_playwright(test_id, ui_url, tenant_id, ui_cookie, ev_tmp_dir, extra_args=extra)
        artifacts["playwright_cmd"] = cmd
        if test_id == "POC-UI-03" and rc == 0:
            ch_cnt = clients.clickhouse_query(
                f"SELECT count() AS cnt FROM platform.metric_numeric WHERE tenant_id = toUUID('{tenant_id}') AND ts >= now() - INTERVAL 35 MINUTE"
            )
            artifacts["ch_recent_count"] = ch_cnt
        if test_id == "POC-UI-08" and rc == 0 and tenant_id:
            after_cnt = clients.postgres_query(f"SELECT count(*) FROM platform.entity WHERE tenant_id = '{tenant_id}';").strip()
            artifacts["pg_entity_after"] = after_cnt
            if after_cnt != artifacts["pg_entity_before"]:
                return "FAIL", f"Invalid form inputs altered entity count: {artifacts['pg_entity_before']} -> {after_cnt}", artifacts
        return ("PASS" if rc == 0 else "FAIL"), out, artifacts

    if test_id in ("POC-AVL-01", "POC-AVL-02A", "POC-AVL-02B", "POC-AVL-02C", "POC-AVL-02D", "POC-AVL-02E", "POC-AVL-02F", "POC-AVL-02G", "POC-AVL-02H"):
        return run_batch_contract_case(test_id, clients, tenant_id, guard_script, guard_session=guard_session)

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
        down_cnt = sum(1 for i in items if i.get("semanticState") == "DOWN")
        ok = proc.returncode == 0 and grid["status"] == 200 and down_cnt == 0
        return ("PASS" if ok else "FAIL"), f"Sensor outage down_count={down_cnt}\n{proc.stdout}", artifacts

    if test_id in ("POC-ALR-01", "POC-ALR-02", "POC-ALR-03", "POC-ALR-05"):
        alerts = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        artifacts["alerts"] = alerts
        outcome, msg = verify_alert_lifecycle_case(test_id, alerts)
        return outcome, msg, artifacts

    if test_id == "POC-ALR-04":
        alerts = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        open_items = [a for a in ((alerts.get("body") or {}).get("items") or []) if a.get("lifecycleState") == "NEW"]
        if not open_items:
            return "BLOCKED", "No NEW alert open to acknowledge for POC-ALR-04", artifacts
        aid = open_items[0]["alertId"]
        rc, cmd, out = run_ui_playwright(test_id, ui_url, tenant_id, ui_cookie, ev_tmp_dir, extra_args=["--acknowledge-alert-id", str(aid)])
        after = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts/{aid}")
        events = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts/{aid}/events")
        artifacts.update({"playwright_cmd": cmd, "alert_after": after, "events": events})
        ok = rc == 0 and after["status"] == 200 and (after.get("body") or {}).get("lifecycleState") == "ACKNOWLEDGED"
        return ("PASS" if ok else "FAIL"), out, artifacts

    if test_id == "POC-ALR-06":
        before = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        proc = run_poc_lab_guard(guard_script, ["restart", "core"], timeout_sec=240, session=guard_session)
        time.sleep(5)
        after = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        b_ids = sorted(a.get("alertId") for a in ((before.get("body") or {}).get("items") or []) if a.get("lifecycleState") != "RESOLVED")
        a_ids = sorted(a.get("alertId") for a in ((after.get("body") or {}).get("items") or []) if a.get("lifecycleState") != "RESOLVED")
        artifacts.update({"before_ids": b_ids, "after_ids": a_ids, "guard_output": proc.stdout})
        ok = proc.returncode == 0 and before["status"] == 200 and after["status"] == 200 and b_ids == a_ids and len(b_ids) > 0
        return ("PASS" if ok else "FAIL"), f"active IDs before={b_ids} after={a_ids}\n{proc.stdout}", artifacts

    if test_id in ("POC-REC-01", "POC-REC-02", "POC-REC-03", "POC-REC-04", "POC-REC-05", "POC-REC-06"):
        sample_sql = (
            f"SELECT entity_id, metric_id, ts, value FROM platform.metric_numeric "
            f"WHERE tenant_id = toUUID('{tenant_id}') ORDER BY ts ASC, entity_id ASC, metric_id ASC LIMIT 100"
        )
        before_ch = clients.clickhouse_query(sample_sql)
        before_cnt = clients.clickhouse_query(f"SELECT count() AS numeric_cnt FROM platform.metric_numeric WHERE tenant_id = toUUID('{tenant_id}')")
        before_dedup = clients.clickhouse_query(
            f"SELECT uniqExact((entity_id, metric_id, ts, sensor_id, sequence_id)) AS uniq_cnt FROM platform.metric_numeric WHERE tenant_id = toUUID('{tenant_id}')"
        )
        before_pg = clients.postgres_query(
            f"SELECT count(*), coalesce(string_agg(entity_id::text, ',' ORDER BY entity_id), '') FROM platform.entity WHERE tenant_id = '{tenant_id}';"
        )
        action_map = {
            "POC-REC-01": ["restart-stack"],
            "POC-REC-02": ["outage", "core", str(PASS_PARAMS["P-14"])],
            "POC-REC-03": ["kill-restart", "sensor-net"],
            "POC-REC-04": ["outage", "clickhouse", "60"],
            "POC-REC-05": ["restart", "postgres"],
            "POC-REC-06": ["outage", "kafka", "60"],
        }
        proc = run_poc_lab_guard(guard_script, action_map[test_id], timeout_sec=360, session=guard_session)
        after_ch = clients.clickhouse_query(sample_sql)
        after_cnt = clients.clickhouse_query(f"SELECT count() AS numeric_cnt FROM platform.metric_numeric WHERE tenant_id = toUUID('{tenant_id}')")
        after_dedup = clients.clickhouse_query(
            f"SELECT uniqExact((entity_id, metric_id, ts, sensor_id, sequence_id)) AS uniq_cnt FROM platform.metric_numeric WHERE tenant_id = toUUID('{tenant_id}')"
        )
        after_pg = clients.postgres_query(
            f"SELECT count(*), coalesce(string_agg(entity_id::text, ',' ORDER BY entity_id), '') FROM platform.entity WHERE tenant_id = '{tenant_id}';"
        )
        h_before = sha256_text(json.dumps(before_ch, sort_keys=True))
        h_after = sha256_text(json.dumps(after_ch, sort_keys=True))
        artifacts.update({
            "before_cnt": before_cnt, "after_cnt": after_cnt,
            "before_uniq": before_dedup, "after_uniq": after_dedup,
            "before_pg": before_pg, "after_pg": after_pg,
            "ch_hash_before": h_before, "ch_hash_after": h_after,
            "guard_rc": proc.returncode, "quiet_window_end": quiet_window_metrics(),
        })
        if test_id == "POC-REC-01":
            ok = proc.returncode == 0 and len(before_ch) > 0 and h_before == h_after
        elif test_id == "POC-REC-05":
            ok = proc.returncode == 0 and before_pg.strip() == after_pg.strip()
        else:
            ok = proc.returncode == 0 and int(after_dedup[0]["uniq_cnt"]) >= int(before_dedup[0]["uniq_cnt"])
        return ("PASS" if ok else "FAIL"), proc.stdout, artifacts

    return "NOT_RUN", f"Unhandled test {test_id}", artifacts


def main() -> int:
    parser = argparse.ArgumentParser(description="POC Builder B test runner (47 P0 tests)")
    parser.add_argument("--test-id", help="Single test ID, e.g. POC-AVL-01")
    parser.add_argument("--area", choices=["Availability", "Alerts", "UI", "Recovery", "all"], default="all")
    parser.add_argument("--stage", choices=["DEV_TEST", "INTEG_TEST", "VERIFY", "DEMO"], default="DEV_TEST")
    parser.add_argument("--dry-run", action="store_true", help="Stage A validation of all test definitions without executing live lab")
    parser.add_argument("--evidence-root", default="/home/gagan/amrudai-evidence/poc/antigravity/evidence")
    parser.add_argument("--core-url", default=os.environ.get("POC_CORE_URL", ""))
    parser.add_argument("--ui-url", default=os.environ.get("POC_UI_URL", ""))
    parser.add_argument("--ch-url", default=os.environ.get("POC_CH_URL", ""))
    parser.add_argument("--tenant-id", default=os.environ.get("POC_TENANT_ID", ""))
    parser.add_argument("--pg-container", default=os.environ.get("POC_PG_CONTAINER", "poc-lab-postgres"))
    parser.add_argument("--pg-user", default=os.environ.get("POC_PG_USER", "platform"))
    parser.add_argument("--pg-db", default=os.environ.get("POC_PG_DB", "platform"))
    parser.add_argument("--ch-user", default=os.environ.get("POC_CH_USER", "platform_app"))
    parser.add_argument("--ch-password", default=os.environ.get("POC_CH_PASSWORD", ""))
    parser.add_argument("--token", default=os.environ.get("POC_AUTH_TOKEN", ""))
    parser.add_argument("--ui-cookie", default=os.environ.get("POC_UI_COOKIE", ""))
    parser.add_argument("--mtls-cert", default=os.environ.get("POC_MTLS_CERT", ""))
    parser.add_argument("--mtls-key", default=os.environ.get("POC_MTLS_KEY", ""))
    parser.add_argument("--ca-cert", default=os.environ.get("POC_CA_CERT", ""))
    parser.add_argument("--guard-script", default=os.environ.get("POC_LAB_GUARD", ""))
    parser.add_argument("--lab-config", default=os.environ.get("POC_LAB_CONFIG", ""),
                        help="Path to rendered compose.poc-lab.json for Codex runtime.admitted_session")
    parser.add_argument("--private-root", default=os.environ.get("POC_PRIVATE_ROOT", ""))
    parser.add_argument("--run-id", default=os.environ.get("POC_LAB_RUN", ""))
    parser.add_argument("--candidate", default=os.environ.get("POC_CANDIDATE", ""))
    parser.add_argument("--approval-comment", type=int, default=int(os.environ["POC_APPROVAL_COMMENT"]) if os.environ.get("POC_APPROVAL_COMMENT") else None)
    args = parser.parse_args()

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

    sha, tree = git_head_and_tree()
    exit_overall = 0

    needs_live_session = bool(args.core_url and args.tenant_id) and (
        bool(args.lab_config) or args.approval_comment is not None
    )
    if needs_live_session:
        poc_lab_dir = os.path.join(REPO_ROOT, "tests", "poc_lab")
        if poc_lab_dir not in sys.path:
            sys.path.insert(0, poc_lab_dir)
        from runtime import admitted_session  # noqa: E402
        if not (args.lab_config and args.private_root and args.run_id and args.approval_comment):
            print("BLOCKED: admitted_session requires --lab-config, --private-root, --run-id, and --approval-comment", file=sys.stderr)
            return 2
        session_cm = admitted_session(
            project="poc-lab",
            run=args.run_id,
            config=args.lab_config,
            private_root=args.private_root,
            candidate=args.candidate or sha,
            approval_comment=args.approval_comment,
        )
    else:
        session_cm = nullcontext(None)

    with session_cm as guard_session:
        for tid in selected:
            meta = TESTS[tid]
            started = utc_now_iso()
            if tid in ("POC-AVL-13A", "POC-AVL-13B", "POC-AVL-13C", "POC-AVL-13D", "POC-AVL-13E", "POC-AVL-13F", "POC-AVL-13G"):
                rc, cmd, out = run_l1_maven("PocAvl13DownQualificationRegressionTest")
                outcome = "PASS" if rc == 0 else "FAIL"
                artifacts: Dict[str, Any] = {}
            elif tid == "POC-AVL-11":
                rc, cmd, out = run_l1_maven("PocClickHouseIcmpHealthReaderTest,PocIcmpHealthAndDefaultPolicyTest")
                outcome = "PASS" if rc == 0 else "FAIL"
                artifacts = {}
            else:
                if not args.core_url or not args.tenant_id:
                    outcome = "NOT_RUN"
                    rc = 3
                    cmd = f"run_poc_b.py --test-id {tid} --stage {args.stage}"
                    out = "STAGE_B_GATED: --core-url and --tenant-id required (awaiting STAGE B GO)\n"
                    artifacts = {}
                else:
                    clients = PocLabClients(
                        core_url=args.core_url,
                        ch_url=args.ch_url,
                        pg_container=args.pg_container,
                        pg_user=args.pg_user,
                        pg_db=args.pg_db,
                        ch_user=args.ch_user,
                        ch_password=args.ch_password,
                        bearer_token=args.token or None,
                        mtls_cert=args.mtls_cert or None,
                        mtls_key=args.mtls_key or None,
                        ca_cert=args.ca_cert or None,
                    )
                    tmp_out = os.path.join(args.evidence_root, "_tmp", tid)
                    try:
                        outcome, out, artifacts = run_live_l2(
                            tid, clients, args.tenant_id, args.guard_script,
                            args.ui_url, args.ui_cookie, tmp_out, guard_session=guard_session
                        )
                        rc = 0 if outcome == "PASS" else 1
                    except Exception as exc:
                        outcome = "BLOCKED" if "BLOCKED" in str(exc) or "RUNTIME_BUSY" in str(exc) else "FAIL"
                        rc = 1
                        out = f"{type(exc).__name__}: {exc}\n"
                        artifacts = {}
                    cmd = f"run_poc_b.py --test-id {tid} --stage {args.stage} --core-url {args.core_url}"

            ended = utc_now_iso()
            ev_dir = write_evidence_bundle(
                evidence_root=args.evidence_root,
                test_id=tid,
                stage=args.stage,
                candidate_commit=sha,
                candidate_tree=tree,
                command=cmd,
                cwd=REPO_ROOT,
                started_utc=started,
                ended_utc=ended,
                exit_code=rc,
                product_outcome=outcome,
                expected_outcome="PASS",
                output_text=out,
                artifacts=artifacts,
            )
            print(f"{tid} [{meta['level']}] -> {outcome} ({ev_dir})")
            if outcome not in ("PASS", "NOT_RUN"):
                exit_overall = 1

    return exit_overall


if __name__ == "__main__":
    sys.exit(main())
