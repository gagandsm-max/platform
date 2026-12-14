# POC lab preparation — Stage A, NOT_CERTIFIED

Parent: C385 `85441a2029d3bd80bcd41c6f02151e1c74df629f`.
Owned area: lab/plumbing, DEP/ENR/SEC/PRV/DSC/SNM. No F1 stack or product changes.

This slice supplies Stage A preparation and a **gated runtime session**, not
37 completed product adapters. The existing laptop dev stack is protected.
Only `runtime.py` may mutate integrated lab resources, after explicit Stage B
authority and lock admission. The separate Stage A toolchain exception permits
`docker run --rm` of a pinned toolchain image without ports, named volumes,
privilege or protected host mounts; this does not admit the integrated lab. No Stage B permission is inferred from a successful static check.

## Stage A commands

Run Stage A assertions/preparation inside a pinned disposable toolchain container.
Do not mount the Docker socket, canonical lock directory or protected checkout.
Commands below name the tools inside that container (Compose configuration rendering
requires the CLI/plugin binaries only, without daemon access). At Stage B GO only,
the controller/guard uses the host OS Python standard library as ruled by the Lead;
product assertions must remain in toolchain containers.

```sh
python3 receipt.py --evidence-root /absolute/private/evidence
python3 packet.py '/path/to/AmrudAi NMS POC Test Cases v2.2.xlsx'
python3 prepare.py --run example-20261214 --private-root /private/new-run-directory --identity
python3 guard.py --project poc-lab --run example-20261214 \
  --config /private/new-run-directory/compose.poc-lab.json \
  --private-root /private/new-run-directory --repo-root /absolute/checkout
python3 pki.py --run example-20261214 --private-root /private/new-run-directory \
  --keytool /absolute/official-jdk-21/bin/keytool
```

`packet.py` checks the exact 37-case inventory and extracts the admitted workbook
criteria. Keep its output outside Git. It does not open the private QA catalogue.
`receipt.py` records stdout followed by stderr digests, commands, source digests,
SHA/tree and dirty status. Its utility PASS is **not** DEP-03 or another workbook
PASS. Product IDs accept BLOCKED records only until real adapters are added.

`readiness.py` checks exact running/healthy states for all seven required services
and an exited/zero ClickHouse migration. Empty output, failed `compose ps`, missing
services, duplicate containers, starting, unhealthy, and failed migrations refuse.
Both array and JSON-lines Compose output are supported. Add
`--require sensor-net-02 --require-completed pki-permissions` for this profile. Its fixture controls are
partial DEP-02 preparation; the real Compose command/control remains unexecuted.

`prepare.py` uses `docker compose config` only. It creates a new mode-0700 runtime
directory, mode-0600 generated secrets, and a **standalone rendered replacement**
for the baseline Compose configuration, including the secondary Sensor and D01–D10.
Do not merge it back with `compose.yaml`:
Compose sequence merging could restore unsafe default ports. Ports are 35432,
38123, 39000, 36379, 38443 and 33000, with identity ports 35433 and 38445;
all bind to 127.0.0.1. Their availability
must be checked again under runtime admission. `prepare.py` does not generate
certificates; `pki.py` creates a new private CA, Core/UI identities and three
distinct Sensor identities with existing OpenSSL and the official JDK keytool.
Store passwords come from the private file, never command-line values. Existing
PKI is never overwritten or rotated. Canonical CA/private keys remain host-owned
mode 0600 and are not mounted into services.

The generator also creates an independent 32-byte AES credential-store key, mode
0600, for this private run. Its only service projection is Core's read-only
`/certs/credential-store.key`, configured by `PLATFORM_CREDENTIALS_KEY_FILE`.
The guarded reader helper gives that copy Core's existing UID/GID and mode 0600.
`pki.py --check-only` checks length, private modes, regular/non-linked files and
byte equality of the canonical key and Core copy without printing either. Existing
keys are never overwritten. Preserve this key for the lifetime of the lab's
encrypted credential data; replacing it makes previously stored credentials
unreadable. This is not a licensing or TLS signing key and grants no admission.

Generated configuration contains credentials. Never commit it, attach it to a PR,
put it in evidence, or print it. Review a redacted projection instead. Credentials
inside container configuration are visible to Docker administrators.

