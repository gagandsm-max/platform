# Stage 1 SMOKE 6 Plan: Headless Browser Check of Operator Screens

POC / NOT_CERTIFIED. Base `main` reference at authoring time: `355473f45fa9fe2c49c91241f0f8d9a0d4dc567d`. This document defines the SMOKE 6 verification plan only; no product code is modified and the isolated lab is not started here.

## 1. Objective

Exercise the real rendered Stage 1 operator screens inside a pinned, permissive-licence headless browser container against the isolated `poc-lab` HTTPS UI (`https://ui:443`) and Keycloak (`https://keycloak:8443/realms/poc-lab`) stack over `poc-lab-net`, verifying:

1. Browser authentication (OIDC login + unauthenticated fail-closed `401` handling)
2. Device list (`ui-009`)
3. Interface chart (`ui-010`, Network Device Detail)
4. Alert list (`ui-055`, Alert Console)
5. Config backup history (`ui-062` / `ui-063`, NCM Overview & Device Configuration)

Zero uncaught browser `pageerror` exceptions, zero unexpected `5xx`/`4xx` API failures during authenticated navigation, and zero leaked secrets or unredacted device credentials in DOM/storage/logs are required for PASS.

## 2. Headless Browser Container & Permissive Licence Selection

- **Runner primitive:** Node + Playwright (`playwright`, **Apache-2.0**) driving open-source headless Chromium (`chromium-headless-shell` / Chromium open-source build, **BSD-3-Clause** plus standard permissive open-source Chromium notices; no proprietary Google Chrome binary, no GPL Selenium Grid runtime).
- **Container & runtime isolation:**
  - Single-use ephemeral test container pinned by immutable `@sha256` digest in `tests/poc_lab_isolated/` (loaded locally via `--pull=never`; built/inspected offline during lab image pin preparation).
  - Runs as non-root UID on `poc-lab-net` with `--read-only` rootfs, bounded `--tmpfs /tmp` and `--tmpfs /dev/shm:rw,nosuid,nodev,size=256m`, `no-new-privileges:true`, and zero host port bindings.
  - **Strict TLS verification:** Mounts only the ephemeral per-run lab CA (`${RUN_DIR}/certs/readers/core/ca.crt:ro`) into the container trust store / NSS DB (`certutil` / `SSL_CERT_FILE` + Chromium trust); `--ignore-certificate-errors` / `-k` is strictly prohibited.
- **OSS Governance Gate (prerequisite before code merge):**
  - Neither `playwright` nor headless Chromium is currently admitted in `project_documentation/Platform_07_OSS_Catalog.md`. Before any SMOKE 6 test PR merges, add the exact pinned package version and container digest as a **test-container-only** (`USE-TOOLING`, never shipped in customer Core, Sensor, Agent, or UI images) entry with full transitive licence/CVE/SBOM check.

## 3. Operator Screen Coverage Matrix & Current Readiness on `main`

