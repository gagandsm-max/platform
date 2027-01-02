#!/usr/bin/env python3
"""Pinned-container DENY + SHA256SUMS + receipt schema control — POC / NOT_CERTIFIED."""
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
        "/src/aggregate_fit/TEST_ONLY/snapshot.json",
        "--control",
        "/src/aggregate_fit/TEST_ONLY/control.json",
        "--structural-proof-pins",
        "/src/aggregate_fit/TEST_ONLY/pins_ok.json",
        "--out-dir",
        "/tmp/out-deny-schema",
        "--candidate-commit",
        "0000000000000000000000000000000000000000",
        "--candidate-tree",
        "1111111111111111111111111111111111111111",
        "--executor-family",
        "cursor",
        "--code-author-family",
        "antigravity",
    ]
)
assert rc == 2, rc
out = Path("/tmp/out-deny-schema")
receipt = json_loads_strict((out / "POC_TOOL_EXECUTION_RECEIPT_V1.json").read_bytes())
assert receipt["exit_code"] == 2
assert receipt["independent"] is True
assert "--executor-family" in receipt["command"]
assert "--code-author-family" in receipt["command"]
assert "cursor" in receipt["command"] and "antigravity" in receipt["command"]
sums = (out / "SHA256SUMS").read_text(encoding="utf-8").strip().splitlines()
assert len(sums) == 2
for line in sums:
    digest, name = line.split("  ", 1)
    assert len(digest) == 64
    assert hashlib.sha256((out / name).read_bytes()).hexdigest() == digest
schema = Path("/src/aggregate_fit/POC_TOOL_EXECUTION_RECEIPT_V1.schema.json").read_bytes()
assert len(schema) == 1905
assert hashlib.sha256(schema).hexdigest() == "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
print("CONTROL_PASS deny_sha256sums_receipt_schema")
