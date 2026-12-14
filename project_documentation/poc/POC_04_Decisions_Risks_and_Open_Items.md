# POC-04: Decisions, Risks and Open Items

**Version:** 0.4 · **Status:** DRAFT · Maintained by the independent reviewer · Updated 11 Dec 2026, 17:00 IST

> Status note (14 Dec 2026): this document records the 11 Dec position. Later decisions (builders, one-machine lab, parked WP-F1 stack, Stage B gate) are in `README.md` of this folder and in `POC_16_Tool_Ledger_and_Operating_Model.md`. Risk R11 (shared host) is now live: the Founder has one machine; see the Stage B conditions in the README.

## 1. Decision register (Lead Auditor, 11 Dec 2026)

| # | Decision | Status |
|---|---|---|
| D1 | POC objective: demonstrable pure-NMS POC, POC / NOT_CERTIFIED | ACCEPTED |
| D2 | Methodology: Test, fix, integrate, verify, demo, accept | ACCEPTED |
| D3 | Test catalogue | ACCEPTED WITH CHANGES (v0.2 applies them) |
| D4 | Lab of 10 simulated devices | ACCEPTED IN PRINCIPLE |
| D5 | L1 / L2 / L3 | ACCEPTED |
| D6 | Parameters | CONDITIONAL (Pass_Params status) |
| D7 | Workbook as acceptance authority | REJECTED as implemented; now a reporting interface |
| D8 | ICMP display-only POC | REJECTED |
| D9 | Candidate selection (PR 384 vs 385) | HOLD FOR EVIDENCE |
| D10 | OSS commercial clearance | NOT VERIFIED |
| D11 | Testing authorisation | HOLD |

## 2. Auditor corrections and where each is applied

| Correction | Applied in |
|---|---|
| ICMP into the existing qualification; five distinct outcomes; No Data ≠ Device Down | POC-01 §4; AVL-01, 03 to 05, 08 to 12 |
| Atomic batch contract; no invented terminal settlement | POC-01 §5; AVL-02A to 02H |
| ACK boundary vs ClickHouse persistence; reconciliation | POC-01 §5; REC-04 |
| Workbook false-greens | Workbook v0.2 formulas; POC-01 §10; GRD-02 |
| Stage applicability | POC-01 §3; Req columns |
| Governed discovery lifecycle | POC-01 §6; DSC-01, 02, 04, 05 |
| Counter and speed validity | POC-01 §7; SNM-12, 13, 14 |
| Security positive controls | POC-01 §8; ENR, SEC |
| DEP-03 destructive-command hazard | POC-01 §9; POC-02 §4; DEP-03 |
| Parameters, completeness split | Pass_Params; P-27 to P-31 |
| Licensing wording | POC-03; OSS_Licence |
| Freeze 26 Dec, soak by 27 Dec | POC-00 §4 |

## 3. Candidate source comparison (PR #384 vs PR #385): minimum evidence

Read-only facts (11 Dec 2026). Main is `3dd7b357`.

| Aspect | PR #385 | PR #384 |
|---|---|---|
| Title | Integrated Agent inventory, provisioning and operational intelligence | Discovery and monitoring integration |
| Branch head | `85441a2029d3bd80bcd41c6f02151e1c74df629f` ("reuse fixture transaction manager in concurrency evaluator", 11 Dec 08:39Z) | `4a91c2d4` ("Disambiguate ObjectMapper supplier in PostgreSQL placement fixture") |
| CI | **All four jobs succeeded** on run 48747329687 (check runs read 11 Dec; integration job completed 09:15Z). Predecessor head `8bfdfcc6` failed unit compile, run 48745305468, preserved | Not re-checked |
| Size and state | Draft; mergeable_state clean; 185 commits; 706 files changed; +114,992 / −651 | |
| Author's own caveats (PR body) | Hosted engineering evidence only; local heavy runs on HOLD; "complete customer workflows and formal acceptance remain separate"; S00 HOLD, S01 NOT_ADMITTED, production NO-GO | |
| Reported test counts (author statement, not independently counted) | 1,558 Java unit; 444 PostgreSQL; 440 UI; integration 20/20 | |
| Content seen in commit titles | Discovery lease fencing, V033/V034/V036 migrations, Agent inventory reads, operational-intelligence hardening, Cursor UI, RT03 foundation, many fixture fixes | Discovery, operational intelligence, V033 composition |
| Overlap | Several commits share substance with #384 under different SHAs (rebase or cherry-pick suspected) | |

