# POC-01: NMS POC Test Contract

**Version:** 0.4 · **Status:** DRAFT for Master adoption · **Label:** POC / NOT_CERTIFIED
**Companion workbook:** `AmrudAi NMS POC Test Cases v2.2.xlsx`. Where a test sentence and this contract disagree, this contract and Pass_Params win.

## 1. Purpose and non-goals

The POC proves that a pure NMS slice works end to end on **one exact source commit**: devices are provisioned or discovered, polled over SNMP v2c/v3 and ICMP, stored, qualified into availability and alerts, shown in the UI, and survive controlled faults, using the real product against a simulated device lab.

It does **not** prove: production readiness, scale, HA, certification, security hardening beyond the listed tests, commercial distribution rights, or any layer beyond NMS (Flow, NCM, APM and others are P1 or later). Enterprise regression tests and GA criteria are unchanged and are not weakened by this POC.

## 2. Acceptance definition

The POC is accepted only when, on the **same frozen candidate SHA**:

1. Every required P0 test has a valid PASS at VERIFY (independent, clean checkout), and customer-visible P0 tests also at DEMO.
2. The Founder records ACCEPT on that same SHA. Any REJECT, FAIL, BLOCKED or invalid record keeps the status below ACCEPTED.
3. The 24 h soak ran on that SHA with the pass conditions of POC-SOK-01.
4. The limitations register (dev bootstrap enrollment, simulated devices, unverified OSS clearance, what P1 items are absent) is shown to and acknowledged by the Founder.

A POC with disclosed gaps can still be demonstrated, but it is described as "demonstrated with gaps", not "accepted".

## 3. Levels and stage applicability

| Level | Meaning | Where it runs |
|---|---|---|
| L1 | Fast checks (unit, static, grep, small component tests) | Per change at DEV_TEST; every integration at INTEG_TEST; again at VERIFY |
| L2 | Integration on the compose stack (poc-lab) | Per coherent integration candidate: DEV_TEST (targeted), INTEG_TEST; again at VERIFY |
| L3 | Long or fault scenarios (restarts, outages, soak, reconciliations) | **Targeted** where a change affects it; **full run once** on the frozen candidate at VERIFY |

| Stage | Bound to candidate SHA | Tests included |
|---|---|---|
| DEV_TEST | No | Relevant L1 and L2 for the change |
| INTEG_TEST | Yes | All L1 and L2 |
| VERIFY | Yes | All required P0 incl. L3, by someone other than the code author |
| DEMO | Yes | Customer-visible workflows only |
| FOUNDER | Yes | One decision on the exact candidate |

Applicability per test is in the workbook (columns Req DEV_TEST to Req FOUNDER). Running all tests at every stage is not required and is wasteful; removing a test from VERIFY is a TEST_CHANGE.

## 4. Availability and alert model (ICMP and SNMP)

**Principle.** There is one authoritative availability and alert qualification model (Platform_02 §20: `HEALTHY → PRIMARY_MONITOR_FAILURE → SUSPECT → VALIDATION → QUALIFIED_STATE`; outcomes include UP, DEGRADED, UNREACHABLE, DEVICE_DOWN, PATH_FAILURE, CREDENTIAL_FAILURE, MONITORING_FAILURE, SENSOR_FAILURE, UNKNOWN/INCONCLUSIVE). ICMP is **typed evidence into that model** (Platform_05 §13, Platform_06 §12). The POC adds **no** second health engine, and ICMP shown only on screen (display-only) does **not** satisfy the POC.

**No Data is not Device Down.** Collection failure, transport failure, missing samples, UNKNOWN or PARTIAL quality never assert DEVICE_DOWN by themselves.

Evidence classes that must remain distinguishable: positive reachability; failed collection; path failure; insufficient evidence; corroborated target failure.

