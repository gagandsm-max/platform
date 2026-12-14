"""Container-only partial SEC03 plans/assertions, no network/executor/receipt.

Exact403 is necessary for the frozen test, but never sufficient RBAC proof.
Literal delete, UI controls and server deny provenance remain blocked/unverified.
"""
import re
from uuid import UUID


class Blocked(RuntimeError):
    pass


def identity(value):
    try:
        if not isinstance(value, str) or str(UUID(value)) != value:
            raise ValueError()
        return value
    except (ValueError, TypeError, AttributeError):
        raise Blocked("canonical scoped UUID required") from None


def marker(run, suffix):
    if not isinstance(run, str) or not re.fullmatch("[a-z0-9][a-z0-9-]{0,39}", run):
        raise Blocked("bounded synthetic run marker required")
    return "poc-sec03-" + run + "-" + suffix


def entity_path(tenant, entity=None):
    path = "/api/v1/tenants/" + identity(tenant) + "/entities"
    return path + "/" + identity(entity) if entity is not None else path


def create_requests(tenant, administrator_subject, run):
    actor = identity(administrator_subject)
    return [{"role": role, "method": "POST", "path": entity_path(tenant), "expected_status": code,
             "body": {"entityType": "NETWORK_DEVICE", "displayName": marker(run, suffix),
                      "description": "synthetic SEC03 fixture", "lifecycleState": "DISCOVERED",
                      "createdBy": actor}}
            for role, suffix, code in (("administrator", "created", 201), ("read-only", "denied-create", 403))]


def edit_requests(tenant, entity, run):
    return [{"role": role, "method": "PUT", "path": entity_path(tenant, entity), "expected_status": code,
             "body": {"displayName": marker(run, suffix)}}
            for role, suffix, code in (("administrator", "edited", 200), ("read-only", "denied-edit", 403))]


def alert_before(before):
    if not isinstance(before, dict):
        raise Blocked("actual open alert snapshot required")
    for field in ("alertId", "entityId", "policyId"):
        identity(before.get(field))
    if (before.get("lifecycleState") not in ("NEW", "ASSIGNED")
            or type(before.get("version")) is not int or before["version"] < 1
            or type(before.get("occurrenceCount")) is not int or before["occurrenceCount"] < 1):
        raise Blocked("fresh unacknowledged scoped alert required")


def ack_requests(tenant, before, run):
    alert_before(before)
    path = "/api/v1/tenants/" + identity(tenant) + "/alerts/" + before["alertId"] + ":acknowledge"
    return [{"role": role, "method": "POST", "path": path, "expected_status": code,
             "body": {"expectedVersion": before["version"], "note": marker(run, "ack")}}
            for role, code in (("read-only", 403), ("administrator", 200))]


def entity_matches(value, tenant, entity, expected):
    if not isinstance(value, dict):
        raise Blocked("actual scoped entity readback required")
    if value.get("tenantId") != identity(tenant) or value.get("entityId") != identity(entity):
        raise Blocked("entity readback identity mismatch")
    if any(value.get(field) != wanted for field, wanted in expected.items()):
        raise Blocked("entity mutation not reflected in readback")


def assess_created(tenant, expected, response_status, response, get_status, readback):
    if (not isinstance(expected, dict) or set(expected) != {"entityType", "displayName", "description", "lifecycleState", "createdBy"}
            or expected.get("entityType") != "NETWORK_DEVICE" or expected.get("lifecycleState") != "DISCOVERED"
            or not isinstance(expected.get("displayName"), str) or not expected["displayName"].startswith("poc-sec03-")):
        raise Blocked("exact prepared create request required")
    identity(expected.get("createdBy"))
    if response_status != 201 or get_status != 200 or not isinstance(response, dict):
        raise Blocked("actual creation and GET positive required")
    entity = identity(response.get("entityId"))
    entity_matches(response, tenant, entity, expected)
    entity_matches(readback, tenant, entity, expected)
    return {"created_readback_matches": True}


def assess_edited(tenant, entity, before, expected, response_status, response, get_status, readback):
    entity_matches(before, tenant, entity, {})
    if (not isinstance(expected, dict) or not expected or all(before.get(k) == v for k, v in expected.items())
            or response_status != 200 or get_status != 200):
        raise Blocked("changed edit and successful GET required")
    entity_matches(response, tenant, entity, expected)
    entity_matches(readback, tenant, entity, expected)
    return {"edited_readback_matches": True}


def assess_acknowledged(before, response_status, response, get_status, readback, old_events, events,
                        administrator_subject, run):
    alert_before(before)
    actor = identity(administrator_subject)
    if response_status != 200 or get_status != 200:
        raise Blocked("actual acknowledge and GET positive required")
    for actual in (response, readback):
        if (not isinstance(actual, dict) or actual.get("lifecycleState") != "ACKNOWLEDGED"
                or type(actual.get("version")) is not int or actual["version"] != before["version"] + 1
                or any(actual.get(k) != before[k] for k in ("alertId", "entityId", "policyId", "occurrenceCount"))):
            raise Blocked("new acknowledged version/readback required")
    if (not isinstance(old_events, list) or not isinstance(events, list)
            or len(old_events) > 500 or len(events) > 500):
        raise Blocked("bounded actual alert events required")
    for row in old_events + events:
        if not isinstance(row, dict) or type(row.get("seq")) is not int or row["seq"] < 1:
            raise Blocked("invalid alert event capture")
    previous_seq = max((row["seq"] for row in old_events), default=0)
    if (len({row["seq"] for row in old_events}) != len(old_events)
            or len({row["seq"] for row in events}) != len(events)
            or sorted([row for row in events if row["seq"] <= previous_seq], key=lambda row: row["seq"])
            != sorted(old_events, key=lambda row: row["seq"])):
        raise Blocked("prior event history must be retained unchanged")
    added = [row for row in events if row["seq"] > previous_seq]
    if (len(added) != 1 or added[0]["seq"] != previous_seq + 1
            or added[0].get("fromState") != before["lifecycleState"]
            or added[0].get("toState") != "ACKNOWLEDGED" or added[0].get("actorId") != actor
            or added[0].get("reason") != marker(run, "ack")):
        raise Blocked("new actor-scoped acknowledge event required")
    return {"ack_readback_and_event_match": True}


def assess_denied_status(status, before, after):
    if status != 403 or not isinstance(before, dict) or not before or before != after:
        raise Blocked("frozen403 and unchanged scoped state required")
    # A CSRF403 can satisfy this necessary HTTP check. It cannot earn RBAC credit:
    # correlated server permission-deny evidence has no capture adapter yet.
    return {"frozen_http403_observed": True, "scoped_state_unchanged": True,
            "rbac_permission_denial": "UNVERIFIED"}


def preparation_status():
    return {"prepared_operations": ["create", "edit", "acknowledge"],
            "live_adapter": False, "parent_case_outcome": "BLOCKED", "literal_delete": "BLOCKED",
            "retire_variant": "PROPOSAL_ONLY", "ui_controls": "NOT_RUN",
            "rbac_permission_denial": "UNVERIFIED"}
