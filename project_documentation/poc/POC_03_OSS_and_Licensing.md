# POC-03: Open Source and Licensing for the POC

**Version:** 0.4 · **Status:** DRAFT for Master adoption · **Not legal advice.**
Authority: `Platform_07_OSS_Catalog.md` v3.3.0 (the allow-list by approved version). This document does not add to the catalogue; it proposes additions to the Master (§6).
The confidential licensing and entitlement master was not used and is not reproduced here.

## 1. Position

- The catalogue exists and is authoritative. Verified by count: 74 entries; 13 `CURRENT_RUNTIME`, 5 `CURRENT_BUILD_TOOLING`, 44 `APPROVED_NOT_IMPLEMENTED`, 8 `CANDIDATE`, 4 `OPTIONAL_FUTURE`.
- **Commercial redistribution clearance is NOT VERIFIED.** Exact versions, transitive dependencies, container contents and obligations have not been scanned. The earlier "commercial-sale verdict" in workbook v0.1 is withdrawn.
- POC assumption: **Founder-controlled demonstration only; no distribution** to any third party. Handing images, binaries or installers to anyone triggers the release gate (§4).

## 2. Policy (from the Lead Auditor's engineering policy)

| Licence family | Engineering policy |
|---|---|
| MIT, BSD-2/3-Clause, Apache-2.0, PostgreSQL Licence | Generally permitted |
| ISC | Generally permitted, subject to catalogue admission |
| MPL, EPL, LGPL | Mandatory review |
| GPL | Restricted; review the usage and distribution boundary |
| AGPL | Blocked by default |
| SSPL and other source-available licences | Blocked by default |
| Unknown or missing licence | HOLD |
| Commercial or paid dependencies | Not authorised without Founder approval |

Permissive licences still carry notice, licence-text and, where applicable, attribution and patent obligations. A catalogue approval is by version, not permanent.

## 3. Two gates (do not conflate them)

**POC gate (needed for 31 Dec).** Proportionate, uses catalogue-approved tools only, no new service or spend:

| Check | Tool | Test |
|---|---|---|
| Machine-readable SBOM of the exact candidate | Syft (OSS-121) | POC-OSS-01 |
| Unapproved-dependency detection against Platform_07 | diff of SBOM vs catalogue | POC-OSS-01 |
| Container image inventory and licence and vulnerability scan | Trivy (OSS-122) | POC-OSS-02 |
| Blocked licences (AGPL, SSPL, unknown) | Trivy / SBOM | POC-OSS-02 |
| GPL components in base images listed with boundary and a Founder decision | Syft / Trivy | POC-OSS-02 |
| Critical vulnerabilities each with owner or exception | Trivy | POC-OSS-02 |
| Secrets scan | Trivy secret scanner | POC-GRD-03 |

Verify first whether any of these tools is already wired in CI; the catalogue lists them `APPROVED_NOT_IMPLEMENTED`, so assume not until shown.

**Release gate (before any distribution; not part of the POC).** Complete OSS register: inventory across the ten categories OSS-AUD-001 to 010; exact candidate manifest; SBOM (SPDX and CycloneDX per REQ-OSS-004); runtime vs development classification; licence compatibility review; unapproved-dependency detection; vulnerability inventory; third-party notices; container image inventory; commercial distribution clearance (counsel). ORT and ScanCode are used here. This gate is the Master's deliverable for the selected candidate; the POC does not claim it.

## 4. Inventory categories (Lead Auditor)

| ID | Category | POC status |
|---|---|---|
| OSS-AUD-001 | Direct runtime dependencies | Partly screened (workbook OSS_Licence); NOT VERIFIED |
| OSS-AUD-002 | Transitive dependencies | NOT VERIFIED |
| OSS-AUD-003 | Build dependencies | NOT VERIFIED |
| OSS-AUD-004 | Testing dependencies (simulators, frameworks, browser automation) | NOT VERIFIED; simulator not in catalogue |
| OSS-AUD-005 | Container base images and OS packages | NOT VERIFIED |
| OSS-AUD-006 | Vendored source (local cilium/ebpf replacement, v0.22.0 with two named backports) | Governed by OSS-124; not re-verified |
| OSS-AUD-007 | Frontend assets (fonts, icons, JS, CSS, charts) | NOT VERIFIED |
| OSS-AUD-008 | AI components | Not in the NMS POC path |
| OSS-AUD-009 | Distribution dependencies | Out of scope for the POC |
| OSS-AUD-010 | Engineering infrastructure (CI/CD, scanners) | NOT VERIFIED |

Every inventory record must carry: name, exact version and upstream source; licence and redistribution obligations; direct or transitive; runtime, build-only, test-only or optional; source path, checksum and provenance; known vulnerabilities and remediation; shipped to customers or internal; approval status and restrictions.

## 5. Open items that decide POC scope

