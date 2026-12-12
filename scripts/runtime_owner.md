# Governed local runtime custody — repository adaptation candidate

Status: source candidate, independent review and operational activation **HOLD**.
This adopts AUD-CODEX-018's accepted disposable-fixture behavior under AUD-CODEX-020;
it does not install or normalize any host lock. Platform_13 §22, Platform_14 “Host-global runtime exclusion acceptance”,
Platform_15 §3.8 and the Auditor's exact assignment govern activation. Kernel custody
is authoritative. These tooling checks do not grant task, cost, publication or
acceptance authority. No dependency, service or scheduler is added (Python stdlib).

## Placement and entry points

Production helper: `scripts/runtime_owner.py`. Maintained lifecycle tests and their
fake Docker are in `tests/engineering_orchestrator/`; the historical nine controls
and `platform_dev_runner_lock.py` in that directory are **fixture-only** historical
comparators, never a second operational lock implementation. The existing
`tests/engineering_orchestrator/run_tests.py` discovers all controls normally.
Receipts default to an automatically removed system temporary directory. Explicit
`LIFECYCLE_RECEIPTS=/absolute/new/external/directory` retains review receipts;
use a fresh directory for each execution. No ignore-rule workaround is used.

`scripts/platform.sh runtime --config /absolute/approved-campaign.json --execute <argv...>`
launches the same helper for one foreground command. The existing JSON-lines stdin
protocol (`label`, `argv`, optional `cwd`/`timeout`, or `action: release`) remains.
There is no shell-string evaluation, automatic retry or nested acquisition.

The platform wrapper's mutating commands require the inherited descriptor first:
certs, dev-build/up/down/restart, test-unit/integration/test and dev-reset. They pin
Make's effective Compose project/file to that admitted context. Help, doctor,
status, logs and local build-file cleanup retain their prior routing. This helper
supports fresh, disposable campaign projects; it does **not** adopt a persistent
occupied dev stack or promise that `dev-up` leaves a stack running after supervisor
release. Such a session is refused pending an independently governed lifecycle.

The isolated Agent E2E wrapper also requires inherited custody before creating its
run directory, uses the approved project as its prefix, and requires the approved
cleanup Compose path to be exactly the new run's `compose.json`. Its existing
rendering, owned cleanup, bounded child handling and result receipts remain.
The campaign config must name that future generated file; its parent run directory
must be new. The helper allows this not-yet-existing absolute Compose file. Failure
to generate a usable cleanup graph cannot establish verified cleanup.

The inherited check reads `/proc/self/fdinfo` to corroborate the **same descriptor's**
exclusive FLOCK, device/inode/path, live ancestor owner, HELD operation metadata,
helper fingerprint, repository and Compose bindings. It performs no new acquisition.
A separately opened descriptor, copied environment or JSON FREE record is insufficient.
This is a cooperative Linux engineering guard, not an authentication mechanism or
sandbox for malicious arbitrary commands. Campaign argv and cleanup graph require
owner review. Supported children must remain foreground/in their owned process group.

The engineering orchestrator CLI is a network-free state/evidence FSM, not a runtime
launcher. No runtime executor or new authority is inserted there. Its existing
manual handoff invokes the platform runtime entry point when a runtime campaign is
separately authorized; its source-only test runner does not acquire a runtime lock.
Direct Make targets, individual scripts and hosted workflows are **not globally
rewired by this local candidate**. Controlled adoption of all shared-host callers
and enforcement remains an activation prerequisite; raw bypass calls are not an
approved shared-host execution route. Ephemeral cloud qualification and the frozen
PR382 workflow/admission mechanism are unchanged. This candidate alone is not a
claim of universal host enforcement.

## Required owner-provisioned operational configuration

No developer path/inode is a repository default. A separately approved host/campaign
configuration must supply **all** of `root`, `evidence_dir`, `owner`, `session`,
`project`, `compose`, `lock`, `expected_inode`, `expected_device`.

- Bind `lock` to the **existing** canonical host-global lock, with its independently
  recorded device/inode. It must be absolute, unambiguous, nonsymlink and a
  single-link regular file. The helper opens without O_CREAT and never replaces,
  renames or unlinks the inode. Missing/incorrect identity is refusal, not a request
  to create a new lock. Never discover and silently accept a replacement inode.
- Root/evidence/Compose paths are absolute. Root must exist; evidence must be a new
  empty existing directory. Owner/session and exact fresh Compose project are required.
  Compose may be a reviewed future generated file as described above.
- `owned_volumes`, if supplied, is a unique list of exact names prefixed by the
  campaign project plus `-` or `_` (including run-specific externally provisioned
  Kafka volumes). Do not list shared caches or unrelated retained volumes as owned.
- Optional bounds: wait_seconds 0..900; command_timeout >0..3600 (default 600);
  cleanup_timeout >0..600 (180); term_grace >0..10 (2); session_timeout >0..86400
  (3600). Optional `plan` and repository-relative `working_files` retain source/plan
  receipts. All numeric timeouts are finite; working paths cannot escape root.
- Duplicate/unknown JSON keys and invalid/missing fields fail closed. This config
  is an owner-reviewed operational input, **not** independently authenticated identity.
  Do not synthesize operational authority or credentials from fixture values.

## Custody, resources and outcomes

