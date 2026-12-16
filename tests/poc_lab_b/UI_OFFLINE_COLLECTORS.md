# Offline Builder B UI collectors (POC-UI-01..08)

POC / NOT_CERTIFIED. Stage A only. **live mode OFF; NOT_RUN parent outcome.**

## Source dependency / review base

- Branches from PR **#466** head `6940d2a089d8d9724dee26e53c8f3b7f4d666081`
- Contains `main` `c73f3fb38d30ad6fa4815ccd4bf4fc1658cc1a49` (merge, never rebase)
- Exact review base for this PR: the commit that adds these collectors (named in the PR body)

## Frozen workbook

- File: `project_documentation/poc/AmrudAi NMS POC Test Cases v2.2.xlsx`
- SHA-256: `c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6`
- Verbatim cells for UI-01..08: `tests/poc_lab_b/ui_oracles.json` (rows 72–79)

## What this PR claims

| Claim | Status |
|---|---|
| Offline fixture collectors for UI-01..08 with named clause→assertion maps | claim (pending independent review) |
| Live UI / lab PASS / parent workbook PASS | **NOT_RUN** |
| DEV_TEST / INTEG_TEST / VERIFY of parent IDs | **0 / 0 / 0** |

## Failing-first / negative controls

For every ID:

1. **Failing-first (pre-implementation):** at #466 head `6940d2a0`, `--offline-fixture true` is not recognized and exits non-zero (observed exit `3`, ui-url gate). Evidence retained by author under private `/tmp` run logs when executing Step 1.
2. **Negative control:** `--fixture-variant empty` and `--fixture-variant wrong` must exit non-zero / `collectorOutcome=FAIL` (empty page or inverted states / mocks / console bomb).
3. **Positive offline control:** `--fixture-variant positive` must exit `0` with `collectorOutcome=PASS` and `parentOutcome=NOT_RUN`.

## Lab must provide (before parent can leave NOT_RUN)

Shared across UI-01..08: Stage B GO, licensed entity admission (route B2 / ENGINEERING_TRUST), authenticated UI session, pinned Playwright bridge via #466/#467, 10 monitored devices as applicable.

| ID | Additional lab prerequisites | Stays NOT_RUN until |
|---|---|---|
| UI-01 | D04 DOWN / D05 SNMP-degraded / D06 ICMP-unavailable scenario; health:summary+grid API | live power-on control within P-11; licensed estate |
| UI-02 | Inventory + D01 interface inventory (24) | live inventory truth |
| UI-03 | D01/D02 monitored ≥30 min; ClickHouse history | stack-restart control (REC-01); live CH compare |
| UI-04 | Network capture on live UI; simulator rate change | Core-stop control; live simulator follow |
| UI-05 | AVL-04 or SNM-03 active | live sensor error injection |
| UI-06 | Active alert | live alert raise/ack path |
| UI-07 | Demo path on lab host | lab-host p95 proof (fixture timing ≠ lab proof) |
| UI-08 | Live provisioning form / API | Core create/reject proof |

## Invocation (pinned throwaway container)

```bash
docker run --rm --network=none --cpus=2 --memory=1536m --pids-limit=128 \
  -v "$PWD/tests/poc_lab_b:/src/tests/poc_lab_b:ro" \
  -v "$OUT:/out:rw" \
  -w /src/tests/poc_lab_b \
  mcr.microsoft.com/playwright@sha256:55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d \
  node playwright_ui_poc.mjs --test-id POC-UI-01 --offline-fixture true \
    --fixture-variant positive --out-dir /out
```

No published ports. Fixture HTTP server binds `127.0.0.1` inside the container only.
