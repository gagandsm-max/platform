# WO-C4 OPEN questions — resolved / remaining (NOTE 21 / CODEX #482)

Product head: `de25af591b50813aff31f8fd2465034cf59d570c`. POC / NOT_CERTIFIED.

## Closed by Lead NOTE 21 / CODEX reviews (implemented)

1. **MonitorTemplate** — complete contract from `MonitoringProfileService.MonitorTemplate` / `validate` (`MonitoringProfileService.java:25-27,81-109`). Partial templates REJECT.
2. **Closed enums** — `conservative_direction ∈ {UP, DOWN}`; `sensitivity ∈ {LOW, MEDIUM, HIGH}`.
3. **Depth** — root depth 1; every nested value (scalars included) adds one; max 16; vectors at 15/16/17.
4. **Decimals** — no trailing fractional zeros, no trailing point, no negative zero (stricter reject retained).
5. **Size** — 262144 bytes on the artifact object only; vectors at 262143/262144/262145.
6. **plan_sha256** — recomputed from `QualifiedWorkloadModelService.planSha256` (`:72-76`) shape; Java golden equality + claimed-hash negatives pass (fixture SHA-256 `e954009cc98b6350be60751c460a54e38af0b54318c555721fe1bd4d32e62b6f`); marker cleared when both controls pass. **Closed** (stale “awaiting Codex Java golden vectors” row removed).
7. **storage_resource_id** — `MonitoringProfileService.text` `:110` only.
8. **C4-NATIVE-01** — `phaseVersion` / `maxOids` / `maxWalkEntries` / `maxResults` / `maxResultBytes` reject above Java `int` max (`2147483647`); `maxBulkRepetitions` rejects above Java `long` max (`9223372036854775807`); below/equal accepted. Matches Codex native probe (18 controls).

## Three result states

| Status | Meaning |
|--------|---------|
| `CONTRACT_VALID` | encoding + complete template + all ID validators resolved + Java-verified plan hash |
| `ENCODING_ONLY_NOT_VALIDATED` | encoding/structure OK but unresolved OPEN item remains (currently `run_id`) |
| `REJECT` | structural/literal/contract violation |

Any unresolved OPEN item forces `ENCODING_ONLY_NOT_VALIDATED`. Former ACCEPT vectors relabelled `ENCODING_ONLY_*`.

## Still OPEN (forces ENCODING_ONLY)

| ID | Status |
|----|--------|
| `run_id` | OPEN — no product validator found at de25af59 for C4 `scope.run_id` |

Do **not** invent a `run_id` product validator. Unresolved `run_id` keeps status `ENCODING_ONLY_NOT_VALIDATED` even when plan-hash Java controls pass.

## Bound validators (file:line at de25af59)

- `monitorDefinitionId`: `RecurringScheduleBounds.requireId` `:84-89`
- `schedulingClass` / `executionClass`: `requireClass` `:92-100` + sets `:47-66`; `NETWORK_POLL` required `:90`
- `sensor_id`: `AgentControlService.requireSensorId` `:616-622`
- `coreResourceId` / `sensorStorageResourceId` / `storage_resource_id`: `MonitoringProfileService.text` `:110`
- ICMP bounds: `IcmpParams.java:8-22`
- SNMP bounds: `RecurringScheduleBounds.requireSnmp` `:230+`
- Native type ceilings: `MonitoringProfileService.java:25-27` (`phaseVersion` int); `SnmpParams.java:25-31` (four int limits; `maxBulkRepetitions` long)
