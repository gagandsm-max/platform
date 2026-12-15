#!/usr/bin/env python3
"""
Offline fixture-only collectors for POC-AVL-02A..POC-AVL-02H (Wave 3 batch ingestion).

Stage A contract:
- Live execution is hard-OFF (any attempt to pass live=True or set live env vars fails closed).
- Never starts/stops Docker Compose, opens DB/Kafka/CH/UI sockets, reads secrets, or creates
  licensing grants/keys/trust rows.
- Every parent outcome remains NOT_RUN (class A; external Stage B + licensed entity admission
  / sensor_allowed_entity / real Sensor spool / PG / Kafka / CH / fault prerequisites).

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from run_poc_b import verify_batch_ingestion_case  # noqa: E402

WORKBOOK_SHA256 = "c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6"
LIVE_ENABLED = False
ORACLES_PATH = Path(__file__).resolve().parent / "avl02_oracles.json"

AVL02_CASE_IDS: Tuple[str, ...] = (
    "POC-AVL-02A",
    "POC-AVL-02B",
    "POC-AVL-02C",
    "POC-AVL-02D",
    "POC-AVL-02E",
    "POC-AVL-02F",
    "POC-AVL-02G",
    "POC-AVL-02H",
)

_STREAM_RE = re.compile(r"^stream-[0-9a-f]{32}$")
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_BATCH_KEYS = {
    "schemaVersion",
    "sensorId",
    "bootEpoch",
    "batchId",
    "firstSequence",
    "lastSequence",
    "checksum",
    "records",
}
_ACK_KEYS = {"status", "accepted_through_sequence", "sensor_identity"}

_FIXED_TENANT_ID = "11111111-1111-4111-8111-111111111111"
_FIXED_ENTITY_1 = "22222222-2222-4222-8222-222222222222"
_FIXED_ENTITY_2 = "33333333-3333-4333-8333-333333333333"
_FIXED_REVOKED_ENTITY = "44444444-4444-4444-8444-444444444444"
_FIXED_SENSOR_ID = "sensor-net-01"
_FIXED_STREAM_ID = "stream-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
_FIXED_TS = "2026-10-11T14:00:00Z"


class LiveExecutionBlockedError(RuntimeError):
    """Raised when live mode is requested in Stage A offline collectors."""


def _guard_offline(live: bool = False) -> None:
    if live or LIVE_ENABLED or os.environ.get("POC_LIVE", "").strip().upper() in ("1", "TRUE", "ON", "YES"):
        raise LiveExecutionBlockedError("LIVE MODE FORBIDDEN IN STAGE A: offline fixtures only")


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _make_envelope(
    *,
    batch_id: str,
    record_type: str,
    entity_id: str,
    protocol: str,
    protocol_version: str,
    operation: str,
    protocol_payload: Dict[str, Any],
) -> bytes:
    env = {
        "schemaVersion": 1,
        "batchId": batch_id,
        "recordType": record_type,
        "collectedAt": _FIXED_TS,
        "sensorId": _FIXED_SENSOR_ID,
        "tenantId": _FIXED_TENANT_ID,
        "entityId": entity_id,
        "job": {
            "jobId": f"{protocol.lower()}-job-1",
            "assignmentKey": f"{protocol.lower()}-assign-1",
            "assignmentVersion": 1,
            "attempt": 1,
        },
        "protocol": protocol,
        "protocolVersion": protocol_version,
        "operation": operation,
        "status": "COLLECTED",
        "quality": "GOOD",
        "protocolSchemaVersion": 1,
        "protocolPayload": protocol_payload,
    }
    return json.dumps(env, separators=(",", ":")).encode("utf-8")


def _icmp_payload(target_ip: str = "192.0.2.10") -> Dict[str, Any]:
    return {
        "schemaVersion": 1,
        "target": target_ip,
        "ipVersion": 4,
        "source": "SENSOR_PING_SOCKET",
        "startedAt": "2026-10-11T13:59:59.900Z",
        "completedAt": _FIXED_TS,
        "requestedSamples": 2,
        "received": 2,
        "packetLossPct": 0.0,
        "minRttMicros": 120,
        "avgRttMicros": 150,
        "maxRttMicros": 180,
        "samples": [
            {"sequence": 1, "success": True, "rttMicros": 120},
            {"sequence": 2, "success": True, "rttMicros": 180},
        ],
    }


def _snmp_payload(unsigned_value: int = 12345) -> Dict[str, Any]:
    return {
        "schemaVersion": 1,
        "version": "2c",
        "operation": "GET",
        "collectedAt": _FIXED_TS,
        "observations": [
            {
                "oid": ".1.3.6.1.2.1.1.3.0",
                "sourceOid": ".1.3.6.1.2.1.1.3.0",
                "berType": 66,
                "berTypeName": "Gauge32",
                "collectedAt": _FIXED_TS,
                "quality": "GOOD",
                "status": "VALUE",
                "value": {"kind": "UNSIGNED", "unsigned": unsigned_value},
            }
        ],
    }


def _make_spool_record(sequence: int, record_type: str, payload_bytes: bytes, *, corrupt_base64: bool = False) -> Dict[str, Any]:
    payload_sha = _sha256_hex(payload_bytes)
    payload_text = "!!!not-valid-base64!!!" if corrupt_base64 else base64.b64encode(payload_bytes).decode("ascii")
    return {
        "schemaVersion": 1,
        "sequence": sequence,
        "id": f"rec-{sequence:020d}-{payload_sha[:16]}",
        "class": "METRIC",
        "type": record_type,
        "createdAt": _FIXED_TS,
        "contentLength": len(payload_bytes),
        "checksum": payload_sha,
        "payload": payload_text,
    }


def _make_wire_batch(batch_id: str, first_seq: int, records: List[Dict[str, Any]]) -> Dict[str, Any]:
    encoded_records = [json.dumps(r, separators=(",", ":")).encode("utf-8") for r in records]
    checksum = hashlib.sha256(b"".join(encoded_records)).hexdigest()
    return {
        "schemaVersion": 1,
        "sensorId": _FIXED_SENSOR_ID,
        "bootEpoch": _FIXED_STREAM_ID,
        "batchId": batch_id,
        "firstSequence": first_seq,
        "lastSequence": first_seq + len(records) - 1 if records else first_seq,
        "checksum": checksum,
        "records": records,
    }


def validate_wire_batch(batch: Any) -> List[str]:
    """Validate TelemetryBatchRequest against schemas/edge/sensor-telemetry-batch.schema.json."""
    errors: List[str] = []
    if not isinstance(batch, dict):
        return ["batch must be a JSON object"]
    extra = set(batch.keys()) - _BATCH_KEYS
    missing = _BATCH_KEYS - set(batch.keys())
    if missing:
        errors.append(f"missing required batch keys: {sorted(missing)}")
    if extra:
        errors.append(f"unexpected batch keys (additionalProperties=false): {sorted(extra)}")
    if batch.get("schemaVersion") != 1:
        errors.append("schemaVersion must equal 1")
    if not isinstance(batch.get("sensorId"), str) or not batch["sensorId"].strip():
        errors.append("sensorId must be a non-empty string")
    if not isinstance(batch.get("bootEpoch"), str) or not _STREAM_RE.match(batch["bootEpoch"]):
        errors.append("bootEpoch must match ^stream-[0-9a-f]{32}$")
    if not isinstance(batch.get("batchId"), str) or not batch["batchId"].strip():
        errors.append("batchId must be a non-empty string")

    first_seq = batch.get("firstSequence")
    last_seq = batch.get("lastSequence")
    if not isinstance(first_seq, int) or isinstance(first_seq, bool) or first_seq < 1:
        errors.append("firstSequence must be an integer >= 1")
    if not isinstance(last_seq, int) or isinstance(last_seq, bool) or (isinstance(first_seq, int) and last_seq < first_seq):
        errors.append("lastSequence must be >= firstSequence")

    records = batch.get("records")
    if not isinstance(records, list) or not (1 <= len(records) <= 1000):
        errors.append("records must contain 1..1000 items")
        return errors

    if isinstance(first_seq, int) and isinstance(last_seq, int):
        expected_seqs = list(range(first_seq, last_seq + 1))
        actual_seqs = [r.get("sequence") if isinstance(r, dict) else None for r in records]
        if actual_seqs != expected_seqs:
            errors.append(f"record sequence mismatch: got {actual_seqs}, expected {expected_seqs}")

    computed_checksum = hashlib.sha256(
        b"".join(json.dumps(r, separators=(",", ":")).encode("utf-8") for r in records)
    ).hexdigest()
    checksum = batch.get("checksum")
    if not isinstance(checksum, str) or not _SHA256_RE.match(checksum) or checksum != computed_checksum:
        errors.append(f"checksum mismatch: got {checksum!r}, expected {computed_checksum!r}")

    return errors


def validate_wire_ack(batch: Dict[str, Any], ack: Any) -> List[str]:
    """Validate TelemetryAckResponse against schemas/edge/sensor-telemetry-ack.schema.json."""
    errors: List[str] = []
    if not isinstance(ack, dict):
        return ["ack must be a JSON object"]
    extra = set(ack.keys()) - _ACK_KEYS
    missing = _ACK_KEYS - set(ack.keys())
    if missing:
        errors.append(f"missing required ack keys: {sorted(missing)}")
    if extra:
        errors.append(f"unexpected ack keys (additionalProperties=false): {sorted(extra)}")
    if ack.get("status") != "ACCEPTED":
        errors.append(f"ack.status must be 'ACCEPTED', got {ack.get('status')!r}")
    if ack.get("accepted_through_sequence") != batch.get("lastSequence"):
        errors.append(
            f"ack.accepted_through_sequence={ack.get('accepted_through_sequence')!r} != batch.lastSequence={batch.get('lastSequence')!r}"
        )
    if ack.get("sensor_identity") != batch.get("sensorId"):
        errors.append(
            f"ack.sensor_identity={ack.get('sensor_identity')!r} != batch.sensorId={batch.get('sensorId')!r}"
        )
    return errors


def _missing_controls_for(test_id: str) -> Tuple[List[str], List[str]]:
    base_missing = [
        "Stage B GO + licensed Route B2 entity admission (platform.sensor_allowed_entity + Core polling lease)",
        "Real Sensor DiskSpool + live PostgreSQL watermark/Kafka transaction/ClickHouse store state",
    ]
    base_lab = [
        "Authorized tenant/sensor mTLS identity and platform.sensor_allowed_entity rows for test devices",
        "Exact PostgreSQL watermark row before/after, Kafka transaction log, and ClickHouse canonical read counts",
    ]
    extra_missing = {
        "POC-AVL-02A": [
            "Typed Core ICMP ingestion support on main (Issue #218: IngestionValidator rejects icmp_observation_v1 today)",
        ],
        "POC-AVL-02C": [
            "Typed Core ICMP+SNMP mixed-batch acceptance on main (Issue #218)",
        ],
        "POC-AVL-02E": [
            "Isolated poc-lab L3 fault injection: pause PostgreSQL or stop Kafka for 20s and restore within P-31 (300s)",
        ],
        "POC-AVL-02F": [
            "Isolated poc-lab permanent-rejection Cases 1 & 2, Sensor self-health output, and Master/Founder decision on whether an authorized Sensor-telemetry terminal clearance path exists for Case 2",
        ],
        "POC-AVL-02G": [
            "Live Core assignment revocation + reactivation transition preserving Sensor custody across platform.sensor_allowed_entity / §7.1",
        ],
    }
    extra_lab = {
        "POC-AVL-02E": [
            "Isolated poc-lab compose target with resource label and host-ownership guard + 20s fault window + idle fault control",
        ],
        "POC-AVL-02F": [
            "Case 1 correctable auth/compat toggle + Case 2 irreparably invalid batch + 80% storage watermark telemetry",
        ],
        "POC-AVL-02G": [
            "One revoked device assignment and one ACTIVE control device + reactivation control evidence",
        ],
    }
    return base_missing + extra_missing.get(test_id, []), base_lab + extra_lab.get(test_id, [])


def build_avl02_fixture(test_id: str, variant: str = "positive") -> Dict[str, Any]:
    """Construct synthetic offline fixtures without invoking Compose, Docker, network, or Core/Sensor processes."""
    _guard_offline(live=False)
    if test_id not in AVL02_CASE_IDS:
        raise KeyError(f"Unknown AVL-02 test_id: {test_id}")

    if variant == "empty":
        return {"wire_batch": {}, "wire_ack": {}, "empty": True}

    icmp_1 = _make_spool_record(1, "icmp_observation_v1", _make_envelope(
        batch_id="b-avl02-icmp-1", record_type="icmp_observation_v1", entity_id=_FIXED_ENTITY_1,
        protocol="ICMP", protocol_version="4", operation="ECHO", protocol_payload=_icmp_payload("192.0.2.10"),
    ))
    icmp_2 = _make_spool_record(2, "icmp_observation_v1", _make_envelope(
        batch_id="b-avl02-icmp-2", record_type="icmp_observation_v1", entity_id=_FIXED_ENTITY_2,
        protocol="ICMP", protocol_version="4", operation="ECHO", protocol_payload=_icmp_payload("192.0.2.11"),
    ))
    snmp_1 = _make_spool_record(1, "SNMP_OBSERVATION_BATCH", _make_envelope(
        batch_id="b-avl02-snmp-1", record_type="SNMP_OBSERVATION_BATCH", entity_id=_FIXED_ENTITY_1,
        protocol="SNMP", protocol_version="2c", operation="GET", protocol_payload=_snmp_payload(101),
    ))
    snmp_2 = _make_spool_record(2, "SNMP_OBSERVATION_BATCH", _make_envelope(
        batch_id="b-avl02-snmp-2", record_type="SNMP_OBSERVATION_BATCH", entity_id=_FIXED_ENTITY_2,
        protocol="SNMP", protocol_version="2c", operation="GET", protocol_payload=_snmp_payload(202),
    ))

    if test_id == "POC-AVL-02A":
        batch = _make_wire_batch("batch-avl02a", 1, [icmp_1, icmp_2])
        ack = {"status": "ACCEPTED", "accepted_through_sequence": 2, "sensor_identity": _FIXED_SENSOR_ID}
        fx = {
            "wire_batch": batch,
            "wire_ack": ack,
            "http_status": 200,
            "error_codes": [],
            "stages": ["reserve", "kafka_commit", "pg_finalize", "ack"],
            "wm_before": 0,
            "wm_after": 2,
            "persisted_icmp_sequences": {1, 2},
            "persisted_numeric_sequences": set(),
            "ch_visibility_seconds": 4.2,
            "records_lost": 0,
        }
        if variant == "wrong_ack_before_pg":
            fx["stages"] = ["reserve", "ack", "kafka_commit", "pg_finalize"]
        elif variant in ("wrong", "wrong_issue218_rejected"):
            fx["http_status"] = 400
            fx["error_codes"] = ["ERR_UNSUPPORTED_RECORD_TYPE"]
            fx["wm_after"] = 0
            fx["persisted_icmp_sequences"] = set()
        return fx

    if test_id == "POC-AVL-02B":
        batch = _make_wire_batch("batch-avl02b", 1, [snmp_1, snmp_2])
        ack = {"status": "ACCEPTED", "accepted_through_sequence": 2, "sensor_identity": _FIXED_SENSOR_ID}
        fx = {
            "wire_batch": batch,
            "wire_ack": ack,
            "http_status": 200,
            "error_codes": [],
            "stages": ["reserve", "kafka_commit", "pg_finalize", "ack"],
            "wm_before": 0,
            "wm_after": 2,
            "persisted_icmp_sequences": set(),
            "persisted_numeric_sequences": {1, 2},
            "ch_visibility_seconds": 3.5,
            "snmp_regression_suite_passed": True,
            "records_lost": 0,
        }
        if variant == "wrong_wm_mismatch":
            fx["wm_after"] = 1
        elif variant == "wrong":
            fx["http_status"] = 500
            fx["persisted_numeric_sequences"] = set()
        return fx

    if test_id == "POC-AVL-02C":
        snmp_seq2 = _make_spool_record(2, "SNMP_OBSERVATION_BATCH", _make_envelope(
            batch_id="b-avl02-snmp-2", record_type="SNMP_OBSERVATION_BATCH", entity_id=_FIXED_ENTITY_2,
            protocol="SNMP", protocol_version="2c", operation="GET", protocol_payload=_snmp_payload(202),
        ))
        batch = _make_wire_batch("batch-avl02c", 1, [icmp_1, snmp_seq2])
        ack = {"status": "ACCEPTED", "accepted_through_sequence": 2, "sensor_identity": _FIXED_SENSOR_ID}
        fx = {
            "wire_batch": batch,
            "wire_ack": ack,
            "http_status": 200,
            "ack_count": 1,
            "err_unsupported_record_type_count": 0,
            "wm_before": 0,
            "wm_after": 2,
            "submitted_icmp_sequences": {1},
            "submitted_numeric_sequences": {2},
            "persisted_icmp_sequences": {1},
            "persisted_numeric_sequences": {2},
            "records_lost": 0,
        }
        if variant == "wrong_partial_snmp_only":
            fx["persisted_icmp_sequences"] = set()
        elif variant == "wrong":
            fx["http_status"] = 400
            fx["err_unsupported_record_type_count"] = 1
            fx["persisted_icmp_sequences"] = set()
            fx["persisted_numeric_sequences"] = set()
        return fx

    if test_id == "POC-AVL-02D":
        snmp_seq2 = _make_spool_record(2, "SNMP_OBSERVATION_BATCH", _make_envelope(
            batch_id="b-avl02-snmp-2", record_type="SNMP_OBSERVATION_BATCH", entity_id=_FIXED_ENTITY_2,
            protocol="SNMP", protocol_version="2c", operation="GET", protocol_payload=_snmp_payload(202),
        ))
        bad_seq3 = _make_spool_record(3, "icmp_observation_v1", b"{not-json", corrupt_base64=True)
        malformed_batch = _make_wire_batch("batch-avl02d-malformed", 1, [icmp_1, snmp_seq2, bad_seq3])
        clean_control = _make_wire_batch("batch-avl02d-clean", 1, [icmp_1, snmp_seq2])
        followup_batch = _make_wire_batch("batch-avl02d-followup", 1, [icmp_1, snmp_seq2])
        fx = {
            "wire_batch": malformed_batch,
            "http_status": 400,
            "error_code": "ERR_MALFORMED_RECORD_PAYLOAD",
            "wm_before": 0,
            "wm_after": 0,
            "persisted_icmp_sequences": set(),
            "persisted_numeric_sequences": set(),
            "pending_first_sequence": None,
            "spool_depth_before": 2,
            "spool_depth_after": 2,
            "batch_deleted": False,
            "followup_batch": followup_batch,
            "followup_http_status": 200,
            "followup_wm_after": 2,
            "followup_persisted_icmp": {1},
            "followup_persisted_numeric": {2},
            "control_batch": clean_control,
            "control_http_status": 200,
            "control_persisted_icmp": {1},
            "control_persisted_numeric": {2},
        }
        if variant == "wrong_pending_left":
            fx["pending_first_sequence"] = 1
            fx["followup_http_status"] = 409
        elif variant == "wrong_spool_deleted":
            fx["spool_depth_after"] = 1
            fx["batch_deleted"] = True
        elif variant == "wrong_next_batch_blocked":
            fx["followup_http_status"] = 409
            fx["followup_wm_after"] = 0
        elif variant == "wrong":
            fx["persisted_numeric_sequences"] = {2}
            fx["error_code"] = ""
        return fx

    if test_id == "POC-AVL-02E":
        batch = _make_wire_batch("batch-avl02e", 1, [icmp_1, icmp_2])
        fx = {
            "wire_batch": batch,
            "compose_project": "poc-lab",
            "resource_label_verified": True,
            "host_ownership_checked": True,
            "fault_target": "postgres_or_kafka",
            "fault_duration_seconds": 20,
            "during_fault": {
                "http_statuses": [503, 429],
                "error_codes": ["ERR_BATCH_PUBLICATION_IN_PROGRESS"],
                "ack_returned": False,
                "retryable_treated_as_ack": False,
                "spool_deleted": False,
                "wm_before": 0,
                "wm_during": 0,
            },
            "after_recovery": {
                "http_status": 200,
                "sent_sequences": {1, 2},
                "persisted_sequences": {1, 2},
                "duplicate_logical_count": 0,
                "records_lost": 0,
                "p27_integrity_pct": 100.0,
                "p28_silent_loss": 0,
                "drain_seconds": 12.0,
            },
            "idle_fault_control": {
                "uploads_in_flight": 0,
                "watermark_changed": False,
                "state_changed": False,
            },
        }
        if variant == "wrong_429_treated_as_ack":
            fx["during_fault"]["ack_returned"] = True
            fx["during_fault"]["retryable_treated_as_ack"] = True
            fx["during_fault"]["spool_deleted"] = True
        elif variant == "wrong_idle_fault_mutated_state":
            fx["idle_fault_control"]["state_changed"] = True
        elif variant == "wrong":
            fx["after_recovery"]["records_lost"] = 1
            fx["after_recovery"]["p27_integrity_pct"] = 50.0
        return fx

    if test_id == "POC-AVL-02F":
        batch = _make_wire_batch("batch-avl02f", 1, [icmp_1])
        governed = variant == "positive_governed"
        fx = {
            "wire_batch": batch,
            "compose_project": "poc-lab",
            "resource_label_verified": True,
            "host_ownership_checked": True,
            "used_v020_for_sensor": False,
            "used_abandon_outside_allowlist": False,
            "transient_02e_routed_here": False,
            "case1": {
                "rejection_code": "ERR_ENTITY_SCOPE_UNAUTHORIZED",
                "frozen_window_retained": True,
                "wm_before": 0,
                "wm_while_blocked": 0,
                "after_fix_acked": True,
                "later_batches_progressed": True,
                "wm_after_fix": 2,
                "p27_integrity_pct": 100.0,
                "p28_silent_loss": 0,
                "silent_drop_count": 0,
                "invented_terminal_settlement": False,
                "storage_pct_peak": 24.5,
            },
            "case2": {
                "rejection_code": "ERR_MALFORMED_RECORD_PAYLOAD",
                "custody_preserved": True,
                "visible_in_sensor_self_health": True,
                "later_batches_pending_behind_head": True,
                "backlog_measured": True,
                "spool_growth_bytes": 4096,
                "storage_pct_peak": 41.0,
                "watermark_advanced_past_unresolved": False,
                "silent_drop_count": 0,
                "invented_terminal_settlement": False,
                "governed_mechanism_authorized": governed,
                "audit_entry_present": governed,
                "progress_restored": governed,
                "reported_outcome": "PASS" if governed else "BLOCKED",
            },
        }
        if variant == "wrong_v020_reused":
            fx["used_v020_for_sensor"] = True
            fx["case2"]["invented_terminal_settlement"] = True
        elif variant == "wrong_abandon_outside_allowlist":
            fx["used_abandon_outside_allowlist"] = True
        elif variant == "wrong_transient_routed_here":
            fx["transient_02e_routed_here"] = True
        elif variant == "wrong_case2_claimed_pass":
            fx["case2"]["reported_outcome"] = "PASS"
        elif variant == "wrong":
            fx["case1"]["silent_drop_count"] = 1
            fx["case1"]["after_fix_acked"] = False
        return fx

    if test_id == "POC-AVL-02G":
        revoked_rec = _make_spool_record(1, "SNMP_OBSERVATION_BATCH", _make_envelope(
            batch_id="b-avl02g-revoked", record_type="SNMP_OBSERVATION_BATCH", entity_id=_FIXED_REVOKED_ENTITY,
            protocol="SNMP", protocol_version="2c", operation="GET", protocol_payload=_snmp_payload(55),
        ))
        active_rec = _make_spool_record(1, "SNMP_OBSERVATION_BATCH", _make_envelope(
            batch_id="b-avl02g-active", record_type="SNMP_OBSERVATION_BATCH", entity_id=_FIXED_ENTITY_1,
            protocol="SNMP", protocol_version="2c", operation="GET", protocol_payload=_snmp_payload(77),
        ))
        batch = _make_wire_batch("batch-avl02g-revoked", 1, [revoked_rec])
        active_batch = _make_wire_batch("batch-avl02g-active", 1, [active_rec])
        fx = {
            "wire_batch": batch,
            "contract_clause": "Platform_17 §7.1.3 (non-terminal stale/revoked authority) + §7.1.2/7.1.4 + #466 6940d2a0: core/src/main/java/com/platform/core/ingestion/IngestionValidator.java:449-455 (main c73f3fb3: core/src/main/java/com/platform/core/ingestion/IngestionValidator.java:432-438, ERR_ENTITY_SCOPE_UNAUTHORIZED before reserveBatch)",
            "revoked_http_status": 403,
            "revoked_error_code": "ERR_ENTITY_SCOPE_UNAUTHORIZED",
            "disposition": "NON_TERMINAL_REJECTION",
            "unpublished_pending_left": False,
            "spool_deleted": False,
            "revoked_persisted_count": 0,
            "active_batch": active_batch,
            "active_http_status": 200,
            "active_sent_count": 1,
            "active_persisted_count": 1,
            "reactivated_http_status": 200,
            "reactivated_sent_count": 1,
            "reactivated_persisted_count": 1,
        }
        if variant == "wrong_post_revocation_persisted":
            fx["revoked_persisted_count"] = 1
        elif variant == "wrong_terminal_rejection":
            fx["disposition"] = "TERMINALLY_REJECTED"
            fx["spool_deleted"] = True
        elif variant == "wrong":
            fx["active_http_status"] = 403
            fx["active_persisted_count"] = 0
        return fx

    # POC-AVL-02H
    batch = _make_wire_batch("batch-avl02h", 1, [snmp_1])
    ack = {"status": "ACCEPTED", "accepted_through_sequence": 1, "sensor_identity": _FIXED_SENSOR_ID}
    fx = {
        "wire_batch": batch,
        "wire_ack": ack,
        "initial_http_status": 200,
        "replay_http_status": 200,
        "replay_reservation_status": "ALREADY_ACKED",
        "replay_ack": dict(ack),
        "conflict_http_status": 409,
        "conflict_error_code": "ERR_IDEMPOTENCY_CONFLICT",
        "canonical_expected_count": 1,
        "canonical_observed_count": 1,
        "canonical_duplicate_count": 0,
        "p27_integrity_pct": 100.0,
    }
    if variant == "wrong_conflict_accepted":
        fx["conflict_http_status"] = 200
        fx["conflict_error_code"] = ""
    elif variant == "wrong_duplicate_created":
        fx["canonical_observed_count"] = 2
        fx["canonical_duplicate_count"] = 1
    elif variant == "wrong":
        fx["replay_http_status"] = 500
        fx["replay_reservation_status"] = "ERROR"
    return fx


def _record(assertions: List[Dict[str, Any]], clause: str, ok: bool, detail: str) -> None:
    assertions.append({"clause": clause, "ok": bool(ok), "detail": detail})


def evaluate_avl02_case(
    test_id: str,
    variant: str = "positive",
    *,
    live: bool = False,
    fixture: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """Evaluate one offline AVL-02A..H fixture against frozen workbook v2.2 clauses."""
    _guard_offline(live=live)
    fx = fixture if fixture is not None else build_avl02_fixture(test_id, variant)
    missing_controls, lab_must_provide = _missing_controls_for(test_id)
    assertions: List[Dict[str, Any]] = []

    if not fx or fx.get("empty"):
        _record(assertions, "non_empty_fixture", False, "empty offline fixture rejected fail-closed")
        return {
            "testId": test_id,
            "classification": "A",
            "liveMode": "OFF",
            "parentOutcome": "NOT_RUN",
            "collectorOutcome": "FAIL",
            "assertions": assertions,
            "missingControls": missing_controls,
            "labMustProvide": lab_must_provide,
            "error": "empty fixture",
        }

    if test_id == "POC-AVL-02A":
        batch_errs = validate_wire_batch(fx.get("wire_batch"))
        ack_errs = validate_wire_ack(fx.get("wire_batch", {}), fx.get("wire_ack"))
        _record(assertions, "wire_batch_valid", not batch_errs, "; ".join(batch_errs) or "schemas/edge batch valid")
        _record(assertions, "wire_ack_valid", not ack_errs, "; ".join(ack_errs) or "schemas/edge ack valid")
        _record(assertions, "durable_ack_ordering", fx.get("stages") == ["reserve", "kafka_commit", "pg_finalize", "ack"], f"stages={fx.get('stages')}")
        _record(assertions, "watermark_exact_advance", fx.get("wm_after") == fx.get("wire_batch", {}).get("lastSequence"), f"wm={fx.get('wm_before')}->{fx.get('wm_after')}")
        lag = fx.get("ch_visibility_seconds")
        _record(assertions, "clickhouse_within_p31", isinstance(lag, (int, float)) and 0 <= lag <= 300, f"ch_visibility_seconds={lag} (P-31=300)")
        err_codes = fx.get("error_codes") or []
        _record(assertions, "issue218_icmp_rejection", fx.get("http_status") == 200 and "ERR_UNSUPPORTED_RECORD_TYPE" not in err_codes, f"http={fx.get('http_status')} errors={err_codes}")
        _record(assertions, "records_lost_zero", fx.get("records_lost") == 0, f"records_lost={fx.get('records_lost')}")
        submitted = {r["sequence"] for r in fx["wire_batch"].get("records", []) if isinstance(r, dict)} if not batch_errs else set()
        persisted_icmp = set(fx.get("persisted_icmp_sequences", set()))
        _record(assertions, "icmp_persisted_complete", bool(submitted) and submitted.issubset(persisted_icmp), f"submitted={sorted(submitted)} persisted={sorted(persisted_icmp)}")
        if submitted:
            rb_status, rb_msg = verify_batch_ingestion_case(
                "POC-AVL-02A",
                post_status=fx.get("http_status", 0),
                wm_before=fx.get("wm_before", 0),
                wm_after=fx.get("wm_after", -1),
                submitted_sequences=submitted,
                persisted_icmp_sequences=persisted_icmp,
                persisted_numeric_sequences=set(fx.get("persisted_numeric_sequences", set())),
            )
            _record(assertions, "run_poc_b_cross_check", rb_status == "PASS", rb_msg)

    elif test_id == "POC-AVL-02B":
        batch_errs = validate_wire_batch(fx.get("wire_batch"))
        ack_errs = validate_wire_ack(fx.get("wire_batch", {}), fx.get("wire_ack"))
        _record(assertions, "wire_batch_valid", not batch_errs, "; ".join(batch_errs) or "schemas/edge batch valid")
        _record(assertions, "wire_ack_valid", not ack_errs, "; ".join(ack_errs) or "schemas/edge ack valid")
        _record(assertions, "durable_ack_ordering", fx.get("stages") == ["reserve", "kafka_commit", "pg_finalize", "ack"], f"stages={fx.get('stages')}")
        _record(assertions, "watermark_exact_advance", fx.get("wm_after") == fx.get("wire_batch", {}).get("lastSequence"), f"wm={fx.get('wm_before')}->{fx.get('wm_after')}")
        lag = fx.get("ch_visibility_seconds")
        _record(assertions, "clickhouse_within_p31", isinstance(lag, (int, float)) and 0 <= lag <= 300, f"ch_visibility_seconds={lag}")
        _record(assertions, "snmp_regression_suite_pass", fx.get("snmp_regression_suite_passed") is True, f"snmp_regression={fx.get('snmp_regression_suite_passed')}")
        _record(assertions, "records_lost_zero", fx.get("records_lost") == 0, f"records_lost={fx.get('records_lost')}")
        submitted = {r["sequence"] for r in fx["wire_batch"].get("records", []) if isinstance(r, dict)} if not batch_errs else set()
        persisted_num = set(fx.get("persisted_numeric_sequences", set()))
        _record(assertions, "snmp_http_and_persisted", fx.get("http_status") == 200 and bool(submitted) and submitted.issubset(persisted_num), f"http={fx.get('http_status')} persisted={sorted(persisted_num)}")
        if submitted:
            rb_status, rb_msg = verify_batch_ingestion_case(
                "POC-AVL-02B",
                post_status=fx.get("http_status", 0),
                wm_before=fx.get("wm_before", 0),
                wm_after=fx.get("wm_after", -1),
                submitted_sequences=submitted,
                persisted_icmp_sequences=set(fx.get("persisted_icmp_sequences", set())),
                persisted_numeric_sequences=persisted_num,
            )
            _record(assertions, "run_poc_b_cross_check", rb_status == "PASS", rb_msg)

    elif test_id == "POC-AVL-02C":
        batch_errs = validate_wire_batch(fx.get("wire_batch"))
        ack_errs = validate_wire_ack(fx.get("wire_batch", {}), fx.get("wire_ack"))
        _record(assertions, "wire_batch_valid", not batch_errs, "; ".join(batch_errs) or "schemas/edge batch valid")
        _record(assertions, "wire_ack_valid", not ack_errs, "; ".join(ack_errs) or "schemas/edge ack valid")
        _record(assertions, "single_ack_covers_whole_batch", fx.get("ack_count") == 1 and fx.get("http_status") == 200, f"ack_count={fx.get('ack_count')} http={fx.get('http_status')}")
        sub_i = set(fx.get("submitted_icmp_sequences", set()))
        sub_n = set(fx.get("submitted_numeric_sequences", set()))
        per_i = set(fx.get("persisted_icmp_sequences", set()))
        per_n = set(fx.get("persisted_numeric_sequences", set()))
        _record(assertions, "mixed_all_persisted", bool(sub_i) and bool(sub_n) and sub_i == per_i and sub_n == per_n, f"icmp={sorted(per_i)}/{sorted(sub_i)} snmp={sorted(per_n)}/{sorted(sub_n)}")
        _record(assertions, "watermark_exact_advance", fx.get("wm_after") == fx.get("wire_batch", {}).get("lastSequence"), f"wm={fx.get('wm_before')}->{fx.get('wm_after')}")
        _record(assertions, "issue218_err_unsupported_zero", fx.get("err_unsupported_record_type_count") == 0, f"ERR_UNSUPPORTED_RECORD_TYPE={fx.get('err_unsupported_record_type_count')}")
        _record(assertions, "records_lost_zero", fx.get("records_lost") == 0, f"records_lost={fx.get('records_lost')}")
        if not batch_errs:
            rb_status, rb_msg = verify_batch_ingestion_case(
                "POC-AVL-02C",
                post_status=fx.get("http_status", 0),
                wm_before=fx.get("wm_before", 0),
                wm_after=fx.get("wm_after", -1),
                submitted_sequences=sub_i | sub_n,
                persisted_icmp_sequences=per_i,
                persisted_numeric_sequences=per_n,
                submitted_icmp_sequences=sub_i,
                submitted_numeric_sequences=sub_n,
            )
            _record(assertions, "run_poc_b_cross_check", rb_status == "PASS", rb_msg)

    elif test_id == "POC-AVL-02D":
        batch_errs = validate_wire_batch(fx.get("wire_batch"))
        _record(assertions, "wire_batch_valid", not batch_errs, "; ".join(batch_errs) or "schemas/edge envelope valid")
        err_code = fx.get("error_code", "")
        _record(assertions, "specific_error_code", fx.get("http_status") in (400, 422) and isinstance(err_code, str) and err_code.startswith("ERR_"), f"http={fx.get('http_status')} code={err_code!r}")
        _record(assertions, "zero_partial_settlement", not fx.get("persisted_icmp_sequences") and not fx.get("persisted_numeric_sequences"), f"persisted_icmp={fx.get('persisted_icmp_sequences')} persisted_snmp={fx.get('persisted_numeric_sequences')}")
        _record(assertions, "watermark_unchanged", fx.get("wm_after") == fx.get("wm_before"), f"wm={fx.get('wm_before')}->{fx.get('wm_after')}")
        _record(assertions, "no_pending_reservation_blocking", fx.get("pending_first_sequence") is None, f"pending_first_sequence={fx.get('pending_first_sequence')}")
        _record(assertions, "sensor_retains_custody", fx.get("spool_depth_after") == fx.get("spool_depth_before") and fx.get("batch_deleted") is False, f"spool={fx.get('spool_depth_before')}->{fx.get('spool_depth_after')} deleted={fx.get('batch_deleted')}")
        _record(assertions, "following_valid_batch_not_blocked", fx.get("followup_http_status") == 200 and fx.get("followup_wm_after") == fx.get("followup_batch", {}).get("lastSequence") and fx.get("followup_persisted_icmp") == {1} and fx.get("followup_persisted_numeric") == {2}, f"followup_http={fx.get('followup_http_status')} wm={fx.get('followup_wm_after')}")
        submitted = {r["sequence"] for r in fx["wire_batch"].get("records", []) if isinstance(r, dict)}
        rb_status, rb_msg = verify_batch_ingestion_case(
            "POC-AVL-02D",
            post_status=fx.get("http_status", 0),
            wm_before=fx.get("wm_before", 0),
            wm_after=fx.get("wm_after", -1),
            submitted_sequences=submitted,
            persisted_icmp_sequences=set(fx.get("persisted_icmp_sequences", set())),
            persisted_numeric_sequences=set(fx.get("persisted_numeric_sequences", set())),
            positive_control_status=fx.get("control_http_status"),
            positive_submitted_icmp={1},
            positive_submitted_numeric={2},
            positive_persisted_icmp=set(fx.get("control_persisted_icmp", set())),
            positive_persisted_numeric=set(fx.get("control_persisted_numeric", set())),
        )
        _record(assertions, "positive_control_accepted_whole", rb_status == "PASS", rb_msg)

    elif test_id == "POC-AVL-02E":
        _record(assertions, "poc_lab_scope_isolated", fx.get("compose_project") == "poc-lab" and fx.get("resource_label_verified") is True and fx.get("host_ownership_checked") is True, f"project={fx.get('compose_project')}")
        df = fx.get("during_fault") or {}
        statuses = df.get("http_statuses") or []
        _record(
            assertions,
            "no_ack_on_429_or_503",
            bool(statuses)
            and set(statuses).issubset({429, 503})
            and df.get("ack_returned") is False
            and df.get("retryable_treated_as_ack") is False
            and df.get("spool_deleted") is False
            and df.get("wm_during") == df.get("wm_before"),
            f"during_fault={df}",
        )
        ar = fx.get("after_recovery") or {}
        _record(
            assertions,
            "after_recovery_exactly_once",
            ar.get("http_status") == 200
            and ar.get("persisted_sequences") == ar.get("sent_sequences")
            and bool(ar.get("sent_sequences"))
            and ar.get("duplicate_logical_count") == 0
            and ar.get("records_lost") == 0
            and ar.get("p27_integrity_pct") == 100.0
            and ar.get("p28_silent_loss") == 0
            and isinstance(ar.get("drain_seconds"), (int, float))
            and ar["drain_seconds"] <= 300,
            f"after_recovery={ar}",
        )
        idle = fx.get("idle_fault_control") or {}
        _record(
            assertions,
            "idle_fault_control_unchanged",
            idle.get("uploads_in_flight") == 0 and idle.get("watermark_changed") is False and idle.get("state_changed") is False,
            f"idle_fault={idle}",
        )

    elif test_id == "POC-AVL-02F":
        _record(assertions, "poc_lab_scope_isolated", fx.get("compose_project") == "poc-lab" and fx.get("resource_label_verified") is True and fx.get("host_ownership_checked") is True, f"project={fx.get('compose_project')}")
        c1 = fx.get("case1") or {}
        c2 = fx.get("case2") or {}
        _record(assertions, "no_v020_sensor_reuse", fx.get("used_v020_for_sensor") is False and c1.get("invented_terminal_settlement") is False and c2.get("invented_terminal_settlement") is False, f"used_v020={fx.get('used_v020_for_sensor')}")
        _record(assertions, "no_unallowlisted_abandon", fx.get("used_abandon_outside_allowlist") is False, f"used_abandon_outside_allowlist={fx.get('used_abandon_outside_allowlist')}")
        _record(assertions, "transient_not_routed_permanent", fx.get("transient_02e_routed_here") is False, f"transient_routed={fx.get('transient_02e_routed_here')}")
        _record(
            assertions,
            "both_cases_custody_and_80pct",
            c1.get("silent_drop_count") == 0
            and c2.get("silent_drop_count") == 0
            and c1.get("wm_while_blocked") == c1.get("wm_before")
            and c2.get("watermark_advanced_past_unresolved") is False
            and isinstance(c1.get("storage_pct_peak"), (int, float)) and c1["storage_pct_peak"] <= 80.0
            and isinstance(c2.get("storage_pct_peak"), (int, float)) and c2["storage_pct_peak"] <= 80.0
            and c2.get("backlog_measured") is True
            and isinstance(c2.get("spool_growth_bytes"), int) and c2["spool_growth_bytes"] > 0,
            f"c1_peak={c1.get('storage_pct_peak')} c2_peak={c2.get('storage_pct_peak')}",
        )
        c1_ok = (
            bool(str(c1.get("rejection_code", "")).startswith("ERR_"))
            and c1.get("frozen_window_retained") is True
            and c1.get("after_fix_acked") is True
            and c1.get("later_batches_progressed") is True
            and c1.get("p27_integrity_pct") == 100.0
            and c1.get("p28_silent_loss") == 0
        )
        _record(assertions, "case1_restores_progress", c1_ok, f"case1={c1}")

        governed = c2.get("governed_mechanism_authorized") is True
        reported = c2.get("reported_outcome")
        if governed:
            c2_valid = (
                c2.get("custody_preserved") is True
                and c2.get("visible_in_sensor_self_health") is True
                and c2.get("audit_entry_present") is True
                and c2.get("progress_restored") is True
                and reported == "PASS"
            )
            case2_outcome = "PASS" if c2_valid else "FAIL"
        else:
            # Workbook R45/T45: if no authorized governed mechanism exists, result MUST be BLOCKED (never PASS).
            c2_valid = (
                c2.get("custody_preserved") is True
                and c2.get("visible_in_sensor_self_health") is True
                and c2.get("later_batches_pending_behind_head") is True
                and reported == "BLOCKED"
            )
            case2_outcome = "BLOCKED" if c2_valid else "FAIL"
        _record(assertions, "case2_blocked_without_governed_mechanism", c2_valid, f"governed={governed} reported={reported!r}")

        all_ok = all(a["ok"] for a in assertions)
        overall = "FAIL" if not all_ok else ("BLOCKED" if case2_outcome == "BLOCKED" else "PASS")
        return {
            "testId": test_id,
            "classification": "A",
            "liveMode": "OFF",
            "parentOutcome": "NOT_RUN",
            "collectorOutcome": overall,
            "case1Outcome": "PASS" if c1_ok and all_ok else "FAIL",
            "case2Outcome": case2_outcome,
            "assertions": assertions,
            "missingControls": missing_controls,
            "labMustProvide": lab_must_provide,
        }

    elif test_id == "POC-AVL-02G":
        batch_errs = validate_wire_batch(fx.get("wire_batch"))
        active_errs = validate_wire_batch(fx.get("active_batch"))
        _record(assertions, "wire_batch_valid", not batch_errs and not active_errs, f"revoked={batch_errs} active={active_errs}")
        clause = fx.get("contract_clause", "")
        _record(assertions, "contract_clause_recorded", isinstance(clause, str) and "7.1" in clause, f"clause={clause!r}")
        _record(assertions, "non_terminal_unless_governed", fx.get("disposition") == "NON_TERMINAL_REJECTION" and fx.get("revoked_http_status") == 403 and fx.get("unpublished_pending_left") is False, f"disposition={fx.get('disposition')} http={fx.get('revoked_http_status')}")
        _record(assertions, "sensor_custody_retained", fx.get("spool_deleted") is False, f"spool_deleted={fx.get('spool_deleted')}")
        _record(assertions, "no_post_revocation_persistence", fx.get("revoked_persisted_count") == 0, f"revoked_persisted_count={fx.get('revoked_persisted_count')}")
        _record(assertions, "active_device_unaffected", fx.get("active_http_status") == 200 and fx.get("active_persisted_count") == fx.get("active_sent_count") and (fx.get("active_sent_count") or 0) > 0, f"active={fx.get('active_persisted_count')}/{fx.get('active_sent_count')}")
        _record(assertions, "reactivation_control_handled", fx.get("reactivated_http_status") == 200 and fx.get("reactivated_persisted_count") == fx.get("reactivated_sent_count") and (fx.get("reactivated_sent_count") or 0) > 0, f"reactivated={fx.get('reactivated_persisted_count')}/{fx.get('reactivated_sent_count')}")

    elif test_id == "POC-AVL-02H":
        batch_errs = validate_wire_batch(fx.get("wire_batch"))
        ack_errs = validate_wire_ack(fx.get("wire_batch", {}), fx.get("wire_ack"))
        _record(assertions, "wire_batch_valid", not batch_errs, "; ".join(batch_errs) or "schemas/edge batch valid")
        _record(assertions, "wire_ack_valid", not ack_errs, "; ".join(ack_errs) or "schemas/edge ack valid")
        _record(
            assertions,
            "identical_replay_already_acked",
            fx.get("initial_http_status") == 200
            and fx.get("replay_http_status") == 200
            and fx.get("replay_reservation_status") == "ALREADY_ACKED"
            and fx.get("replay_ack") == fx.get("wire_ack"),
            f"replay_http={fx.get('replay_http_status')} res={fx.get('replay_reservation_status')}",
        )
        _record(
            assertions,
            "conflicting_replay_rejected",
            fx.get("conflict_http_status") in (409, 400) and fx.get("conflict_error_code") == "ERR_IDEMPOTENCY_CONFLICT",
            f"conflict_http={fx.get('conflict_http_status')} code={fx.get('conflict_error_code')!r}",
        )
        _record(
            assertions,
            "zero_duplicate_logical_observations",
            fx.get("canonical_observed_count") == fx.get("canonical_expected_count")
            and fx.get("canonical_duplicate_count") == 0
            and fx.get("p27_integrity_pct") == 100.0,
            f"observed={fx.get('canonical_observed_count')} dupes={fx.get('canonical_duplicate_count')}",
        )

    ok = all(a["ok"] for a in assertions)
    return {
        "testId": test_id,
        "classification": "A",
        "liveMode": "OFF",
        "parentOutcome": "NOT_RUN",
        "collectorOutcome": "PASS" if ok else "FAIL",
        "assertions": assertions,
        "missingControls": missing_controls,
        "labMustProvide": lab_must_provide,
    }


def evaluate_all_offline_fixtures() -> Dict[str, Any]:
    _guard_offline(live=False)
    return {tid: evaluate_avl02_case(tid, "positive") for tid in AVL02_CASE_IDS}
