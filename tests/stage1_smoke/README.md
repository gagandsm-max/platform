# Stage 1 Isolated Lab Smoke Script (`tests/stage1_smoke/`)

POC / NOT_CERTIFIED. Exercises the real Stage 1 product chain end-to-end against the isolated `poc-lab` compose stack (`tests/poc_lab_isolated/compose.poc-lab.yaml`) without touching `/home/gagan/nms` or the protected `amrudai-dev-20261201-lr02` stack.

## Safety & Isolation Rules
- Holds `/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock` via `flock -n` before starting containers (do **not** run live until `SMOKE GO` is issued by the Lead).
- Runs `tests/poc_lab_isolated/check_isolation.py` and `docker compose config` offline first; fails closed on any collision or unpinned image digest.
- Uses project `-p poc-lab` and bridge network `poc-lab-net` (zero `--network host` probes), loopback ports (`41432`, `41123`, `41900`, `41379`, `41443`, `41300`, `41205/udp`), per-run random passwords and ephemeral PKI under `/tmp/poc-lab-stage1-smoke-*` (never committed), and project-scoped `docker compose -p poc-lab ... down --remove-orphans` teardown (never `docker system prune` or `volume rm`).

## Usage
```bash
# Offline preflight check only (safe before SMOKE GO; starts zero containers):
./tests/stage1_smoke/run_smoke.sh --preflight-only

# Full live isolated smoke run (ONLY after Lead posts SMOKE GO; refuses to start otherwise):
./tests/stage1_smoke/run_smoke.sh --smoke-go <lead_comment_id>
```

## Steps & Failure Attribution
1. **Isolated stack startup & health** (`postgres`, `clickhouse`, `clickhouse-migrate`, `kafka`, `valkey`, `core`, `ui`, `sensor-net`, `sensor-infra`, `analytics`, `simulator` `D01` on `UDP:1161`).
2. **Core probe & licence check** (`https://127.0.0.1:41443/api/v1/version`).
3. **UI HTTPS & Nginx reverse proxy** (`https://127.0.0.1:41300/` and `/api/v1/version` — catches `http://core:8443` mismatch).
4. **Sensor mTLS enrolment & desired state** (`https://127.0.0.1:41443/api/v1/sensor/status` vs `PLATFORM_SENSOR_ID`).
5. **SNMP (`D01`) & ICMP target registration** (`POST /api/v1/tenants/{id}/entities` — catches OIDC `AUTH_REQUIRED` / empty security directory / missing poll schedule API).
6. **Polled metrics readback** (`GET .../metric-observations` + ClickHouse row counts).
7. **Flow ingestion & query** (sends valid RFC NetFlow v5, IPFIX, and sFlow v5 datagrams over `poc-lab-net` to `sensor-net:2055/udp`, also mapped to `127.0.0.1:41205/udp`; checks `sensor-net` logs, `IngestionValidator`, ClickHouse flow tables, and `GET .../flows/top-talkers`).
8. **Protected-stack verification** (asserts `amrudai-dev-20261201-lr02` remained untouched).
