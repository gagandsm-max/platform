# WO-E2 envelope bound harness

POC / NOT_CERTIFIED. Offline proof harness for observed envelope / spool-record sizes using the **real** Go Sensor encoder at product head `de25af591b50813aff31f8fd2465034cf59d570c`.

## Scope
- Tracked files: `tests/poc_lab/envelope_bound/**` only
- Ephemeral `git archive` of `sensor/` at the product head; overlay test package under `internal/poclab/envelopebound/` (not committed under `sensor/`)
- No product-code change; no ceiling number chosen

## Toolchain
- Image pin: `golang:1.27.1-alpine3.24@sha256:8a5910f31396cd4d89662f56c68b3ae31d374308270a1c3bd96672ee5ed43414` (board: CURSOR WO-E2 toolchain pin)
- One contained `go mod download`, then `--network=none`

## Run
```bash
REPO_ROOT=/path/to/clone/with/de25af59 ./tests/poc_lab/envelope_bound/run_harness.sh
```

## Numeric-only second pass
- `TestNumericOnlyMatrixAndFit`: BULKWALK K∈{1,2,3,5,9} × R∈{1,24,48}, GET 128, ICMP repeat; linear fit; 393216/524288 gate flags
- Encodings: Counter64/Gauge32/TimeTicks maxima, Integer32 minimum, long CanonicalOID-accepted OID text
- `TestDiskSinkDurableAppendAndRefuse` + executor invalid-payload no-write
- Core hop: `./run_core_hop.sh` (pinned Maven image; offline `b2-maven-cache-20261215` if present)

## Status labels
All sizes are **OBSERVED** for constructed legal vectors. "Worst legal" completeness and any ceiling remain **BLOCKED** until Codex field/cardinality review. **No ceiling chosen.**
