# Offline derivation tool (catalogue v2.1 §11)

POC / NOT_CERTIFIED. Python 3 **stdlib only**. Pinned image
`python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1`,
`--network=none`, outside `core/**`.

## Dependencies
- #488 REPORT-1 + exact rationals: `45f50efda3438cc1bd42e9ee0202a72444f0781a` (vendored under `vendor_report1/`)
- #482 C4 encoder: `99f2173bffe41856149bd884126ddf71fd49f44c` (vendored under `vendor_c4/`; no second serializer)
- Receipt schema SHA-256 `46c01f3787e4add3ef0c10f9b210ddffb1b5a15ac6cae3b93f52dc825960bc7a` (1905 B)
- Inventory: WO-P v2 FINAL `7763202231` (107 baseline + conditional 108th; cadence `{30000}`)

## Antigravity #488 follow-ups folded
1. Nested objects/arrays + receipt `int`/`bool` via `nested_encode.py`
2. Callers wrap decode errors as `Report1Error` at tool boundary
3. `format_rational_exact` uses integer arithmetic only (no Decimal context mutation)

## Outputs
`derivation_ledger.json`, `c4_artifact.json`, `c4_envelope.json`, `POC_TOOL_EXECUTION_RECEIPT_V1.json`

## Rules
- Every uncertainty key mandatory; missing → **BLOCKED** (never zero-fill)
- Missing/unpinned E_i proof, coefficient, cadence, or producer → **BLOCKED**
- Synthetic fixtures labelled `TEST_ONLY` — cannot promote a plan
- No ceiling/coefficient/approval invented here

Reviewers: **ANTIGRAVITY** (source), **CODEX** (arithmetic + U-STRICT-1).
