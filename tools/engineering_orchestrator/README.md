# Engineering Orchestrator — Phase 1

Deterministic, network-free Python foundation for Platform engineering task
state, evidence, authority, and an append-only SHA-256 journal.

**Hash-chain journaling provides tamper detection only.** It is **not** a
signature scheme and does **not** provide non-repudiation.

**Actors are LOGICAL / UNATTESTED in Phase 1.** `INDEPENDENT_REVIEWER` and other
actor labels are workflow roles only — not authenticated worker identities.
Cryptographic worker identity and trusted evidence ingestion are Phase 2.

**Hash/state integrity ≠ evidence attestation.** Phase 1 evidence is always
`UNATTESTED`. There is no `TRUSTED` attestation value in Phase 1.

## Scope (Phase 1)

Included:

- Explicit FSM with authority-separated transitions + expected-state CAS
- Dedicated `reconcile_base()` for `FULL_VALIDATION` → `BASE_RECONCILIATION`
- Failure classification + bounded transient retry (`MAX=2`)
- Evidence model with provenance, RequiredGates, path/dependency invalidation
- Path/lane ownership checks
- Migration **reservation model only** (permission-gated; no migration files)
- Append-only journal with replay/validate (reconcile-only HEAD/base changes)
- Single atomic `bundle.json` store with process-serialized generation CAS (local POSIX)
- Structured manual handoffs (`codex_enabled` default **false**)
- Founder status projection, readiness vs 100%-pass
- Network-free CLI (`argparse`)
- JSON schemas under `schemas/` + stdlib `validation.py`
- Standalone deterministic unittest suite (wired into Platform CI Unit job)

## Not included (Phase 2+)

- Authenticated actor identities / cryptographic evidence signing
- GitHub API writes / remote locks / tags / autonomous merge
- AI tool invocation / Codex worker execution
- Distributed locking / consensus
- Language-level dependency graphs
- Trusted CI attestation

## Authority (critical)

| Transition | Allowed actor |
|---|---|
| Pre-review through `FULL_VALIDATION` | `WRITER` / `SYSTEM` |
| `FULL_VALIDATION` → `BASE_RECONCILIATION` | `SYSTEM` via `reconcile_base` only |
| `BASE_RECONCILIATION` → `INDEPENDENT_REVIEW` | `SYSTEM` |
| `INDEPENDENT_REVIEW` → `EXACT_HEAD_CI` | `INDEPENDENT_REVIEWER` only |
| `EXACT_HEAD_CI` → `REALITY_GATE` | `SYSTEM` only |
| `REALITY_GATE` → `READY_FOR_MERGE_GATE` | `REALITY_CHECKER` only |
| `READY_FOR_MERGE_GATE` → `MERGED` | `MERGE_AUTHORITY` only |
| `BUSINESS_DECISION_REQUIRED` resume | `FOUNDER_CTO` only |

Writer cannot self-certify readiness. CI alone never promotes readiness.
100%-pass ≠ readiness. Empty applicable RequiredGate set ≠ 100% PASS.

## Store

Single `bundle.json` (`schema_version`, `generation`, `task`, `journal`,
`evidence`, `lanes`, `migrations`, `handoffs`). Mutations use temp + `os.replace`
with `expected_generation` CAS. **Cooperating local POSIX writers are serialized; stale snapshots are rejected.**

## CLI

```bash
python3 -m tools.engineering_orchestrator --help

python3 -m tools.engineering_orchestrator init-task \
  --store /tmp/eo-store --task-id T1 --title "demo" --head-sha abc --base-sha base

python3 -m tools.engineering_orchestrator transition \
  --store /tmp/eo-store --to-state SOURCE_INSPECTION \
  --expected-state TASK_ACCEPTED --actor WRITER

python3 -m tools.engineering_orchestrator reconcile-base \
  --store /tmp/eo-store --expected-state FULL_VALIDATION \
  --expected-head-sha abc --expected-base-sha base \
  --new-head-sha def --new-base-sha base2 \
  --changed-path tools/engineering_orchestrator/engine.py \
  --verification-evidence-id src1 --impact-known

python3 -m tools.engineering_orchestrator record-evidence \
  --store /tmp/eo-store --evidence-id e1 --type LOCAL_TEST \
  --head-sha abc --claim-scope default --result PASS \
  --collected-at 2026-01-01T00:00:00Z --command-identity "unittest"
```

