# POC-02: Runbook and Build-Test Loop

**Version:** 0.4 · **Status:** DRAFT for Master adoption · **Applies only after the Master lifts the testing hold.**
This runbook does not authorise any run. It describes how the loop is operated once authorised.

> Operating note (14 Dec 2026): section 2 (Roles) is superseded by the Founder decision of 14 Dec 2026 recorded in `README.md` of this folder (builders are Codex and Antigravity; the POC Lead coordinates and does not write product code). Everything else applies.

## 1. The loop

```
Test → (fail) → fix PRODUCT → Test → Integrate → Test → Independent VERIFY → DEMO → Founder ACCEPT
```

- Fix the product, never the test or the parameter. A believed test defect goes through TEST_CHANGE (POC-01 §12).
- A pass needs every passing-parameter condition and the control. Missing capability or environment is BLOCKED, never PASS.
- Tools append results; they do not type into status cells.

## 2. Roles

| Role | Who (suggested) | Responsibility |
|---|---|---|
| Founder | Founder | Final ACCEPT or REJECT on one exact candidate; accepts the limitations register |
| Master | ChatGPT Master | Selects the candidate SHA; lifts the testing hold; approves TEST_CHANGE; owns Mother Reference |
| Lead Auditor | ChatGPT Auditor | Adjudicates; samples evidence |
| Independent reviewer / documentation owner | Claude | Owns POC documents and the workbook; reviews evidence read-only; does not build product code and does not modify the repository |
| Builders | Codex, Cursor, Antigravity (as assigned in the workbook) | Implement and run their own tests (DEV_TEST, INTEG_TEST) |
| Verifier | A tool or person **different from the code author** | Independent VERIFY from a clean checkout |

A tool never verifies code it authored. Different tool names alone are not proof; the verifier works from a clean checkout and produces its own evidence (digest recorded).

## 3. Preconditions to start

1. Master has selected **one exact source SHA** (POC-04 §3) and lifted the testing hold in writing.
2. Candidate SHA entered on Gate_Tracker!B4.
3. The existing engineering result-record format is identified; the Result_Log evidence digest points to it.
4. OSS gate for the POC scope is understood (POC-03 §3). No dependency is added outside the catalogue process.
5. A host (Linux, 8 CPU, 32 GB) with Docker Engine and Compose, dedicated to the POC lab where possible.

## 4. Lab and safety guard

- All POC runs use the compose project name **`poc-lab`**, but the name alone does not isolate (POC-01 §9: the compose file fixes `container_name` values, names volumes explicitly and uses default host ports that collide with the development stack). A POC environment file or override must set unique volume names, host ports and credentials and neutralise fixed container names, and the **effective rendered configuration is inspected before startup**. Runs happen in a fresh clone at the exact candidate SHA, in a directory separate from any working tree used for development; never in a tree with untracked work.
- A small guard script (owned by the DEP-03 builder, reviewed by another tool) must: (a) refuse to run unless the project is exactly `poc-lab`; (b) list every container, volume and network it would affect and abort if any lacks the `poc-lab` project label; (c) print the list before acting. It is the only path for teardown with volumes (`down -v`) and for fault injection (stop, pause, kill, network faults). Before any Docker mutation the runner must hold the canonical host-global lock of Platform_13 §22: `/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock`, acquired with `flock` (or `fcntl.flock`), held through provisioning, test execution, fault injection and owned cleanup, released by process exit. Never unlink, truncate or recreate the lock file; never create a second lock; if another owner holds it, fail visibly as runtime-busy and do not touch foreign containers (for example `agent-e2e-*`), stacks or volumes. Cleanup after cancellation touches only positively owned resources and then verifies the lock is free. The guard script combines this lock with the `poc-lab` project and label checks.
- Negative control: running the guard against the dev project or an unlabelled resource must exit non-zero and change nothing. Before and after each destructive step, hash the inventory of all non-`poc-lab` resources; it must be unchanged.
- Credentials: lab-only, generated per run, never committed. No real devices. Synthetic simulator data only.

## 5. Devices

(Phase 0 is described in §12.)

Ten simulated devices as on the Lab sheet (D01 to D10). The simulator is an already admitted test fixture if one exists; otherwise the simplest qualified deterministic SNMP v2c/v3 simulator, test-only, after catalogue admission (POC-03 §5). The product itself (Core, Sensor, UI, databases) is real.

## 6. Stage procedure

