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
assert rc["zero_unexpected_failures"] is True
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
