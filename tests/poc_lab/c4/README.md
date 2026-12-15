# WO-C4 — POC_PROVISIONAL_CAPACITY_V1 reference encoding (Python, stdlib)

**POC / NOT_CERTIFIED.** Independent Cursor reference implementation of the approved C4 encoding contract (`7732057053`, clarification `7732067281`). Written from the contract text, not from Codex Java. Purpose: later Java encoder and offline derivation tool must match these canonical bytes.

## Scope
- Path: `tests/poc_lab/c4/**` only
- Canonical encoder + strict validator
- `vectors.json` ENCODING_ONLY / REJECT (former ACCEPT relabelled; each reject names the broken rule)
- Complete `MonitorTemplate` + `plan_sha256` reference from product head `de25af59` (`monitor_contract.py`)
- Three states: `CONTRACT_VALID` / `ENCODING_ONLY_NOT_VALIDATED` / `REJECT` (`assess_contract`)
- Java golden fixture `fixtures/C4_JAVA_GOLDEN.json` SHA-256 `e954009cc98b6350be60751c460a54e38af0b54318c555721fe1bd4d32e62b6f`; marker cleared after equality + claimed-hash negatives; `run_id` stays OPEN
- No Core code, keys, signing, secrets, or concrete capacity coefficients beyond fixture placeholders

## Layout
| File | Role |
|---|---|
| `canonical.py` | encoder / validator / `assess_contract` |
| `monitor_contract.py` | complete MonitorTemplate + plan hash port (de25af59 file:line) |
| `fixtures.py` | minimal complete-template artifact builder |
| `vectors.json` | ENCODING_ONLY + REJECT + depth boundary vectors |
| `test_c4_encoding.py` | failing-first then ENCODING_ONLY unittest |
| `OPEN_QUESTIONS.md` | resolved NOTE 21 items + remaining OPEN IDs |

## Pinned offline control
```bash
IMG=python@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1
docker run --rm --network=none --cpus=1 --memory=512m --pids-limit=64 \
  -v "$PWD/tests/poc_lab/c4:/src:ro" -w /src \
  "$IMG" python -m unittest test_c4_encoding -v
```

## Pinned control evidence (this laptop)
- `docker image inspect` `.Id` = `sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1` (64-hex after `sha256:`)
- `python -m unittest test_c4_encoding -v` in that image `--network=none`: **5 tests OK**, EXIT=0
- unittest stdout SHA-256 `968e7ed2ce53d10c41a862b3f6572f4fccb6143fc6990b5dd122518830c88612`

## Reviewer
Antigravity: `ANTIGRAVITY REVIEW` at the exact head. Codex: check vectors against the contract text it authored.
