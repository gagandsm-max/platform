# POC lab preparation — Stage A, NOT_CERTIFIED

Parent: C385 `85441a2029d3bd80bcd41c6f02151e1c74df629f`.
Owned area: lab/plumbing, DEP/ENR/SEC/PRV/DSC/SNM. No F1 stack or product changes.

This slice supplies Stage A preparation and a **gated runtime session**, not
37 completed product adapters. The existing laptop dev stack is protected.
Only `runtime.py` may mutate Docker, after explicit Stage B authority and lock
admission. No Stage B permission is inferred from a successful static check.

## Stage A commands

Run from this directory with the host's existing Python 3.10+ standard library:

```sh
python3 receipt.py --evidence-root /absolute/private/evidence
python3 packet.py '/path/to/AmrudAi NMS POC Test Cases v2.2.xlsx'
python3 prepare.py --run example-20261214 --private-root /private/new-run-directory
python3 guard.py --project poc-lab --run example-20261214 \
  --config /private/new-run-directory/compose.poc-lab.json \
  --private-root /private/new-run-directory --repo-root /absolute/checkout
```

`packet.py` checks the exact 37-case inventory and extracts the admitted workbook
criteria. Keep its output outside Git. It does not open the private QA catalogue.
`receipt.py` records stdout followed by stderr digests, commands, source digests,
SHA/tree and dirty status. Its utility PASS is **not** DEP-03 or another workbook
PASS. Product IDs accept BLOCKED records only until real adapters are added.

`readiness.py` checks exact running/healthy states for all seven required services
and an exited/zero ClickHouse migration. Empty output, failed `compose ps`, missing
services, duplicate containers, starting, unhealthy, and failed migrations refuse.
Both array and JSON-lines Compose output are supported. Its fixture controls are
partial DEP-02 preparation; the real Compose command/control remains unexecuted.

`prepare.py` uses `docker compose config` only. It creates a new mode-0700 runtime
directory, mode-0600 generated secrets, and a **standalone rendered replacement**
for the baseline Compose configuration, including the secondary Sensor and D01–D10.
Do not merge it back with `compose.yaml`:
Compose sequence merging could restore unsafe default ports. Ports are 35432,
38123, 39000, 36379, 38443 and 33000, all bound to 127.0.0.1. Their availability
must be checked again under runtime admission. No certificates are generated;
the projected mounts point at this run's private `certs/readers` tree.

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
Founder quote must name the exact hostname, full candidate SHA and `poc-lab` fault
scope. The existing canonical flock spans live discovery, port/subnet checks,
startup, allowlisted faults and cleanup. The Founder must stop the dev stack;
coexistence requires the explicit phrase `COEXISTENCE EXPLICITLY AUTHORISED` in
that decision. Input permits only stop/start/restart/pause/unpause SERVICE or exit.
Cleanup re-discovers resources and refuses foreign labels/consumers before
`down --volumes`. A resource mismatch or failed cleanup is an escalation, never a
successful receipt. Do not run Compose directly. Real startup, faults, cleanup,
deployment rehearsals and all Stage B checks remain unexecuted.

The Sensor spool is separate per service. `sensor-net-02` has its own projection
directory and ID, with no certificate/key sharing. Both Sensors share one physical
host/network; their identities do not establish independent network paths. The
secondary enrollment and per-run certificate generation are still prerequisites:
the C385 dev bootstrap enrolls only sensor-net-01 and sensor-infra-01. Missing bind
sources refuse before startup; their presence alone does not prove enrollment.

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
`simulator/Dockerfile` supplies a test-only engine definition (Python 3.12.8,
snmpsim 1.2.1, cryptography 46.0.3); it has not been built. Private per-device
credentials enter through bind files; the engine's logging is disabled to avoid
community/USM disclosure. V3 profiles use SHA/AES and context `lab`; D06 ignores
ICMP in its own network namespace; D10 opens no SNMP listener. The selected private
subnet is checked for overlap with existing Docker networks and host routes at
runtime admission. Transitive dependency/license review, image digest pinning,
engine interoperability and wire validation remain outstanding. The model's unit
checks do not prove SNMP or ICMP interoperability.

## Evidence limits

Codex authored this slice; checks are DEV_TEST, `independent=false`. Antigravity
must review the exact head. Lead amendments allow non-container Java/UI tests
while the dev stack is running. Integrated workbook cases remain gated by Stage B.
No VERIFY, acceptance, soak, runtime or certification claim is made here.
