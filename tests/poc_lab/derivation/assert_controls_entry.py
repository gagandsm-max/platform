#!/usr/bin/env python3
"""Pinned-container entry for derivation controls — POC / NOT_CERTIFIED."""
from __future__ import annotations

import hashlib
import unittest
from pathlib import Path

p = Path("POC_TOOL_EXECUTION_RECEIPT_V1.schema.json")
b = p.read_bytes()
assert len(b) == 1905
assert hashlib.sha256(b).hexdigest() == "46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a"
print("CONTROL_PASS receipt_schema_pin")

suite = unittest.defaultTestLoader.discover(".", pattern="test_controls.py")
result = unittest.TextTestRunner(verbosity=2).run(suite)
raise SystemExit(0 if result.wasSuccessful() else 1)