| SNMP | ICMP | Other evidence | Qualified state |
|---|---|---|---|
| ok | ok | | UP |
| failed | ok | | Reachable, **SNMP monitoring degraded** (not DOWN) |
| ok | blocked or failed | | Reachable, **ICMP unavailable** (not DOWN) |
| failed | failed | path unknown, no corroboration | UNKNOWN or MONITORING_DEGRADED (not DOWN) |
| no data | Sensor offline | | MONITORING_DEGRADED or UNKNOWN (not DOWN) |
| failed | failed | qualified and corroborated | **DOWN**, only after at least P-04 (3) consecutive failed cycles |

Three failed cycles are necessary, never sufficient. DOWN additionally requires: fresh, GOOD-quality failure evidence from at least two **distinct qualified sources**; a healthy collector and Sensor; a vantage that is not suspect; and **no credible contradictory evidence**. Two fresh failures alone are insufficient. A policy label (for example a name containing `CORROBORATED`) or an expression structure (for example a `COMPOSITE`) is **never** corroboration. Evidence from one Sensor over one network path shares failure domains even if the protocols differ; the shared failure domains and the reference-target confidence are recorded with the alert, and where attribution stays uncertain the state is MONITORING_DEGRADED or UNKNOWN and DOWN is withheld. A same-Sensor reference probe is supporting evidence only: one reference failure neither proves a vantage fault nor proves a device is down.

**Evaluator integration (design hypothesis, not a finding).** The existing policy engine consumes numeric and counter samples only. Deriving qualified samples from typed ICMP and TCP evidence preserves one qualification authority, provided the adapter keeps freshness, quality, source identity, vantage and contradiction information; numeric values alone cannot establish corroboration. The existing source reports DOWN only through the evaluator's evidence-class mapping, so a default availability policy must exist or be authored (open item; bootstrap not yet inspected). Typed ICMP is decoded at Core ingest and persisted on candidate `85441a20` (source level); it is not consumed by the health read model. The corroborating source is whatever the product's validation policy offers (TCP management port, secondary vantage, neighbour or upstream-port evidence, per Platform_02). The test records which source was used. If the candidate has none, POC-AVL-03 is BLOCKED and the Founder decides whether DOWN detection is shown in the demo. Recovery is qualified: P-05 consecutive good cycles.

Tests: AVL-01, 03 to 12, AVL-13A to 13H (regression of the confirmed predicate defect: label text, expression structure, duplicate source, contradiction, stale or low-quality evidence, qualified DOWN once, other paths to DOWN, shared failure domains), UI-01.

## 5. Batch, ACK and durability contract

Source: Platform_17 §10 and §7.1, Platform_05 LLD (agent-ingress and telemetry ingress), Issue #218.

- A Sensor upload batch is validated **as a whole**, then: durable reservation, publisher lease, Kafka transaction commit, PostgreSQL finalisation, **ACK**. Only then may the Sensor delete the spooled data. Delivery is at-least-once; canonical reads collapse stable duplicate identities.
- A deterministic pre-publication rejection must not leave an unpublished pending reservation that blocks continuity. Rejected batches stay in Sensor custody.
- 429, 503 or any status without a verified durable ACK never authorises deletion. Clients retry with bounded backoff and jitter.
- Stale, unknown, revoked or fenced assignment authority is non-terminal unless the contract explicitly makes it terminal.
- Terminal rejection of a permanent defect is governed (reconciliation code, audited resolution). **The POC does not invent a terminal settlement, does not drop records silently and does not advance watermarks past an unresolved rejection.** If the governed mechanism is absent on the candidate, the test is BLOCKED and a decision goes to the Master.
- **ACK boundary:** ACK means Kafka commit plus PostgreSQL finalisation. ClickHouse persistence is downstream and eventual; after any ClickHouse outage, **reconciliation is mandatory**: every ACKed observation appears in canonical reads exactly once logically.

Issue #218 (open): Core's numeric-only validator rejects `icmp_observation_v1`, and a mixed batch is wholly rejected. The POC cannot be accepted while ICMP evidence is rejected by Core.

