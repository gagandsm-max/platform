# POC lab preparation — Stage A, NOT_CERTIFIED

Parent: C385 `85441a2029d3bd80bcd41c6f02151e1c74df629f`.
Owned area: lab/plumbing, DEP/ENR/SEC/PRV/DSC/SNM. No F1 stack or product changes.

This initial slice supplies **non-mutating preparation**, not a runnable lab or
37 completed product adapters. The existing laptop dev stack is protected.
No build, package install, image pull or container lifecycle operation is part
of these scripts. No Stage B permission is inferred from a successful check.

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
for the baseline Compose configuration. Do not merge it back with `compose.yaml`:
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

**No runtime mutation entry point exists yet.** Before adding one: obtain the
Lead's `STAGE B GO` quoting the Founder and pin host/candidate/scope; discover and
list all affected resources live; reject a running protected dev stack or port
conflict; hold the host-global canonical lock across the entire session; inspect
the effective rendered config; compare non-lab resource inventories before/after;
allow only labelled `poc-lab` targets. Cleanup and faults must use that same guard.
Do not run Compose directly. Real wrong-project/unlabelled-resource controls,
two clean deployment rehearsals and all Stage B checks remain unexecuted.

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
No dependency has been installed or container built. Transitive dependency/license
review, image pinning, engine integration, v2c/v3 authentication, ten isolated
network identities, ICMP behaviours, reboot/fault controls and wire validation
are outstanding. The model's unit checks do not prove SNMP or ICMP interoperability.

## Evidence limits

Codex authored this slice; checks are DEV_TEST, `independent=false`. Antigravity
must review the exact head. Baseline Java/UI execution and every full workbook
case remain BLOCKED/NOT_RUN on the conflicted host. No VERIFY, acceptance, soak,
runtime or certification claim is made.
