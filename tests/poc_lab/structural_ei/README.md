# WO-E3 structural E_i proof harness

POC / NOT_CERTIFIED. **No ceiling, coefficient, or approval is chosen.**

## Dependencies
- Product pin: `de25af591b50813aff31f8fd2465034cf59d570c`
- #485 successor: `42075413c1e7b5255ad359c7d165a38ce1318591` (tree `ca4521f9c0f52e077d11118926ffa570c3f59e9b`)
- Plan v2 board comment: `7763848778`
- Codex E3-V2 review: `7763920008` (CHANGES_REQUESTED — folded here)
- Antigravity plan v2 review: `7764288950` (REQUEST_REVISION — folded here)
- Reviewers: **CODEX**, **ANTIGRAVITY**

## E3-V2 corrections reflected in this tree
| ID | Correction |
|---|---|
| E3-V2-01 | `M_record.id` = **41** bytes (`rec-`+20+`-`+16); harness exact-length assert from Append/readback |
| E3-V2-02 | Response OID bound = configured full `CollectionResult` **MaxResultBytes** (not 35-char / one-arc); GET response OIDs separate from requested OIDs |
| E3-V2-03 | `M_batch.SensorID` / `StreamID`: `uploader.New` nonempty only → **BLOCKED**; spool StreamID producer format named; batchId repeats ids; proposed max-identifier admission is **text for Lead** |
| E3-V2-04 | Pre-Append refusal vs post-write Append failure in **both** ICMP and SNMP; file/sequence/readback inventory + assertion IDs |
| E3-V2-05 | Named `.UTC()` at each producer (or offset charged); populated optional-field / `normalizePDU` one-of matrix; record-count contract assertion IDs |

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
- `run_controls.sh` — failing-first controls (lock, pins, E3-V2 asserts, numeric-only DENY, 47/48/49)
- `run_harness.sh` — real Go EncodeBounded / DiskSpool.Append / makeBatch probes (pinned Go image, network none, canonical lock first)
- `harness_mrecord_mbatch.go.txt` — ephemeral overlay (not committed under `sensor/`)

## OID text (Lead 34 §4d / Note 35)
`client.go:209–293` `json.Marshal(observation)` **counts OID text** inside `MaxResultBytes`. Response OID width uses the configured full-CollectionResult MaxResultBytes bound (parameter). Absolute `E_i` remains parameterized by frozen Limits.

## Non-goals
Ceiling selection; coefficient; plan approval; Stage B; touching protected dev stack.
