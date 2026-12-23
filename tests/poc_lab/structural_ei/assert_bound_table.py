#!/usr/bin/env python3
"""Pinned-container bound_table asserts — POC / NOT_CERTIFIED."""
from __future__ import annotations

import json
from pathlib import Path

tbl = json.loads(Path("bound_table.json").read_text())
assert tbl["ceiling_chosen"] == "NONE"
assert tbl["coefficient_chosen"] == "NONE"
assert tbl["parameters"]["OID_text_counted_in_MaxResultBytes"] is True
assert tbl["parameters"]["response_OID_35_char_assumption"] is False
assert tbl["parameters"]["response_OID_bound"] == "configured_full_CollectionResult_MaxResultBytes"
assert tbl["parameters"]["M_record_id_bytes"] == 41
assert tbl["dependency_485_head"] == "42075413c1e7b5255ad359c7d165a38ce1318591"
assert len(tbl["dependency_485_head"]) == 40 and len(tbl["product_head"]) == 40
assert "E3-V2-01" in tbl["e3_v2_corrections"]
roots = {r["oid"] for r in tbl["parameters"]["F4_F5_COLUMN_ROOTS"]}
assert ".1.3.6.1.2.1.31.1.1.1.6" in roots
assert ".1.3.6.1.2.1.2.2.1.2" not in roots
assert tbl["parameters"]["MaxWalkEntries_WO_P"] == 48
blocked = [r for r in tbl["rows"] if r["bound_status"] == "BLOCKED"]
assert any(r["field"] == "M_record (full metadata excl payload)" for r in blocked)
assert any(r["field"] == "M_batch" for r in blocked)
assert any(r["field"] == "M_batch.SensorID" and r["bound_status"] == "BLOCKED" for r in tbl["rows"])
assert any(r["field"] == "M_batch.StreamID (bootEpoch)" and r["bound_status"] == "BLOCKED" for r in tbl["rows"])
id_row = next(r for r in tbl["rows"] if r["field"] == "M_record.id")
assert id_row["E_or_M_bytes"] == 41 and id_row["bound_status"] == "PROVEN"
assert any(r["field"].startswith("response.observation.oid") for r in tbl["rows"])
assert any(r["field"].startswith("request.OIDs") for r in tbl["rows"])
assert any(r["field"].startswith("pre_Append_refusal") and r["family_id"] == "F1_ICMPv4" for r in tbl["rows"])
assert any(
    r["field"].startswith("post_write_Append_failure") and r["family_id"] == "F5_SNMPv3_BULKWALK"
    for r in tbl["rows"]
)
rc = tbl["record_count_contract_assertion_ids"]
for k in ("collection_retry", "scheduler_retry_after_durable_ICMP_failure", "upload_replay"):
    assert len(rc[k]) == 3
# R489-21-03: harness literal is not measured proof
assert rc["zero_unexpected_failures"] is False
assert rc.get("control_coverage") == "NOT_RUN"
assert "7766465267" in str(tbl.get("codex_r489_21_review", ""))
# R489-21-02 product literals
f1_status = next(r for r in tbl["rows"] if r["family_id"] == "F1_ICMPv4" and r["field"] == "status")
assert "COLLECTED_WITH_LOSS" in f1_status["domain_method"]
assert "PARTIAL" in f1_status["domain_method"]
# R26-489-01: declared status content width must cover every reachable F1 executor literal.
# Content bytes only; JSON quote framing is charged separately and must not shrink this bound.
_F1_STATUS_LITERALS = (
    "COLLECTED",
    "COLLECTED_WITH_LOSS",
    "PARTIAL",
    "COLLECTION_FAILED",
)
_f1_status_widths = {s: len(s.encode("ascii")) for s in _F1_STATUS_LITERALS}
assert _f1_status_widths == {
    "COLLECTED": 9,
    "COLLECTED_WITH_LOSS": 19,
    "PARTIAL": 7,
    "COLLECTION_FAILED": 17,
}, _f1_status_widths
_f1_status_max = max(_f1_status_widths.values())
assert _f1_status_max == 19
assert f1_status["E_or_M_bytes"] == _f1_status_max, (
    f1_status["E_or_M_bytes"],
    _f1_status_max,
    _f1_status_widths,
)
f1_rt = next(r for r in tbl["rows"] if r["family_id"] == "F1_ICMPv4" and r["field"] == "recordType")
assert "icmp_observation_v1" in f1_rt["domain_method"]
assert any(r["field"] == "evidence.target" for r in tbl["rows"])
assert any(r["field"] == "evidence.samples[].rttMicros" for r in tbl["rows"])
retry = next(r for r in tbl["rows"] if r["field"] == "record_count.collection_retry")
assert retry.get("control_coverage") == "NOT_RUN"
assert "first nil-error" in retry["domain_method"] or "first_nil_error" in retry.get("asserted_product_contract", "")
assert any(r["field"].startswith("value.kind=") for r in tbl["rows"])
assert any(r["field"] == "packetLossPct float lexical" for r in tbl["rows"])
assert any(r["field"] == "protocol" for r in tbl["rows"])
# R489-23: unquoted ASCII content; JSON quotes are framing and are not counted.
assert tbl.get("string_content_byte_convention") == (
    "unquoted_ascii_content_json_quotes_are_framing"
)
assert sum(1 for r in tbl["rows"] if r["bound_status"] == "BLOCKED") == 40
_F1_QUALITY = ("GOOD", "PARTIAL", "UNKNOWN")
_SNMP_QUALITY = ("GOOD", "DEGRADED", "UNKNOWN")
_SNMP_STATUS = ("COLLECTED", "COLLECTED_WITH_EXCEPTIONS")
_SNMP_EXC = ("SNMP_NO_SUCH_OBJECT", "SNMP_NO_SUCH_INSTANCE", "SNMP_END_OF_MIB_VIEW")
_ICMP_EVIDENCE_CODES = (
    "ICMP_PERMISSION_DENIED",
    "ICMP_TIMEOUT",
    "ICMP_UNREACHABLE",
    "ICMP_TRANSPORT",
    "ICMP_PROTOCOL",
    "ICMP_CANCELLED",
    "ICMP_DEADLINE_EXCEEDED",
)
def _max_ascii(vals):
    widths = {s: len(s.encode("ascii")) for s in vals}
    return max(widths.values()), widths
