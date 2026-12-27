# First-session composition — Stage A / POC / NOT_CERTIFIED

Live is hard OFF, both CLI and programmatic entry. Nothing here authorises or
executes a lab start, stop, removal, upload, fault or soak. Existing448 still owns
all actual admission, same-inode canonical flock, inventory/ports/routes, typed
lifecycle and cleanup checks. The new controller never takes a second lock.

## Source identity and layout

Two **disjoint fresh clones**, not worktrees, at canonical absolute paths:

- PRODUCT: exact Lead-frozen candidate SHA/tree. Core/Sensor/UI and ordinary
  deploy/config build contexts remain here. No harness copied into product.
- HARNESS: exact separately reviewed first-session PR SHA/tree, containing448,
 460,461 and457 input ancestry recorded in source_layout.COMPONENTS. Source/build
  composition is harness tooling, not approval of a product candidate.
- PRIVATE: new0700 per-run directory outside both clones; config/PKI/identity
  material prepared here, never committed or printed. No licensing material.
- MANIFEST: source JSON outside both clones; full40-hex product/harness commit and
  tree, exact component heads and SHA256/mode for **every** tracked file under
  tests/poc_lab/ and tests/poc_lab_a/. Its canonical bytes get a separate SHA256
  approved with the actual Founder host/candidate/scope decision in the Lead GO
  quote. No pin derived from incoming unapproved content becomes authority.

`--write-manifest` is source preparation only. It requires explicit `--candidate`
and `--harness-commit`, clean clones and preserved input ancestry. It uses exclusive
creation; no overwrite. `--manifest-sha256` verifies the independently pinned bytes.
Git status alone is insufficient: exact tracked blob bytes/modes and safe tracked
symlink targets are checked too. Hidden index flags, ignored/untracked files,
missing/changed files, partial/extra manifest entries, escaping paths and shared
worktrees refuse. The controller disables bytecode reads/writes for local imports;
use host OS `python3 -I -B` for the later reviewed stdlib entry so PYTHONPATH and
user site cannot inject modules. No host language dependency installation.

Prepared source-only command shape (execute only in an authorised pinned
throwaway toolchain for Stage A; all paths/SHAs must be real, not literal tokens):

```
python3 HARNESS/tests/poc_lab_a/first_session.py --product-root PRODUCT --harness-root HARNESS --manifest MANIFEST --candidate FULL_PRODUCT_SHA --harness-commit FULL_HARNESS_SHA --write-manifest
python3 HARNESS/tests/poc_lab_a/first_session.py --product-root PRODUCT --harness-root HARNESS --manifest MANIFEST --manifest-sha256 APPROVED_64_HEX_PIN
```

The second command is PLAN_ONLY/no Docker/gh/network/credentials/lock. No generated
example manifest qualifies as a successful product result. After this PR.s source
commit, record a fresh source-only manifest/plan check in a pinned offline container;
that is not a lab session. A fresh product/harness checkout must be created after
the exact review/freezing decision; uncommitted worktrees cannot be relabelled fresh.

## Config preparation and the narrowly bound harness sources

`prepare.py --product-root PRODUCT --harness-root HARNESS` reads the real product
compose files, generates ordinary per-run lab credentials/PKI prerequisites and
uses only HARNESS/tests/poc_lab for the simulator build and its fixed
simulator/Dockerfile. Only the fixed projection_permissions.py may be an extra
read-only harness bind. Other product build/mount paths remain under PRODUCT;
arbitrary harness build contexts, Dockerfiles and binds are refused. Stage A
preparation is still done in pinned containers; this change installs no host tools
or trust. Rendered config remains private; inspect only redacted identities/ports/
labels/digests publicly. Actual runtime bind existence/PKI/readiness still gate.

`runtime.admitted_session(source_binding=...)` verifies both clean identities and
complete manifest before using the separate product root. Existing GO checks still
apply; additionally the Founder quote must include product SHA, harness SHA and
source-manifest SHA256. Before each non-cleanup typed mutation it re-attests source
bytes. Source drift cannot prevent safely attempting ownership-checked cleanup;
post-cleanup source/residual checks withhold success. No production/source bytes
are changed to fit a candidate or hidden behind the old untracked-harness exception.
The default legacy448 entry remains unchanged; this composition uses the stricter
separate-source binding. No approval-body parsing or lock gate is relaxed.

## First session, still disabled

The prepared function enters ONE admitted session. That context owns the one
initial `up`; the callback never calls `up` again. Under the same lease:

1. Re-attest both source clones and the source manifest.
2. Host controller reads Docker service metadata only; a pinned socket-free,
   offline assertion container checks `initial-ready` within300s. The minimum
   seven workbook services plus completed-zero ClickHouse migration cannot be
   omitted. Extra configured healthchecks and PKI/identity one-shots also apply.
   Empty/failed/missing/duplicate/unhealthy/late-ready observations refuse.
3. Only after that readiness succeeds, attest the exact run-labelled bridge
   network and every attached consumer. A contained461 transport performs a fixed
   CA/hostname-verified TLS1.2+ GET of the UI root, no login/token/redirect escape.
   Mount only the admitted canonical public CA file RO, never CA key, private
   root, Docker socket or canonical lock. The response body is bounded/discarded.
4. Each helper has a unique run-labelled name, RO source/root and resource bounds.
   Failure/timeout attempts only positively owned helper cleanup under the lease.
   Child output is allowlisted, mode-specific and cannot carry private payloads.
5. Context exit performs448 ownership-checked cleanup and unchanged-foreign /
   empty-run residual audit before releasing the SAME lock. Return requires source
   re-attestation; exceptions do not write a parent PASS.

The returned precondition observation explicitly says parent_case_outcome=NOT_RUN.
It is not DEP01, DEP02, a security verdict or a case receipt. Existing case adapters,
strict403/supplementary404 rules and outer receipt closure stay separate. DEP02's
candidate456 bootstrap-helper dependency is **not** silently satisfied by the
new `initial-ready` callback; full DEP02 remains blocked if candidate lacks it.
No all37-adapter or authenticated API readiness claim is made by a TLS UI-root check.

## Activation and unresolved external gates

No `--live` invocation, even with a GO-looking argument, reads inputs or enters
admission while LIVE_ENABLED=False. Direct prepared_session also refuses. Only a
separately reviewed enabled successor may execute after real Founder decision,
Lead STAGE B GO, frozen product and harness source-manifest pins, Founder dev STOP
proof (or explicit coexistence exception), quiet-window/resource gate(d), inspected
rendered config and all existing guard checks. Present448 requires explicit fault
scope; a narrower start-only Founder decision must be resolved by the Lead rather
than embellished.24h soak, production acceptance, licensing overlay and merge are
not authorised. Rollback is to the earlier disabled harness; no migration/product
or installed-runtime state is changed by this tooling PR.
