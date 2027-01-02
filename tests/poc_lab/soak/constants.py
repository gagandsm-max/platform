"""POC-01 §11 soak parameters (workbook SOK-01 / SOK-02)."""

from __future__ import annotations

# P-16: soak length
SOAK_DURATION_S = 24 * 3600  # 86400

# P-17: scheduled-poll completeness of eligible expected samples
COMPLETENESS_MIN = 0.995  # 99.5%

# P-18: Core memory growth hour 2 → hour 24
MEMORY_GROWTH_MAX = 0.20  # 20%

# P-19: peak memory per container vs limit
PEAK_MEMORY_MAX = 0.90  # 90%

# P-27 / P-28
ACKED_ACCOUNTING_REQUIRED = 1.0  # 100%
SILENT_LOSS_MAX = 0  # zero

# Declared Core outage
CORE_OUTAGE_OFFSET_S = 12 * 3600  # hour 12
CORE_OUTAGE_DURATION_S = 120

VERDICT_PASS = "PASS"
VERDICT_FAIL = "FAIL"
VERDICT_NOT_MEASURED = "NOT_MEASURED"

OBS_STATES = frozenset({"accepted", "pending", "persisted", "duplicate"})
