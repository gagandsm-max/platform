# Isolated POC-Lab Compose & Static Checker (Stage A Isolation Template Only)

POC / NOT_CERTIFIED. Stage A only. Nothing is started, pulled, or stopped.

> **Stage A vs Stage B boundary:** `compose.poc-lab.yaml` is a **Stage A isolation template / skeleton**, not a runnable Stage B compose file yet. Before Stage B (`STAGE B GO`), all of the following runtime prerequisites must be completed and reviewed:
> 1. Pin `simulator` with a verified `@sha256:<64-hex>` digest once `#468` builds (the other 10 services now carry `@sha256:` pins: `kafka` from `main` plus the 9 local host digests reported by Cursor in issue `#391` comment `8117520692`).
> 2. Supply a generated gitignored `lab.env` (never committed) and private mode-`0700` PKI cert mounts matching the final `poc-lab` CA.
> 3. Wire the `#468` `simulator` entrypoint/command and artifact digest once `#468` lands.
> 4. Re-verify `apache/kafka` under `read_only: true` at Stage B startup (`apache/kafka` image config/startup scripts may require an extra bounded `tmpfs` or writable sub-path).

## Files in This Folder
- `compose.poc-lab.yaml`: Project-local (`name: poc-lab`) Stage A isolation skeleton with no fixed `container_name`, project-local `poc-lab-*` volumes/networks, loopback-only host ports (`41432`, `41123`, `41900`, `41379`, `41443`, `41300`), `restart: "no"`, no `privileged`/host-network/`docker.sock`, `read_only: true` with bounded `tmpfs` where needed, allowlisted read-only config/migration mounts (`init.sql`, `migrations`), separate `sensor-*` and `simulator` services on `poc-lab-net`, `apache/kafka` digest from `main` (`.github/workflows/kafka-snapshot-qualification.yml` and `deploy/docker/kafka/STORAGE_MIGRATION.md`), 9 local service digests from Cursor `8117520692`, and `NOT_PINNED` retained only on `simulator` (`NOT_LOCAL` until `#468`).
- `protected_stack.json`: Protected `platform` names, six default ports (`25432, 28123, 29000, 26379, 28443, 23000`) from `main:compose.yaml`, allowlisted read-only repo bind paths (`deploy/docker/postgres/init.sql`, `deploy/docker/clickhouse/migrations`), and host capacity budget (`8` CPU, `32 GiB` RAM, `~23 GiB` free; limit sum `7.25 CPU` / `6144 MiB` RAM, reservations `2.55 CPU` / `2496 MiB` RAM). Contains no host names, IP addresses, MAC addresses, or account names.
- `check_isolation.py`: Stdlib-only fail-closed static checker with top-level/network/volume/service/deploy allow-lists. Fails closed on any non-allowlisted key (`include`, `extends`, `cgroup`, `device_cgroup_rules`, `deploy.replicas`, volume `driver`/`driver_opts`, network `driver_opts`), any `privileged` value other than absent/`false`, unallowlisted or writable bind mounts (e.g. `/:/host`, `/var/run:/h`, `/var/lib/docker/volumes/platform_pg_data/_data`), collisions, fixed `container_name`, external volumes/networks, non-`127.0.0.1` ports, missing `@sha256:` digest pins (`NOT_PINNED`), or resource limit sums exceeding budget.
- `test_check_isolation.py`: Unit tests with failing-first controls covering every rule and C1 escape vector (each mutated compose is refused).

## Exact Offline Commands for Cursor Review (No `up`, `start`, or `pull`)
Run from repository root (offline only):

```bash
# 1. Offline Compose render (config only; no pull, no start)
docker compose -f tests/poc_lab_isolated/compose.poc-lab.yaml config

# 2. Offline JSON render and static checker verification
docker compose -f tests/poc_lab_isolated/compose.poc-lab.yaml config --format json > /tmp/poc-lab-rendered.json
python3 tests/poc_lab_isolated/check_isolation.py --compose /tmp/poc-lab-rendered.json
# Expected exit 1 today: fails closed ONLY on MISSING_DIGEST_PIN (NOT_PINNED) for 'simulator' (NOT_LOCAL).

# 3. Direct YAML check and failing-first test suite
python3 tests/poc_lab_isolated/check_isolation.py
python3 -m unittest -v tests/poc_lab_isolated/test_check_isolation.py
```

## Day-of-Run Steps for the Founder (Plain Words)
1. **Wait for the Lead's go-ahead first.** Do not start or stop anything until the Lead posts `STAGE B GO` and asks you to post your approval comment.
2. **Stop the dev stack only on the Lead's word.** Even though `poc-lab` uses non-colliding ports and names, only stop the protected dev stack if the Lead explicitly tells you to (for CPU/RAM headroom), using only the exact command the Lead gives you. Never run `docker system prune` or delete dev volumes.
3. **Keep wall power plugged in.** Do not run on battery during a multi-hour test or 24-hour soak.
4. **Disable sleep, suspend, and lid-close sleep.** Keep the laptop awake for the entire run.
5. **Pause automatic OS/Docker updates and reboots.** Defer `apt-daily-upgrade` / system updates and restarts until the Lead confirms the run is finished and evidence is saved.
6. **Avoid heavy unrelated apps.** Keep free disk space above the 80% storage-protection threshold and avoid running extra builds or heavy browser/container workloads during the run.
