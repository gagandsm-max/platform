# Offline soak accounting analyzer

POC / NOT_CERTIFIED. Stage A only. **live mode OFF; parent SOK-01 / SOK-02 stay NOT_RUN.**

Owned exclusively by Cursor under Lead NOTE 13 / WO-C3: `tests/poc_lab/soak/**`.
Does **not** edit `core/**`, `sensor/**`, pom files or Dockerfiles.

Formats (for Codex review): [FORMATS.md](FORMATS.md).

## What it does

Given an offline fixture directory (`soak_manifest.json`, hourly snapshots, scheduler
slots, observations, docker stats, restart/OOM, error signatures), judge each SOK-01
and SOK-02 clause separately as **PASS**, **FAIL** or **NOT_MEASURED**.

A missing input is **NOT_MEASURED**, never PASS. Fixture PASS is never parent credit.

Clauses cover: manifest before t0; 24 h length (P-16); exactly one 120 s Core outage
at hour 12; scheduled-poll completeness ≥ 99.5% eligible (P-17); 100% ACKed accounted
(P-27); silent/unexplained loss 0 (P-28); restarts/OOM 0 outside injected fault;
unexplained ERROR signatures 0; Core memory growth hour 2→24 ≤ 20% (P-18); peak memory
≤ 90% of limit (P-19); CPU throttling events recorded. Unexplained Sensor outages are
not excluded from completeness. Raw duplicate rows are not logical duplicates.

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
