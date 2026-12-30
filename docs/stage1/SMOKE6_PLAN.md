# Stage 1 SMOKE 6 Plan: Headless Browser Check of Operator Screens

POC / NOT_CERTIFIED. Base `main` reference: `521673c4ceef049bbf10348e5cd1fc5460bd9e98`. This document defines the SMOKE 6 verification plan only; no product code is modified and the isolated lab is not started here.

## 1. Objective

Exercise the real rendered Stage 1 operator screens inside a pinned headless browser container against the isolated `poc-lab` HTTPS UI (`https://127.0.0.1:41300` via a small loopback forwarder inside the browser container to `ui:443` over `poc-lab-net`) and Keycloak (`https://keycloak:8443/realms/poc-lab`, proxied behind UI `/idp/`), verifying:

1. Browser authentication (OIDC login + unauthenticated fail-closed `401` handling)
2. Device list (`ui-009`)
3. Interface chart (`ui-010`, Network Device Detail)
4. Alert list (`ui-055`, Alert Console)
5. Config backup history (`ui-062` / `ui-063`, NCM Overview & Device Configuration)

Zero uncaught browser `pageerror` exceptions, zero unexpected `5xx`/`4xx` API failures during authenticated navigation, and zero leaked secrets or unredacted device credentials in DOM/storage/logs are required for PASS.

## 2. Headless Browser Container & OSS / Licence Selection

- **Runner primitive:** Node + Playwright (`playwright`, **Apache-2.0**) driving headless browser engine (`chromium-headless-shell` / Chromium or equivalent in the pinned container).
  - **Licence status (important):** Playwright is Apache-2.0, **not** "Chromium is permissive-only". Chromium carries LGPL components (including WebKit-derived code and FFmpeg; see Qt WebEngine licensing documentation for examples). The exact third-party component licences and transitive dependencies of the specific `chromium-headless-shell` / Playwright container build are currently **`UNVERIFIED`**.
- **OSS Governance Gate (prerequisite before browser harness code merges):**
  - Playwright is **already listed** in `project_documentation/Platform_07_OSS_Catalog.md` (line 284: `Browser/UI E2E | Playwright | Apache-2.0 | USE — TEST | Test tooling only`).
  - Only **Chromium** (and the exact pinned browser image/binary digest) is not yet listed in `Platform_07_OSS_Catalog.md`. Before any browser harness PR merges, verify the exact build licences and transitive SBOM/CVE scan and add the Chromium / pinned browser image entry as test-container-only tooling (`USE — TEST`, never shipped in customer Core, Sensor, Agent, or UI images).
- **Container & runtime isolation:**
  - Single-use ephemeral test container pinned by immutable `@sha256` digest in `tests/poc_lab_isolated/` (loaded locally via `--pull=never`; inspected offline during lab image preparation).
  - Runs as non-root UID on `poc-lab-net` with `--read-only` rootfs, bounded `--tmpfs /tmp` and `--tmpfs /dev/shm:rw,nosuid,nodev,size=256m`, `no-new-privileges:true`, and zero host port bindings.
  - **Loopback access via in-container forwarder (untested):** Inside its own container on `poc-lab-net`, the harness listens on `127.0.0.1:41300` and forwards TCP connections to `ui:443` so the test browser navigates to `https://127.0.0.1:41300`. Sign-in stays strictly loopback-only without changing the Keycloak realm (`redirectUris` remains exact loopback) or publishing Keycloak on the host; the per-run lab certificate already includes `127.0.0.1` SAN. *Status: planned design only, untested.*
  - **Strict TLS verification:** Trusts only the ephemeral per-run lab CA (`${RUN_DIR}/certs/readers/core/ca.crt:ro`, which signs both `ui` and `keycloak` certificates); certificate-bypass flags (`--ignore-certificate-errors`, `-k`, `ignoreHTTPSErrors`) are strictly prohibited.

## 3. Operator Screen Coverage Matrix & Readiness on `main` (`521673c4`)