**Permanent rejection (AVL-02F), source-level facts (Lead Auditor, `85441a20`).** A permanently rejected batch stays in a frozen outbound window at the head of its Sensor stream (`ReadOrReserveOutboundBatch`); `AbandonOutboundBatch` is limited to explicit pre-reservation poison-allowlist rejections; automatic rebatching is disabled; the Agent-ingress terminal settlement (migration V020) is specific to Agent ingress and is not Sensor telemetry settlement. So later valid batches wait behind a permanent rejection and the spool grows toward its 80% watermark. The test therefore has two cases: (1) correctable cause: correct and replay, progress must resume with no loss; (2) irreparably invalid: custody preserved, blocker visible, and the result is BLOCKED unless an authorised governed mechanism exists. Never turn a rejection into an ACK.

Tests: AVL-01, AVL-02A to 02H, REC-02, REC-03, REC-04, REC-06, SOK-01.

## 6. Discovery and provisioning lifecycle

Source: Platform_20. Discovery is governed: **discover → reconcile and dedupe → candidate for review → approve and assign policy → activate → verify telemetry.** Pending candidates are not monitored and consume no capacity. "Monitored without further steps" is allowed only under an explicit, audited, trusted auto-approval policy. Manual add (PRV tests) is the other path. Tests: DSC-01 to 05, PRV-01 to 05.

## 7. Data validity (no clamping)

Derived values are computed only from valid inputs. Invalid inputs yield "no value" plus a reason code, never a plausible number. Required cases: Counter64 above 2^53 exact (SNM-04); 32-bit wrap handled (SNM-05); counter reset or discontinuity (SNM-12); unknown or invalid interface speed (SNM-13); zero, negative or tiny time delta (SNM-14). No value above 100% or below 0 from these cases; no stored 0 for a missing value; no alert from an invalid interval.

## 8. Security tests

Every negative test has an authorised positive control and proof that protected state is unchanged (hash or row count before and after). Unauthorised operations that succeeded = 0 (P-29, mandatory). Tests: ENR-02 to 04, SEC-01 to 06. The dev bootstrap enrollment is a declared POC limitation (SEC-06), not hidden.

## 9. Safety of the lab

**Compose isolation (verified by the reviewer at `85441a20`).** The compose file names the project `platform` at top level, fixes `container_name` for every service (platform-postgres, platform-clickhouse, platform-kafka, platform-valkey, platform-core, platform-ui, platform-sensor-net, platform-sensor-infra, platform-analytics), gives named volumes explicit names (default `platform_pg_data` and so on, overridable through environment variables) and defaults host ports to 25432, 28123, 29000, 26379, 28443 and 23000. Setting `COMPOSE_PROJECT_NAME=poc-lab` therefore does not isolate the lab: fixed container names collide, explicit volume names may be shared with the development stack, and a volume-removing teardown could reach development data (hypothesis, not tested). Before any startup the effective rendered configuration must be inspected and every name, volume, port and credential shown to be unique to the POC lab. Whether the lab runs on a separate host or VM, or on this laptop with the development stack stopped by the Founder, is a Founder decision (POC-04 §5).

Destructive cleanup and fault injection run only against resources positively identified as the isolated POC lab: compose project name `poc-lab`, a resource-label check, and the repository's host-global runtime lock (Platform_13 §22): `/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock`, acquired with `flock` and held for provisioning, execution, fault injection and owned cleanup; never unlinked, truncated or recreated; no second lock; on contention fail visibly as runtime-busy and never touch foreign resources. The `poc-lab` project name is a proposed isolation identifier on top of this lock, not a substitute for it. Platform_13 §22.6 records the CI side of the lock as PENDING_IMPLEMENTATION. `docker compose down -v` is never run against the existing dev environment. POC-DEP-03 includes a guard with a negative control and a before/after hash of everything outside poc-lab. See POC-02 §4.

## 10. Result-record contract

The workbook is a **reporting interface, not an authority**. A result counts only when its Result_Log row is **valid**:

