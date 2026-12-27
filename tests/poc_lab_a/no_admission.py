"""Pure capture adapters: no sockets, executor, mutations, receipts or PASS rows.

Inputs must later come from an admitted host-controller / container transport.
These component predicates deliberately cannot establish source/capture custody.
"""
from datetime import datetime
import hashlib
import json
import math
from sec03_preparation import Blocked

# R2 classifications identify licence dependencies, not permission to skip fixture
# admission, authority, UI/DB checks or the ordinary Stage B/runtime gate.
_CAPTURE = {
    "DEP-01": ("deployment", "fresh clone; warm images; no prior lab volumes; inspected isolated effective config"),
    "DEP-02": ("controller460", "healthy/unhealthy/restored real Docker controls; candidate456"),
    "ENR-01": ("sensor_restarts", "candidate463; actual Sensor; two guarded restarts; UI and Core mTLS subject"),
    "ENR-02": ("ingress_denial", "throwaway unknown CA; same-route enrolled Sensor positive; Core rejection log"),
    "ENR-03": ("ingress_denial", "actually expired lab certificate; same-route valid positive; rejection log"),
    "ENR-04": ("ingress_denial", "valid unenrolled identity; minimal valid upload; enrolled persisted positive"),
    "SEC-01": ("transport461", "TLS1.2+ positive; old-version server alert; no plaintext/port80; loopback publications"),
    "SEC-02": ("anonymous_routes", "four real same-route authenticated controls; denied protected-state snapshots"),
    "SEC-05": ("controller460", "effective env/config and actual env file; no secret values in evidence"),
    "SEC-06": ("declaration", "actual dev-bootstrap flag/mechanism; explicit Founder acknowledgement at FOUNDER"),
    "DSC-01": ("discovery", "empty baseline; all10 simulator identities; readable real capacity counter"),
    "DSC-02": ("discovery", "DSC01; two reruns; simulator name change; post-approval dedupe not waived"),
    "DSC-03": ("scope", "responding excluded device; widening scope finds that device"),
    "PRV-05": ("duplicate", "D01 already monitored (not waived by N classification); hostname/IP attempts and UI messages"),
    "SNM-14": ("component452", "frozen candidate includes452; five injectable time-delta cases with reasons and arithmetic"),
    "OSS-01": ("pending_scan", "exact candidate Syft SBOM/catalogue comparison and fake-dependency negative control"),
    "OSS-02": ("pending_scan", "pinned Trivy licence/CVE scan, known-vulnerable image positive; Founder licence decisions"),
    "GRD-01": ("pending_regression", "full Java/Go/UI counts plus assertion/test-change review on exact candidate"),
    "GRD-02": ("pending_independent_integrity", "authoritative receipt schema, all counted rows and three recomputed digests; independent VERIFY"),
    "GRD-03": ("pending_scan", "candidate secret scan and planted fake-token detection; no real secrets in evidence"),
}


def preparation():
    return [{"id": "POC-" + case, "licence_classification": "A_INGRESS_ONLY" if case in {"ENR-02", "ENR-03", "ENR-04"} else "N",
             "capture_adapter": adapter, "precondition": condition, "live_adapter": False,
             "product_outcome": "NOT_RUN", "runtime_binding": "BLOCKED_PENDING_REVIEWED_CONTROLLER_INTEGRATION"}
            for case, (adapter, condition) in _CAPTURE.items()]


def observed(**data):
    return {"component_assertions_satisfied": True, "parent_case_outcome": "NOT_RUN",
            "capture_custody": "NOT_ESTABLISHED_BY_PURE_ASSERTION", **data}


def finite_seconds(value, maximum):
    if type(value) not in (int, float) or not math.isfinite(value) or not 0 <= value <= maximum:
        raise Blocked("finite nonnegative elapsed time within the frozen bound required")


def timestamp(value):
    try:
        if not isinstance(value, str) or not value.endswith("Z"):
            raise ValueError()
        return datetime.fromisoformat(value[:-1] + "+00:00")
    except (ValueError, TypeError):
        raise Blocked("actual UTC timestamp required") from None


def unchanged(before, after, tables):
    for state in (before, after):
        if (not isinstance(state, dict) or set(state) != set(tables)
                or not any(state.values()) or any(not isinstance(v, list) for v in state.values())):
            raise Blocked("complete protected snapshots including existing positive fixture required")
    try:
        raw = [json.dumps(s, sort_keys=True, separators=(",", ":"), allow_nan=False).encode() for s in (before, after)]
    except (ValueError, TypeError):
        raise Blocked("canonical protected snapshots required") from None
    if raw[0] != raw[1]:
        raise Blocked("protected state changed")
    return hashlib.sha256(raw[0]).hexdigest()


