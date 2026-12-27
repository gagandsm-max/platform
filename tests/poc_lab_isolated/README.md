# Isolated POC-Lab Compose & Static Checker (Stage A Only)

POC / NOT_CERTIFIED. Stage A only. Nothing is started, pulled, or stopped.

## Files in This Folder
- `compose.poc-lab.yaml`: Project-local (`name: poc-lab`) compose definition with no fixed `container_name`, project-local `poc-lab-*` volumes/networks, loopback-only host ports (`41432`, `41123`, `41900`, `41379`, `41443`, `41300`), `restart: "no"`, no `privileged`/host-network/`docker.sock`, `read_only: true` with bounded `tmpfs` where needed, separate `sensor-*` and `simulator` services on `poc-lab-net`, and `NOT_PINNED` markers where `main` (`3df9b2d1e0548aabd31f5ec23a6a47b3ed342e59`) lacks an existing `@sha256:` image digest (`kafka` uses the existing `main` digest from `.github/workflows/kafka-snapshot-qualification.yml` and `deploy/docker/kafka/STORAGE_MIGRATION.md`).
- `protected_stack.json`: Protected `platform` names and six default ports (`25432, 28123, 29000, 26379, 28443, 23000`) from `main:compose.yaml`, plus the host capacity budget (`8` CPU, `32 GiB` RAM, `~23 GiB` free; limit sum `7.25 CPU` / `6144 MiB` RAM, reservations `2.55 CPU` / `2496 MiB` RAM). Contains no host names, IP addresses, MAC addresses, or account names.
- `check_isolation.py`: Stdlib-only static checker. Fails closed on collisions, fixed `container_name`, external volumes/networks, non-`127.0.0.1` ports (e.g. `0.0.0.0`), missing `@sha256:` digest pins (`NOT_PINNED`), or resource limit sums exceeding budget.
- `test_check_isolation.py`: Unit tests with failing-first controls (every rule tested with a mutated compose that is refused).

## Exact Offline Commands for Cursor Review (No `up`, `start`, or `pull`)
Run from repository root (offline only):

```bash
# 1. Offline Compose render (config only; no pull, no start)
docker compose -f tests/poc_lab_isolated/compose.poc-lab.yaml config

# 2. Offline JSON render and static checker verification
docker compose -f tests/poc_lab_isolated/compose.poc-lab.yaml config --format json > /tmp/poc-lab-rendered.json
python3 tests/poc_lab_isolated/check_isolation.py --compose /tmp/poc-lab-rendered.json
# Expected exit 1 today: fails closed ONLY on MISSING_DIGEST_PIN (NOT_PINNED) for the 10 unpinned services.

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
