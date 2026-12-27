# Stage B readiness tooling — PREPARED, NOT_RUN against the host

Builder A / POC / NOT_CERTIFIED. No Stage B GO. No actual dev stop, resource
snapshot or lab action has been executed. These scripts add no product dependency,
licensing route, image, service, schema or Mother Reference change.

## Founder-only STOP command

When the Founder decides to stop his development programs, after independent
review of this tooling, he can paste the command below. Codex/other tools must not
execute its mutation mode against Docker under Stage A.

```sh
bash /home/gagan/amrudai-poc/codex-stageb-readiness-20261214/tests/poc_lab_ready/founder_stop_dev.sh --founder-stop
```

It opens the existing canonical lock read-only, refuses contention or a changed
inode, requires a local Unix Docker context without DOCKER_HOST override, and
selects only project amrudai-dev-20261201-lr02. Before STOP it records every project
container ID plus referenced named volumes (including creation metadata), networks
and images. Only currently running, positively labelled project containers receive
`docker stop --time 120`. No remove/down/prune operation exists. It then confirms
zero running project containers, unchanged container IDs and retained referenced
resources/volume creation metadata. New/replaced/missing identities refuse. It
never reads environment variables from containers, secret contents or volume data.
A failed attempt remains private and cannot be marked completed.

Read-only proof after a completed stop:

```sh
bash /home/gagan/amrudai-poc/codex-stageb-readiness-20261214/tests/poc_lab_ready/founder_stop_dev.sh --verify-only
```

Both commands report a private evidence directory under
/home/gagan/amrudai-poc/founder-dev-stop. A separate simple inspection is:

```sh
docker ps --filter label=com.docker.compose.project=amrudai-dev-20261201-lr02 --format '{{.ID}} {{.Names}} {{.Status}}'
```

No output from the inspection alone does not prove preservation; Docker must have
succeeded, and the before/after proof must also pass. STOP can cause normal graceful
application writes; retention proof is resource identity, not a database/content
checksum or a full data-integrity test. No proof of host-global unrelated changes
is claimed. Do not restore the dev stack until the Lead coordinates lab cleanup
and custody release. The private last-attempt pointer identifies the newest
attempt; failed attempts do not silently fall back to an older completed proof.

## Gate-d resource procedure (read-only; NOT executed)

The approved host controller/Founder can later run:

```sh
bash /home/gagan/amrudai-poc/codex-stageb-readiness-20261214/tests/poc_lab_ready/resource_snapshot.sh
```

Capture actual argv/stdout/stderr/start/end/exit/output SHA-256 and candidate/tree,
harness revision and dev-stop proof reference. It reports CPU count, total/available
RAM, swap, load, seven CPU-tick samples over30 seconds, filesystem free/used bytes,
Docker storage summary, dev total/running container counts, process names (never
argv) and I/O pressure. Failed Docker/metric discovery is not zero usage. No
admission decision is made by the script. Gate-d remains NOT_RUN until real host
output is collected and posted for Lead judgement in a quiet window. No Maven/npm/
image build may overlap timing-sensitive POC measurements. Thin headroom requires
a Lead sequencing decision; the inherited heavy-slot targets are25% CPU idle and
8GiB available memory, not a sizing/capacity claim.

## Offline controls

Only `bash -n` and synthetic fake-Docker/scratch-lock controls run inside a pinned,
socket-free, network-none toolchain. The test makes a private copy replacing the
single canonical-path constant with a temporary scratch lock: this is an explicit
unit seam, never a shipped alternate-lock option. The fake Docker is a Python
fixture in the container; it cannot reach an engine. Tests cover plan/no action,
label scope, local context, successful STOP/retention, read-only verification,
failed STOP, disappearing volume and contention without changing scratch-lock
bytes/inode. Resource snapshot is syntax/static checked only, not executed.
These controls are not Founder execution, gate-d, DEP03 or independent VERIFY.
