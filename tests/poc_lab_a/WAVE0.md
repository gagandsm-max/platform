# Wave 0 offline evidence, POC / NOT_CERTIFIED

Source dependency / exact review base: approved #467
`7d634bbba28dd4ab49703b0763f32e818bef1e11`. Target main;
`c73f3fb38d30ad6fa4815ccd4bf4fc1658cc1a49` stays in ancestry.
Only SNM-14, GRD-03 and GRD-01 are in this group. No live flag exists.

This is an **offline case entry**, not a second lab launcher. #467's admitted
session unconditionally starts Compose; calling it for these three offline
cases would cross Stage B. We reuse its exact fresh-clone `SourceBinding`,
canonical source/hash manifest (new files fall inside its existing inventory),
and existing read-only `CanonicalLock`. No Compose, ports, fault, helper-network,
credential, licence, Docker-socket mount, or stack API is used. Only fixed,
pinned disposable toolchains run under the host lock. The full Agent suite alone
uses the existing default Docker bridge so its explicitly enabled native /proc
NIC control sees a genuine non-loopback container interface. It creates no lab
network, publishes no port, mounts no host /proc, has no lab credentials, and
never connects to poc-lab; scanner/Sensor/Maven/UI use network none. No image pull is implicit.
Missing cache/image/resources fail closed. Tools are not installed on the host.

## Frozen oracle and clause mapping

Verbatim cells Q–V, including preconditions, expected results, controls and
evidence, live in [wave0_oracles.json](wave0_oracles.json). They are copied from
`Test_Cases`, rows 38/90/92 of public workbook v2.2, SHA-256
`c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6`.
The runner refuses a different candidate workbook.

| Case / exact passing clause | Collection / limits |
|---|---|
| SNM-14: “For each invalid delta: no rate value, a reason code recorded, no exception or divide-by-zero, no clamped value.” | Disposable export of exact candidate; external Go oracle calls actual `counter.Derive` for 0, -1s, 999ms and duplicate timestamp; JSON records actual raw counters, typed quality, reason and nil rate. Go panic/process failure refuses. Full candidate remains untouched. |
| SNM-14: “Normal delta within P-06 of the hand calculation.” | Fifth case `(31000-1000)/30 = 1000` octets/s, exact equality, actual rate finite. P-06 is 0.5 percentage points for utilization; exact rate equality is stronger than positive rate tolerance, without inventing conversion units. |
| GRD-03: “Findings that are real secrets = 0. Lab-only placeholders allowed if documented.” | Trivy 0.77.0 secret-only filesystem scan of the full candidate export; pinned linux/amd64 OCI digest, version checked, no DB/network. **Any finding is UNADJUDICATED/BLOCKED**, not automatically real or automatically waived. Documented placeholder disposition belongs to independent review. |
| GRD-03 control: “Plant a fake token in a scratch branch: scan must flag it.” | Separate private scratch Git branch with runtime-generated synthetic fake token. Default pinned scanner must flag it before candidate scanning. Neither planted token nor raw scanner match/code is posted. Missing positive or malformed report refuses. |
| GRD-01: “Executed at least baseline (P-25). Skipped = 0.” | Actual whole Sensor/Agent Go packages + tagged cross-module pipeline, Java unit Surefire XML and UI TAP; process exits, every testcase/package completion, skips and duplicate/truncated reports checked. Java uses the repository's unit command excluding `postgres`, explicitly **not full PostgreSQL integration**. Raw XML/TAP/Go JSON are preserved privately. |
| GRD-01: “Disabled or removed tests without an approved TEST_CHANGE = 0.” | Exact C385→candidate diff, conservatively requiring independent TEST_CHANGE adjudication of **all** changed test/runner/config paths, including changed expected values. A comment saying `TEST_CHANGE` is never a waiver. No caller-supplied PASS/summary is trusted. |
| GRD-01 precondition baseline confirmation | Preserved C385 receipts confirm Java **1,558**, not provisional workbook 1,555; UI **440**. Exact C385 Go counts recovered from hosted run48747329687 are Sensor1763, Agent1126 and pipeline158 passed test identities (including subtests). Historical Agent skips2 are not passes. Independent TEST_CHANGE dispositions and PostgreSQL reports keep GRD-01 **BLOCKED**. This collector does not claim a subset meets the full-suite oracle. |

