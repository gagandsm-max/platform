# AmrudAi NMS POC: documents (POC / NOT_CERTIFIED)

Target: a Founder-accepted, demonstrable pure-NMS POC on 31 Dec 2026. This folder holds the POC contract documents, the test workbook and the current mission briefs. It is a **docs-only** folder: no product code, no secrets, no receipts, no customer data.

**Status as of 14 Dec 2026 ~16:00 IST.** Required P0 tests with a valid PASS at VERIFY on one frozen candidate: **0 of 91**. No POC test has run on a lab; the lab is not built; Stage B (first start of the integrated `poc-lab`) has not been authorised. Production NO-GO. S00 HOLD. S01 NOT_ADMITTED. Nothing here certifies anything.

## Documents

| File | What it is | Currency |
|---|---|---|
| `AmrudAi NMS POC Test Cases v2.2.xlsx` | The master list: 97 tests (91 P0, 6 P1), Pass_Params, Lab (10 simulated devices), OSS_Licence, Result_Log, Gate_Tracker. Internal label "Version 0.4, 11 Dec 2026". sha256 `c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6` | Current. All 97 tests NOT_RUN |
| `POC_01_Test_Contract.md` | Acceptance contract: availability model, batch/ACK contract, discovery lifecycle, data validity, security, lab safety, result records, parameters | Current (v0.4, 11 Dec) |
| `POC_02_Runbook_and_Loop.md` | How the build-test loop is run; lab guard; stages; Founder acceptance protocol | Current except section 2 (roles), see below |
| `POC_03_OSS_and_Licensing.md` | OSS policy for the POC, what is not verified, proposed test-only additions | Current (v0.4) |
| `POC_04_Decisions_Risks_and_Open_Items.md` | Decisions, candidate comparison, verified source facts F1 to F11, risks R1 to R11 | 11 Dec record; later decisions are below |
| `POC_06_Availability_Qualification_Design.md` | Proposed availability qualification design (not implemented as written) | Proposal; PR #447 is the current implementation attempt |
| `POC_16_Tool_Ledger_and_Operating_Model.md` | Operations ledger: who did what, PRs, CI evidence, decisions | Snapshot (updated by the Lead; the Project copy is the living one) |
| `POC_18_Status_Tracker.md` | The one number that counts and the per-area table | Snapshot |
| `NEXT_Codex_20261214_1415.md`, `NEXT_Antigravity_20261214_1415.md` | The two builders' mission briefs | Current; amended by Lead comments on issue #391 |

## Decisions since 11 Dec (Founder and POC Lead)

1. **Builders (Founder, 14 Dec 13:42 IST):** Codex (Builder A: lab, Deploy, Enrollment, Security, Provisioning, Discovery, SNMP, 37 P0 tests) and Antigravity (Builder B: Availability, Alerts, UI, Recovery, 47 P0 tests). They review each other. ChatGPT and Duet are stood down. The POC Lead (Claude) coordinates, reads CI and PRs, adjudicates and does not write product code. This supersedes POC-02 section 2.
2. **Test-first on baseline C385** (`85441a2029d3bd80bcd41c6f02151e1c74df629f`, development baseline only). Fix only what a POC test shows failing. The alert-recovery hardening stack (WP-F1, PRs #436 to #445) is **parked** and not part of the baseline.
3. **One machine.** Build and test share the Founder's laptop; there is no second host. Per POC-01 section 9 and POC-04 R11 the existing dev stack is stopped (not removed) by the Founder before the first lab start, or he states he needs it running and the limitation is recorded. The lab always runs from a fresh clone in its own directory, never in a development working tree.
4. **Stage gate.** Stage A (code, local builds and unit tests, lab-as-code, simulator definition, guard script, failing-first tests) is authorised. Stage B (first start of the integrated `poc-lab` stack, fault injection, soak) needs all of: a written Founder decision naming host, exact candidate and scope; guard and runtime commands implemented with negative controls; independent APPROVE of the guard; a resource snapshot; and a `STAGE B GO` comment by the Lead on issue #391.
5. **Independence.** The author never verifies own work; a different tool and model family, a clean checkout in a new directory and a new compose project are required. On one host that is the achievable meaning of independent, and the limitations register says so.
6. **Workbook.** Single writer for `Result_Log`: the Lead. Builders produce receipts and one row per result; nobody edits the workbook concurrently. Verdict words: VERIFIED_AS_OBSERVED, DEFECT_FOUND, NOT_RUN, BLOCKED; reviews APPROVE or CHANGES_REQUESTED at an exact head SHA.
7. **No merges** of product code without green CI and an independent verdict. This docs folder is merged only as a docs-only PR after green CI and an independent review for secrets and scope.
8. **Toolchains stay in containers (AGENTS.md, non-negotiable engineering rules).** Builders do not install Java, Maven, Node, Go or Python on the laptop; builds and tests run in pinned throwaway containers (`docker run --rm`, no published ports, no privileged mode, no named volumes, no protected mounts, command in the receipt) or in the repository's Docker Compose environment. The Lead reads a pinned container run as satisfying the rule's intent (no host dependencies, reproducible toolchain); the lab itself runs under Docker Compose. Results produced earlier on 14 Dec with a host-installed toolchain stay DEV_TEST evidence with a recorded deviation and are not VERIFY evidence. The limitations register lists this.

## Dates

19 Dec critical checkpoint (P0 areas implemented, or the Founder decides scope); 26 Dec candidate freeze; 27 Dec latest start of the 24 h soak; 28 to 30 Dec VERIFY and DEMO; 31 Dec Founder decision. Schedule risk is real (POC-04 section 4).

## Where the rest lives

Per-day mission briefs, tool reports and receipts are evidence archives and stay in the Claude Project "AmrudAi" (`poc/` folder). The living board is issue #391.
