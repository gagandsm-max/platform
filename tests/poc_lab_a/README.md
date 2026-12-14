# Builder A case automation — Stage A preparation, NOT_CERTIFIED

Lead ruling7696110961 separates the host standard-library controller from
container-only assertions. `--live` is therefore explicitly disabled in this
draft until that split is integrated and independently reviewed. A Stage B GO
alone does not enable the currently prepared same-process live adapters.

Run in a pinned disposable toolchain; do not run project Python on the host.
`run_a.py` verifies the exact Founder-admitted workbook bytes and selects all37
assigned IDs or one `--test-id`. `--plan` emits NOT_RUN definitions, no result.
Default execution writes BLOCKED receipts without entering a live session. Source
hashes, full captured output and stdout-then-stderr digests accompany receipts.
Only DEV_TEST and INTEG_TEST are accepted; this author-run harness grants no VERIFY.

Inactive legacy definitions (never executable through the closed live CLI): DEP-02 (the actual bootstrap helper and guard
readiness against healthy, failed/empty, actually unhealthy and restored states),
SEC-01 (strict CA validation, TLS1.2+ positive, old-TLS server alerts, plaintext and
port80 checks), SEC-05 (effective configuration has zero development-password
markers). Remaining34 adapters explicitly BLOCKED, not scripted product successes.
DEP-02 needs the separate #456 readiness fix in the frozen candidate.

The inactive legacy batch definition would enter `runtime.admitted_session` once,
requiring the full candidate/run/config/private-root/Lead GO binding. The CLI
refuses before it can reach that definition. Any later integrated execution is Stage
B and has NOT_RUN. All Docker health faults must run through the existing guard. The
new typed `force-unhealthy`/`restore-health` actions only recreate the owned Valkey
container with a fixed failing health probe, then restore its original probe;
there is no arbitrary command/target input. Context exit performs guarded cleanup.
No full `tests/run-all-tests.sh` execution is performed by these adapters.

`clients.py` prepares normal browser-code login for later API adapters. It uses the
real IdP form and Core server-session gateway, private cookies, normal CSRF, strict
CA/hostname validation and only explicit lab HTTPS origins. No password grant,
token extraction, UI-transport mock or authentication bypass. Stage A checks cover
parser/origin/private-file boundaries only; real login/API/UI remains NOT_RUN.
The approved split keeps the lock and Docker socket on the host; they must never
be mounted in a toolchain/assertion container. Reviewed contained transport wiring
and Lead/Founder Stage B admission remain prerequisites. Never start the stack to
resolve that boundary yourself.

## Receipt closure

Case assertions first write `case-result.json` with `receipt_status=NOT_FINALIZED`.
They do **not** write qualifying receipts before the process exits. Use the small
host Bash recorder `capture.sh EVIDENCE_ROOT JOB_ID CWD STAGE COMMAND [ARGS...]`
around the already-authorized pinned toolchain command; it captures actual argv
(including literal newlines), full stdout/stderr, exit and output digest. The
recorder itself grants no runtime authority and does not start Docker implicitly.

After that process finishes, run `finalize.py --launcher-evidence PATH
--result-root PATH` in a pinned, socket-free toolchain. It verifies the launcher
bytes/exit/source, provisional evidence digests and completed guard custody before
writing append-only receipts. Case assertion logs remain separate; each receipt's
command/output/exit refer to the actual complete launcher command. A failed or
partial batch cannot qualify individual PASS assertions. Select the supported
cases individually while other adapters are incomplete. Cancellation or cleanup
failure withholds intermediate successes. Closure never grants independent VERIFY.

Stage A `--plan` or default blocked runs need no Docker socket, canonical-lock
mount or network. A fresh clone mounted read-only at the same absolute path lets
Git identify the source; also bind the admitted workbook read-only and evidence
root writable. Existing worktrees additionally need their own common Git metadata
read-only, never `/home/gagan/nms`. Actual controller mounts/network for Stage B
remain pending Lead/Founder admission. Use a fresh disposable browser profile for
the lab; do not reuse the Founder's dev browser/session cookies on localhost.

## Ingress-only mTLS preparation

`ingress_transport.py` prepares one bounded POST to the real Sensor route
`/api/v1/telemetry`, fixed lab TCP core:8443 and verified SNI core (as the actual
Sensor uses). CA, certificate and private key must be private singly linked files;
no URL/verb/proxy/redirect/bearer/hostname override exists. TLS1.2+ remains required.
Only peer UNKNOWN_CA and CERTIFICATE_EXPIRED alerts are classified as certificate
rejection observations; local trust/key/cipher/network/HTTP setup failures are
BLOCKED, never negative-control successes. Replies are bounded private bytes, not
printed/logged; no persistence or record-count claim follows from HTTP/TLS alone.

This has no CLI and is not wired to --live. Its future container needs the exact
positively labelled network under the host guard and read-only lab cert mounts.
No socket/lock mount is allowed. Source/API/DB/role/certificate validity capture,
unknown-CA/expired certificate generation, valid same-route accepted-and-persisted
positive, unchanged protected-state queries, Core rejection logs and parent
receipts remain actual Stage B requirements. Pinned offline fake-socket tests do
not establish any server TLS policy. No licensing/admission bypass is introduced.
## SEC03 Stage A partial preparation

`sec03_preparation.py` contains only fixed create/edit/ack request descriptions
and persisted-capture checks; see SEC03_PREPARATION.md. No live executor is wired.
Literal delete remains BLOCKED, retirement is a proposal only, and even an exact
HTTP403 does not establish RBAC denial without server evidence. C385's deliberate
404 concealment is escalated; it is never counted as the frozen403. PLAN_ONLY now
shows no executable live adapters, distinguishing legacy definitions from partial
preparation. Existing same-process client/check definitions remain inactive under
the closed live CLI; later host-controller/container integration requires its own
review and Stage B GO. These descriptions add no workbook PASS.

## No-admission adapter preparation update

See NO_ADMISSION.md for the15 requested N/ingress-only cases plus5 shared OSS/GRD
entries, pure capture assertions, actual wire-field projections and remaining
collectors. `--plan` exposes this partial preparation; all live entries stay false.
SEC03 supplementary404 evidence is separate from strict403 and cannot produce
parent credit. No case registry or receipt gate was weakened.

## First-session composition

See FIRST_SESSION.md. The separate first_session.py binds disjoint clean product
and harness clones through a complete, approved source hash manifest. It composes
the448 admitted session,460 host metadata/controller,461 contained strict transport
and457 preparation without enabling their live flags. New initial-ready is only
a session precondition, not DEP02 bootstrap or any parent-case PASS. No runtime
was started by this composition; all actual GO/host/candidate/scope checks remain.
