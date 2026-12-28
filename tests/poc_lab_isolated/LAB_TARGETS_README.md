# Isolated POC-Lab Target Devices (`compose.lab-targets.yaml`)

POC / NOT_CERTIFIED. Provides deterministic isolated target devices on `poc-lab-net` without touching the protected `amrudai-dev-20261201-lr02` stack or adding host ports beyond the existing loopback-only lab rules.

## Devices & Permissive Licences
| Compose Service | Role | Network Port (internal `poc-lab-net` only) | Implementation & Licence |
| --- | --- | --- | --- |
| `sim-snmp-01` | Simulated SNMP device (`D01`) | `UDP 1161` | `snmpsim 1.2.1` (**BSD-2-Clause**) inside pinned `platform-poc-simulator:dev` |
| `sim-ssh-01` | Simulated SSH/NCM device | `TCP 2222` | [`ncm_ssh_sim.py`](ncm_ssh_sim.py) (clean-room Python script using existing container `cryptography` **Apache-2.0 / BSD-3-Clause**; zero new dependency or licence) |
| `sim-icmp-01` | Simulated ICMP target 1 (`D10`) | ICMP echo | `platform-poc-simulator:dev` (`POC_DEVICE_ID=D10`) |
| `sim-icmp-02` | Simulated ICMP target 2 (`D10`) | ICMP echo | `platform-poc-simulator:dev` (`POC_DEVICE_ID=D10`) |
| `sim-icmp-03` | Simulated ICMP target 3 (`D10`) | ICMP echo | `platform-poc-simulator:dev` (`POC_DEVICE_ID=D10`) |

- Zero host ports are published by `compose.lab-targets.yaml` (all target traffic remains inside `poc-lab-net`; all existing lab published ports remain `127.0.0.1` loopback-only).
- Resource limits total `0.50` CPU / `416 MiB` RAM with `read_only: true`, `no-new-privileges:true`, and bounded `tmpfs`. Alongside `compose.poc-lab.yaml` (`7.00` CPU / `7168 MiB` RAM), the combined stack totals `7.50` CPU / `7584 MiB` RAM, within the `7.50` CPU / `20 GiB` capacity budget.
- No secrets are committed in Git; per-run SNMP and NCM credentials are generated outside the repository with `0600` permissions (owned by UID/GID `10001:10001` for the simulator image) by [`prepare_lab_targets.sh`](prepare_lab_targets.sh).

## Static Verification (Offline Only — Starts Nothing)
```bash
# 1. Compose render check (offline, no containers started)
docker compose -p poc-lab -f tests/poc_lab_isolated/compose.lab-targets.yaml config >/dev/null

# 2. Fail-closed isolation checker (inside pinned python:3.12-slim with --network=none)
docker compose -p poc-lab -f tests/poc_lab_isolated/compose.lab-targets.yaml config --format json > /tmp/poc-lab-targets-rendered.json
docker run --rm --network=none --read-only --tmpfs /tmp:rw,nosuid,nodev,size=16m \
  -v "$(pwd):$(pwd):ro" -v /tmp/poc-lab-targets-rendered.json:/rendered.json:ro -w "$(pwd)" \
  python:3.12-slim@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1 \
  python3 -B tests/poc_lab_isolated/check_isolation.py --compose /rendered.json --repo-root "$(pwd)" --project-name poc-lab --targets-only

# 3. Unit tests (checker + lab targets + offline SSH-2.0 handshake test)
docker run --rm --pull=never --network=none --entrypoint python \
  -v "$(pwd):/work:ro" -w /work \
  platform-poc-simulator:dev@sha256:4703537edae293ee118eafafd365b7e1768001859efae4fa3a21c307607fe674 \
  -B -m unittest -v tests/poc_lab_isolated/test_lab_targets.py
```

## Exact Start & Stop Commands (Only After Lead Authorization)
```bash
# Prepare per-run ephemeral target credentials outside the repository
TARGETS_DIR="$(mktemp -d /tmp/poc-lab-targets-XXXXXX)"
rmdir "$TARGETS_DIR"
bash tests/poc_lab_isolated/prepare_lab_targets.sh "$TARGETS_DIR"

# Start targets onto an already running poc-lab stack (poc-lab-net), no build, no pull
docker compose -p poc-lab \
  -f tests/poc_lab_isolated/compose.lab-targets.yaml \
  -f "${TARGETS_DIR}/compose.targets-override.yaml" \
  up -d --no-build --pull=never

# Stop and remove only the target containers (never docker system prune or volume rm)
docker compose -p poc-lab \
  -f tests/poc_lab_isolated/compose.lab-targets.yaml \
  -f "${TARGETS_DIR}/compose.targets-override.yaml" \
  rm -s -f

# Clean up ephemeral target credentials directory
rm -rf "$TARGETS_DIR"
```
