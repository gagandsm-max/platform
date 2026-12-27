# Identity/API wave — Stage A, live hard OFF

Source dependencies: #468fc99c1ca plus identity-profile #47077bf1a2f merged,
review base256f16f8 (full hash in PR). These need independent approval before
this collector group is relied on. One existing #467 session and assertion
transport only; no new launcher, lock or live entry point. No DSC/PRV/OSS/GRD or
SEC03 scope. All actual operations below are NOT_RUN in Stage A.

| Case | Future real collector | Lab prerequisites / remaining parent evidence |
|---|---|---|
| SEC02 | Contained ordinary browser-code OIDC operator login; actual authenticated DISCOVERED entity create and GET/list readback; four same-route anonymous401/403 controls, authenticated positives and stable API-state hashes | Prepared identity profile, actual permissions, empty synthetic marker namespace; database snapshot custody and final case receipt/closure still required.404/redirect/500 never denial proof. Positive fixture remains DISCOVERED; no admission/monitoring success row. |
| ENR01 | Actual #463 Sensor API contact fields; scoped ACTIVE+ONLINE Sensor, lastSeenAt<=60s, two guarded Sensor restarts with strictly newer contacts and bounded readiness; bounded Core log hash capture | #463 controller bytes, live enrolled Sensor, normal identity. Core certificate-subject verification, UI screenshot, initial start-to-enrolled timer and outer receipt still missing. A log hash is not a certificate-subject oracle. |
| DEP02 | Actual #456 helper mounted read-only from separate product clone, healthy/empty/failed predicates, actual guarded Valkey unhealthy observation and restored healthy readiness | #456 exact helper bytes, complete owned stack; explicit future GO fault scope. Case finalization/outer custody still missing. Parser fixtures are not actual unhealthy runtime evidence. |

The future product is recipev2: v1 plus #463 product commits eb7fc42a/973679ef
and #456 f849dc11/095290a9. Candidate cherry-picks need not retain PR head ancestry;
collectors positively check reviewed controller/helper SHA256 bytes within the
source-bound product clone. Changed dependencies require re-review, not bypass.
No product source or helper is copied into the harness or relabelled tested.

Host stdlib code only orchestrates existing session actions and fixed contained
assertions. OIDC/API run in a pinned bridge helper with run-owned network/consumer
attestation, CA validation, fixed UI/IdP origins, bounded reads and no env proxy.
Only canonical CA public cert and identity/logins.json are mounted read-only,
never private root, CA key, cookies file, Docker socket or lock. Passwords/cookies
stay in child RAM. Only fixed counts/booleans, actual contact timestamps and
SHA256 observation hashes leave the helper; raw bodies/headers/private errors do
not. The pure api_contract validator keeps contained transport out of the host
import graph. Failure/timeout retains the existing owned-helper cleanup path.

API-state hash covers stable visible entity/alert/Sensor fields and excludes
changing heartbeat timestamps. It is **not** a complete database snapshot and is
labelled partial. Complete bounded pagination is required; hasMore or inconsistent
total refuses rather than treating a partial page as an empty/complete estate.
Contact lastSeenAt is the actual server-received timestamp; capture_epoch_ms is
the assertion container's observation clock, not a fabricated server clock.

Selecting fixed --cases POC-SEC-02 POC-ENR-01 POC-DEP-02 in the existing first
session will dispatch these only in a separately authorised enabled successor.
LIVE_ENABLED stays False now at CLI and direct entry. No faults/restarts/API calls
run in fixtures: all are mocked. Every result keeps parent_case_outcome=NOT_RUN,
explicit missing_controls; no workbook receipt/PASS, no licence grant, no monitored
inventory or direct successful database rows. All parent INTEG/VERIFY/live evidence
remains NOT_RUN. Enablement remains a text-only spec and Founder/Lead gate.