| # | Item | Needed for | Owner |
|---|---|---|---|
| 1 | Logback licence election (EPL-1.0 vs LGPL-2.1) | Release gate | **HELD** (Founder or counsel); not decided here |
| 2 | GPL and other components in the actual base images (Alpine layers; Core, Sensor, Analytics Dockerfiles not inspected) | POC-OSS-02 | Master with Syft/Trivy output |
| 3 | **Resolved at manifest level (11 Dec):** `ui/package.json` at `85441a20` lists only react and react-dom; no chart library, so no admission is needed. The lockfile (116 entries, 115 licence fields per the Lead Auditor) is metadata only; transitive licences remain unscanned | POC-OSS-01 | Master |
| 4 | SNMP simulator for the lab | Lab | See §6 |
| 5 | Is any scanner already wired in CI | POC-OSS-02 | Master |
| 6 | Playwright and Locust exact versions | Test tooling | Master (catalogue lists them as USE-TEST and CANDIDATE-TEST) |

## 6. Build-versus-reuse: where open source should replace custom code

Principle (Platform_07 §1): libraries and infrastructure over custom reimplementation; do not embed another complete NMS as authority. The licences below come from the reviewer's general knowledge, **not** from verification; each addition needs catalogue admission by exact version first, and every added dependency raises the admission burden, so prefer what is already admitted for the 31 Dec window.

**Already approved, use instead of building (catalogue):**
- GoSNMP for SNMP; `x/net/icmp` for ICMP; do not hand-write BER or ICMP.
- Kafka, PostgreSQL, ClickHouse, Valkey as already wired.
- For POC UI graphs and tables: ECharts, TanStack Table and TanStack Query are approved but not yet wired; use only if PR 385 does not already supply working equivalents, and admit exact versions first. Custom SVG or plain tables need no catalogue entry.
- Syft, Trivy, ORT, ScanCode for compliance evidence rather than hand-built scripts.

**Proposed additions, test-only (the Master decides; each is a proposal, not an approval):**

| Need | Candidate | Note |
|---|---|---|
| Deterministic SNMP simulator | An already admitted test fixture if any; otherwise a qualified simulator such as snmpsim (believed BSD-2-Clause; confirm) | Largest gap. Synthetic recordings only (REQ-OSS-006/007). Never shipped. |
| Per-test throwaway containers for L2 | Testcontainers (believed MIT; confirm) | Also removes the `down -v` hazard of shared Compose state. Optional. |
| Network fault injection | Docker pause/stop/kill and the Linux `tc`/`netem` tools first; Toxiproxy (believed MIT) only if needed | Do not write custom chaos code. |
| Load generation (P1) | Locust (catalogue: CANDIDATE-TEST, MIT) | **Do not use k6**: believed AGPL-3.0, which the policy blocks by default. |
| Do not use | Prometheus Alertmanager as the alert engine; Grafana embedded; NetBox as IPAM authority; Elasticsearch as store | All rejected in Platform_07 §4 |

**Where reuse does not apply:** availability qualification, alert qualification, discovery governance, batch and ACK semantics, and the lab oracle are product logic; the catalogue says Platform owns them.

## 7. Proposed catalogue rows (for the Master to adopt or reject)

Text for Platform_07 §10 (Development and test tooling), to be added only after exact-version admission:

| Capability | Tool | Posture | Decision | Boundary |
|---|---|---|---|---|
| SNMP device simulation | (to be selected; see §6) | Permissive (confirm at pinned version) | CANDIDATE: TEST | Test lab only; never shipped; synthetic data |
| Ephemeral integration containers | Testcontainers | Permissive (confirm) | CANDIDATE: TEST | Test only |
| Browser E2E | Playwright | Apache-2.0 (catalogue) | USE: TEST (pin version) | Test only |
| HTTP load | Locust | MIT (catalogue) | CANDIDATE: TEST (pin version) | Test only |

## 7a. Findings added 11 Dec 2026 (candidate `85441a20` unless stated)

| Finding | Evidence level |
|---|---|
| Base images are tag-pinned, not digest-pinned: core `eclipse-temurin:21-jre-alpine`, sensor `alpine:3.20`, agent `alpine:3.24` (version skew), ui `node:20-alpine` then `nginx:1.27-alpine`, analytics `python:3.12-slim`. Platform_15 §3.3 requires pinned base images with recorded digests | Dockerfile source (reviewer on main; Lead Auditor on the candidate lines) |
| The Temurin JRE layer and Alpine, Debian and nginx layers carry GPL-family components (boundary and decision open); Alpine 3.20 may be past end of life | Reviewer knowledge, not verified |
| No Syft, Trivy, ORT, ScanCode, SPDX or CycloneDX step in `platform-ci.yml` or `rt03-hosted-qual.yml`; indirectly invoked scanning not excluded | Source search and Lead Auditor read |
| The candidate's Platform_07 differs from the earlier copy (for example OSS-010 Keycloak 26.8.2 now selected, digest-pinned); the earlier 74-entry split must be recomputed against the candidate | Lead Auditor |
| Round 3 (Lead Auditor): no new OSS dependency is justified by the audit; TCP corroboration reuses the existing bounded TCP collector in the Sensor | Lead Auditor |
| Commercial redistribution clearance remains a separate release gate; no Logback licence election is made | Unchanged |

## 8. What this document does not claim

No dependency is cleared for sale. No transitive tree was scanned. No container was scanned. No scanner is shown to be wired. The OSS_Licence sheet in the workbook is an engineering screen only.
