# Offline SEC04 known-secret scanning — Stage A

POC / NOT_CERTIFIED. Test-only preparation, no product code or live adapter. The
utility neither acquires runtime authority nor opens the lab. Run it only inside
a pinned disposable toolchain with no network/socket and read-only input mounts.
The host may orchestrate Docker under the existing canonical flock; project
Python runs inside the container. No new dependencies or image downloads.

The admitted v2.2 workbook POC-SEC-04 requires actual profile creation/use and a
successfully polled device before a zero-hit scan can count. It requires API
responses, UI payloads, all container logs, and Core/Sensor spool captures. This
utility cannot prove that a capture came from a real run, that it is complete,
or that credential use succeeded. Those live positive controls and capture
provenance remain NOT_RUN. There is no case runner integration, PASS receipt,
VERIFY, Stage B permission, or licence admission here.

## Private inputs

Mount a private corpus of copied capture files read-only. The manifest is a JSON
array of objects containing exactly `role`, relative `path`, and the lowercase
SHA-256 of the captured bytes. Roles: `api`, `ui`, `logs`, `core-spool`,
`sensor-spool`. Every role needs at least one nonempty file; multiple files per
role are allowed, up to256 files /20MiB each /64MiB total. Missing, empty, mutated,
unknown-role, duplicate-path, symlink, hardlink and out-of-root artifacts refuse.
If a spool is genuinely empty, do not fabricate a file to satisfy this utility:
the complete case remains BLOCKED pending an agreed actual empty-spool control.

Supply a separate owner-only0600 regular JSON file listing the generated run's
known secret strings, including its fake-marker secret. Never pass values in
argv/environment, publish that file or mount it into the product. The list must
contain1..64 nonempty strings, each at most4096 UTF-8 bytes. All committed fixture
markers are explicitly synthetic. The scanner checks raw UTF-8, URL-encoded,
JSON-escaped and standard base64 representations. It does not prove absence of
unknown secrets, arbitrary encodings, compression, transformed/fragmented values
or other artifacts. Preserve original captured bytes; decompression or additional
encodings require separately bounded preparation and explicit evidence.

Within the container:

```sh
python3 /src/tests/poc_evidence/redaction_scan.py \
  --corpus-root /private/captures --manifest /private/manifest.json \
  --secrets-file /private/known-secrets.json
```

Use a bounded command timeout and preserve its actual exit. Exit0 emits CLEAN,
exit1 LEAK_DETECTED, exit2 INCOMPLETE. Output contains counts/status only, with no
values, snippets, paths or secret hashes. CLEAN is a utility observation, never a
workbook PASS. A timeout, truncation, missing capture or parser error cannot be
promoted to clean. Keep any leaking captures private; publish only sanitised
status/digests, and investigate the product source separately.

Synthetic regression controls (in the same pinned socket-free container):

```sh
cd /src/tests/poc_evidence
python3 -m unittest -v test_redaction_scan test_redaction_cli
```

These controls establish scanner behavior only. Actual credentials, endpoints,
network connections, Docker mutations, issuer material and runtime services are
absent. No new OSS or shipping dependency, schema or Mother Reference change.
