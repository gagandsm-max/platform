#!/usr/bin/env python3
"""Literal workbook row 86/87 clause → input → judge coverage map (frozen v2.2).

Workbook SHA-256 c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6.
Every mandatory clause listed here is judged. Missing evidence → NOT_MEASURED
(never omitted from the report, never PASS).
"""

from __future__ import annotations

# Each entry: workbook anchor, required offline input(s), judge id.
# Live adapters remain OFF; absence of input is NOT_MEASURED.

COVERAGE_MAP: list[dict[str, str]] = [
    # --- POC-SOK-01 / row 86 ---
    {
        "workbook": "POC-SOK-01/U86 start/end/fault declared before run",
        "input": "soak_manifest.json",
        "judge": "SOK01_MANIFEST_BEFORE_T0",
    },
    {
        "workbook": "POC-SOK-01/T86 P-16 duration 24h",
        "input": "soak_manifest.json",
        "judge": "SOK01_DURATION_P16",
    },
    {
        "workbook": "POC-SOK-01/R86 one injected 120s Core outage at hour 12",
        "input": "soak_manifest.json",
        "judge": "SOK01_CORE_OUTAGE_H12",
    },
    {
        "workbook": "POC-SOK-01/R86 Collect samples hourly (grid/metric/time binding)",
        "input": "hourly_snapshots.json + soak_manifest.json",
        "judge": "SOK01_HOURLY_GRID_BINDING",
    },
    {
        "workbook": "POC-SOK-01/T86 P-17 completeness of eligible expected samples",
        "input": "scheduler_slots.jsonl + soak_manifest.json",
        "judge": "SOK01_COMPLETENESS_P17",
    },
    {
        "workbook": "POC-SOK-01/T86 scheduler expected/attempted/completed/failed/missed recorded",
        "input": "scheduler_slots.jsonl",
        "judge": "SOK01_SCHEDULER_COUNTERS",
    },
    {
        "workbook": "POC-SOK-01/T86 P-27 ACKed accounting 100%",
        "input": "observations.jsonl",
        "judge": "SOK01_ACKED_ACCOUNTING_P27",
    },
    {
        "workbook": "POC-SOK-01/T86 P-28 silent/unexplained loss = 0",
        "input": "observations.jsonl",
        "judge": "SOK01_SILENT_LOSS_P28",
    },
    {
        "workbook": "POC-SOK-01/T86 accepted/pending/persisted/duplicate logical observations",
        "input": "observations.jsonl",
        "judge": "SOK01_OBS_STATE_RECONCILIATION",
    },
    {
        "workbook": "POC-SOK-01/T86 restarts=0 OOM=0 outside injected fault",
        "input": "restart_oom.json + soak_manifest.json",
        "judge": "SOK01_RESTART_OOM",
    },
    {
        "workbook": "POC-SOK-01/T86 unexplained ERROR signatures = 0",
        "input": "error_signatures.json",
        "judge": "SOK01_ERROR_SIGNATURES",
    },
    {
        "workbook": "POC-SOK-01/T86 P-18 Core memory growth hour2→24 ≤20%",
        "input": "hourly_snapshots.json",
        "judge": "SOK01_MEMORY_GROWTH_P18",
    },
    {
        "workbook": "POC-SOK-01/T86 physical filesystem usage per backing FS (no double count)",
        "input": "store_metrics.json",
        "judge": "SOK01_PHYSICAL_FS_USAGE",
    },
    {
        "workbook": "POC-SOK-01/T86 capacity headroom + abort before 80% storage",
        "input": "store_metrics.json",
        "judge": "SOK01_STORAGE_HEADROOM_ABORT",
    },
    {
        "workbook": "POC-SOK-01/T86 ClickHouse raw/canonical rows and storage growth",
        "input": "store_metrics.json",
        "judge": "SOK01_CLICKHOUSE_GROWTH",
    },
    {
        "workbook": "POC-SOK-01/T86 Kafka topic growth, consumer lag, retained data",
        "input": "store_metrics.json",
        "judge": "SOK01_KAFKA_GROWTH",
    },
    {
        "workbook": "POC-SOK-01/T86 PostgreSQL database and WAL growth",
        "input": "store_metrics.json",
        "judge": "SOK01_POSTGRES_WAL_GROWTH",
    },
    {
        "workbook": "POC-SOK-01/T86 Sensor spool pending records/bytes/age/ACK watermark",
        "input": "store_metrics.json",
        "judge": "SOK01_SPOOL_WATERMARK",
    },
    {
        "workbook": "POC-SOK-01/T86 container log rotation and disk use",
        "input": "store_metrics.json",
        "judge": "SOK01_LOG_ROTATION_DISK",
    },
    {
        "workbook": "POC-SOK-01/Q86 frozen SHA / 10 devices / scenario coverage",
        "input": "soak_manifest.json",
        "judge": "SOK01_FROZEN_SCOPE",
    },
    {
        "workbook": "POC-SOK-01/R86 actual fault-execution evidence vs declared schedule",
        "input": "fault_execution.json + soak_manifest.json",
        "judge": "SOK01_FAULT_EXECUTION_EVIDENCE",
    },
    # --- POC-SOK-02 / row 87 ---
    {
        "workbook": "POC-SOK-02/R87 sample docker stats every 60s (coverage)",
        "input": "docker_stats.jsonl + soak_manifest.json",
        "judge": "SOK02_STATS_COVERAGE_60S",
    },
    {
        "workbook": "POC-SOK-02/T87 Peak memory ≤ P-19 (90%) of limit",
        "input": "docker_stats.jsonl + soak_manifest.json",
        "judge": "SOK02_PEAK_MEMORY_P19",
    },
    {
        "workbook": "POC-SOK-02/T87 CPU throttling events recorded",
        "input": "docker_stats.jsonl + soak_manifest.json",
        "judge": "SOK02_CPU_THROTTLING_RECORDED",
    },
]

# Planning figure 28,800 cycles is explicitly NOT a measured denominator.
PLANNING_ONLY_NOTE = (
    "10 devices at 30 s → 28,800 scheduled cycles / 24 h is a planning figure only "
    "(workbook T86); never used as a universal measured observation count."
)
