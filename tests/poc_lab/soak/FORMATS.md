# Soak offline input formats (proposal for Codex review)

POC / NOT_CERTIFIED. Stage A. Offline fixtures only. Live adapters are interfaces —
no docker, psql, ClickHouse or network call in this package.

Parameters (POC-01 §11 / workbook SOK cells): **P-16** = 24 h, **P-17** = 99.5%,
**P-18** = 20%, **P-19** = 90%, **P-27** = 100% ACKed accounted, **P-28** = 0
silent/unexplained loss.

All timestamps are ISO-8601 UTC (`YYYY-MM-DDTHH:MM:SSZ`). Durations are integer
seconds unless noted.

---

## 1. `soak_manifest.json`

Declared **before** `t0`. Analyzer fails if `declared_at >= t0`.

```json
{
  "schema": "POC_SOAK_MANIFEST_V1",
  "declared_at": "2026-12-27T00:00:00Z",
  "t0": "2026-12-27T01:00:00Z",
  "end": "2026-12-28T01:00:00Z",
  "fault_schedule": [
    {
      "id": "core-outage-h12",
      "kind": "CORE_OUTAGE",
      "start_offset_s": 43200,
      "duration_s": 120,
      "affects": ["core"]
    }
  ],
  "memory_metric": "cgroup_memory_current_bytes",
  "containers_in_scope": ["core", "sensor", "postgres", "kafka", "clickhouse"],
  "notes": "predeclared capacity abort before 80% — recorded out of band"
}
```

Rules the analyzer enforces from this file alone:

- `end - t0` must equal exactly 86400 s (P-16).
- Exactly one `CORE_OUTAGE` with `start_offset_s == 43200` and `duration_s == 120`.
- Extra CORE_OUTAGE entries, wrong hour, or duration ≠ 120 → FAIL.

---

## 2. `hourly_snapshots.json`

One object per elapsed hour (hours 0..24 inclusive of the end boundary sample at hour 24).
Missing any required hour → clause **NOT_MEASURED** (never PASS).

```json
{
  "schema": "POC_SOAK_HOURLY_V1",
  "snapshots": [
    {
      "hour": 0,
      "captured_at": "2026-12-27T01:00:00Z",
      "core_memory_bytes": 1073741824,
      "container_restarts": {"core": 0, "sensor": 0},
      "oom_kills": {"core": 0, "sensor": 0},
      "sensor_up": true
    }
  ]
}
```

Core memory growth uses hours **2** and **24** with the frozen `memory_metric`.
Growth = `(m24 - m2) / m2`. Missing hour 2 or 24 → NOT_MEASURED for the growth clause.

---

## 3. `scheduler_slots.jsonl` (JSON Lines)

One line per scheduled poll slot. Eligibility: `sensor_up == true` AND not inside a
documented fault window from the manifest. An unexplained Sensor outage
(`sensor_up == false` outside fault windows) is **not** excluded — those slots remain
eligible expected samples and incomplete cycles count against completeness (reported
separately as `unexplained_sensor_outage_slots`).

```json
{"slot_id":"d01-000001","device_id":"D01","scheduled_at":"2026-12-27T01:00:00Z","sensor_up":true,"expected":1,"attempted":1,"completed":1,"failed":0,"missed":0}
```

Completeness = `sum(completed) / sum(expected)` over **eligible** slots. Threshold P-17.

---

## 4. `observations.jsonl`

Logical observation identities (not raw row dumps).

```json
{"obs_id":"obs-0001","state":"accepted","acked_for_deletion":true,"accounted":true,"raw_row_count":1}
```

`state` ∈ `{accepted, pending, persisted, duplicate}`.

- **P-27:** every observation with `acked_for_deletion == true` must have `accounted == true`.
- **P-28:** silent/unexplained loss = count of accepted observations with `accounted == false`.
- Raw duplicates: `raw_row_count > 1` does **not** create a logical duplicate. Logical
  duplicate is only `state == "duplicate"`. Analyzer reports raw_row extras separately
  and must not treat them as duplicate logical observations for integrity clauses.

---

## 5. `docker_stats.jsonl`

One sample every 60 s (SOK-02). Missing file → SOK-02 peak/throttle clauses NOT_MEASURED.

```json
{"captured_at":"2026-12-27T01:00:00Z","container":"core","memory_usage_bytes":900000000,"memory_limit_bytes":1000000000,"cpu_throttling_periods":0,"cpu_throttled_periods":0}
```

Peak = max(`memory_usage_bytes / memory_limit_bytes`) per container. Missing or zero
`memory_limit_bytes` → NOT_MEASURED for that container's peak clause (cannot PASS).

CPU throttling: events are **recorded** when the field is present on every in-scope
sample (presence check). Absence of the field → NOT_MEASURED; zero is a valid recorded value.

---

## 6. `restart_oom.json`

Cumulative counters at tend, plus optional event list with timestamps for window checks.

```json
{
  "schema": "POC_SOAK_RESTART_OOM_V1",
  "restarts": [
    {"container":"core","count":1,"at":"2026-12-27T13:00:05Z","inside_declared_fault":true}
  ],
  "oom_kills": []
}
```

Any restart or OOM with `inside_declared_fault == false` → FAIL.
Missing file → NOT_MEASURED for restart/OOM clauses.

---

## 7. `error_signatures.json`

```json
{
  "schema": "POC_SOAK_ERROR_SIG_V1",
  "signatures": [
    {"id":"E-CORE-TIMEOUT","count":3,"explained":true,"explanation":"inside hour-12 outage"}
  ]
}
```

Unexplained = `explained == false`. Count must be 0. Missing file → NOT_MEASURED.

---

## Live adapters (interfaces only)

`live_adapters.py` declares abstract collectors that *would* produce the files above from
a running lab. This PR ships no implementations that call docker, psql, ClickHouse or the
network. Wiring stays Stage B / later work orders.

---

## Verdict vocabulary

Each SOK-01 / SOK-02 clause is judged independently:

| Verdict | Meaning |
|---------|---------|
| `PASS` | Input present and clause arithmetic/rule holds |
| `FAIL` | Input present and clause arithmetic/rule does not hold |
| `NOT_MEASURED` | Required input missing or incomplete — **never** treated as PASS |

Parent outcomes `SOK-01` / `SOK-02` stay **NOT_RUN** in this PR. Fixture PASS is never parent credit.