def assess_deployment(rows, command_exit, elapsed_seconds):
    finite_seconds(elapsed_seconds, 300)
    if type(command_exit) is not int or command_exit != 0 or not isinstance(rows, list):
        raise Blocked("successful actual compose status required")
    if any(not isinstance(r, dict) or not r.get("Service") for r in rows):
        raise Blocked("named status objects required")
    by = {r["Service"]: r for r in rows}
    if len(by) != len(rows):
        raise Blocked("duplicate service status")
    required = {"postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net"}
    if any(by.get(s, {}).get("Health") != "healthy" or by[s].get("State") != "running" for s in required):
        raise Blocked("all frozen required services must be exactly healthy/running")
    migrate = by.get("clickhouse-migrate", {})
    if migrate.get("State") != "exited" or type(migrate.get("ExitCode")) is not int or migrate["ExitCode"] != 0:
        raise Blocked("completed-zero ClickHouse migration required")
    if any(r.get("State") == "restarting" or r.get("Health") == "unhealthy"
           or (r.get("State") == "exited" and r.get("ExitCode") != 0) for r in rows):
        raise Blocked("unhealthy/restarting/nonzero-exited service exists")
    return observed(elapsed_seconds=elapsed_seconds, missing_controls=["fresh_candidate_and_volume_proof", "config_isolation", "cold_cache_record", "missing_service_negative"])


def assess_sensor_restarts(snapshots, observed_utc, tenant, sensor):
    if not isinstance(snapshots, list) or len(snapshots) != 3 or len(observed_utc) != 3:
        raise Blocked("initial plus two post-restart API captures required")
    previous = None
    for rows, now in zip(snapshots, observed_utc):
        if not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], dict):
            raise Blocked("one enrolled record for the scoped Sensor required after every restart")
        row = rows[0]
        if row.get("tenantId") != tenant or row.get("sensorId") != sensor or row.get("status") != "ACTIVE" or row.get("livenessStatus") != "ONLINE":
            raise Blocked("scoped ACTIVE Sensor with live contact required")
        seen = timestamp(row.get("lastSeenAt"))
        age = (timestamp(now) - seen).total_seconds()
        if not 0 <= age <= 60 or (previous is not None and seen <= previous):
            raise Blocked("fresh strictly newer server contact required after each restart")
        previous = seen
    return observed(missing_controls=["guarded_restart_commands", "start_to_enrolled_60s", "UI_screenshot", "Core_mTLS_subject_log"])


def assess_ingress_denial(*, test_id, denial, positive, denial_route, positive_route,
                          before, after, persisted_for_rejected_identity):
    if test_id not in {"POC-ENR-02", "POC-ENR-03", "POC-ENR-04"}:
        raise Blocked("named ingress-only case required")
    if denial_route != "/api/v1/telemetry" or positive_route != denial_route:
        raise Blocked("positive and negative must use the actual same Sensor upload route")
    if not isinstance(positive, dict) or type(positive.get("status")) is not int or positive["status"] != 200:
        raise Blocked("valid enrolled same-route positive upload required")
    peer_alert = {"POC-ENR-02": "TLSV1_ALERT_UNKNOWN_CA",
                  "POC-ENR-03": "SSLV3_ALERT_CERTIFICATE_EXPIRED"}.get(test_id)
    http_denied = (isinstance(denial, dict) and type(denial.get("status")) is int
                   and denial["status"] in (401, 403))
    tls_denied = (isinstance(denial, dict) and peer_alert is not None
                  and set(denial) == {"tls_server_alert"} and denial["tls_server_alert"] == peer_alert)
    if not (http_denied or tls_denied):
        # Structured alerts are emitted only by the contained461 transport. Raw
        # local exception strings, generic TLS failure and404 are not proof.
        raise Blocked("actual401/403 or exact case-appropriate peer certificate alert required")
    if type(persisted_for_rejected_identity) is not int or persisted_for_rejected_identity != 0:
        raise Blocked("zero persisted records for rejected identity required")
    digest = unchanged(before, after, ("entities", "sensors", "observations"))
    return observed(protected_state_sha256=digest,
                    missing_controls=["certificate_issuer_expiry_identity_proof", "Core_rejection_log", "positive_upload_persisted", "database_query_custody"])


def assess_anonymous_routes(routes, before, after):
    expected = {"device-list": 200, "device-create": 201, "alert-list": 200, "sensor-list": 200}
    if not isinstance(routes, list) or len(routes) != 4 or any(not isinstance(r, dict) for r in routes):
        raise Blocked("four route pairs required")
    if {r.get("name") for r in routes} != set(expected):
        raise Blocked("exact representative route set required")
    for row in routes:
        if (type(row.get("anonymous_status")) is not int or row["anonymous_status"] not in (401, 403)
                or row.get("authenticated_status") != expected[row["name"]]):
            raise Blocked("each same-route authenticated positive and anonymous denial required;404 needs explicit contract evidence")
    digest = unchanged(before, after, ("entities", "alerts", "sensors"))
    return observed(protected_state_sha256=digest, missing_controls=["actual_route_and_session_provenance", "authenticated_create_persistence"])