GRD-01 is evidence preparation, **not yet a complete automatable parent oracle**:
PostgreSQL execution under separately admitted scope, independent test-change
adjudication and frozen baseline selection remain necessary. Actual suite counts
are compared with recovered C385 counts; historical skips do not waive the
current zero-skipped-test requirement. The
runner always reports these missing controls. It cannot currently emit a full
GRD-01 success; this is explicit rather than a silent gate reduction.

Baseline source receipts, read only:
- C385 Java `BASELINE-C385-CORE-CONTAINER/DEV_TEST/20261214T113120Z`, exit 0,
  output SHA-256 `861ca3c8c14352b4eab9119e313d218e1a5545079725d68ce7063a72edf17895`.
- C385 UI `BASELINE-C385-UI-CONTAINER/DEV_TEST/20261214T113604Z`, exit 0,
  output SHA-256 `cb65b3961fcf0ca5818e1557f925f20e3bd2093841163a252fa4743462894bde`.
- C385 hosted run `48747329687`, Unit job `149854152101`, exact head
  `85441a2029d3bd80bcd41c6f02151e1c74df629f`, success; full log SHA256
  `07f086faecabda61fe54cbf8fd178e3ff2f80443a309d9cf98f7d6cbedfa840b`.
  Sensor Go1763, Agent Go1126, pipeline158 PASS identities including subtests.
  Historical Agent **2 skips**, `TestNativeLiveCounter64ProductionConstructors`
  and `TestLiveDPKGSmoke`, are recorded, never ignored as current candidate passes.
These establish baseline counts only; they are not candidate execution evidence.
Current Agent run explicitly enables `PLATFORM_RUN_NATIVE_COUNTER64_LIVE=1`
inside the isolated Go1.27.1/Debian toolchain container (its own /proc and dpkg
inventory, no device polling, host mounts or licence admission). That executes
rather than disables the gated native test. Debian's actual dpkg database lets
its smoke test execute; no fabricated package inventory is supplied. Any test
still skipped blocks the report. Go packages explicitly reporting `[no test
files]` are counted separately, **not** as skipped test identities; a skip with
an actual test name or an unproved skipped package always refuses.

## Invocation and evidence

Use #467's existing `source_layout.build_manifest` / `manifest_bytes` on separate
fresh, clean full clones of the product and this committed harness. Pin both
40-hex commits/trees and the manifest SHA-256. A worktree/shared clone, dirty or
ignored files, hidden index flags, changed bytes, overlapping paths or changed
manifest refuses. Existing `first_session.py --prepare` instructions describe
this layout; preparation grants no runtime admission.

```
python3 -B /absolute/harness/tests/poc_lab_a/wave0.py POC-SNM-14 \
  --product-root /absolute/product --harness-root /absolute/harness \
  --source-manifest /private/source-manifest.json \
  --manifest-sha256 <64-hex> --output /private/new-evidence-directory
```

The host runs only standard-library orchestration and existing Git/Docker CLIs.
All project/scanner execution is inside the pinned containers. The other two
fixed IDs are `POC-GRD-03` and `POC-GRD-01`. No arbitrary shell/test selector,
imported report, live, VERIFY or freeze-authority flag is accepted. Same command
layout runs unchanged at a later frozen product SHA; **independent executor
identity/stage/frozen-candidate adjudication must be supplied by the existing
external receipt/review process**, not invented by this author-run collector.
Local receipts are Codex DEV_TEST component evidence with parent `NOT_RUN`.
They deliberately do not assign independent credit to the author.

