#!/usr/bin/env python3
"""#491-21-01: governed pins_ok must BLOCKED exit=3 with report/receipt/SHA256SUMS — POC / NOT_CERTIFIED."""
from __future__ import annotations

import hashlib
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "derivation"))

from nested_encode import json_loads_strict  # noqa: E402

from fit import main  # noqa: E402

rc = main(
    [
        "--c4-artifact",
        "/src/aggregate_fit/TEST_ONLY/c4.json",
        "--formula-basis",
        "/src/aggregate_fit/TEST_ONLY/basis.json",
        "--finite-set",
        "/src/aggregate_fit/TEST_ONLY/finite_set.json",
        "--resource-snapshot",
        "/src/aggregate_fit/TEST_ONLY/snapshot_fresh.json",
        "--control",
        "/src/aggregate_fit/TEST_ONLY/control.json",
        "--structural-proof-pins",
        "/src/aggregate_fit/TEST_ONLY/pins_ok.json",
        "--out-dir",
        "/tmp/out-governed-pins-ok-assert",
        "--candidate-commit",
        "0000000000000000000000000000000000000000",
        "--candidate-tree",
        "1111111111111111111111111111111111111111",
        "--executor-family",
        "cursor",
        "--code-author-family",
        "cursor",
    ]
)
assert rc == 3, rc
out = Path("/tmp/out-governed-pins-ok-assert")
report = json_loads_strict((out / "aggregate_fit_report.json").read_bytes())
assert report["status"] == "BLOCKED"
assert "BLOCKED" in report["reason"]
assert all(ord(c) < 128 for c in report["reason"]), "reason must be printable ASCII"
receipt = json_loads_strict((out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").read_bytes())
assert receipt["exit_code"] == 3
assert receipt["product_outcome"] == "BLOCKED"
sums = (out / "SHA256SUMS").read_text(encoding="utf-8").strip().splitlines()
assert len(sums) == 2
for line in sums:
    digest, name = line.split("  ", 1)
    assert len(digest) == 64
    assert hashlib.sha256((out / name).read_bytes()).hexdigest() == digest
print("CONTROL_PASS governed_pins_ok_report_receipt_sha256sums")
