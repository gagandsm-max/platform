# Offline aggregate-fit tool (catalogue v2.1 §11)

POC / NOT_CERTIFIED. Consumes **#490** modules under `tests/poc_lab/derivation/`
(`catalogue_math`, `nested_encode`, `vendor_report1`) — no vendored copies.

dependency #490 head `162e8d38f82b8c50c51f39d76df95cb1daaa5d7a`.

## Modes
- `--test-only`: C7 fixtures (capacity 1000 / demand 799·800·801 → PASS/DENY/DENY),
  finite-set omit/dup/add DENY, stamps `NOT ADMISSIBLE / TEST_ONLY`.
- Governed (default): exit **3 BLOCKED** until structural E_i proof reviewed.

## Controls
Pinned `python:3.12.8-alpine3.21@sha256:a6e34c…`, `--network none`. Covers BLOCKED,
DENY (exit 2), INVALID, BOM→Report1Error, SHA256SUMS/receipt schema, TEST_ONLY pins_ok.
