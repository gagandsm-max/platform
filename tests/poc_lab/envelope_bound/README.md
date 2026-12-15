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
MUTANT=1 ./tests/poc_lab/envelope_bound/run_core_hop.sh   # disabled-gate must exit nonzero
CONTROL=busy-lock|wrong-source|wrong-image|existing-output ./tests/poc_lab/envelope_bound/run_harness.sh
```

## Qualifying vs stress
- **QUALIFYING_ONE_ROOT_WALK**: `ValidateRequest` + exactly one SourceOID root; returned OIDs under that subtree
- **NON_QUALIFYING_STRESS_MULTI_ROOT_PACKING**: K>1 packed roots — size stress only, not a legal walk
- ICMP via `icmpintegration.Evidence` (product builder), not a raw map
- Legacy named-arc `oidForColumn` path: labelled non-qualifying only
- Do **not** call sizes "worst legal" unless product builders+validators produced them

## Core hop labels
- Manufactured boundary cases: **SIZE-GATE ONLY** (`validateBatchBounds` with expected ACCEPT/REJECT+code)
- Real Go upload-batch bytes → `validateAndExtract`: reported as GO_TRANSPORT; otherwise **NOT_PROVEN**
