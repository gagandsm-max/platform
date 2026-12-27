# Stage A controller split — live entry disabled

Delta parent: #457 `f630e6d40cb399f0b1809681b69ef2655a4fa825`.
Lead ruling: #391 comment7696110961. Not Stage B authority or workbook evidence.

The prepared host runner now delegates only Docker observations, fixed helper
container lifecycle and typed guard actions to `host_controller.py`. The
controller consumes an already admitted Session and rechecks its live lock inode;
it never acquires or creates another lock. It contains no HTTP/TLS/login client.
Readiness/default-password predicates run in `container_assertions.py` inside a
pinned offline disposable container, with source mounted read-only and no Docker
socket, lock mount, host network, ports, privilege or named volumes. JSON input
can contain private configuration, is provided through stdin, and is never
echoed to evidence. Only fixed boolean/integer results cross back to the host.

The temporary helper has a random run-scoped name and all three lab ownership
labels. Every invocation checks/removes its exact helper in `finally`, including
timeout/interrupt. Cleanup refuses foreign labels and unresolved inspection;
removal failures propagate and invalidate the parent case. No dev resource is a
target. The existing outer guard remains responsible for integrated-lab startup,
typed faults, shutdown, residual checks and continuous canonical lock custody.

Two adapters are prepared: DEP02 and SEC05. DEP02 requires the independently
reviewed #456 helper in the frozen candidate. Its unhealthy control now checks
that repairing only Valkey's health metadata would make the captured observation
pass both predicates; unrelated missing/unhealthy services cannot supply its
negative-control credit. Such repaired data is an explicit fixture check; actual
unhealthy Valkey still must have been observed, then actually restored.

SEC01 and normal OIDC/API assertions remain incomplete until a reviewed
container-to-lab endpoint transport exists. The old `checks.py`/`clients.py`
network implementations are inactive in the prepared runner path and must not
be invoked on the host. Thirty-five of37 case adapters remain unavailable.
`run_a.py --live` still unconditionally exits2 before reading any input. No
actual helper container, integration, unhealthy fault, identity login or
cleanup under a real lock has run. Unit controls use fake Sessions/subprocesses.
No INTEG_TEST/VERIFY/acceptance claim is made.

`tests/poc_lab/stdlib_only.py --host-runner` statically audits the complete host
runner and guard import graph without executing it. This extends reviewed #458
(`9cb332a053aa2a0d2cbe6624f47098717c77819c`) to the two explicit local source
directories; missing/ambiguous modules, path escapes, symlinks, dynamic import or
execution and non-standard-library imports refuse. The original six controls
remain, with two added controls for the real host graph and cross-root ambiguity.