Subcommands: `init-task`, `transition`, `reconcile-base`, `record-evidence`,
`status`, `replay`, `validate-journal`, `handoff-create`.

## Capability Pack v1.2

The Engineering Orchestrator remains the Phase 1 deterministic task/evidence
engine. Agent/Skill **semantics** for Cursor Cloud, Cursor CLI, Antigravity CLI
and ChatGPT+GitHub live in the Capability Pack:

- Canonical agents/skills: `project_agents/`
- Generated adapters: `.cursor/agents/`, `.agents/agents/`, `.codex/agents/`
- Generated shared skills: `.agents/skills/` (legacy mirror: `skills/`)
- Routing: `project_agents/CHATGPT_AGENT_ROUTER.md` and
  `project_agents/skills/AGENT_SKILL_MATRIX.md`

This orchestrator does not own those generated projections. Sync/validate with
`python3 project_agents/tools/sync_agents.py` and
`python3 project_agents/tools/validate_agents.py`.

## Tests

```bash
python3 tests/engineering_orchestrator/run_tests.py
```

## Stage governance extension (CODEX-S00-GOVERNANCE-CLOSURE-01)

`OrchestratorEngine.govern()` and the existing CLI's `stage` command extend the
same atomic `bundle.json`. No service, second store or runtime lock is introduced.
The optional `governance` projection is backward compatible for existing bundles;
older binaries reject bundles containing the extension rather than discarding it.
Task FSM, legacy EvidenceResult values, RequiredGate readiness, migration
reservations, handoff rules and conservative head invalidation remain in force.
The extension uses existing EvidenceType, path checks, LaneRegistry, journal
canonicalization/hash primitives and control-plane tool-role policy.

Frozen plans carry source commit/tree, requirement/document/BUILD/profile mappings,
unique tests and parent relationships, acceptance conditions, explicit applicability,
environment, evidence class and definition/configuration/dependency digests. The
content digest excludes only lifecycle state and the digest field itself. Frozen
content cannot be edited; versioned replacements retain prior plans and evidence.
Cycles and unresolved prerequisites cannot freeze. Supplied authoritative mappings
are compared, never silently inferred or authenticated.

Results have separate PASS, FAIL, PENDING, NOT_RUN, BLOCKED and
NOT_APPLICABLE_WITH_EVIDENCE states. This does not reinterpret legacy EvidenceResult.
A run can preserve incomplete observations; `record-run` exits 2 if that aggregate
is incomplete or failed. Duplicate `(test_id, attempt)` entries and unexpected IDs
cannot pass. Corrected attempts preserve prior failures. Reports distinguish parent
methods, subtests, repetitions and applicability exclusions. Applicable
`Total = Pass + Fail + Pending`; an empty applicable inventory cannot admit a stage.

PASS/FAIL requires explicit execution and a nonempty argv. Each artifact is a
UTF-8 JSON execution envelope containing all result fields except `artifacts`, plus
`evidence_class`. The descriptor names a relative path, SHA-256 and evidence class.
The tool verifies actual bytes, duplicate JSON keys, path containment, symlinks and
all execution bindings. Artifacts are rechecked during admission and baseline
registration. This checks reported execution and byte custody; it cannot prove that
an untrusted writer actually ran the declared command. Logs or independently
controlled execution evidence must still substantiate the envelope externally.

A real plan requires a clean Git observation through `--repository-root` for the
source condition. This observes local HEAD/tree and relevant blobs; it does not
fetch or establish canonical remote truth. Canonical refresh remains a separate
existing control-plane responsibility. Real admission always stops at
`MANUAL_MASTER_REQUIRED` (or HOLD). Manual receipt registration accepts only
PENDING/HOLD/REJECTED and never authenticates acceptance. Existing
`control_plane._has_trusted_gate_history` still fails closed.

Only explicit `SYNTHETIC_FIXTURE` plans can exercise local ADMITTED, baseline,
exception and replacement flows, under logical writer/reviewer separation using
the existing tool authority validator. Every fixture receipt is
`UNATTESTED_FIXTURE`; every report has `formal_admission: false`. These fixtures
cannot close S00, establish real protected-baseline acceptance, or certify a
product. Real accepted-baseline import/reopening requires external Master
acceptance and a separately governed trusted integration. No historical prose or
owner-controlled catalogue is imported as accepted evidence.