**Not verified:** commit ancestry; migration compatibility; any #384 facts (its source was not read); the `CORROBORATED` label defect (see §3.1); retention TTL; coverage of the 24 mandatory NMS capabilities; lockfile and transitive packages; whether typed ICMP rows are persisted to ClickHouse.

### 3.1 Verified source facts at PR #385 head `85441a20` (read-only, 11 Dec 2026)

| # | Fact | How verified | Consequence for the POC |
|---|---|---|---|
| F1 | Core ingest now routes `icmp_observation_v1` (and `SYSLOG_EVENT` and four flow packet types) through `TypedEvidenceDecoder` into `CanonicalTypedObservation`; typed results travel in `TelemetryObservationBatch`. On main, `IcmpObservationDecoder` is referenced only by its own test (no `TypedEvidenceDecoder`). | Read `IngestionValidator.java` and `TypedEvidenceDecoder.java` at the head; code search on main | The #218 rejection (ERR_UNSUPPORTED_RECORD_TYPE for ICMP) appears **resolved at ingest on #385, not on main**. Test AVL-01 must still prove it end to end. |
| F2 | `IngestionValidator` throws on the first bad record, so the whole batch is rejected; "partial source record ACK is prohibited"; typed evidence may not masquerade as numeric. | Same file | Consistent with the atomic batch contract and AVL-02D. |
| F3 | A code comment in the validator says ICMP "keeps Issue #218 characterization deeper in the envelope path", which contradicts F1 | Same file | Stale comment or surviving test oracle; to be cleared by the Master (do not rely on either). |
| F4 | `IcmpQuality` is GOOD / PARTIAL / UNKNOWN and "never invents DEVICE_DOWN"; `IcmpEvidence` keeps loss and RTT nullable and carries `errorCode` | Read both files | Good alignment with "No Data ≠ Device Down". |
| F5 | The string `CORROBORATED` has **no hit in Core code on main** and is not in the ICMP quality enum on #385. Code search does not index branches, so the reported label defect is neither confirmed nor refuted for #385 | Code search; file reads | Stays UNVERIFIED; AVL-11 checks it by source reading at the frozen SHA. |
| F6 | `HealthQueryService` (the health read model) never references ICMP or typed evidence. UP requires fresh numeric or counter values with GOOD quality and no breached policy. No numeric values gives UNKNOWN or NO_DATA. Collector OFFLINE or DEGRADED gives MONITORING_DEGRADED. **DOWN appears only if an open alert carries semantic state DOWN.** | Read the full class | Sensor-offline never DOWN is already implemented (AVL-08 direction). An ICMP-only host (D10) would read UNKNOWN or NO_DATA, and "SNMP failed, ICMP ok" would read NO_DATA or MONITORING_DEGRADED, **not** "reachable, SNMP degraded" (inference from the class; not executed). |
| F7 | Alerting is a policy engine: `ThresholdExprV1` kinds STATIC, DURATION, CONSECUTIVE, RATE, BASELINE, MISSING, COMPOSITE, GROUP, DEPENDENCY, BUSINESS_TIME, with `unknown_behavior`, `evidence_class` and `evidence_contract_ref`. There is no separate device availability state machine in the files read | Read `AlertPolicyDefinitionV1`, `ThresholdExprV1`, `AlertCurrent` | A DOWN needs a configured policy (for example MISSING plus CONSECUTIVE inside a COMPOSITE). Whether policies can take ICMP evidence as an input (`input_ref`, `evidence_class`) is **unverified** and decides the effort. |
| F8 | `ui/package.json` on #385 has only `react` and `react-dom` as dependencies; no chart library | Read the file | Charts are custom code; no chart admission needed (transitive lockfile still unscanned). |
| F9 | Base images on main: ui `node:20-alpine` then `nginx:1.27-alpine`; core `maven:3.9.9-eclipse-temurin-21-alpine` then `eclipse-temurin:21-jre-alpine`; sensor `golang:1.27.1-alpine3.24` then `alpine:3.20`; agent `golang:1.27.1-alpine3.24` then `alpine:3.24`; analytics `python:3.12-slim`; test image pins digests, product images pin tags only | Code search of Dockerfiles | Tags are not digest-pinned (reproducibility gap). Sensor runtime on Alpine 3.20 while Agent uses 3.24 (version skew; I believe 3.20 is past end of life, unverified). The Temurin JRE layer carries GPL-2.0 with Classpath Exception (my knowledge, unverified). |
| F10 | Workflows on the branch: `platform-ci.yml`, `rt03-hosted-qual.yml`. No Trivy, Syft, SPDX or CycloneDX match in `.github` in indexed code search | Directory listing; search | Scanners appear **not wired** (not conclusive; workflow bodies not read). |
| F11 | Repository has `engineering/` (compatibility, evidence, governance, specs, spikes), `project_agents/`, `tests/`, `tools/` | Root listing | The "existing engineering result-record format" is most likely under `engineering/evidence` or `engineering/governance`; not yet read. |

