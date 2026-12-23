# First-session wave 1: actual collectors, live OFF

POC / NOT_CERTIFIED. Stacked on #467 at
7d634bbba28dd4ab49703b0763f32e818bef1e11. This is preparation, not
Stage B authority. `first_session.LIVE_ENABLED = False` remains enforced at CLI
and direct-function entry. No second launcher, lock or session is introduced.
The existing first session dispatches `--cases POC-DEP-01 POC-SEC-01
POC-SEC-05 POC-SEC-06` only after its initial readiness and TLS callback.
Unknown/duplicate IDs refuse before admission. Other wave IDs are not implemented
by this group and cannot silently succeed.

| Case | Actual future capture | Remaining parent controls |
|---|---|---|
| DEP-01 | Guarded pre-up monotonic time; first qualified readiness; actual image IDs before/after; actual complete compose health JSON | Actual missing-service runtime control; cold-cache record when applicable; full receipt/closure |
| SEC-01 | Actual inspected published ports for every configured service; host port80 listener count; contained UI/Core TLS positives, TLS1.0/1.1 peer rejections, plaintext controls | Complete case receipt and outer closure; local TLS/cipher limitation BLOCKED |
| SEC-05 | Actual private lab.env, effective rendered config and actual four service environments, checked in the contained predicate for the default-password marker | Complete case receipt and outer closure |
| SEC-06 | Actual Core environment bootstrap flag and bounded Core log mechanism observation | Effective-property override proof and Founder acknowledgement; absence of the log does not prove governed enrollment |

Host code is standard-library orchestration only, under #467's already admitted
lease and exact disjoint source binding. Fixed read-only Docker inspect/image
inspect/logs and `ss -H -ltn 'sport = :80'` commands execute only in that future
session. Container identity/labels are checked before and after capture. No
host API/TLS client, arbitrary target/command or independent live CLI exists.
Predicates run in #460's network-none pinned Node/Python container; TLS probes
use #467's positively owned bridge and consumer attestation. They mount only
the run CA public certificate and the ordinary enrolled Sensor leaf identity,
read-only, never CA private key, Docker socket, lock or host root.

Raw effective environment/config/log values travel in RAM via subprocess stdin
to the contained predicate, never a command argument, output or evidence file.
Only fixed booleans/counts leave those predicates. Failures suppress raw child
stderr/private diagnostics. The bounded health status JSON is retained as
non-secret observation. TLS versions need a valid same-endpoint positive and an
actual peer protocol-version alert; unsupported local OpenSSL, CA/certificate
errors and plaintext 401 are not policy proof. Unknown/cold/changed image IDs
cannot establish the warm-cache300s bound. Timing uses full precision and rounds
elapsed milliseconds upwards. Removing Core from a captured health document is
labelled parser-only supplementary evidence, never an actual runtime fault run.

Every collector result keeps `parent_case_outcome=NOT_RUN`. A contained
`assertion=PASS` is a component predicate only. No parent PASS row, synthetic
success receipt or credit is generated. The future outer case finalizer must
bind actual commands/exits/outputs and every required control to candidate/tree,
harness/manifest, executor/authorship and cleanup/residual closure. Full live
capture, denial controls, complete parent receipts and independent VERIFY remain
NOT_RUN. Unit fixtures mock all Docker, ports, TLS and admission calls.

No product, licence, Mother Reference, dependency, UI label or gate changes.
The image-cache/timing additions in runtime.py are scoped to source-bound first
sessions and keep the same canonical lease. The existing renderer/guard still
owns resource lists, conflict checks and cleanup.