- exact 40-hex SHA; executor; exact command; exit status; evidence path; 64-hex evidence digest;
- VERIFY: executor different from the code author;
- TEST_CHANGE: a unique Change ID, resolved by an APPROVED or REJECTED row with the same ID;
- INTEG_TEST, VERIFY, DEMO, FOUNDER results count only on the candidate SHA; older results stay in history as superseded; failures are never deleted.

Because tool names and flags are self-declared, **the evidence digest must point to the repository's own result record or receipt**, and POC-GRD-02 re-computes sampled digests. Two existing formats are reported by the Lead Auditor (not inspected by the reviewer): the Engineering Orchestrator evidence schema (`tools/engineering_orchestrator/schemas/evidence.schema.json`, UNATTESTED only, tamper-detection only) and the owner-controlled `RESULT_RECORD.schema.json` (adds source tree, suite and oracle digests, executor identity, evidence digest, attestation reference; stages limited to S00 to S08). **Position:** POC stages (DEV_TEST, INTEG_TEST, VERIFY, DEMO, FOUNDER) are not S00 to S08 and must not be silently relabelled; a separate mapping or an approved schema extension is required, and schema compatibility remains unverified until inspected. The suite or oracle digest, source tree SHA and change ID are carried by the authoritative receipt; the workbook holds only the receipt digest.

**Round-3 position (Lead Auditor).** `RESULT_RECORD.schema.json` has `additionalProperties: false` and `stage_id` limited to S00 to S08, and its raw success status is `PASS_CANDIDATE`, not final PASS. Recommended: leave it unchanged and create a versioned POC-profile derivative that reuses its source, fixture, oracle, evidence and execution fields and adds `poc_stage`, `code_author_identity`, `independent_verifier_identity`, `test_change_id` and `acceptance_profile_id`. DEMO and FOUNDER records keep their own semantics. **Limit of the workbook:** it checks only that a digest is well formed. A well-formed digest string is not evidence validation; the receipt itself must exist, validate and (for PASS_CANDIDATE) carry independent verification, which POC-GRD-02 samples. These schema facts were reported by the Lead Auditor and are not inspected by the reviewer.

## 11. Parameters

Single source: workbook sheet Pass_Params. Summary: 10 devices; 30 s polling; 3 baseline cycles; ±10% cadence; ±0.5 pp utilization; 80% threshold, 2-cycle persistence, alert within 5 cycles; 60 s UI freshness; 300 s discovery; 300 s clean deploy (warm cache; cold start recorded separately); 120 s outage; 120 s restart readiness (backlog drain measured separately, P-31 proposed 300 s); 24 h soak mandatory; 20% memory growth; 90% memory ceiling; UI p95 3 s; TLS 1.2 minimum; 0 uncaught JS errors; DOWN needs ≥3 cycles **and** corroboration (amended).

Completeness is three measures: scheduled-poll completeness ≥99.5% of eligible expected samples (P-17); accepted-telemetry integrity 100% accounted for with zero unrecoverable loss of deletion-acknowledged telemetry (P-27); silent or unexplained loss = 0 (P-28). 99.5% never permits losing accepted telemetry. API p95 500 ms is PROPOSED and not binding until endpoints and workload are bound.

## 12. Change control

Changing a test or parameter: append a TEST_CHANGE (PROPOSED) with a unique Change ID and reason; the Master appends APPROVED or REJECTED with the same ID; a tool other than the proposer reviews. Nobody edits expected results or parameters to make a test pass.

## 13. Test inventory by area (v0.4)

97 tests: 91 P0, 6 P1. Areas: Deploy 3, Enrollment 4, Security 6, Provisioning 5, Discovery 5, SNMP 14, Availability 27 (incl. AVL-02A to 02H and AVL-13A to 13H), Alerts 6, UI 8, Recovery 6, Stability 2, OSS and guards 5; P1: Topology, Traps, Syslog, Flow, NCM, Reports (1 each). The workbook is the master list.
