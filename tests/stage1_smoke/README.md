# Stage 1 Isolated Lab Smoke Script (`tests/stage1_smoke/`)

POC / NOT_CERTIFIED. Exercises the real Stage 1 product chain end-to-end against the isolated `poc-lab` compose stack (`tests/poc_lab_isolated/compose.poc-lab.yaml`) without touching the shared development checkout or the protected `amrudai-dev-20261201-lr02` stack.

## Safety & Isolation Rules
- Holds `~/amrudai-evidence/runtime/platform-dev-runner.lock` via `flock -n` before starting containers (do **not** run live until authorized by a `#391` Lead Note from `gagandsm-max`, either with `#496`+`#499` merged on `main` or from the exact CI-4/4 + Claude-CLI-approved `#499` head per Lead Note 50 R3).
- Sets `STACK_OWNED=1` only after `SMOKE GO` verification, lock acquisition, and cert generation succeed, so failed prechecks or lock contention never execute `docker compose down`.
- Runs `tests/poc_lab_isolated/check_isolation.py --project-name poc-lab` and `docker compose config` offline first; fails closed on any collision or unpinned image digest.
- Uses project `-p poc-lab` and bridge network `poc-lab-net` (zero `--network host` probes), loopback ports (`41432`, `41123`, `41900`, `41379`, `41443`, `41300`, and `41205/udp` only with `STAGE1_ENABLE_FLOW=1`), persistent DB/Valkey volume credentials per volume set under `STAGE1_STATE_DIR` (`0600`), private `10001:10001` mode-`0600` simulator credentials, ephemeral PKI under `/tmp/poc-lab-stage1-smoke-*` (verified with `--cacert`, never `-k`), redacted failure log tails, and project-scoped `docker compose -p poc-lab ... down --remove-orphans` teardown (never `docker system prune` or `volume rm`).

## Usage
```bash
# Offline preflight check only (safe before SMOKE GO; starts zero containers):
./tests/stage1_smoke/run_smoke.sh --preflight-only

# Full live isolated smoke run (ONLY after Lead posts SMOKE GO; refuses to start otherwise):
./tests/stage1_smoke/run_smoke.sh --smoke-go <lead_comment_id>

# Second terminal live watcher (read-only, refreshes every 5s, exits on SMOKE DONE):
./tests/poc_lab_isolated/watch_lab.sh

# When finished, paste the last 40 lines of the newest smoke log:
tail -n 40 "$(ls -1t ~/poc-lab-logs/smoke-*.log | head -n 1)"
```
Logs are written via `tee` to `~/poc-lab-logs/smoke-<YYYYmmdd_HHMM>.log` (directory mode `0700`, log file mode `0600`).

## Steps & Failure Attribution
1. **Isolated stack startup & health** (`keycloak`, `postgres`, `clickhouse`, `clickhouse-migrate`, `kafka`, `valkey`, `core`, `ui`, `sensor-net`, `sensor-infra`, `analytics`, `simulator` `D01` on `UDP:1161`).
2. **Core probe & licence check** (`https://127.0.0.1:41443/api/v1/version`).
3. **UI HTTPS & Nginx reverse proxy** (`https://127.0.0.1:41300/` and `/api/v1/version` — catches `http://core:8443` mismatch).
4. **Sensor mTLS enrolment & desired state** (`https://127.0.0.1:41443/api/v1/sensor/status` vs `PLATFORM_SENSOR_ID`, expected `sensor-net-01`; the infrastructure Sensor uses `sensor-infra-01`). Desired-state HTTP 200 means configuration was published. HTTP 204 is a normal state when Core has not published any desired state yet; other statuses fail.
5. **Operator login, then SNMP (`D01`) & ICMP target registration** (`POST /api/v1/tenants/{id}/entities` — catches OIDC `AUTH_REQUIRED` / empty security directory / missing poll schedule API).
   After registration, step 5a registers the simulator's lab-network address as a management endpoint and publishes an SNMP assignment to `sensor-net-01` on UDP 1161. See [Core polling assignments](../../docs/stage1/CORE_POLL_ASSIGNMENTS.md). The Core and Sensor images must be rebuilt and repinned to include this polling path.
6. **Polled metrics readback** (`GET .../metric-observations?metricId=.1.3.6.1.2.1.2.2.1.8.1&valueKind=NUMERIC` + ClickHouse entity/metric row counts; poll-scheduler defect emitted only on HTTP 200 with zero observations).
7. **Flow ingestion & query** (opt-in with `STAGE1_ENABLE_FLOW=1`; otherwise reported as `SKIP` and counted as neither pass nor fail; counts existing ClickHouse flow rows fail-closed before sending, sends valid RFC NetFlow v5, IPFIX, and sFlow v5 datagrams over `poc-lab-net` to `sensor-net:2055/udp`, also mapped to `127.0.0.1:41205/udp`; requires ClickHouse flow-row increase and HTTP 200 non-empty `GET .../flows/top-talkers`).
7a-7c. **NCM SSH config backup & diff (SMOKE 4; requires `#505`, `#507`, `#508`):** prepares a per-run `0400` (`100:101`) NCM secret key file outside Git mounted `:ro` at `/run/poc-ncm/secret.key` (`PLATFORM_SECRET_KEY_FILE`), starts `sim-ssh-01` (`ncm_ssh_sim.py` on internal port `2222`), registers an SSH entity + management endpoint + stored credential profile + `ACCEPT_NEW` NCM config, triggers backup 1 (verifying redaction and absence of secrets/`contentDigest`), mutates `running-config.txt`, triggers backup 2, reads `GET .../ncm/diffs`, and asserts `status=CURRENT`. Opt out via `STAGE1_ENABLE_NCM=0`.
8. **Protected-stack verification** (asserts `amrudai-dev-20261201-lr02` remained untouched).

## Persistent State and Flow Isolation
The Sensor writes unbound flow datagrams as `FLOW_QUARANTINE_UNBOUND` records into the same spool that carries polled metrics. Core rejects that record type, and the uploader keeps retrying the rejected head batch without logging, so metrics queued behind it are never delivered.

- By default the runner leaves FLOW off and mounts a separate set of volumes named `poc-lab-g3-*`.
- `STAGE1_ENABLE_FLOW=1` enables FLOW and step 7 on its own set, `poc-lab-g3-flow-*`. Flow runs can still block metrics within that set.
- Each set moves the database, Kafka, Valkey and both spool volumes together, because Core ties each Sensor to one spool stream and sequence. Each set has its own credentials in `${STAGE1_STATE_DIR}/db-<set>.env`.
- Earlier `poc-lab-g2-*` and unsuffixed volumes and their `db*.env` files are left untouched. The runner never overwrites an existing `db-<set>.env` or deletes any volumes.

A set is reused across runs. If a metric record is still unacknowledged at teardown and the next run starts after its 24-hour grant and drain window have passed, Core rejects that backlog with `ERR_SENSOR_POLL_DRAIN_EXPIRED`. Look for `Ingestion rejected` in the Core log when step 6 finds no data.
