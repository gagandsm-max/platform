# Offline AVL/ALR collectors (Wave 4 availability + alerts)

POC / NOT_CERTIFIED. Stage A only. **live mode OFF; NOT_RUN parent outcome.**

## Source dependency / review base

- Branches from PR **#466** head `6940d2a089d8d9724dee26e53c8f3b7f4d666081` (contains `#467` `7d634bbb`)
- Contains `main` `c73f3fb38d30ad6fa4815ccd4bf4fc1658cc1a49`
- Wires into `#467` session mechanism for **live** readiness via existing `run_poc_b.verify_*` + `require_admitted_session`; offline fixtures never call compose/`admitted_session`

## IDs

`POC-AVL-03,04,05,06,07,09,10,12,13H` and `POC-ALR-01..05` (14 IDs).

**Not in scope:** AVL-01, AVL-02A..H (ingress), AVL-02E/F, AVL-08, ALR-06, REC-01..06, licence overlay.

## Frozen workbook

- `project_documentation/poc/AmrudAi NMS POC Test Cases v2.2.xlsx`
- SHA-256 `c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6`
- Verbatim oracles: `avl_alr_oracles.json`

## Controls

1. **Failing-first:** before this module exists, offline CLI is absent (import/argv fail). After: positive variant passes collector checks.
2. **Negative:** `--fixture-variant empty|wrong` → `collectorOutcome=FAIL`, `parentOutcome=NOT_RUN`.
3. **Positive:** `--fixture-variant positive` → `collectorOutcome=PASS`, `parentOutcome=NOT_RUN`.

## Lab prerequisites (parent remains NOT_RUN)

- Stage B GO + route B2 ENGINEERING_TRUST entity admission
- `#465` active `default-device-availability` policy where required
- `#467` admitted session + `#468` mTLS patterns for live
- Device scenario preconditions per oracle (D01/D04/D05/D06/`unknown-rtr`)
- ALR-04 additionally needs live UI ack path (`#466` Playwright) — offline only proves alert envelope fields

## Invocation

```bash
docker run --rm --network=none --cpus=1 --memory=512m --pids-limit=64 \
  -v "$PWD/tests/poc_lab_b:/src/tests/poc_lab_b:ro" \
  -v "$OUT:/out:rw" -w /src/tests/poc_lab_b \
  python:3.12-slim \
  python avl_alr_offline_collectors.py --test-id POC-AVL-03 \
    --fixture-variant positive --out-dir /out
```