## Guard scope and remaining runtime work

The guard rejects any project except `poc-lab`, missing labels, resources with
foreign consumers, host namespaces, privilege/device escapes, undeclared
volumes/networks, source-external bind mounts, non-loopback/default ports and
shared build image tags. Negative controls use immutable fake inventory and
scratch locks; they do not access or alter the running dev project.

`CanonicalLock` opens an existing lock read-only, takes nonblocking `flock` and
checks the inode. It never creates, truncates or unlinks the canonical lock.
The utility suite exercises a temporary lock only.

`runtime.py --dry-run` discovers live Docker metadata without environment/command
values and lists all existing affected resources and planned containers, volumes,
networks and build images. It performs no Docker mutation and takes no real lock.
`live_refusals.py --config PATH --run RUN` exercises wrong-project refusal and a
real unlabelled resource, then checks the foreign-inventory digest and lock metadata
unchanged. These are negative controls, not two DEP-03 deployment rehearsals.

A real `runtime.py` session additionally needs `--approval-comment ID` pointing at
the Lead's #391 `STAGE B GO` comment. The first line must say `STAGE B GO`; the
Founder quote must name the exact hostname (or explicitly this laptop), full
candidate SHA and `poc-lab` fault scope. This checks the shared GitHub account and
comment scope, not cryptographic author/model identity; Lead/Founder admission
remains external. The existing canonical flock spans live discovery, port/subnet checks,
startup, allowlisted faults and cleanup. The Founder must stop the dev stack;
coexistence requires an unambiguous quoted Founder decision that the dev stack
must stay/remain running or is to be kept running. Conditional proposals do not
qualify. Input permits stop/start/restart/pause/unpause SERVICE or exit, plus
bounded `model-rate`, `model-name`, `model-interfaces`, and `model-speed-fixed`
controls for D01–D09. Model controls recreate only that simulator; its process
clock restarts, so establish a new baseline before measuring rates.
Cleanup re-discovers resources and refuses foreign labels/consumers before
`down --volumes`. A resource mismatch or failed cleanup is an escalation, never a
successful receipt. Do not run Compose directly. Real startup, faults, cleanup,
deployment rehearsals and all Stage B checks remain unexecuted.

The Sensor spool is separate per service. `sensor-net-02` has its own projection
directory and ID, with no certificate/key sharing. Both Sensors share one physical
host/network; their identities do not establish independent network paths. The
secondary enrollment remains a prerequisite: C385 enrolls only
sensor-net-01 and sensor-infra-01. Draft PR #454 supplies a failing-first fix; it
is not included in this branch. Missing bind
sources refuse before startup; their presence alone does not prove enrollment.

The labelled one-shot `pki-permissions` service projects Core/Sensor readers to
Alpine's existing 100:101 identity before dependent services start. It has a read-only
root filesystem and only the private reader tree writable; canonical CA/private
key sources are never mounted. It rejects a wrong ownership marker, symlinks,
hardlinks or unexpected files before changing ownership. It retains the default
Docker CHOWN/DAC_OVERRIDE/FOWNER capabilities needed for that tree; no host
namespace/device/privileged mode is used. This helper has NOT_RUN under Stage B.
UI reader ownership remains unchanged.

## Synthetic simulator definition

`oracle.py` defines D01–D10 from the admitted Lab sheet. Integer nanosecond
arithmetic preserves D03's Counter64 above 2^53. D08 wraps Counter32, D06 retains
traffic with zero/absent interface speed, D09 flaps two 30-second cycles down and
two up, and CPU/memory objects are absent on unsupported devices. Both directional
counters currently use the same synthetic rate. `records()` emits ordered,
unique snmprec OIDs; `variation/poc.py` supplies live counter/uptime/oper values.

