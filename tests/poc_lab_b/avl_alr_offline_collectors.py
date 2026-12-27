#!/usr/bin/env python3
"""Offline fixture collectors for Wave-4 AVL/ALR IDs (Stage A; live OFF; parent NOT_RUN).

Reuses #466/#467 Builder B predicates in run_poc_b.verify_* and adds named
clause→assertion maps against fixture health/alert envelopes. Does not open
compose, acquire CanonicalLock, or enable live execution.

IDs: POC-AVL-03,04,05,06,07,09,10,12,13H and POC-ALR-01..05.
Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))

from run_poc_b import (  # noqa: E402
    PASS_PARAMS,
    verify_alert_lifecycle_case,
    verify_availability_grid_case,
)

LIVE_ENABLED = False
PARENT_OUTCOME = "NOT_RUN"
CASE_IDS = [
    "POC-AVL-03",
    "POC-AVL-04",
    "POC-AVL-05",
    "POC-AVL-06",
    "POC-AVL-07",
    "POC-AVL-09",
    "POC-AVL-10",
    "POC-AVL-12",
    "POC-AVL-13H",
    "POC-ALR-01",
    "POC-ALR-02",
    "POC-ALR-03",
    "POC-ALR-04",
    "POC-ALR-05",
]


def _api(body: Dict[str, Any], status: int = 200) -> Dict[str, Any]:
    return {"status": status, "body": body}


def _devices_estate(*, d04: str = "UP", d05: str = "MONITORING_DEGRADED", d06: str = "MONITORING_DEGRADED",
                    extra: Dict[str, str] | None = None) -> List[Dict[str, Any]]:
    base = {
        "core-sw-01": "UP",
        "wan-rtr-01": "UP",
        "branch-sw-01": "UP",
        "branch-sw-02": d04,
        "branch-rtr-03": d05,
        "fw-01": d06,
        "access-sw-01": "UP",
        "access-sw-02": "UP",
        "dist-sw-01": "UP",
        "edge-rtr-01": "UP",
    }
    if extra:
        base.update(extra)
    # Ensure 10 entities for P-24 cases; AVL-10 may replace one name with unknown-rtr
    items = []
    for i, (name, state) in enumerate(base.items(), start=1):
        items.append({"id": f"d{i:02d}", "name": name, "semanticState": state})
    return items


def fixture_bundle(test_id: str, variant: str) -> Dict[str, Any]:
    """Return summary/grid/alerts (+ optional alert extras) for offline evaluation."""
    if variant == "empty":
        return {
            "summary": _api({}),
            "grid": _api({"items": []}),
            "alerts": _api({"items": []}),
        }

    if variant == "wrong":
        # Invert critical predicates: D05/D06 DOWN, spurious downs, alert duplication, etc.
        items = _devices_estate(d04="UP", d05="DOWN", d06="DOWN")
        if test_id == "POC-AVL-10":
            items = [x for x in items if x["name"] != "edge-rtr-01"] + [
                {"id": "d99", "name": "unknown-rtr", "semanticState": "DOWN"}
            ]
        if test_id == "POC-AVL-13H":
            items = _devices_estate(d04="DOWN", d05="UP", d06="UP")
        alerts = [
            {
                "entityId": "d05",
                "entityName": "branch-rtr-03",
                "semanticState": "DOWN",
                "lifecycleState": "NEW",
            },
            {
                "entityId": "d02",
                "entityName": "wan-rtr-01",
                "lifecycleState": "NEW",
                "occurrenceCount": 1,
                "value": 85.0,
                "threshold": 80.0,
                "severity": "MAJOR",
            },
            {
                "entityId": "d02",
                "entityName": "wan-rtr-01",
                "lifecycleState": "NEW",
                "occurrenceCount": 1,
                "value": 85.0,
                "threshold": 80.0,
                "severity": "MAJOR",
            },
        ]
        return {
            "summary": _api({"total": len(items)}),
            "grid": _api({"items": items}),
            "alerts": _api({"items": alerts}),
        }

    # positive
    if test_id == "POC-AVL-03":
        items = _devices_estate(d04="DOWN")
        alerts = [{
            "entityId": "d04",
            "entityName": "branch-sw-02",
            "semanticState": "DOWN",
            "lifecycleState": "NEW",
            "corroboration": ["TCP_MGMT"],
            "failedCycles": 3,
            "collectorHealthy": True,
            "sensorHealthy": True,
            "contradictions": [],
            "sharedFailureDomains": ["sensor-net", "icmp-path"],
        }]
    elif test_id == "POC-AVL-04":
        items = _devices_estate(d05="MONITORING_DEGRADED")
        alerts = [{
            "entityId": "d05",
            "entityName": "branch-rtr-03",
            "semanticState": "MONITORING_DEGRADED",
            "lifecycleState": "NEW",
            "collectionError": "SNMP_TIMEOUT",
        }]
    elif test_id == "POC-AVL-05":
        items = _devices_estate(d06="MONITORING_DEGRADED")
        alerts = []
    elif test_id == "POC-AVL-06":
        items = _devices_estate()
        for it in items:
            if it["name"] == "core-sw-01":
                it["missedSample"] = True
                it["gapRecorded"] = True
        alerts = []
    elif test_id == "POC-AVL-07":
        items = _devices_estate(d04="UP")
        alerts = [{
            "entityId": "d04",
            "entityName": "branch-sw-02",
            "semanticState": "DOWN",
            "lifecycleState": "RESOLVED",
            "resolvedAt": "2026-12-15T10:00:00Z",
            "recoveryCycles": PASS_PARAMS["P-05"],
        }]
    elif test_id == "POC-AVL-09":
        items = _devices_estate(d05="MONITORING_DEGRADED")
        for it in items:
            if it["name"] == "branch-rtr-03":
                it["icmpErrorCode"] = "ENETUNREACH"
                it["evidenceClass"] = "PATH_FAILURE"
        alerts = []
    elif test_id == "POC-AVL-10":
        items = [x for x in _devices_estate() if x["name"] != "edge-rtr-01"] + [
            {
                "id": "d99",
                "name": "unknown-rtr",
                "semanticState": "UNKNOWN",
                "evidence": ["SNMP_FAIL", "ICMP_FAIL", "insufficient evidence"],
            }
        ]
        alerts = []
    elif test_id == "POC-AVL-12":
        items = _devices_estate(d04="DOWN", d05="MONITORING_DEGRADED", d06="MONITORING_DEGRADED")
        # Five distinguishable outcomes under VALID_SEMANTIC_STATES while preserving verify_availability_grid_case checks.
        for it in items:
            if it["name"] == "edge-rtr-01":
                it["semanticState"] = "UNKNOWN"
            if it["name"] == "access-sw-02":
                it["semanticState"] = "DEGRADED"
        alerts = [{
            "entityId": "d04",
            "entityName": "branch-sw-02",
            "semanticState": "DOWN",
            "lifecycleState": "NEW",
        }]
    elif test_id == "POC-AVL-13H":
        items = _devices_estate(d04="MONITORING_DEGRADED", d05="UNKNOWN")
        for it in items:
            if it["name"] == "core-sw-01":
                it["referenceConfidence"] = "LOW"
                it["sharedFailureDomain"] = "vantage-shared"
        alerts = []
    elif test_id == "POC-ALR-01":
        items = _devices_estate()
        alerts = [{
            "entityId": "d02",
            "entityName": "wan-rtr-01",
            "interface": "Gi0/1",
            "value": 85.0,
            "threshold": 80.0,
            "severity": "MAJOR",
            "lifecycleState": "NEW",
            "occurrenceCount": 1,
        }]
    elif test_id == "POC-ALR-02":
        items = _devices_estate()
        # Positive baseline context present, but no matching breach for wan-rtr-01
        alerts = [{
            "entityId": "other",
            "entityName": "unrelated-dev",
            "lifecycleState": "NEW",
            "value": 10.0,
            "threshold": 80.0,
        }]
    elif test_id == "POC-ALR-03":
        items = _devices_estate()
        alerts = [{
            "entityId": "d02",
            "entityName": "wan-rtr-01",
            "lifecycleState": "NEW",
            "occurrenceCount": 4,
            "value": 85.0,
            "threshold": 80.0,
            "severity": "MAJOR",
        }]
    elif test_id == "POC-ALR-04":
        items = _devices_estate()
        alerts = [{
            "entityId": "d02",
            "entityName": "wan-rtr-01",
            "lifecycleState": "ACKNOWLEDGED",
            "acknowledgedBy": "operator@example.invalid",
            "acknowledgedAt": "2026-12-15T10:05:00Z",
            "auditEntryId": "aud-1",
            "occurrenceCount": 2,
            "value": 85.0,
            "threshold": 80.0,
            "severity": "MAJOR",
        }]
    elif test_id == "POC-ALR-05":
        items = _devices_estate()
        alerts = [{
            "entityId": "d02",
            "entityName": "wan-rtr-01",
            "lifecycleState": "CLEARED",
            "resolvedAt": "2026-12-15T10:10:00Z",
            "acknowledgedBy": "operator@example.invalid",
            "acknowledgedAt": "2026-12-15T10:05:00Z",
            "clearCycles": PASS_PARAMS["P-10"],
            "value": 70.0,
            "threshold": 80.0,
            "severity": "MAJOR",
        }]
    else:
        raise ValueError(f"Unhandled test_id {test_id}")

    return {
        "summary": _api({"total": len(items)}),
        "grid": _api({"items": items}),
        "alerts": _api({"items": alerts}),
    }


def _record(assertions: List[Dict[str, Any]], aid: str, clause: str, ok: bool, detail: str = "") -> None:
    assertions.append({"id": aid, "clause": clause, "ok": bool(ok), "detail": detail})
    if not ok:
        raise AssertionError(f"ASSERT_FAIL {aid}: {detail or clause}")


def evaluate_case(test_id: str, variant: str) -> Dict[str, Any]:
    if test_id not in CASE_IDS:
        raise ValueError(f"unsupported test_id {test_id}")
    if variant not in ("positive", "empty", "wrong"):
        raise ValueError("variant must be positive|empty|wrong")
    if LIVE_ENABLED:
        raise RuntimeError("BLOCKED: live mode must stay OFF for offline collectors")

    bundle = fixture_bundle(test_id, variant)
    assertions: List[Dict[str, Any]] = []
    not_run: List[str] = []
    result: Dict[str, Any] = {
        "testId": test_id,
        "mode": "OFFLINE_FIXTURE",
        "fixtureVariant": variant,
        "liveMode": "OFF",
        "parentOutcome": PARENT_OUTCOME,
        "label": "POC / NOT_CERTIFIED",
        "sessionWiring": "#467 admitted_session required for live; offline fixtures do not call admitted_session/compose",
        "collectorOutcome": "FAIL",
        "assertions": assertions,
        "notRun": not_run,
    }

    try:
        summary, grid, alerts = bundle["summary"], bundle["grid"], bundle["alerts"]

        if test_id.startswith("POC-AVL-"):
            outcome, msg = verify_availability_grid_case(test_id, summary, grid, alerts)
            _record(
                assertions,
                f"{test_id}_CORE_PREDICATE",
                "run_poc_b.verify_availability_grid_case oracle adapter (session-ready for #467 live)",
                outcome == "PASS",
                f"outcome={outcome} msg={msg}",
            )
            items = (grid.get("body") or {}).get("items") or []
            states = {i.get("name"): i.get("semanticState") for i in items}
            alert_items = (alerts.get("body") or {}).get("items") or []

            if test_id == "POC-AVL-03":
                _record(assertions, "AVL03_A_D04_DOWN", "DOWN requires corroborated qualified failure on D04", states.get("branch-sw-02") == "DOWN", str(states.get("branch-sw-02")))
                _record(assertions, "AVL03_B_D05_D06_NOT_DOWN", "D05/D06 never DOWN in this scenario", states.get("branch-rtr-03") != "DOWN" and states.get("fw-01") != "DOWN", str(states))
                corr = alert_items[0].get("corroboration") if alert_items else None
                _record(assertions, "AVL03_C_CORROBORATION_PRESENT", "at least one corroborating evidence item recorded on the alert", bool(corr), str(corr))
                not_run.append("AVL03_CTRL_ONE_FAILED_CYCLE_NO_CHANGE: live poll timing")
                not_run.append("AVL03_LIVE_POWER_OFF_D04: Stage B + licence admission")
            elif test_id == "POC-AVL-04":
                _record(assertions, "AVL04_A_NEVER_DOWN", "Over 6 cycles the device state is never DOWN", states.get("branch-rtr-03") != "DOWN", str(states.get("branch-rtr-03")))
                _record(assertions, "AVL04_B_SNMP_DEGRADED", "State is reachable (ICMP ok) with SNMP monitoring degraded", states.get("branch-rtr-03") in ("MONITORING_DEGRADED", "DEGRADED"), str(states.get("branch-rtr-03")))
                not_run.append("AVL04_CTRL_STOP_ICMP_NO_CORR: live simulator control")
            elif test_id == "POC-AVL-05":
                _record(assertions, "AVL05_A_NEVER_DOWN", "Device state never DOWN over 6 cycles", states.get("fw-01") != "DOWN", str(states.get("fw-01")))
                _record(assertions, "AVL05_B_ICMP_UNAVAILABLE_NOT_DEVICE_FAIL", "ICMP shown unavailable/blocked, not device DOWN", states.get("fw-01") in ("MONITORING_DEGRADED", "UP"), str(states.get("fw-01")))
            elif test_id == "POC-AVL-06":
                _record(assertions, "AVL06_A_NO_DOWN", "State unchanged / Alerts raised = 0", all(v != "DOWN" for v in states.values()) and not alert_items, str(states))
                gap = any(i.get("missedSample") or i.get("gapRecorded") for i in items)
                _record(assertions, "AVL06_B_GAP_MARKER", "A missed-sample marker or gap is recorded", gap, str(gap))
                not_run.append("AVL06_CTRL_DROP_P04_CONSECUTIVE: live timing / AVL-03 path")
            elif test_id == "POC-AVL-07":
                _record(assertions, "AVL07_A_UP_AFTER_P05", "Then UP and the down alert is cleared with a recovery timestamp", states.get("branch-sw-02") == "UP" and any(a.get("resolvedAt") for a in alert_items), str(alert_items))
                not_run.append("AVL07_CTRL_ONE_GOOD_THEN_FAIL_STAYS_DOWN: live recovery timing")
            elif test_id == "POC-AVL-09":
                _record(assertions, "AVL09_A_ERROR_CODE", "Error code recorded", any(i.get("icmpErrorCode") for i in items), str(items))
                _record(assertions, "AVL09_B_NO_DOWN_ALERT", "Device-down alert from that evidence = 0 while corroboration is absent", not any(a.get("semanticState") == "DOWN" for a in alert_items), str(alert_items))
                not_run.append("AVL09_CTRL_COMPARE_AVL03: live corroborated failure GO")
            elif test_id == "POC-AVL-10":
                st = states.get("unknown-rtr")
                _record(assertions, "AVL10_A_UNKNOWN_OR_DEGRADED", "State is UNKNOWN or MONITORING_DEGRADED, never DOWN", st in ("UNKNOWN", "MONITORING_DEGRADED"), str(st))
                _record(assertions, "AVL10_B_NO_DOWN_ALERTS", "Device-down alerts = 0 over 10 cycles", not any(a.get("semanticState") == "DOWN" for a in alert_items), str(alert_items))
                not_run.append("AVL10_CTRL_ENABLE_CORROBORATOR: live Stage B")
            elif test_id == "POC-AVL-12":
                distinct = set(states.values())
                _record(assertions, "AVL12_A_FIVE_DISTINCT", "Five distinct outcomes returned by the API with evidence lists", len(distinct) >= 5, str(sorted(distinct)))
                _record(assertions, "AVL12_B_LABELS", "UP / SNMP-degraded / ICMP-unavailable / UNKNOWN / DOWN labelling", states.get("core-sw-01") == "UP" and states.get("branch-sw-02") == "DOWN", str(states))
            elif test_id == "POC-AVL-13H":
                _record(assertions, "AVL13H_A_NO_SPURIOUS_DOWN", "DOWN withheld under shared-domain uncertainty", states.get("core-sw-01") != "DOWN" and states.get("branch-sw-02") != "DOWN", str(states))
                _record(assertions, "AVL13H_B_DOMAIN_VISIBLE", "uncertainty withholds DOWN and is visible", "MONITORING_DEGRADED" in states.values() or "UNKNOWN" in states.values(), str(states))
                not_run.append("AVL13H_LIVE_GUARD_FAULTS: Stage B fault GO + poc-lab guard only")

        else:
            if test_id == "POC-ALR-04":
                items = (alerts.get("body") or {}).get("items") or []
                matching = [a for a in items if "wan-rtr-01" in str(a.get("entityName", ""))]
                a0 = matching[0] if matching else {}
                _record(assertions, "ALR04_A_ACK_STATE", "State ACKNOWLEDGED", a0.get("lifecycleState") == "ACKNOWLEDGED", str(a0.get("lifecycleState")))
                _record(assertions, "ALR04_B_WHO_WHEN", "Acknowledging user and timestamp stored", bool(a0.get("acknowledgedBy")) and bool(a0.get("acknowledgedAt")), str(a0))
                _record(assertions, "ALR04_C_AUDIT", "Audit entry exists", bool(a0.get("auditEntryId")), str(a0.get("auditEntryId")))
                _record(assertions, "ALR04_D_NO_DUP_WHILE_BREACHING", "Alert not duplicated while still breaching", len(matching) == 1, str(len(matching)))
                not_run.append("ALR04_CTRL_READONLY_CANNOT_ACK: see SEC-03 live")
                not_run.append("ALR04_LIVE_UI_PLAYWRIGHT: Stage B + #466 live browser")
            else:
                outcome, msg = verify_alert_lifecycle_case(test_id, alerts)
                _record(
                    assertions,
                    f"{test_id}_CORE_PREDICATE",
                    "run_poc_b.verify_alert_lifecycle_case oracle adapter (session-ready for #467 live)",
                    outcome == "PASS",
                    f"outcome={outcome} msg={msg}",
                )
                items = (alerts.get("body") or {}).get("items") or []
                matching = [a for a in items if "wan-rtr-01" in str(a.get("entityName", ""))]
                if test_id == "POC-ALR-01":
                    a0 = matching[0] if matching else {}
                    _record(assertions, "ALR01_A_CONTEXT", "Device D02, interface, value (85% +/- P-06), threshold 80% and severity are correct",
                            a0.get("value") == 85.0 and a0.get("threshold") == 80.0 and a0.get("severity") == "MAJOR" and a0.get("interface"),
                            str(a0))
                    _record(assertions, "ALR01_B_COUNT_1", "Alert count for the condition = 1", len(matching) == 1, str(len(matching)))
                    not_run.append("ALR01_LIVE_P09_TIMING: licensed SNMP polling + Stage B")
                elif test_id == "POC-ALR-02":
                    _record(assertions, "ALR02_A_ZERO_MATCHING", "Alerts raised = 0 over 10 cycles", len(matching) == 0, str(matching))
                    not_run.append("ALR02_CTRL_RAISE_TO_81: live simulator")
                elif test_id == "POC-ALR-03":
                    occ = max((int(a.get("occurrenceCount", 1)) for a in matching), default=0)
                    _record(assertions, "ALR03_A_DEDUP", "Active alerts for the condition = 1; occurrence count updates", len(matching) == 1 and occ >= 2, f"n={len(matching)} occ={occ}")
                elif test_id == "POC-ALR-05":
                    a0 = matching[0] if matching else {}
                    _record(assertions, "ALR05_A_CLEARED_TS", "then CLEARED with a cleared timestamp; history keeps acknowledgement",
                            a0.get("lifecycleState") in ("CLEARED", "RESOLVED") and a0.get("resolvedAt") and a0.get("acknowledgedAt"),
                            str(a0))
                    not_run.append("ALR05_CTRL_ONE_CYCLE_BELOW_THEN_ABOVE: live P-10 timing")

        # Shared live gates always NOT_RUN in Stage A
        not_run.append("PARENT_LIVE_LAB: Stage B GO + ENGINEERING_TRUST licence/entity admission (route B2)")
        result["collectorOutcome"] = "PASS"
    except AssertionError as exc:
        result["collectorOutcome"] = "FAIL"
        result["error"] = str(exc)
    except Exception as exc:  # noqa: BLE001 — collector must fail closed
        result["collectorOutcome"] = "FAIL"
        result["error"] = f"BLOCKED/ERROR: {exc}"

    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Offline AVL/ALR fixture collectors (live OFF)")
    parser.add_argument("--test-id", required=True, choices=CASE_IDS)
    parser.add_argument("--fixture-variant", default="positive", choices=["positive", "empty", "wrong"])
    parser.add_argument("--out-dir", default=".")
    parser.add_argument("--self-check", action="store_true")
    args = parser.parse_args()

    if args.self_check:
        print(json.dumps({
            "status": "OK",
            "liveEnabled": LIVE_ENABLED,
            "cases": CASE_IDS,
            "parentOutcome": PARENT_OUTCOME,
            "sessionDependency": "#467 admitted_session for live only",
        }))
        return 0

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    result = evaluate_case(args.test_id, args.fixture_variant)
    (out_dir / "avl_alr_result.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    (out_dir / "assertions.json").write_text(json.dumps(result["assertions"], indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))
    return 0 if result["collectorOutcome"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