| Step | Screen & Workspace ID | Target Behaviour & Core Endpoints | Main Readiness (`355473f4`) & Blocking Prereqs |
| --- | --- | --- | --- |
| `step9a_ui_unauth_fail_closed` | Unauthenticated shell (`ui-009`, `ui-010`) | Visiting UI without a browser session shows explicit unauthenticated/sign-in state; API reads return HTTP `401` and render alert messages rather than empty-estate tables or zeroed charts. | Ready on `main` (`entity-read.ts`, `interface-read.ts`, `OPERATOR_INTERFACE_CHART.md`). |
| `step9b_ui_oidc_login` | Shell header Account / OIDC login flow (`AppShell.tsx`) | Operator clicks Sign in, authenticates through lab Keycloak (`poc-lab` realm) over HTTPS (`ca.crt` trusted), returns with an active browser session, and loads authorized tenant scope (`GET /api/v1/tenants`). | **Blocked on `main`:** `AppShell` currently marks `Account` disabled (`Identity session UI is not wired yet`); needs browser OIDC/session wiring + rebuilt/pinned `platform-ui:dev`. |
| `step9c_ui_device_list` | Device List (`ui-009`, `DeviceList.tsx`) | Renders `poc-sim-d01` (`NETWORK_DEVICE`), `poc-icmp-d10` (`HOST`), and `poc-sim-ssh-01` from `GET /api/v1/tenants/{tenantId}/entities?page=1&limit=50`; verifies page navigation controls match `hasMore`/`page` bounds without losing tenant selection. | Partially ready on `main`; pagination (`PR #509`) must be merged and `platform-ui:dev` rebuilt/pinned in `compose.poc-lab.yaml`. |
| `step9d_ui_interface_chart` | Network Device Detail -> Interfaces (`ui-010`, `DeviceCharts.tsx`, `InterfaceCharts.tsx`) | Selects `poc-sim-d01`, waits for `GET /api/v1/tenants/{tenantId}/entities/{entityId}/interfaces`, picks `SNMP ifIndex 1` + `Operational status` (`.1.3.6.1.2.1.2.2.1.8.1`), reads `GET .../metric-observations`, asserts `Observation response: state OK`, `Latest 1 (up)`, and rendered SVG `<polyline>`/`<circle>` points. | Merged on `main` (`PR #529`); requires `platform-ui:dev` rebuild & digest re-pin in `compose.poc-lab.yaml`. |
| `step9e_ui_alert_list` | Alert Console (`ui-055`) | Navigates via Ctrl/Cmd+K or primary Operate nav to Alert Console (`ui-055`), verifies `200` Core alert read renders active/empty alert contract cleanly without fabricated rows or `404`/`500` console errors. | **Blocked on `main`:** Core alert read API (`PR #501`) and `AlertConsole.tsx` (`PR #503`) must merge and both `platform-core:dev` & `platform-ui:dev` be rebuilt/pinned. |
| `step9f_ui_ncm_history` | NCM Overview / Device Configuration (`ui-062` / `ui-063`) | Navigates to Device Configuration (`poc-sim-ssh-01`), inspects device status (`CURRENT`, `versionCount >= 2`), version history (`GET .../configs`), redacted config (`GET .../configs/{v1}`), and unified diff (`GET /ncm/diffs`); asserts `<redacted:` placeholder and diff hunks render while raw SNMP community (`sim-ro-marker-v1`), SSH password, sealing key, and `contentDigest` **never** appear in DOM text, network assertions, storage, or logs. | **Blocked on `main`:** `NcmController.java` endpoints exist (`#508`), but `ui-062` & `ui-063` in `workspace-registry.ts` are `PENDING_BACKEND` placeholders; requires NCM UI components + `platform-ui:dev` rebuild/pin. |

## 4. Runner Architecture & Safety Boundaries

1. **Reuse SMOKE 5 fixtures (`run_smoke.sh`):**
   - SMOKE 6 extends the same isolated `poc-lab` execution (`-p poc-lab`, `g3` or later volume set, `STAGE1_ENABLE_FLOW=0`, `STAGE1_ENABLE_NCM=1`, canonical lab lock held, explicit `Lead SMOKE GO` comment).
   - Steps `1..7c` seed real telemetry (`poc-sim-d01` `ifOperStatus`) and two real NCM SSH config versions + diff (`poc-sim-ssh-01`) before launching the headless browser check (`step9a..step9f`), ensuring charts and config history render real Core/ClickHouse/PostgreSQL state rather than mocks.
2. **Ephemereal credentials & zero-leak logging:**
   - Browser operator password is read from `${RUN_DIR}/keycloak/...` (mode `0600`, stdin/env-file mount — never CLI arguments).
   - Runner script must log only per-step `PASS`/`FAIL`, HTTP status codes, redacted error reasons, and bounded console error counts — **never** full config text, diff text, tokens, passwords, or community strings. Fail-closed unit tests must verify secret-bearing DOM/API failure paths do not emit secrets (matching `step7b`/`step7c` discipline).
3. **Teardown & isolation guarantees:**
   - Strictly `poc-lab-net` internal access (`https://ui:443`, `https://keycloak:8443`); protected stack `amrudai-dev-20261201-lr02` untouched.
   - Browser container `--rm` finishes before `teardown_lab` executes `docker compose -p poc-lab ... down --remove-orphans` (no `docker system prune` or `volume rm`).

## 5. Exit & Acceptance Gate for SMOKE 6

- **Offline PR checks (no lab start):** `Platform_07_OSS_Catalog.md` entry reviewed, `check_isolation.py` passes with pinned browser container digest, `bash -n` and unit/contract tests pass (`ui` tests + `tests/stage1_smoke/` negative/leak tests), CI `4/4`, independent review APPROVE.
- **Live SMOKE 6 GO criteria:** all Step 2–3 prerequisite UI/Core PRs merged, `platform-core:dev` + `platform-ui:dev` + `platform-sensor:dev` rebuilt from exact `main` and re-pinned in `compose.poc-lab.yaml`, and explicit Lead `SMOKE GO` issued on `#391`.
