# WO-E3 structural E_i proof harness

POC / NOT_CERTIFIED. **No ceiling, coefficient, or approval is chosen.**

## Dependencies
- Product pin: `de25af591b50813aff31f8fd2465034cf59d570c`
- #485 successor: `42075413c1e7b5255ad359c7d165a38ce1318591` (tree `ca4521f9c0f52e077d11118926ffa570c3f59e9b`)
- Plan v2 board comment: `7763848778` (folds CODEX E3-01..05 + Antigravity)
- Reviewers: **CODEX**, **ANTIGRAVITY**

## Five shapes (column root / GET OID-list are parameters)
| ID | Family |
|---|---|
| F1 | ICMPv4 |
| F2 | SNMPv2c GET (OID-list lengths `{2,8}`) |
| F3 | SNMPv3 authPriv GET (OID-list length `2`) |
| F4 | SNMPv2c BULKWALK (10 admitted column roots; D08 omits ifHC*) |
| F5 | SNMPv3 authPriv BULKWALK (same roots) |

## Artifacts
- `bound_table.json` — field/branch domains with source lines; `BLOCKED` where absolute bytes unbound
- `bound_table_schema.json` — row schema
- `run_controls.sh` — failing-first controls (lock, pins, numeric-only DENY, 47/48/49, OID outside set)
- `run_harness.sh` — real Go EncodeBounded / DiskSpool.Append / makeBatch probes (pinned Go image, network none, canonical lock first)
- `harness_mrecord_mbatch.go.txt` — ephemeral overlay (not committed under `sensor/`)

## OID text (Lead 34 §4d)
`client.go:209–293` `json.Marshal(observation)` **counts OID text** inside `MaxResultBytes`. F4/F5 are not BLOCKED solely for CanonicalOID arc-count; absolute `E_i` remains parameterized by frozen Limits.

## Unreviewed assumptions (recorded)
See `bound_table.json` `unreviewed_assumptions`. Harness must not silently zero-fill.

## Non-goals
Ceiling selection; coefficient; plan approval; Stage B; touching protected dev stack.
