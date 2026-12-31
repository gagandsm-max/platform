# Isolated POC-Lab Compose & Static Checker (Stage A Isolation Template Only)

POC / NOT_CERTIFIED. Stage A only. Nothing is started, pulled, or stopped.

> **Runtime prerequisites:** `compose.poc-lab.yaml` pins all 12 services to verified `@sha256:` digests. Before any `SMOKE GO` startup, supply (via a per-run smoke compose override outside `compose.poc-lab.yaml`):
> 1. A generated gitignored `lab.env` (never committed) and private mode-`0700` PKI cert mounts matching the final `poc-lab` CA.
> 2. `simulator` device ID/port/credentials env & mounts (`POC_DEVICE_ID`, `POC_SNMP_PORT`, `POC_CREDENTIALS_FILE`).
> 3. Re-verify `apache/kafka` under `read_only: true` at runtime (`apache/kafka` image startup may require an extra bounded `tmpfs` or writable sub-path).

## Files in This Folder
- `compose.poc-lab.yaml`: Project-local (`name: poc-lab`) isolated compose definition with no fixed `container_name`, project-local `poc-lab-*` volumes/networks, loopback-only host ports (`41432`, `41123`, `41900`, `41379`, `41443`, `41300`), `restart: "no"`, no `privileged`/host-network/`docker.sock`, `read_only: true` with bounded `tmpfs` where needed, allowlisted read-only config/migration mounts (`init.sql`, `migrations`), separate `sensor-*` and `simulator` services on `poc-lab-net`, `apache/kafka` digest from `main`, 9 local service digests from Cursor `8117520692`, and `simulator` digest built locally offline (`platform-poc-simulator:dev@sha256:4703537edae293ee118eafafd365b7e1768001859efae4fa3a21c307607fe674`).
- `protected_stack.json`: Protected `platform` names, six default ports (`25432, 28123, 29000, 26379, 28443, 23000`) from `main:compose.yaml`, allowlisted read-only repo bind paths (`deploy/docker/postgres/init.sql`, `deploy/docker/clickhouse/migrations`), and host capacity budget (`8` CPU, `32 GiB` RAM, `~23 GiB` free; limit sum `7.50 CPU` / `7168 MiB` RAM, reservations `2.75 CPU` / `3008 MiB` RAM). Contains no host names, IP addresses, MAC addresses, or account names.
- `check_isolation.py`: Stdlib-only fail-closed static checker with top-level/network/volume/service/deploy allow-lists. Fails closed on any non-allowlisted key (`include`, `extends`, `cgroup`, `device_cgroup_rules`, `deploy.replicas`, volume `driver`/`driver_opts`, network `driver_opts`), any `privileged` value other than absent/`false`, unallowlisted or writable bind mounts (e.g. `/:/host`, `/var/run:/h`, `/var/lib/docker/volumes/platform_pg_data/_data`), collisions, fixed `container_name`, external volumes/networks, non-`127.0.0.1` ports, missing `@sha256:` digest pins (`NOT_PINNED`), or resource limit sums exceeding budget.
- `test_check_isolation.py`: Unit tests with failing-first controls covering every rule and C1 escape vector (each mutated compose is refused).

## Operator Login
The lab Compose file configures Core to use the lab Keycloak service. See [OPERATOR_LOGIN.md](OPERATOR_LOGIN.md) for the design, resource allocation, and per-run credential preparation.

## Isolated Target Devices (SNMP + SSH/NCM + 3 ICMP)
See [LAB_TARGETS_README.md](LAB_TARGETS_README.md) and [compose.lab-targets.yaml](compose.lab-targets.yaml) for the isolated simulated targets (`sim-snmp-01`, `sim-ssh-01`, `sim-icmp-01`..`03`), permissive licence inventory, and exact start/stop commands.

## Network Egress Decision (`poc-lab-net`)
- Per Lead ruling (Issue `#391` Lead Note 50 R1), `poc-lab-net` keeps `driver: bridge` without `internal: true`, because Compose `internal: true` blocks host access to the loopback-only published `127.0.0.1:41*` service ports required by the smoke runner and UI verification.
- **Residual risk**: lab containers on `poc-lab-net` can initiate outbound network egress unless blocked by host firewall rules. In Stage 1 POC runs, all 12 services use pre-pulled digest-pinned images (`--pull=never`), ephemeral per-run `lab.env` secrets, and zero host credentials.