Proposed test-only engine: **snmpsim 1.2.1, BSD-2-Clause**, never shipped.
Sources: [official release](https://pypi.org/project/snmpsim/1.2.1/),
[variation API](https://docs.lextudio.com/snmpsim/documentation/simulation-with-variation-modules).
Wheel SHA-256: `c52998be6c72270ba510b30dd9d425fba3af9db80249a9c28c27df0db0831ca5`.
`simulator/Dockerfile` supplies a test-only engine definition using an official
Python 3.12 image pinned by digest (the inspected runtime is 3.12.15). The exact
Python dependency closure is in `simulator/requirements.txt`; compatible PySNMP
7.1.22 supplies SHA/AES support. The simulator image has not been built.
Private per-device credentials enter through bind files; engine logging is
disabled to avoid community/USM disclosure. V3 profiles use SHA/AES and context
`lab`; D06 ignores ICMP in its own network namespace; D10 opens no SNMP listener.
The selected private subnet is checked for overlap with existing Docker networks
and host routes at runtime admission.

`simulator/test_wire.py` ran in the separately authorized pinned, disposable
Stage A toolchain container. It checks v2c and v3 exchanges, exact Counter64
values above 2^53 at independently specified virtual times, and bounded name,
interface and rate controls. Those component checks do not qualify Sensor/Core
integration, ICMP fault behaviour, the simulator image or any full workbook case.
Full transitive licence/CVE review remains outstanding; these dependencies are
test-only, never shipped. Per-run PKI checks cover distinct keys/chains and
unknown-CA/expired negative fixtures, without exercising actual TLS endpoints.

## Normal lab identity and runner interface

`prepare.py --identity` reuses the approved existing `compose.keycloak.yaml`
services with run-specific names, volumes, loopback ports and generated database,
admin and client passwords. Public issuer is `https://localhost:38445/realms/platform`;
open the UI at `https://localhost:33000`. Explicit internal token/JWKS/userinfo
URLs use `keycloak-proxy:8443` with a matching lab certificate SAN. No OS hosts
file edit or password/direct-access grant is needed. Import only the public lab
CA into the disposable test browser; never disable TLS validation for acceptance.

Private `identity/logins.json` contains three separate operator/viewer/denied
passwords. Never publish it or copy its contents into commands, logs or receipts.
The operator has explicit existing tenant/resource permissions needed for the lab;
viewer has read permissions; denied has no tenant membership. No credential
REVEAL, licence-management or wildcard grant is installed. `identity-seed` uses
normal directory tables after Core migrations/health, through a private PGPASSFILE.
It seeds identities and the bootstrap tenant only, never inventory, observations,
licences, capacity or fake success. The setup is a labelled lab fixture, not a
production bootstrap/admin-provisioning claim. The viewer/admin negative controls
must still run against actual routes and audit/state evidence.

Java's outbound TLS truststore password enters through a mode-0600 Java argument
file in Core's reader projection. `JAVA_TOOL_OPTIONS` is empty because the JVM
prints it. UI lab access logging uses method/path without the query string to
avoid retaining OAuth codes. The private rendered config has zero `change_in_prod`
markers, including the Valkey health probe's unused default fallback. Component
rendering, PKI and JVM argument parsing passed; actual Keycloak/seed/login/API
execution remains NOT_RUN pending Stage B.

A and B runners import `runtime.admitted_session` and enter it **once** around
the complete live batch. This starts the integrated lab, so it requires Stage B GO:

```python
with admitted_session(project="poc-lab", run=run, config=config_path,
                      private_root=private_root, candidate=full_sha,
                      approval_comment=lead_go_comment_id) as lab:
    # Readiness and case assertions run here, under the same canonical flock.
    lab.act("stop", "sensor-net")  # typed fault only, when in approved scope
    lab.act("start", "sensor-net")
```

Do not acquire another flock or spawn a second one-shot guard from inside this
context. `lab.act` rechecks resource ownership before every mutation. Context exit,
including an assertion/exception, performs owned cleanup and residual/foreign
inventory checks before releasing custody. The interactive CLI uses this same
admission path. Context-manager refusal controls use fixtures only; real admission,
startup, faults and cleanup are NOT_RUN. Browser sessions and API evidence must
use normal authorization; the interface is not a bypass for Stage B or RBAC.

## Evidence limits

Codex authored this slice; checks are DEV_TEST, `independent=false`. Antigravity
must review the exact head. Lead amendments allow non-container Java/UI tests
while the dev stack is running. Integrated workbook cases remain gated by Stage B.
No VERIFY, acceptance, soak, runtime or certification claim is made here.