| Step | Screen & Workspace ID | Target Behaviour & Core Endpoints | Main Readiness (`521673c4`) & Blocking Prereqs |
| --- | --- | --- | --- |
| `step9a_ui_unauth_fail_closed` | Unauthenticated shell (`ui-009`, `ui-010`) | Visiting UI without a browser session shows explicit unauthenticated/sign-in state; API reads return HTTP `401` and render alert messages rather than empty-estate tables or zeroed charts. | Ready on `main` (`entity-read.ts`, `interface-read.ts`, `OPERATOR_INTERFACE_CHART.md`). |
| `step9b_ui_oidc_login` | Shell header Account / OIDC login flow (`AppShell.tsx` + `keycloak`) | Harness opens `https://127.0.0.1:41300/` (via the in-container forwarder to `ui:443`; *untested*), clicks Sign in, authenticates through Keycloak (`poc-lab` realm via UI `/idp/`) over HTTPS (`ca.crt` trusted), returns to `https://127.0.0.1:41300/oidc/callback` with an active in-memory session, and loads authorized tenant scope (`GET /api/v1/tenants`). | **Blocked on `main` (blocks `step9b`–`step9f`):** (1) **Missing UI sign-in:** `AppShell.tsx` leaves `Account` `disabled` (`Identity session UI is not wired yet`) with no OIDC session redirect/token wiring; (2) **Keycloak realm blocker:** in `tests/poc_lab_isolated/keycloak-realm.json`, the lab's only client (`poc-lab-operator`) is confidential (`publicClient: false`), has **`standardFlowEnabled: false`**, and has empty **`redirectUris: []`** / **`webOrigins: []`**. Browser login requires a **separate public UI client** (PKCE authorization-code flow, `standardFlowEnabled: true`, **exact loopback redirect addresses and no wildcard**, e.g. `https://127.0.0.1:41300/oidc/callback`), leaving the confidential `poc-lab-operator` client and realm flow unchanged (Issue #391 comment `8216959608`, item 3). The container browser reaches `https://127.0.0.1:41300` via its internal forwarder to `ui:443` (*untested*). Also requires `platform-ui:dev` rebuild & digest re-pin. |
| `step9c_ui_device_list` | Device List (`ui-009`, `DeviceList.tsx`) | Renders `poc-sim-d01` (`NETWORK_DEVICE`), `poc-icmp-d10` (`HOST`), and `poc-sim-ssh-01` from `GET /api/v1/tenants/{tenantId}/entities?page=1&limit=50`; verifies page navigation controls match `hasMore`/`page` bounds without losing tenant selection. | **UI/Core code merged on `main`** (`PR #509`); **blocked for live SMOKE 6** by `step9b` OIDC sign-in & Keycloak realm flow, plus `platform-ui:dev` digest re-pin. |
| `step9d_ui_interface_chart` | Network Device Detail -> Interfaces (`ui-010`, `DeviceCharts.tsx`, `InterfaceCharts.tsx`) | Selects `poc-sim-d01`, waits for `GET /api/v1/tenants/{tenantId}/entities/{entityId}/interfaces`, picks `SNMP ifIndex 1` + `Operational status` (`.1.3.6.1.2.1.2.2.1.8.1`), reads `GET .../metric-observations`, asserts `Observation response: state OK`, `Latest 1 (up)`, and rendered SVG `<polyline>`/`<circle>` points. | **UI/Core code merged on `main`** (`PR #510`, `PR #511`, `PR #529`); **blocked for live SMOKE 6** by `step9b` OIDC sign-in & Keycloak realm flow, plus `platform-ui:dev` digest re-pin. |
| `step9e_ui_alert_list` | Alert Console (`ui-055`, `AlertConsole.tsx`) | Navigates to Alert Console (`ui-055`), verifies `200` Core alert read renders populated alerts or normal empty-state contract (`ALERT_EMPTY_STATE`) cleanly without fabricated rows or `404`/`500` console errors. | **UI/Core code merged on `main`** (`PR #501`, `PR #503`, `PR #533`); **blocked for live SMOKE 6** by `step9b` OIDC sign-in & Keycloak realm flow, plus `platform-core:dev` / `platform-ui:dev` digest re-pin. |
| `step9f_ui_ncm_history` | NCM Overview / Device Configuration (`ui-062` / `ui-063`) | Navigates to Device Configuration (`poc-sim-ssh-01`), inspects device status (`CURRENT`, `versionCount >= 2`), version history (`GET .../configs`), redacted config (`GET .../configs/{v1}`), and unified diff (`GET /ncm/diffs`); asserts `<redacted:` placeholder and diff hunks render while raw SNMP community (`sim-ro-marker-v1`), SSH password, sealing key, and `contentDigest` **never** appear in DOM text, network assertions, storage, or logs. | **Blocked on `main`:** Core `NcmController.java` endpoints exist (`#508`), **but the NCM backup history UI screens do not exist yet** (`ui-062` and `ui-063` remain `PENDING_BACKEND` placeholders in `workspace-registry.ts` / `WorkspaceHost.tsx`). Requires implementing NCM UI components + `step9b` OIDC login + `platform-ui:dev` rebuild/pin. |

