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

## Not proven by a single observed vector
Completeness of the worst-case domain, live executor write-branch matrix, uploader batch packing, and Core 512 KiB / 2 MiB acceptance remain separate gates (Core stays NOT_PROVEN until the Java hop runs).