Assignments for cooperating writers share **one local store**. `assign` reserves
paths through LaneRegistry and checks baseline protection. `check-write` rechecks
active owner, reserved scope and exceptions before a cooperating writer modifies
files. `release` records completion/cancellation; restart restores reservations.
Legacy init/claim entry points also check protection and cannot steal assignment
lane IDs. Recovery checks assignment/lane agreement. This is logical coordination,
not filesystem enforcement, distributed locking or coordination between stores.
Generation CAS now serializes cooperating local POSIX mutations under the
store-local lock described below; stale snapshots fail and must be reloaded. Exception revocation removes permission on the
next check-write; it does not kill an already running writer or edit source.

Governance mutations append a hash-linked audit entry with payload and projection
digests inside the same atomic bundle. The original task transition journal is
preserved and replayed separately because its events describe one task FSM.
Neither hash chain authenticates an actor; a party rewriting every digest can
forge history. Failed mutations do not publish a candidate. Assessment/report/source/
impact/reuse commands never claim authenticated acceptance. Reports, source checks,
impact/reuse and check-write do not increment store generation.

Reuse is an explicit assessment of matching relevant blob/configuration/dependency/
definition/environment/profile identities. Unknowns require re-execution; changed
heads never satisfy mandatory exact-head CI. A qualified unchanged scope remains
pending external independent validation, and does not make old Evidence usable.
`impact` reports the affected regression IDs; unknown impact selects the inventory.

### CLI usage and reproducible synthetic demonstration

Every action takes a JSON object file. `stage --help` lists available actions;
validation errors exit 1, HOLD/incomplete execution/re-execution assessments exit 2.
A successful local operation exits 0; this is never formal product acceptance.

```sh
python3 -m tools.engineering_orchestrator stage propose --store /tmp/owned-stage-demo --input proposed-plan.json
python3 -m tools.engineering_orchestrator stage freeze --store /tmp/owned-stage-demo --input plan-id.json
python3 -m tools.engineering_orchestrator stage record-run --store /tmp/owned-stage-demo --input run.json --artifact-root /tmp/owned-stage-evidence
python3 -m tools.engineering_orchestrator stage assess --store /tmp/owned-stage-demo --input assessment.json --artifact-root /tmp/owned-stage-evidence --repository-root /path/to/clean/repository
python3 -m tools.engineering_orchestrator stage report --store /tmp/owned-stage-demo --artifact-root /tmp/owned-stage-evidence
```

The synthetic plan, result envelope and authoritative-input constructors are in
`tests/engineering_orchestrator/test_stage_governance.py` (`plan`, `result`,
`authority`). They are examples only. A complete disposable CLI demonstration
executes all ten campaign workflow steps and verifies rejection and exit codes:

```sh
python3 -m unittest -v tests.engineering_orchestrator.test_stage_cli_workflow
python3 tests/engineering_orchestrator/run_tests.py
```

The demonstration preserves a missing-results run, rejects its admission, records
complete fixture evidence, stops at the manual boundary, applies fixture-only
logical approval, registers a synthetic baseline, rejects an unrelated path
reservation and proves reports deterministic and non-mutating. It does not access
the real 2,051 + 40 catalogue or resolve its 550 pending applicability entries.

### GOV04 descendant, retry and authoritative inventory controls

Reports preserve `own_states` separately from effective `states`. A wrapper can
pass only when its own required result and every applicable mandatory descendant
pass. A failed descendant makes its ancestors fail; incomplete descendants make
otherwise passing ancestors pending. Excluded definitions remain in `exclusions`
and require matching supplied applicability evidence during assessment. Excluding
an ancestor while requiring its descendant is contradictory. `wrappers` and
`leaves` identify inventory nodes; neither repetitions nor wrappers create new
leaf definitions.

