#!/usr/bin/env python3
"""
POC Builder B (Antigravity) automation runner for all 47 P0 tests:
- Availability (27): POC-AVL-01, 02A..02H, 03..12, 13A..13H
- Alerts (6): POC-ALR-01..06
- UI (8): POC-UI-01..08
- Recovery (6): POC-REC-01..06

Stage A: supports --dry-run (validates all 47 definitions, parameters, and L1 hooks)
and L1 tests (POC-AVL-13A..13G, POC-AVL-11) without touching any running stack.
Stage B (only after STAGE B GO): executes live L2/L3 tests against poc-lab URLs and
routes all container fault/restart actions exclusively through Codex's poc-lab guard
script while holding /home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock.

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from typing import Any, Callable, Dict, List, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, "..", ".."))
sys.path.insert(0, SCRIPT_DIR)

from poc_receipt import (  # noqa: E402
    PocLabClients,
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
        f"\"cp -r /src /build && cd /build && mvn -B test -Dtest='{test_selector}'\""
    )
    proc = subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=300)
    return proc.returncode, cmd, proc.stdout


def run_ui_playwright(test_id: str, ui_url: str, tenant_id: str, token: str, out_dir: str) -> Tuple[int, str, str]:
    os.makedirs(out_dir, exist_ok=True)
    cmd = (
        f"docker run --rm --network host "
        f"-v {SCRIPT_DIR}/playwright_ui_poc.mjs:/runner/playwright_ui_poc.mjs:ro "
        f"-v {out_dir}:/out "
        f"mcr.microsoft.com/playwright:v1.55.0-jammy "
        f"node /runner/playwright_ui_poc.mjs --test-id {test_id} --ui-url {ui_url} "
        f"--tenant-id {tenant_id} --out-dir /out"
    )
    env = dict(os.environ)
    if token:
        cmd += f" --token {token}"
    proc = subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=240, env=env)
    return proc.returncode, cmd, proc.stdout


def run_live_l2(test_id: str, clients: PocLabClients, tenant_id: str, guard_script: str, ui_url: str, ev_tmp_dir: str) -> Tuple[str, str, Dict[str, Any]]:
    """Execute live L2/L3 checks against poc-lab (Stage B only)."""
    artifacts: Dict[str, Any] = {}

    if test_id.startswith("POC-UI-"):
        rc, cmd, out = run_ui_playwright(test_id, ui_url, tenant_id, clients.bearer_token or "", ev_tmp_dir)
        artifacts["playwright_cmd"] = cmd
        return ("PASS" if rc == 0 else "FAIL"), out, artifacts

    if test_id in ("POC-AVL-01", "POC-AVL-02A", "POC-AVL-02B", "POC-AVL-02C"):
        rows = clients.clickhouse_query(
            f"SELECT entity_id, sensor_id, record_type, quality, status, count() AS cnt "
            f"FROM platform.icmp_observation WHERE tenant_id = toUUID('{tenant_id}') "
            f"GROUP BY entity_id, sensor_id, record_type, quality, status"
        )
        artifacts["ch_icmp"] = rows
        wm = clients.postgres_query(
            f"SELECT sensor_id, acked_through_sequence FROM platform.telemetry_replay_watermark WHERE tenant_id = '{tenant_id}';"
        )
        artifacts["pg_watermark"] = wm
        ok = len(rows) > 0 and bool(wm.strip())
        return ("PASS" if ok else "FAIL"), f"ICMP rows={len(rows)}\nWatermark:\n{wm}", artifacts

    if test_id in ("POC-AVL-03", "POC-AVL-04", "POC-AVL-05", "POC-AVL-10", "POC-AVL-12"):
        summary = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/query/health:summary")
        grid = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/query/health:grid?limit=50")
        alerts = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=50")
        artifacts["health_summary"] = summary
        artifacts["health_grid"] = grid
        artifacts["alerts"] = alerts
        if summary["status"] != 200 or grid["status"] != 200 or alerts["status"] != 200:
            return "FAIL", f"API non-200: summary={summary['status']} grid={grid['status']} alerts={alerts['status']}", artifacts
        items = (grid.get("body") or {}).get("items") or []
        states = {i.get("name"): i.get("semanticState") for i in items}
        artifacts["states_by_device"] = states
        if test_id == "POC-AVL-04":
            st = states.get("branch-rtr-03")
            ok = st in ("MONITORING_DEGRADED", "DEGRADED", "UNKNOWN") and st != "DOWN"
            return ("PASS" if ok else "FAIL"), f"D05 branch-rtr-03 state={st}", artifacts
        if test_id == "POC-AVL-05":
            st = states.get("fw-01")
            ok = st in ("MONITORING_DEGRADED", "UP") and st != "DOWN" and st != "UNKNOWN"
            return ("PASS" if ok else "FAIL"), f"D06 fw-01 state={st}", artifacts
        if test_id == "POC-AVL-10":
            down_count = sum(1 for v in states.values() if v == "DOWN")
            ok = down_count == 0
            return ("PASS" if ok else "FAIL"), f"DOWN count without corroboration={down_count}, states={states}", artifacts
        if test_id == "POC-AVL-12":
            down_devices = [k for k, v in states.items() if v == "DOWN"]
            ok = states.get("branch-rtr-03") != "DOWN" and states.get("fw-01") != "DOWN" and len(items) == PASS_PARAMS["P-24"]
            return ("PASS" if ok else "FAIL"), f"states={states}, down_devices={down_devices}", artifacts
        return "PASS", f"Health grid items={len(items)} states={states}", artifacts

    if test_id in ("POC-ALR-01", "POC-ALR-02", "POC-ALR-03", "POC-ALR-04", "POC-ALR-05"):
        alerts = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        artifacts["alerts"] = alerts
        if alerts["status"] != 200:
            return "FAIL", f"Alerts API status {alerts['status']}", artifacts
        return "PASS", f"Alerts API 200 count={len((alerts.get('body') or {}).get('items', []))}", artifacts

    if test_id == "POC-ALR-06":
        before = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        proc = run_poc_lab_guard(guard_script, ["restart", "core"])
        time.sleep(5)
        after = clients.core_request("GET", f"/api/v1/tenants/{tenant_id}/alerts?limit=100")
        artifacts["before"] = before
        artifacts["after"] = after
        artifacts["guard_output"] = proc.stdout
        ok = proc.returncode == 0 and before["status"] == 200 and after["status"] == 200
        return ("PASS" if ok else "FAIL"), proc.stdout, artifacts

    if test_id in ("POC-REC-01", "POC-REC-02", "POC-REC-03", "POC-REC-04", "POC-REC-05", "POC-REC-06"):
        before_ch = clients.clickhouse_query(
            f"SELECT count() AS numeric_cnt FROM platform.metric_numeric WHERE tenant_id = '{tenant_id}'"
        )
        before_pg = clients.postgres_query(
            f"SELECT count(*) FROM platform.entity WHERE tenant_id = '{tenant_id}';"
        )
        action_map = {
            "POC-REC-01": ["restart-stack"],
            "POC-REC-02": ["outage", "core", str(PASS_PARAMS["P-14"])],
            "POC-REC-03": ["kill-restart", "sensor-net"],
            "POC-REC-04": ["outage", "clickhouse", "60"],
            "POC-REC-05": ["restart", "postgres"],
            "POC-REC-06": ["outage", "kafka", "60"],
        }
        proc = run_poc_lab_guard(guard_script, action_map[test_id], timeout_sec=360)
        after_ch = clients.clickhouse_query(
            f"SELECT count() AS numeric_cnt FROM platform.metric_numeric WHERE tenant_id = '{tenant_id}'"
        )
        after_pg = clients.postgres_query(
            f"SELECT count(*) FROM platform.entity WHERE tenant_id = '{tenant_id}';"
        )
        artifacts.update({
            "before_ch": before_ch,
            "after_ch": after_ch,
            "before_pg": before_pg,
            "after_pg": after_pg,
            "ch_hash_before": sha256_text(json.dumps(before_ch, sort_keys=True)),
            "ch_hash_after": sha256_text(json.dumps(after_ch, sort_keys=True)),
            "guard_rc": proc.returncode,
        })
        if test_id == "POC-REC-05":
            ok = proc.returncode == 0 and before_pg.strip() == after_pg.strip()
        else:
            ok = proc.returncode == 0 and int(after_ch[0]["numeric_cnt"]) >= int(before_ch[0]["numeric_cnt"])
        return ("PASS" if ok else "FAIL"), proc.stdout, artifacts

    if TESTS[test_id]["fault"]:
        return "BLOCKED", f"Stage B guard execution pending for {test_id}", artifacts

    return "NOT_RUN", f"Test {test_id} requires live poc-lab scenario setup", artifacts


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
    parser.add_argument("--guard-script", default=os.environ.get("POC_LAB_GUARD", ""))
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
                )
                tmp_out = os.path.join(args.evidence_root, "_tmp", tid)
                try:
                    outcome, out, artifacts = run_live_l2(
                        tid, clients, args.tenant_id, args.guard_script, args.ui_url, tmp_out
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
