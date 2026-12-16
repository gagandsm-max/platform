# WO-E2 envelope bound harness

POC / NOT_CERTIFIED. Offline proof harness for observed envelope / spool-record sizes using the **real** Go Sensor encoder at product head `de25af591b50813aff31f8fd2465034cf59d570c`.

## Scope
- Tracked files: `tests/poc_lab/envelope_bound/**` only
- Ephemeral `git archive` of `sensor/` at the product head; overlay under `internal/poclab/envelopebound/`
- No product-code change; **no ceiling number chosen**

## Toolchain (pinned; no unpinned override)
- Go: `golang:1.27.1-alpine3.24@sha256:8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414`
- Maven: `maven:3.9.9-eclipse-temurin-21-alpine@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a`
- Both runners acquire `/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock` RO/nonblocking **before** any Docker action

## Run
```bash
REPO_ROOT=/path/to/clone ./tests/poc_lab/envelope_bound/run_harness.sh
GO_BYTES_DIR=<harness OUT_DIR> ./tests/poc_lab/envelope_bound/run_core_hop.sh
GO_TRANSPORT_REQUIRED=1 GO_BYTES_DIR=<harness OUT_DIR> ./tests/poc_lab/envelope_bound/run_core_hop.sh
MUTANT=1 ./tests/poc_lab/envelope_bound/run_core_hop.sh   # disabled-gate must exit nonzero with ASSERT_FAIL
CONTROL=busy-lock|wrong-source|wrong-image|existing-output|mismatched-class ./tests/poc_lab/envelope_bound/run_core_hop.sh
```

## Qualifying vs stress
- **QUALIFYING_ONE_ROOT_WALK**: `ValidateRequest` + exactly one SourceOID root; returned OIDs under that subtree
- **NON_QUALIFYING_STRESS_MULTI_ROOT_PACKING**: K>1 packed roots — size stress only, not a legal walk
- ICMP via `icmpintegration.Evidence` (product builder), not a raw map
- Legacy named-arc `oidForColumn` path: labelled non-qualifying only
- Do **not** call sizes "worst legal" unless product builders+validators produced them

## Core hop labels / identity
- Manufactured boundary cases: **SIZE-GATE ONLY** (`validateBatchBounds` with expected ACCEPT/REJECT+code)
- Fixture identity: `source.tar` SHA-256 must equal the frozen git-archive of product head `de25af59…`; `IngestionValidator.class` must equal frozen digest `fc2c17eb…` (mismatch → REFUSE). `CONTROL=mismatched-class` exercises that refusal.
- `GO_TRANSPORT_REQUIRED=1`: pinned Go batch digest `c1e7cebe…` / 1698 bytes must ACCEPT with nonzero observations; malformed/tampered/authority negatives must REJECT. Soft `NOT_PROVEN` remains only when the required flag is off.
- `makeUploadBatchBytes` is a separately authored map-based mirror of `uploader.makeBatch` (uploader.go:251–279) — component evidence only; it does **not** execute the real uploader, MaxRequestBytes branch, or ACK path.
- Docker daemon restart / compile setup failure → **NOT_RUN**, never mutant CONTROL_PASS.