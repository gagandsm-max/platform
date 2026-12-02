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
- Single atomic `bundle.json` store with generation CAS (one writer process)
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
with `expected_generation` CAS. **Phase 1 assumes one writer process.**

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
Existing generation CAS assumes one writer process; do not use simultaneous
processes as if it were a mutex. Exception revocation removes permission on the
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
