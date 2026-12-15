# WO-C4 — POC_PROVISIONAL_CAPACITY_V1 reference encoding (Python, stdlib)

**POC / NOT_CERTIFIED.** Independent Cursor reference implementation of the approved C4 encoding contract (`7732057053`, clarification `7732067281`). Written from the contract text, not from Codex Java. Purpose: later Java encoder and offline derivation tool must match these canonical bytes.

## Scope
- Path: `tests/poc_lab/c4/**` only
- Canonical encoder + strict validator
- `vectors.json` ACCEPT / REJECT (each reject names the broken rule)
- No Core code, keys, signing, secrets, or concrete capacity coefficients beyond fixture placeholders

## Layout
| File | Role |
|---|---|
| `canonical.py` | encoder / validator |
| `fixtures.py` | minimal valid artifact builder |
| `vectors.json` | ACCEPT + REJECT vectors |
| `test_c4_encoding.py` | failing-first then ACCEPT unittest |
| `OPEN_QUESTIONS.md` | ambiguous/missing contract rules (no guessing) |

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