**What this changes.** The biggest P0 risk is no longer "ICMP rejected at Core" (apparently fixed on #385) but **availability qualification**: the read model has no ICMP input and no DOWN logic of its own. Delivering the Auditor's availability matrix probably means a build item (expose ICMP reachability and SNMP freshness to the alert policy engine and map the result in `HealthQueryService`), reusing the existing engine and adding no competing one. That is a design hypothesis until F7's open question is answered.

**Selection criteria (minimum):** one exact SHA, chosen only if: (1) integration and unit jobs are green **on that SHA**; (2) typed ICMP reaches the qualification model (POC-AVL-11 evidence); (3) discovery follows the governed lifecycle (DSC-05); (4) migrations apply cleanly on a fresh `poc-lab`; (5) no unapproved dependency or blocked licence (OSS-01 and OSS-02 evidence); (6) the P0 capability checklist gaps are listed. Green CI alone is not selection.

### 3.2 Lead Auditor evidence response (11 Dec 2026): dispositions

| Q | Subject | Reviewer disposition |
|---|---|---|
| 1 | Alert path and DOWN origin | Accepted. Evaluator sets DOWN from evidence-class mapping; typed ICMP is not an evaluator input; bootstrap of a default policy NOT KNOWN |
| 2 | Original "ICMP audit" | NOT KNOWN; findings stay author claims unless re-established from source |
| 3 | `CORROBORATED` predicate | **Source-confirmed** by the reviewer at `85441a20` (blob `3b2fc108`): `kind == COMPOSITE` or label substring counts as corroboration; DOWN mapping follows. Runtime reproduction not done; equivalent logic on main not found (path absent on main) |
| 4 | Result-record formats | Reported, not inspected; POC stage mapping needed (POC-01 §10) |
| 5 | Corroboration source | Mechanisms are approved in Platform_02 §20; the POC selection is open; independence is not implied by protocol difference |
| 6 | Permanent rejection | Uploader retains the spool; no governed reconciliation found; AVL-02F stays BLOCKED until identified |
| 7 | Typed persistence | Source-level yes (ICMP, flow, syslog raw tables); runtime golden path mandatory |
| 8 | #384 vs #385 | Diverged (#385 ahead 104, behind 11); both 4 of 4 green; #385 development baseline only; reconcile the 11 #384-only commits (including `ce3a6310`) first |
| 9 | TTL; host lock | No TTL in inspected DDL (not blocking for a bounded POC; capacity check for the soak stays); canonical lock verified by the reviewer |
| 10 | Supply chain | Manifest and lockfile metadata only; scanners not found; digests not pinned |

Advisory disposition on this response: ACCEPT WITH CHANGES for amendment preparation; HOLD for contract adoption and candidate freeze. The six adoption blockers remain open: (1) candidate SHA and hold decision; (2) design of typed-evidence integration and independence; (3) AVL-02F reconciliation path; (4) POC-stage mapping; (5) default-policy bootstrap inspection and reconciliation of the 11 commits; (6) independent audit of the amended workbook formulas.

### 3.3 Round 3 (Lead Auditor) and Phase 0 (Codex)

**Lead Auditor round 3 (HOLD FOR EVIDENCE).** He audited the superseded v2 workbook and v0.2 documents because v0.3 was never uploaded (a Founder action), so R1 (workbook formula audit) is NOT KNOWN for the current files. His source findings, each cited by him and flagged here by what the reviewer re-checked:

| Finding | Reviewer check |
|---|---|
| All 11 C384-only commits are present in substance in C385 (not by SHA) | **Checked one:** `ce3a6310` fail-closed read (`if (!batch.storeAvailable()) return ... false`) is present in `ClickHouseTelemetryHealthReader` at `85441a20`. The other 10 are his claim. R10 is downgraded accordingly |
| Default availability policy: NOT KNOWN; typed ICMP and TCP evidence not resolved into policy input | Consistent with the reviewer's earlier read of the evaluator and health read model |
| Frozen outbound window; `AbandonOutboundBatch` limited; V020 is Agent-ingress only | His claim; folded into AVL-02F as two cases |
| `RESULT_RECORD.schema.json`: `stage_id` S00 to S08, `additionalProperties:false`, PASS_CANDIDATE | His claim; reviewer has not seen the zip |
| Compose project `platform`, fixed `container_name`, explicit volume names | **Verified by the reviewer** (`compose.yaml` at `85441a20`); ports default to 25432, 28123, 29000, 26379, 28443, 23000; Core carries `DEV_BOOTSTRAP_ENROLLMENT: "true"` and "change_in_prod" default passwords |
| Sensor capabilities in compose are `SNMP,ICMP`; a bounded TCP collector exists but is not shown to be scheduled | Capabilities verified; the collector is his claim |
| Soak: 28,800 scheduled cycles per 24 h at 10 devices and 30 s; Core-wide 80% storage protection NOT KNOWN; Kafka retention not set in compose | Arithmetic checked (10 x 86,400 / 30); remaining items are his claims |

**Codex Phase 0 receipt (11 Dec).** Observations reported by Codex; the full receipt has not been reviewed by the reviewer: input staging SKIPPED (POC-01 to POC-03 declared v0.2); checkout at `3c99763371264a4320f9eb4cc6ba6517ec99b5de` with four untracked entries (the reviewer read that commit on GitHub: 30 Nov 2026, "preserve(agent): Cursor Linux collector custody snapshot for Codex Counter64"; it is neither main nor a candidate); all four audit SHAs exist locally; 11 commits C384-only and 104 C385-only (matches the Lead Auditor); listeners on ports 23000 and 28443 (the default Core and UI ports, so a platform stack is probably running here: inference); no lock holder visible; nothing modified. Tests, builds and runtime execution: NOT_RUN; hold unchanged.

**Consequence.** The laptop that runs Codex also appears to host a live development environment and a working tree with untracked work. The POC lab must not share them.

## 4. Risks

Likelihood and impact are the reviewer's estimates, not measurements.

| # | Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|---|
| R1 | ICMP evidence is accepted at ingest on #385 but not consumed by the health read model or (unverified) the alert policy engine; DOWN logic is absent outside alert policy | High | Blocks acceptance (D8); likely a build item, not just a test | Master decides by 12 Dec whether to build availability qualification on the existing policy engine (F6, F7); AVL-01, AVL-11, AVL-12 are the early gates |
| R2 | Schedule: freeze 26 Dec leaves about 15 days; the soak needs a stable candidate; any change restarts it | High | POC date slips | 19 Dec checkpoint; Founder scope decision; narrower POC is a Founder option, not a default |
| R3 | No qualified, independent corroboration for DOWN; the evaluator currently mis-credits labels and composites | High | AVL-03 and AVL-13 fail; false DOWN in front of a customer | Fix the predicate under regression tests AVL-13A to 13H; choose the corroboration mechanism and record shared failure domains |
| R4 | Governed reconciliation for permanent rejection not implemented | Medium | AVL-02F BLOCKED | Master decision; do not invent settlement |
| R5 | Evidence integrity relies on self-declared fields | Medium | False acceptance | Digest to repository receipts; GRD-02 sampling; independent verifier |
| R6 | OSS surprises in images or the chart library | Medium | Late rework | Run Syft and Trivy on the candidate as soon as it is chosen |
| R7 | Destructive command hits dev environment | Low if guard used; severe if not | Data loss | poc-lab guard; negative control |
| R8 | Simulator or lab fidelity differs from real devices | High | Demo credibility | Say so openly in the limitations register |
| R10 | Candidate reconciliation: #385 lacks 11 #384-only commit identities | Low to medium | Silent regression | Lead Auditor reports all 11 present in substance; the reviewer confirmed `ce3a6310`; remaining 10 and migration compatibility are still open |
| R11 | POC lab shares Docker daemon, ports, volumes and container names with the development stack on the same host | High if unaddressed | Data loss or false results | Separate host or VM (recommended) or dev stack stopped by the Founder; rendered-config inspection; fresh clone at the exact SHA; canonical lock |
| R9 | 24 h soak fails late | Medium | No time for a second soak | Start earlier if the candidate is ready; do a short pre-soak on the integration candidate |

## 5a. Founder decisions needed now (not for ChatGPT)

1. **Where the POC lab runs.** Recommended: a separate Linux host or VM (the clean 8 CPU, 32 GB machine you described). Alternative: this laptop with your development stack stopped by you, not by a tool.
2. **Upload the v0.4 documents and workbook v2.2 to ChatGPT** (Founder's work), so the formula audit can happen.
3. **Lift or keep the testing hold, in writing, naming the candidate SHA.** Not before blockers 2 to 6 below have an owner.

## 5. Open items for the Master

1. Select the exact candidate SHA and lift or keep the testing hold.
2. Identify the existing engineering result-record format and verified receipts the workbook should reference.
3. Decide the corroboration source for DOWN.
4. Decide the governed reconciliation path for permanent rejection (if not implemented).
5. Bind API p95 endpoints and workload (P-21), and confirm P-05, P-10, P-25, P-26, P-30, P-31 (PROPOSED).
6. Adopt, amend or reject the proposed catalogue rows (POC-03 §7) and the POC test contract.
7. Run Syft and Trivy on the candidate; inspect the lockfile and Dockerfiles (POC-03 §5).
8a. Read `engineering/evidence` and `engineering/governance` and name the result-record format; answer whether alert policies can take ICMP evidence as an input (F7).
8. Recover the original evidence for the earlier "ICMP audit" (REPORT.md, RECEIPT.json). It is not part of this review session and remains unverified.
9. Confirm the host-global runtime ownership controls the poc-lab guard must use (Platform_13).
10. Confirm whether the Founder is the Logback licence decision-maker or counsel.

## 6. Disagreements and positions on record

| Topic | Position |
|---|---|
| Workbook role | Accepted as a reporting interface only; kept as the Founder's single view; fails closed on missing evidence |
| Three failed cycles | Kept only as a necessary condition; never sufficient (accepted Auditor amendment) |
| Partial-batch settlement | My v0.1 AVL-02 was wrong; withdrawn |
| Commercial OSS verdict | My v0.1 wording was wrong; withdrawn |
| Earlier probability of hitting 31 Dec | Withdrawn; no calibrated probability is claimed. Estimates: 4 to 6 weeks for one builder from the existing repo, 2.5 to 3.5 weeks with three parallel builders, ±40%; the freeze on 26 Dec allows about 2 weeks, so 31 Dec depends on parallel work and an early candidate decision |
| Soak plus freeze timing | Freeze 26 Dec and soak start 27 Dec leave no slack; a soak failure cannot be repeated before 31 Dec |

## 7. Unverified claims register

| Claim | Source | Status |
|---|---|---|
| 1,555 Java and 440 UI tests on PR 385 | PR description | Not verified (GRD-01 baseline) |
| UI lockfile has 116 entries | ChatGPT | Not verified by reviewer |
| Agent Go 1.27.0; cilium/ebpf 0.22.0 local replacement | ChatGPT; Platform_07 OSS-124 for the replacement | Not independently re-verified |
| `CORROBORATED` string-label defect | Earlier ICMP audit (provenance unconfirmed) | No hit in Core code on main; not in the ICMP quality enum on #385; code search does not index branches; UNVERIFIED (AVL-11 checks at the frozen SHA) |
| Retention TTL missing | Same | UNVERIFIED |
| Licence facts marked "Author knowledge" in the workbook | Reviewer | To be confirmed at pinned versions |
