---
name: monitoring_work_units
description: Monitoring work-unit placement, Sensor assignment, capacity impact and locality constraints.
---

<!-- generated from project_agents/skills/monitoring_work_units/SKILL.md sha256:98791aeb9e48117bd7dd702aa6c696ff09aa7c71973166aa9b40179c5ed84d91 -->

POC authority overlay v1 (source `project_agents/POC_AUTHORITY_OVERLAY.md`, injected by `project_agents/tools/sync_agents.py`; rules `project_documentation/poc/POC_20_Operating_Rules.md` sha256:d88b2c9968dff34ae01ca9ab2b4dea98cc6885c8304f353ffc96339b322e9d07). For POC work on issue #391 that rules file is read on top of this text, as its section 1 says, and this text gives no tool authority. No tool, agent or skill has merge, certification, approval or gatekeeper authority: the Founder decides acceptance, the POC Lead coordinates, and a review is APPROVE or CHANGES_REQUESTED at one exact head and is never a certification. Where this text names ChatGPT, ChatGPT + GitHub or a control plane as CTO, orchestrator, gatekeeper, certifier or merge authority, read it as the POC Lead coordinating and the Founder deciding; ChatGPT and Duet are stood down for the POC. Outside the POC, `project_documentation/AGENTS.md` governs unchanged.

# monitoring_work_units

## Purpose

Schedule and own monitoring work units with fair leases, bounded concurrency and honest UNKNOWN/maintenance semantics—without poll storms or silent lease theft.

## Use when

Poll scheduling, Sensor assignment, work-unit leases/fencing, adaptive intervals, maintenance windows, or capacity placement changes. Required for Sensor runtime and Core scheduling paths (`platform-sensor-runtime-engineer`).

## Authoritative inputs

Always read:

1. Existing scheduler/lease/watermark code on the exact head (e.g. wall-clock lease semantics)
2. Architecture notes on Sensor locality and work-unit placement
3. `Platform_11` capacity and polling-interval guidance
4. Maintenance window / expected-state semantics in alert masters when present
5. Storage-protection interaction when backlog grows

If adaptive ML-based intervals or advanced fair-queuing are not implemented, mark `UNVERIFIED`.

## Invariants

- Poll scheduling is deterministic enough to reason about; jitter is intentional to prevent stampedes.
- Lease/ownership of work units is fenced; dual-active pollers for the same unit are defects.
- Adaptive intervals (if present) stay within safety bounds—never starve critical polls silently.
- Fairness across tenants/devices prevents one hot target from dominating a Sensor.
- Jitter/storm prevention on restart and mass rediscovery is mandatory.
- Retries are budgeted; they must not amplify into poll storms.
- Backpressure interacts with Sensor capacity and 80% storage protection.
- **UNKNOWN** / collector-degraded semantics are distinct from DOWN.
- Maintenance windows produce EXPECTED_STATE (or equivalent)—not false outages—when implemented; otherwise `UNVERIFIED`.
- Bounded concurrency per Sensor/protocol worker.

## Required procedure

1. Identify work-unit types in scope and their lease/ownership mechanism in code.
2. Verify clock/lease predicates (prefer DB wall clock where leases matter).
3. Define interval, jitter and concurrency caps; simulate restart stampede.
4. Confirm retry budgets and backoff; test failure amplification.
5. Separate scheduling failure (UNKNOWN/degraded) from resource DOWN in alert paths touched.
6. Apply maintenance-window behaviour if present; else document gap.
7. Evaluate assignment locality (Sensor site/network) and capacity impact.
8. Record metrics: queue depth, overdue polls, lease steal attempts.

## Negative / failure cases

- Two Sensors polling the same unit after partition (split brain).
- Removing jitter so all SNMP walks align on the minute.
- Infinite retry on timeout collapsing the worker pool.
- Marking device DOWN because scheduler fell behind.
- Starving tenant B because tenant A has 100k interfaces.

## Security / tenant implications

Work-unit metadata is tenant-scoped. Lease keys must not permit cross-tenant steal. Operators cannot reassign across tenants without authz. Logs include correlation IDs, not credentials.

## Required evidence

- Lease/ownership test results
- Concurrency/jitter/retry settings
- UNKNOWN vs DOWN separation
- Maintenance behaviour or `UNVERIFIED`
- Capacity impact note
- Exact SHA

## Stop conditions

Stop when:

- Dual ownership possible without detection
- Storm prevention absent for mass reassignment
- DOWN collapsed into scheduler lag
- Capacity impact unassessed for large enablement

## Anti-patterns

- Sleep-based tests instead of lease/clock orchestration
- “Run polls as fast as possible”
- Writer self-certifying scheduler safety without concurrent tests

## Handoff / output

Return: scheduling model; lease evidence; storm/capacity notes; nextOwner (Sensor runtime verifier). Not MERGE_READY alone.

## Non-ownership

Does not own protocol semantics (`snmp_mib`), HA Core fencing designs, or alert policy authoring. Owns work-unit scheduling discipline.
