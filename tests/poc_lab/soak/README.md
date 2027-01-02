# Offline soak accounting analyzer

POC / NOT_CERTIFIED. Stage A only. **live mode OFF; parent SOK-01 / SOK-02 stay NOT_RUN.**

Owned exclusively by Cursor under Lead NOTE 13 / WO-C3: `tests/poc_lab/soak/**`.
Does **not** edit `core/**`, `sensor/**`, pom files or Dockerfiles.

Formats (for Codex review): [FORMATS.md](FORMATS.md).

## What it does

Given an offline fixture directory (`soak_manifest.json`, hourly snapshots, scheduler
slots, observations, docker stats, restart/OOM, error signatures, optional store/fault
evidence), judge each SOK-01 and SOK-02 clause separately as **PASS**, **FAIL** or
**NOT_MEASURED**.

A missing input is **NOT_MEASURED**, never PASS. Fixture PASS is never parent credit.
Literal workbook row 86/87 coverage is in `coverage_map.py` — every mandatory clause is
emitted (store metrics / frozen scope / fault-execution stay NOT_MEASURED until evidence
exists). Empty store objects without validated schema/time/source/unit and the relevant
oracle stay **NOT_MEASURED** (never PASS). Fault execution must prove actual start,
duration and outcome for **all** declared required executions (an ID alone is not
evidence). Scheduler counters must conserve: `expected == completed+failed+missed` and
`attempted == completed+failed` (strict ints; no bool/str coercion). `raw_row_count` 0
stays 0 (no `or 1`); accepted+accounted+ACKed without `identity_evidence` is
**NOT_MEASURED**. Store `captured_at` must fall inside the declared run `[t0,end]`
(stale/foreign snapshots stay **NOT_MEASURED**). Structured `identity_evidence` must
resolve a relative producer file under the soak root, recompute its SHA-256, and match
claimed identities from that payload (labels/all-zero digests/missing files stay
**NOT_MEASURED**). Memory growth is gated on hourly grid PASS (**NOT_MEASURED** otherwise).
`devices_in_scope` requires uniqueness, not length alone. SOK-02 peak/throttle require
complete 60 s coverage for the declared window and manifest containers; sparse stats
cannot PASS. Fault exclusion derives from event time AND device/container identity
against the pre-declared fault; a caller boolean is never proof. CLI exit 0 means only
that a report was emitted — not soak PASS.

Live adapters in `live_adapters.py` are interfaces only — no docker/psql/ClickHouse/network.

## Run (pinned throwaway container)

```bash
docker run --rm --network=none --cpus=1 --memory=512m --pids-limit=64 \
  -v "$PWD/tests/poc_lab/soak:/src:ro" -w /src \
  python@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1 \
  python -m unittest test_soak_analyzer -v
```

Analyze a fixture directory:

```bash
python analyzer.py /path/to/fixtures --json-out /tmp/report.json
```

## Non-goals

No licence logic, product code, signer, key or grant. No Stage B. No ingress/fault
collectors. No host installs. Parent outcomes remain NOT_RUN.