f1_quality = next(r for r in tbl["rows"] if r["family_id"] == "F1_ICMPv4" and r["field"] == "quality")
_f1_q_max, _f1_q_w = _max_ascii(_F1_QUALITY)
assert _f1_q_max == 7, _f1_q_w
assert f1_quality["E_or_M_bytes"] == _f1_q_max
assert "DEGRADED" not in f1_quality["source_lines"]
assert "DEGRADED" not in f1_quality["domain_method"]
assert "DEGRADED is not emitted on this F1 path" in f1_quality["notes"]
for fam in ("F2_SNMPv2c_GET", "F3_SNMPv3_GET", "F4_SNMPv2c_BULKWALK", "F5_SNMPv3_BULKWALK"):
    q = next(r for r in tbl["rows"] if r["family_id"] == fam and r["field"] == "quality")
    _sq_max, _sq_w = _max_ascii(_SNMP_QUALITY)
    assert _sq_max == 8 and _sq_w["DEGRADED"] == 8, _sq_w
    assert q["E_or_M_bytes"] == _sq_max, (fam, q["E_or_M_bytes"], _sq_max)
    assert "DEGRADED" in q["domain_method"]
    st = next(r for r in tbl["rows"] if r["family_id"] == fam and r["field"] == "status")
    _ss_max, _ss_w = _max_ascii(_SNMP_STATUS)
    assert _ss_max == 25 and _ss_w["COLLECTED_WITH_EXCEPTIONS"] == 25, _ss_w
    assert st["E_or_M_bytes"] == _ss_max, (fam, st["E_or_M_bytes"], _ss_max)
    rt = next(r for r in tbl["rows"] if r["family_id"] == fam and r["field"] == "recordType")
    assert rt["E_or_M_bytes"] == len("SNMP_OBSERVATION_BATCH".encode("ascii")) == 22
    assert "SNMP_OBSERVATION_BATCH" in rt["domain_method"]
    err = next(
        r for r in tbl["rows"]
        if r["family_id"] == fam and r["field"] == "observation.errorCode enums (persisted exceptions)"
    )
    _se_max, _se_w = _max_ascii(_SNMP_EXC)
    assert _se_max == 21 and _se_w["SNMP_NO_SUCH_INSTANCE"] == 21, _se_w
    assert err["E_or_M_bytes"] == _se_max, (fam, err["E_or_M_bytes"], _se_max)
f1_err = next(r for r in tbl["rows"] if r["family_id"] == "F1_ICMPv4" and r["field"] == "evidence.errorCode (COLLECTION_FAILED)")
_ie_max, _ie_w = _max_ascii(_ICMP_EVIDENCE_CODES)
assert _ie_max == 22, _ie_w
assert f1_err["E_or_M_bytes"] == _ie_max, (f1_err["E_or_M_bytes"], _ie_max)
rtt = next(r for r in tbl["rows"] if r["field"] == "evidence.samples[].rttMicros")
assert "int64" in rtt["domain_method"] and "omitempty" in rtt["domain_method"]
assert "*int64" not in rtt["domain_method"]
ipver = next(r for r in tbl["rows"] if r["field"] == "evidence.ipVersion")
assert ipver["E_or_M_bytes"] == 1
ev_schema = next(r for r in tbl["rows"] if r["field"] == "evidence.schemaVersion")
assert ev_schema["family_id"] == "F1_ICMPv4"
assert ev_schema["bound_status"] == "PROVEN"
assert ev_schema["E_or_M_bytes"] == 1
for field in (
    "record_count.scheduler_retry_after_durable_ICMP_failure",
    "record_count.upload_replay",
):
    row = next(r for r in tbl["rows"] if r["field"] == field)
    assert row.get("control_coverage") == "NOT_RUN", field
print(
    "CONTROL_PASS bound_table_structure rows=%d blocked=%d proven=%d roots=%d id_bytes=41"
    % (
        len(tbl["rows"]),
        sum(1 for r in tbl["rows"] if r["bound_status"] == "BLOCKED"),
        sum(1 for r in tbl["rows"] if r["bound_status"] == "PROVEN"),
        len(roots),
    )
)