Acquire kernel FLOCK before inspecting prior metadata. Legacy FREE alone never
proves cleanup. A busy lock returns 75, without metadata/foreign-resource mutation.
Verified prior cleanup is mandatory before preflight. Project container/network,
Compose-labelled volume and explicit volume inventories run under the lock before
HELD metadata or any workload. A collision/unavailable inventory returns nonzero
(76 with PREFLIGHT_REFUSED), preserves prior metadata byte-for-byte and performs no
cleanup. A later eligible fresh campaign is not poisoned by that refusal.

After admission, the same process owns the descriptor throughout the command,
bounded cancellation and owned cleanup; children inherit it so owner death cannot
release exclusion while a foreground child is still running. Workload/source exits,
actual elapsed acquisition and evidence errors are separate receipt fields.

Before down, positively project-bound container inspection records volume mounts.
Cleanup preserves the existing project-scoped `compose down --remove-orphans`;
**no new volume deletion, prune or broad daemon cleanup is introduced**. Reconcile
project-labelled volumes, explicitly configured run-owned volumes and observed mount
names after down. Remaining/unreadable required inventory or unresolved retained
mounts means CLEANUP_INCOMPLETE/76, with exact output receipts. An unclassified mounted
volume is not presumed disposable; an owner must adjudicate it. Unrelated volumes
are neither queried globally nor removed. Existing workload-owned cleanup may remove
its independently authorized disposable volumes before returning.

Successful cleanup writes same-inode RELEASE_READY under FLOCK, then closes the
descriptor and emits the local RELEASED observation. There is no post-release global
metadata overwrite/probe. A legitimate successor acquiring immediately does not
invalidate a completed release. FREE/RELEASE_READY is never physical-lock authority.
Incomplete cleanup prevents compliant subsequent admission until governed recovery.
SIGKILL may leave HELD metadata; process exit alone is not cleanup evidence.

Exit 0 requires completed work, verified cleanup and complete auxiliary evidence;
75 contention; 76 custody/preflight refusal or incomplete required cleanup; 74
auxiliary-evidence failure; 124 timeout with successful cleanup; 128+signal
cancellation with successful cleanup; other workload failures propagate; invalid
configuration/context returns 64. Read the event and cleanup fields as well as exit.
Evidence-writing errors stop further workload but cannot skip owned cleanup.

## RT-005: controlled legacy transition procedure (NOT EXECUTED)

This is a bounded owner handoff procedure, not an automatic migration command.

1. Obtain separate explicit transition authorization naming the canonical existing
   path/device/inode, prior owner/session, transition operator, exact reviewed helper
   source and affected resource scope. Reconcile all participating launchers and
   active ownership through existing status records. Ambiguity means HOLD.
2. In that separately authorized window, acquire the **existing same inode** using
   compatible process-bound FLOCK. Contention means stop. Validate device/inode,
   regular-file/link properties before any write. Do not normalize from a status-only
   probe or while another writer owns custody.
3. Preserve complete original legacy bytes, SHA-256, parsed historical observations,
   authorization and acquisition provenance in a new durable evidence directory.
   Keep originals immutable. CUR014 FREE or stale PID is not verified cleanup.
4. Under continuous ownership, inspect actual containers, networks, Compose-labelled
   volumes, declared external/run-owned volumes and relevant container volume mounts.
   Bind exact names/labels, source/campaign, observation time, commands and exits.
   Reconcile retained/foreign resources against approved ownership/retention policy.
   No broad pruning, guessed ownership or inferred empty state is permitted. If
   separately authorized cleanup is needed, it requires its own exact allowlist and
   verified resulting inventory; this procedure grants no deletion authority.
5. If inventory, legacy custody, retained-resource classification, evidence durability
   or authorization is incomplete, preserve the legacy/incomplete state and evidence,
   release physical custody without writing a clean state, and return HOLD for owner
   reconciliation. No retries, inferred cleanup or fallback to older clean records.
6. Only after independently reviewed verification and explicit transition authority,
   write a new complete RELEASE_READY record with cleanup_verified=true **in place**
   on the held inode, binding transition operation/owner, exact prior-byte digest and
   verified resource/evidence references. Flush/fsync record and evidence; verify
   same identity while still held. Close the owner descriptor, then emit local release
   evidence without post-release metadata writes or invalidating a legitimate next
   owner's acquisition. Critical write failure remains unverified/HOLD.
7. Independent reviewer and Master Auditor adjudicate transition receipts and all
   caller adoption before operational activation. Merely delivering this source,
   fixtures or procedure does not authorize transition or runtime acquisition.

## Qualification and remaining activation gates

Use normal source-only engineering discovery:
`python3 -B tests/engineering_orchestrator/run_tests.py`.
The runtime tests use temporary Git repos, real disposable flock/signals and fake
Docker only. The wrapper tests likewise use an inherited disposable descriptor and
fake Docker/PKI; their existing outcome and foreign-process controls remain.
No fixture result is shared-runtime, hosted-CI or formal S00 acceptance.

Required before activation: independent exact-source review; ratified operational
configuration and canonical identity; explicit legacy transition/custody evidence;
shared-caller adoption and bypass inventory; owner-authorized real runtime/cancellation/
volume-retention qualification and recovery runbook rehearsal. Global installation,
workflow changes, actual host transition, PR publication/merge and formal acceptance
are NOT_RUN and not authorized by this candidate.