## 4. Runner Architecture & Secret-Safe Artifact Boundaries

1. **Reuse SMOKE 5 fixtures (`run_smoke.sh`):**
   - SMOKE 6 extends the same isolated `poc-lab` execution (`-p poc-lab`, `g3` or later volume set, `STAGE1_ENABLE_FLOW=0`, `STAGE1_ENABLE_NCM=1`, canonical lab lock held, explicit `Lead SMOKE GO` comment).
   - Steps `1..7c` seed real telemetry (`poc-sim-d01` `ifOperStatus`) and two real NCM SSH config versions + diff (`poc-sim-ssh-01`) before launching the headless browser check (`step9a..step9f`), ensuring charts and config history render real Core/ClickHouse/PostgreSQL state rather than mocks.
2. **Ephemeral credentials, Playwright recording off, and zero raw error logging:**
   - Browser operator password is read from `${RUN_DIR}/keycloak/...` (mode `0600`, stdin only — never CLI arguments or container env vars).
   - **Traces, HAR recording, video recording, and Playwright automatic failure screenshots MUST be turned OFF** (`trace: 'off'`, `recordHar` disabled, `recordVideo` disabled, `screenshot: 'off'`). Capture login view only **before** typing credentials; never capture raw DOM dumps or failure artifacts automatically.
   - **Never log raw Playwright exception messages, call logs, or stack traces:** Playwright call-log error text can echo typed input values or sensitive element values. Log only fixed/sanitized step names, HTTP status codes, and bounded failure codes after redaction. Fail-closed unit tests must verify secret-bearing DOM/API/auth failures never emit secrets.
3. **Teardown & isolation guarantees:**
   - Strictly `poc-lab-net` internal access (`127.0.0.1:41300` forwarded inside the browser container to `ui:443`; UI proxies `/idp/` to `keycloak:8443`); protected stack `amrudai-dev-20261201-lr02` untouched.
   - Browser container `--rm` finishes before `teardown_lab` executes `docker compose -p poc-lab ... down --remove-orphans` (no `docker system prune` or `volume rm`).

## 5. Exit & Acceptance Gate for SMOKE 6

- **Offline PR checks (no lab start):** Chromium / pinned browser image entry + verified licence & SBOM added to `Platform_07_OSS_Catalog.md`, `check_isolation.py` passes with pinned browser container digest, `bash -n` and unit/contract tests pass (`ui` tests + `tests/stage1_smoke/` negative/leak tests), CI `4/4`, independent review APPROVE.
- **Live SMOKE 6 GO criteria:** `AppShell.tsx` OIDC sign-in + separate Keycloak public UI client (PKCE `standardFlowEnabled: true`, exact loopback redirect addresses and no wildcard, leaving `poc-lab-operator` unchanged), NCM UI (`ui-062`/`ui-063`) implemented and merged, `platform-core:dev` + `platform-ui:dev` + `platform-sensor:dev` rebuilt from exact `main` and re-pinned in `compose.poc-lab.yaml`, and explicit Lead `SMOKE GO` issued on `#391`.