def estate(rows):
    if not isinstance(rows, list) or len(rows) != 10:
        raise Blocked("exact10-device capture required")
    required = ("id", "managementIp", "sysName", "sysObjectID")
    if any(not isinstance(r, dict) or any(not isinstance(r.get(k), str) or not r[k] for k in required) for r in rows):
        raise Blocked("normalised candidate ID/address/sysName/sysObjectID required")
    if len({r["id"] for r in rows}) != 10 or len({r["managementIp"] for r in rows}) != 10:
        raise Blocked("duplicate candidate IDs or management addresses")
    return {r["managementIp"]: r for r in rows}


def assess_discovery(test_id, expected, baseline, *, elapsed_seconds=None, monitored_ids=None,
                     capacity_before=None, capacity_after=None, reruns=None):
    oracle, first = estate(expected), estate(baseline)
    if set(first) != set(oracle) or any(any(first[ip][k] != oracle[ip][k] for k in ("sysName", "sysObjectID")) for ip in first):
        raise Blocked("discovery differs from exact Lab identity oracle")
    if test_id == "POC-DSC-01":
        finite_seconds(elapsed_seconds, 300)
        if monitored_ids != [] or not isinstance(capacity_before, dict) or not capacity_before or capacity_before != capacity_after:
            raise Blocked("no monitored candidates and unchanged real readable capacity counter required")
        return observed(missing_controls=["initial_empty_baseline", "no_device_address_negative", "capacity_query_provenance"])
    if test_id != "POC-DSC-02" or not isinstance(reruns, list) or len(reruns) != 2:
        raise Blocked("two actual rerun captures required")
    for rows in reruns:
        now = estate(rows)
        if set(now) != set(first) or any(now[ip]["id"] != first[ip]["id"] for ip in first):
            raise Blocked("rerun changed canonical candidate set/IDs")
    return observed(missing_controls=["simulator_sysName_change_same_identity", "post_approval_dedupe"])


def assess_scope(excluded_ip, narrow_candidates, narrow_inventory, widened_candidates):
    if not isinstance(excluded_ip, str) or not excluded_ip:
        raise Blocked("responding excluded target required")
    for rows in (narrow_candidates, narrow_inventory, widened_candidates):
        if not isinstance(rows, list) or any(not isinstance(r, dict) or not r.get("managementIp") for r in rows):
            raise Blocked("complete normalised candidate/inventory captures required")
    if (any(r["managementIp"] == excluded_ip for r in narrow_candidates + narrow_inventory)
            or sum(r["managementIp"] == excluded_ip for r in widened_candidates) != 1):
        raise Blocked("excluded target must remain absent until a widened-scope positive finds it")
    return observed(missing_controls=["actual_discovery_scope_and_responding_device_capture"])


def assess_duplicate(d01_ip, before, repeated, different_ip_positive):
    def by_ip(rows):
        if not isinstance(rows, list) or not rows or any(not isinstance(r, dict) or not r.get("id") or not r.get("managementIp") for r in rows):
            raise Blocked("complete nonempty normalised inventory required")
        if len({r["id"] for r in rows}) != len(rows) or len({r["managementIp"] for r in rows}) != len(rows):
            raise Blocked("duplicate inventory identity/address")
        return {r["managementIp"]: r["id"] for r in rows}
    old = by_ip(before)
    if d01_ip not in old or not isinstance(repeated, list) or len(repeated) != 2:
        raise Blocked("existing D01 and IP/hostname duplicate attempts required")
    if any(by_ip(rows) != old for rows in repeated):
        raise Blocked("duplicate attempt changed inventory")
    new = by_ip(different_ip_positive)
    if len(new) != len(old) + 1 or any(new.get(ip) != ident for ip, ident in old.items()):
        raise Blocked("different-IP positive must add exactly one distinct inventory identity")
    return observed(missing_controls=["D01_preexisting_MONITORED", "hostname_resolution", "UI_error_or_merge_messages", "actual_attempt_responses"])


def assess_bootstrap_declaration(effective_flag, mechanism):
    if type(effective_flag) is not bool or mechanism not in {"DEV_BOOTSTRAP", "GOVERNED_ENROLLMENT"}:
        raise Blocked("actual boolean effective flag and observed mechanism required")
    if effective_flag != (mechanism == "DEV_BOOTSTRAP"):
        raise Blocked("enrollment mechanism conflicts with effective configuration")
    return observed(dev_bootstrap_enabled=effective_flag, mechanism=mechanism,
                    missing_controls=["effective_environment_origin", "explicit_FOUNDER_stage_acknowledgement"])