Attempt identities are per test and frozen plan: positive consecutive integers
starting at one. Evidence may arrive out of order, but missing predecessors,
duplicate identities and changed execution bindings prevent admission. Interrupted
attempts use PENDING with explicit execution/exit fields. A valid successful retry
can replace the current outcome, while `attempt_history` and
`historical_failures` retain preceding outcomes. Historical invalid evidence still
appears in issues and blocks admission. Requirement comparison includes all
supplied authoritative rows applicable to the plan phase/profile, not only rows
already mapped in the plan. New baseline registration rechecks the latest supplied authoritative inventory and
execution evidence even after historical fixture admission. A new mandatory
requirement HOLD therefore cannot be bypassed with an old fixture receipt. This
input comparison does not authenticate authority or discover unsupplied changes.

### Opt-in deterministic observation evaluation

Existing plans and execution envelopes remain compatible. A test may additionally
freeze an `evaluation` object before execution. It contains:

- `assertions`: unique `{id, comparator, expected, unit}` predicates; comparator is
  `eq`, `le` or `ge`. Numeric bounds must be supplied by the plan, never inferred.
- `execution_profile`: a nonempty exact string map supplied by the plan.
- `artifacts`: unique `{id, sha256}` required payload identities.
- `diagnostics`: required diagnostic IDs.
- `required_defect_checks`: required defect IDs.

Its completed result must include `observations`, bound inside the hashed JSON
execution envelope. Observation fields are `assertions` (unique
`{id, status, observed, unit}`), `execution_profile`, `artifacts` and `diagnostics`
(each unique `{id, path, sha256}`), and `defects` (unique `{id, status}`). The
required inventories must match exactly. PASS requires every assertion to satisfy
its frozen comparator with matching units, all required defects RESOLVED, the
exact execution profile, actual contained nonsymlink artifact/diagnostic files
and verified digests. OPEN defects, missing observations, duplicate IDs, nonfinite
numbers, boolean numeric substitutions, incomplete assertions and prepared-only
receipts cannot pass. Explicit observed failures remain separate from incomplete
execution. A FAIL receipt without a validated failed assertion remains incomplete;
a nonzero setup exit alone cannot establish the declared predicate failure. Legacy plans without `evaluation` do not gain these stronger assertion
semantics automatically; they retain their prior envelope-only evidence tier.

This is deterministic verification of supplied observations and file bytes. It
neither proves a physical execution nor authenticates a writer. No production SLO
or business limit is selected here.

### Local cooperating-process mutation guarantee

The store now serializes the generation comparison and atomic publication under
POSIX `flock` on a persistent store-local `.bundle.lock` inode. It never unlinks
that inode on release. Stale snapshots are rejected; callers must reload and
reconcile before retrying. File fsync precedes replacement and directory fsync
follows it. Failure before replacement preserves the previous bundle. A failure
after replacement can leave the new complete bundle visible; callers must reload
and inspect after that ambiguous durability error, not assume rollback. Readers
observe complete old/new bundles. Process exit releases the kernel lock.

This applies to cooperating local POSIX processes using the same store and stable
lock inode on a filesystem supporting these facilities. Unsupported platforms
fail mutation rather than claim cross-process safety. It is not distributed/NFS
coordination, a security boundary against a party that can replace the store or
lock, or proof of host-crash/power-loss durability. Separate stores are unrelated.
This lock is separate from the existing Docker runtime lease; these controls do
not acquire the shared runtime.

### External Master request and claimed receipt boundary

`stage master-request` takes `{plan_id}` after a prior assessment. It rechecks
execution evidence, authoritative inputs, prerequisites and source; returns a
canonical digest binding plan/stage/profile/source, result inventory and current
assessment; and does not mutate store generation. HOLD is CLI exit 2.

`stage external-receipt` takes `{plan_id, record}`, with record fields
`receipt_id`, `issuer`, `decision` (`APPROVE`, `HOLD`, `REJECTED`) and
`request_digest`. Binding mismatches and repeated receipt identities are rejected.
A bound receipt is retained in the existing receipts registry/audit history as
`UNATTESTED_EXTERNAL_CLAIM`. An APPROVE claim with complete evidence still returns
MANUAL_MASTER_REQUIRED, never ADMITTED. An incomplete or negative claim returns
HOLD. Real external authentication, detached custody and trusted promotion are
not configured. Actor labels and request digests supply no approval authority;
no credentials, signing keys or competing trust service are created.
