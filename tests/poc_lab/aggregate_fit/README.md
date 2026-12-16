# Aggregate-fit tool (catalogue v2.1 §11)

POC / NOT_CERTIFIED. Python 3 **stdlib only**. Pinned image
`python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1`,
`--network=none`, outside `core/**`.

## Dependencies
- #490 (successor) `5d0b080869410ceb5d928562073ff4403718764b` (prior `d06bf8a001a9cc08cb4c21e4ee5fabf7b3f40679`)
- #488 serializer / exact-rational reused via vendored `vendor_report1` + `nested_encode` (no second serializer)

## Outputs
`aggregate_fit_report.json` (no self-digest), `POC_TOOL_EXECUTION_RECEIPT_V1.json`, `SHA256SUMS`

## Exit codes
| Code | Meaning |
|---|---|
| 0 | fully derived PASS only |
| 2 | DENY |
| 3 | BLOCKED |
| 4 | invalid inputs |

Process exit alone never upgrades a result. Synthetic fixtures under `TEST_ONLY/` cannot promote a plan.

## Reviewers
**ANTIGRAVITY** (source), **CODEX** (arithmetic + U-STRICT-1).

No ceiling, coefficient, or approval chosen.
