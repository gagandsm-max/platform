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
print(
    "CONTROL_PASS bound_table_structure rows=%d blocked=%d proven=%d roots=%d id_bytes=41"
    % (
        len(tbl["rows"]),
        sum(1 for r in tbl["rows"] if r["bound_status"] == "BLOCKED"),
        sum(1 for r in tbl["rows"] if r["bound_status"] == "PROVEN"),
        len(roots),
    )
)