**DEV_TEST (builder, own branch).** Run the relevant L1 and L2 tests. On FAIL: fix, rebuild, rerun. Append a Result_Log row per run (SHA of the tested commit, executor, code author, exact command, exit status, evidence path and SHA-256).

**INTEG_TEST (builder or Master, on the integration candidate).** Run all L1 and L2 on the exact candidate SHA. A failure returns the work to DEV_TEST on a new SHA and resets any VERIFY on the old SHA to NOT_RUN automatically.

**VERIFY (independent).** Clean checkout of the candidate SHA, no reuse of the author's artefacts. Run all required P0 including L3 once. Executor must differ from the code author. BLOCKED results are reported as evidence blockers.

**Soak.** Start the 24 h run on the frozen candidate no later than 27 Dec. Write down start time, end time and the injected fault times (one 120 s Core outage at hour 12) *before* starting. Any code change after freeze restarts VERIFY and the soak.

**DEMO.** Scripted, recorded run of the customer-visible tests against the live lab: provisioning, discovery with governed approval, interface utilization, availability scenarios, alert lifecycle, history after restart, Sensor health. Zero mocks. Zero JavaScript errors.

**FOUNDER.** One decision on the exact candidate after the demo, with the limitations register shown.

## 7. Daily rhythm

| Time | Action |
|---|---|
| Start of day | Master posts the candidate SHA and any approved TEST_CHANGE IDs |
| During | Builders loop; each result appended to Result_Log |
| End of day | Gate_Tracker snapshot taken; Blocked and failed items listed with owner |
| 19 Dec | Critical checkpoint: which P0 areas are implemented on the candidate; Founder decides scope if not |
| 26 Dec | Freeze |

## 8. Stop rules

Stop and report (do not continue to guess) when: a required capability does not exist on the candidate (BLOCKED); a destructive step is about to touch a resource not labelled `poc-lab`; a result would require editing a test or parameter without an approved TEST_CHANGE; evidence cannot be reproduced; any dependency outside the catalogue is needed.

## 9. Evidence conventions

- Folder per run: `evidence/<test-id>/<stage>/<timestamp>/`.
- Contents: command, full output, relevant logs, query outputs, screenshots or HAR, a `SHA256SUMS` file. The Result_Log digest is the SHA-256 of the evidence index (or the repository receipt).
- No secrets in evidence. Redact before archiving.

## 10. Founder acceptance protocol

1. Master declares the candidate SHA and shows Gate_Tracker verdict `READY FOR FOUNDER ACCEPTANCE` (all required VERIFY and DEMO passes, zero invalid records, zero unresolved test changes).
2. Demo is run live or replayed from the recording on that SHA.
3. The limitations register is read out: dev bootstrap enrollment; simulated devices; unverified commercial OSS clearance; P1 items not included; any BLOCKED item and the Founder's decision on it.
4. Founder records ACCEPT or REJECT (per area or overall) as a FOUNDER row bound to the SHA.
5. Verdict `POC ACCEPTED (POC / NOT_CERTIFIED)` appears only if the Founder acceptance covers all required tests.

## 11. What this runbook does not do

It does not certify, benchmark, authorise release or distribution, or replace formal S00 gating.

## 12. Phase 0: read-only preparation (accepted as not testing; hold unchanged)

Phase 0 may be run while the testing hold is in force. It is limited to source, configuration and evidence inspection. It must **not** execute product behaviour, tests, builds, CI dispatch, Docker mutation, runtime lock acquisition or gate changes.

It stages read-only copies of the POC documents and workbook outside the repository (`/home/gagan/amrudai-poc/`, with `MANIFEST.sha256`), records the repository baseline (HEAD SHA, status, worktrees, stashes, presence of the three audit SHAs, ancestry where objects exist locally) with read-only git commands, and inventories the host and Docker runtime (read-only listings, `stat` of the lock file without opening it).

The receipt (`PHASE0_RECEIPT.md`) must: identify the exact inspected SHAs and paths; separate **observations** from **hypotheses**; list every command with its exit status; and state explicitly `TESTS: NOT_RUN`, `BUILDS: NOT_RUN`, `RUNTIME EXECUTION: NOT_RUN`, `TESTING HOLD: UNCHANGED`. The first Phase 0 run (Codex CLI, 11 Dec) stopped at the version check because three documents still declared v0.2; the reviewer corrected the headers (v0.4). Phase 1 (the loop) starts only on written authorisation naming the candidate SHA and scope.
