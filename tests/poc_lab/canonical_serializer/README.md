# Canonical REPORT-1 serializer + exact rationals

POC / NOT_CERTIFIED. Stdlib-only library released after CURSOR REVIEW CATALOGUE v2.1 R2 `APPROVE_TEXT`.

## Contents
- `report1.py` — REPORT-1 encoder, decimal parse refusals, `ceil` / `ceil9` / `floor9`
- `test_report1.py` — golden fragment, refusal variants, rational fixtures (failing-first)
- **No** formula catalogue code, **no** derivation tool, **no** aggregate-fit logic

## Run (pinned image, network none after pull)
```bash
./tests/poc_lab/canonical_serializer/run_tests.sh
```

Image pin: `python:3.12.8-alpine3.21@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1`
