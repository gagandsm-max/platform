# Offline aggregate-fit tool (catalogue v2.1 §11)

POC / NOT_CERTIFIED. Consumes **#490** modules under `tests/poc_lab/derivation/`
(`catalogue_math`, `nested_encode`, `vendor_report1`) — no vendored copies.

dependency #490 head `eee1c1761ac9aded53f487b77d141f00c0b955f8` (prior `fb3b498e1d5b51f1503fde2e19e067a8a0dd6d8e`).

## Modes
- `--test-only`: C7 fixtures (capacity 1000 / demand 799·800·801 → PASS/DENY/DENY),
  finite-set omit/dup/add DENY, stamps `NOT ADMISSIBLE / TEST_ONLY`.
- Governed (default): exit **3 BLOCKED** until structural E_i proof reviewed.

## Controls
Pinned `python:3.12.8-alpine3.21@sha256:a6e34c…`, `--network none`. Covers BLOCKED,
DENY (exit 2), INVALID, BOM→Report1Error, SHA256SUMS/receipt schema, TEST_ONLY pins_ok.