## Exact Offline Commands for Review (Compose / Containerized, No `up`, `start`, or `pull`)
Run from repository root using the pinned `simulator` image in Compose (or the pinned `python:3.12-slim` image with `--network=none --read-only`); `check_isolation.py` uses Python stdlib only and installs no dependencies on the host:

```bash
# 1. Offline Compose render (config only; no pull, no start)
docker compose -p poc-lab -f tests/poc_lab_isolated/compose.poc-lab.yaml config

# 2. Offline JSON render and static checker verification inside the pinned container (no network)
docker compose -p poc-lab -f tests/poc_lab_isolated/compose.poc-lab.yaml config --format json > /tmp/poc-lab-rendered.json
docker run --rm --network=none --read-only --tmpfs /tmp:rw,nosuid,nodev,size=16m \
  -v "$(pwd):$(pwd):ro" -v /tmp/poc-lab-rendered.json:/rendered.json:ro -w "$(pwd)" \
  python:3.12-slim@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1 \
  python3 -B tests/poc_lab_isolated/check_isolation.py --compose /rendered.json --repo-root "$(pwd)" --project-name poc-lab
# Expected exit 0 (PASS): all 12 services carry verified @sha256 digest pins.

# 3. Direct YAML check and failing-first test suite via Compose (--no-deps --pull=never) or --network=none container
docker compose -p poc-lab -f tests/poc_lab_isolated/compose.poc-lab.yaml run --rm --no-deps --pull=never \
  --entrypoint python3 -e PYTHONDONTWRITEBYTECODE=1 -v "$(pwd):/work:ro" -w /work \
  simulator -B -m unittest -v tests/poc_lab_isolated/test_check_isolation.py
# Networkless equivalent (leaves no Compose network behind):
docker run --rm --network=none --read-only --tmpfs /tmp:rw,nosuid,nodev,size=16m \
  -v "$(pwd):/work:ro" -w /work \
  python:3.12-slim@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1 \
  python3 -B -m unittest -v tests/poc_lab_isolated/test_check_isolation.py
```

## Day-of-Run Steps for the Founder (Plain Words)
1. **Wait for the Lead's go-ahead first.** Do not start or stop anything until the Lead posts `SMOKE GO` (or `STAGE B GO` where applicable) and asks you to proceed.
2. **Run the smoke test in terminal 1** (only after `SMOKE GO`):
   ```bash
   tests/stage1_smoke/run_smoke.sh --smoke-go <lead_comment_id>
   ```
3. **Watch live progress in a second terminal:**
   ```bash
   tests/poc_lab_isolated/watch_lab.sh
   ```
   It clears and refreshes every 5 seconds with `poc-lab` container names/statuses, the redacted last 20 lines of the newest `~/poc-lab-logs/smoke-*.log`, and elapsed time, and exits with `LAB RUN FINISHED` when `SMOKE DONE` appears.
4. **When finished, paste the last 40 lines of the newest smoke log:**
   ```bash
   tail -n 40 "$(ls -1t ~/poc-lab-logs/smoke-*.log | head -n 1)"
   ```
5. **Stop the dev stack only on the Lead's word.** Even though `poc-lab` uses non-colliding ports and names, only stop the protected dev stack if the Lead explicitly tells you to (for CPU/RAM headroom), using only the exact command the Lead gives you. Never run `docker system prune` or delete dev volumes.
6. **Keep wall power plugged in.** Do not run on battery during a multi-hour test or 24-hour soak.
7. **Disable sleep, suspend, and lid-close sleep.** Keep the laptop awake for the entire run.
8. **Pause automatic OS/Docker updates and reboots.** Defer `apt-daily-upgrade` / system updates and restarts until the Lead confirms the run is finished and evidence is saved.
9. **Avoid heavy unrelated apps.** Keep free disk space above the 80% storage-protection threshold and avoid running extra builds or heavy browser/container workloads during the run.