`command.json`, true stdout/stderr, execution exits/times/digests, source
manifest, per-case results, receipt and SHA256SUMS stay in a private 0700 evidence
directory. An exit-zero component result never upgrades parent credit. Scanner
raw report, source/build exports, fake token and general logs stay **private**;
only the allowlisted redacted report/receipt digests may be published. Each
finding exports hashed path/rule/match plus line numbers, never arbitrary code,
Match/Target/title or raw logs. No automatic deletion of evidence occurs.

Pinned scanner: official Aqua Trivy 0.77.0, Apache-2.0, catalogue OSS-122,
**tooling-only, not shipped**. OCI linux/amd64 digest
`sha256:2549d88efbca87517ad102cbd43e741624b5ecd04cb86fa17798774f5a80844c`
(index `sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36`).
No paid scanner, vulnerability database or hosted scan is required.

## Controls and remaining work

`test_wave0` has malformed/summary-only report, no package completion, skip/fail,
duplicate/absent case, wrong rate, clamped rate, missing reason, malformed scanner,
redaction, missing/zero baseline, genuine test skips versus no-test-file packages, removed assertion/disabled test/changed runner,
pretend TEST_CHANGE and unsupported live/VERIFY/case controls. Original red
(module absent) is a **scaffolding failure, not a product reproduction**. Mutant
controls exercise the implemented predicates with wrong observations.

Author fixture checks and a rehearsal run are not parent POC PASS, INTEG, VERIFY,
licence admission or Stage B. All 3 parents remain NOT_RUN until independent
execution on the frozen candidate meets every frozen clause. No schema/product,
network protocol, database migration, shipped dependency or old guard changes;
rollback is removal of this isolated harness delta.

Go uses the pre-existing official `golang:1.27.1-bookworm` image pinned by
`sha256:648f440f42a0958804efb24df176f806f9d353b41f1c0627f666428e40310f6b`;
Agent requires Go1.27, so the old Sensor-only Go1.26 toolchain is insufficient
for the full-suite collector. No host toolchain is mounted or executed.

Author rehearsal exposed and preserved two collector defects, not product bugs:
`copytree` dereferenced tracked eBPF symlinks and falsely tripped OSS124 manifest;
now it preserves symlinks (failing-first control). Copying the entire host npm
cache into bounded tmpfs exhausted it; now only `_cacache` is mounted read-only,
with no `_npx`, logs, settings or credentials. An actual offline npm-ci/unit probe
passed with this mount. A real non-loopback NIC is required by the enabled native
Agent control; network-none correctly failed that precondition, so only that
fixed unit container uses the ordinary bridge as explicitly recorded above.
No product assertion/gate was deleted, suppressed, filtered or redefined.

Receipt closure: the host controller is quiet. Its primary `output_sha256`
binds its actual empty stdout then stderr; `sys.orig_argv`
preserves the exact interpreter flags (including `-B`); its resolved interpreter
path is recorded separately. Child commands each bind their own true exit and
stdout-then-stderr digest. The explicitly named `combined_child_output_sha256`
is aggregation only, never mislabelled controller output. Record external
process exit/output with the existing capture wrapper as well; a receipt never
stands in for observing its command's real exit. `INCOMPLETE` remains until
finalization succeeds; interrupted/failed finalization is not usable evidence.
A PASS also requires the fixed expected set of successful child execution
records; no zero-execution component PASS is possible. GRD01 still BLOCKED.
Older raw author rehearsals used child aggregation in the primary output field;
their primary receipts are marked nonqualifying by custody errata. Original
per-child execution records/counts remain source-bound observations, not parent
credit. No historical receipt is overwritten or silently repaired.

Primary job IDs are explicitly `WAVE0-COMPONENT-<POC-ID>` with separate
`parent_test_or_job_id` and `parent_case_outcome=NOT_RUN`. A successful
component receipt must never masquerade as a parent POC success row merely
because a consumer ignores extra fields. Parent promotion is outside this
collector and requires independent frozen-case adjudication.
