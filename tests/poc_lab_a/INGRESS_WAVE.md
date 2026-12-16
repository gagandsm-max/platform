# Ingress wave — Stage A / POC / NOT_CERTIFIED

Depends on identity/API #4711d905072, #47077bf1a2f and #468fc99c1ca;
independent approvals required before reliance. Target main, single existing467
session/contained assertion transport, live remains False. Fixed cases ENR02,
ENR03 and ENR04 only. No arbitrary URL, command, certificate, body path or grant.

Future run prerequisites: approved/frozen source-bound product and harness,
normal lab CA/identities, actually enrolled and scope-authorised sensor-net-01,
valid synthetic batch fixtures created through ordinary scope/setup. No direct
MONITORED inventory, applied_generation, capacity or successful admission rows.
If ordinary ingress cannot accept the positive without licence admission, report
BLOCKED; never disable that gate. This source preparation proves no no-licence
live admission claim. Stage B GO is still absent.

The future controller narrowly mounts public CA plus enrolled Sensor leaf pair,
one fixed negative leaf pair (untrusted-client / expired-client /
unenrolled-client), and two fixed private synthetic batch files read-only. No CA
signing key, whole private root, socket or canonical lock. Files must be private,
canonical, nonempty and bounded256KiB. Batch files are ingress/enr02-positive.json
and enr02-negative.json, correspondingly enr03/enr04; they must have distinct
batchIds. Raw byte payloads are never changed/rechecksummed by this collector.
The server still validates the complete wire schema, checksum, record scope and
assignment authority. Local minimal shape checks are not product validation.

Contained461 upload uses the same fixed POST /api/v1/telemetry Core8443 route for
both controls. An explicit bounded batchId is forwarded as Idempotency-Key,
matching the actual Core ingress contract; local missing TLS setup never counts
as server rejection. The positive requires200, ACCEPTED, actual Sensor identity
and accepted_through_sequence covering the requested interval, not merely HTTP.
Negative requires401/403 or the exact case-appropriate server certificate alert
(unknown CA for02, expired for03);04 needs HTTP denial, not a trust failure.
Redirects/404/local cipher, CA or other TLS errors are BLOCKED. No environment
proxy/redirect/reusable bearer credential or host network client is introduced.

Output is only fixed statuses/alert-code/count and actual positive/negative/ACK
SHA256 digests. It does not print response bodies, passwords, certificate keys,
raw errors or payloads. Core log capture is bounded and recorded by digest only;
no invented rejection message or log verification is claimed. Existing owned
helper cleanup, source/bridge/consumer attestation and host-only lease apply.

**ACK is not persistence evidence.** These real future network collectors leave
parent_case_outcome=NOT_RUN and list mandatory missing controls: independently
captured positive persistence, zero rejected-identity rows, protected database
snapshots, certificate chain/expiry/identity evidence, Core rejection-log oracle,
full outer receipt and cleanup closure. Nothing outputs synthetic PASS or gives
parent credit from a successful TLS negative or ACK. Final database queries and
case finalizer are not implemented by this group and remain required before a
parent result can count. Actual lab/upload/cert/log/storage/parent/VERIFY evidence
is NOT_RUN. Fixtures mock all TLS, private reads, Docker and authority.

No PKI generation/installation, product/licence/Mother changes, enabling code,
new launcher, DSC/PRV/OSS/GRD or SEC03 expansion. Enablement stays text-only.
