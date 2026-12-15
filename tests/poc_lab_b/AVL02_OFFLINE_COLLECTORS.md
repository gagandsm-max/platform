# Wave 3 (`POC-AVL-02A` .. `POC-AVL-02H`) Offline Collectors (`Stage A`)

- **Label:** `POC / NOT_CERTIFIED`
- **Live execution:** `OFF` (hard fail-closed; never runs `docker compose`, opens network sockets, reads secrets, or creates grants/keys/trust rows)
- **Parent outcome:** `NOT_RUN` (Class `A` per `#391` comment `7730191627`: external Stage B + licensed entity admission / `platform.sensor_allowed_entity` + real Sensor spool / Kafka / PostgreSQL / ClickHouse / `poc-lab` fault prerequisites required)
- **Frozen workbook oracle:** `project_documentation/poc/AmrudAi NMS POC Test Cases v2.2.xlsx` (SHA-256 `c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6`, sheet `Test_Cases` rows `40`–`47`, `Pass_Params` `P-27` / `P-28` / `P-31`)

## Wire & Source Contract Grounding (`main` `c73f3fb3`)

| Surface | Authoritative File / Line | Relevance to `POC-AVL-02A..H` |
|---|---|---|
| Edge batch schema | `schemas/edge/sensor-telemetry-batch.schema.json` | Outer `TelemetryBatchRequest`: `schemaVersion`, `sensorId`, `bootEpoch` (`^stream-[0-9a-f]{32}$`), `batchId`, `firstSequence`, `lastSequence`, `checksum`, `records[]` |
| Edge ACK schema | `schemas/edge/sensor-telemetry-ack.schema.json` | `TelemetryAckResponse`: `status` (`"ACCEPTED"`), `accepted_through_sequence`, `sensor_identity` |
| Go spool record & ICMP wire shape | `core/src/test/java/com/platform/core/ingestion/IngestionValidatorTest.java:939-1090` | Go `spool.Record` wraps base64 `observation.Envelope` carrying `recordType="icmp_observation_v1"` (`protocol="ICMP"`, `protocolPayload` has `target`/`ipVersion`/`received`/`packetLossPct`/`minRttMicros`/`avgRttMicros`/`maxRttMicros`/`samples`) |
| Issue #218 characterization | `IngestionValidator.java:740-791` | Core rejects Go `icmp_observation_v1` with `ERR_UNSUPPORTED_RECORD_TYPE` today unless generic `{metric_id, value}` or typed ICMP ingestion lands |
| Pre-reservation entity scope | `IngestionValidator.java:449`; `DevSensorEnrollmentBootstrap.java:75-77` | `ERR_ENTITY_SCOPE_UNAUTHORIZED` (HTTP `403`) executes before `watermarkStore.reserveBatch` (`SensorIngestionService.java:65-78`); requires `platform.sensor_allowed_entity` |
| Replay & conflict semantics | `PostgresTelemetryWatermarkStore.java:142-182`; `SensorIngestionService.java:78-113` | Identical replay returns `ALREADY_ACKED` (HTTP `200`); same sequence range + changed payload/checksum returns `ERR_IDEMPOTENCY_CONFLICT` (HTTP `409`) |
| Spool frozen outbound window | `sensor/internal/uploader/uploader.go:179-245`; `sensor/internal/spool/outbound_window.go` | Permanent rejections retain frozen outbound window; retryable `429`/`503` does not delete spool; `AbandonOutboundBatch` is limited to pre-reservation poison allowlist |
| Agent vs Sensor settlement boundary | `V020__agent_ingress_terminal_settlement.sql`; `Platform_17` §7.1.2–7.1.4 | `V020` applies to Agent-ingress only; no Core terminal settlement exists for Sensor telemetry unless Master authorizes in writing (`02F Case 2 -> BLOCKED`) |

## Per-Case Clause Mapping & `NOT_RUN` Prerequisites

1. **`POC-AVL-02A` (Valid ICMP-only batch):** Verifies `schemas/edge` batch/ACK shape, durable stage ordering (`reserve -> kafka_commit -> pg_finalize -> ack`), exact watermark advance, `ch_visibility_seconds <= P-31` (`300s`, marked `PROPOSED` in `Pass_Params`), zero `ERR_UNSUPPORTED_RECORD_TYPE`, zero loss, and `run_poc_b.verify_batch_ingestion_case` parity. *Missing in Stage A:* typed Core ICMP acceptance (`Issue #218`), Route B2 entity admission, real PG/Kafka/CH counts.
2. **`POC-AVL-02B` (Valid SNMP-only batch regression):** Verifies same durable ACK + watermark + `P-31` + SNMP regression suite hook + `run_poc_b.verify_batch_ingestion_case`. *Missing in Stage A:* live Sensor->Core->CH run and Maven SNMP test execution in live lab.
3. **`POC-AVL-02C` (Valid mixed ICMP + SNMP batch):** Verifies single ACK covers whole batch, both families persist (`sent == persisted`), exact watermark advance, `ERR_UNSUPPORTED_RECORD_TYPE = 0`. *Missing in Stage A:* `Issue #218` mixed-batch Core support + live PG/CH persistence.
4. **`POC-AVL-02D` (Malformed mixed batch rejected atomically):** Verifies `ERR_*` rejection code (`400`/`422`), zero partial persistence, unchanged watermark, zero pending reservation blocking stream, Sensor spool custody retained, subsequent valid batch not blocked, plus clean positive control (`verify_batch_ingestion_case`).
5. **`POC-AVL-02E` (Transient storage failure retried, L3):** Verifies isolated `poc-lab` scoping, no ACK / no spool delete / unchanged watermark during `429`/`503`, post-recovery `P-27=100%` / `P-28=0` / `P-31<=300s`, and idle-fault control.
6. **`POC-AVL-02F` (Permanent rejection governed reconciliation, L3):** Verifies Case 1 recovery (`ERR_*` -> frozen window -> fix -> ACK -> `P-27=100%`, `P-28=0`), prohibitions (`no V020 Sensor reuse`, `no un-allowlisted Abandon`, `no transient 02E routing`, `80% storage watermark`), and enforces Case 2 `BLOCKED` (never `PASS`) whenever no authorized governed Sensor clearance mechanism exists.
7. **`POC-AVL-02G` (Revoked assignment):** Records `Platform_17 §7.1.3` + `IngestionValidator.java:449`, verifies non-terminal disposition, Sensor custody retained, zero post-revocation persistence, active device unaffected, and reactivation control.
8. **`POC-AVL-02H` (Exact replay idempotent):** Verifies `ALREADY_ACKED` HTTP `200` on exact replay, `ERR_IDEMPOTENCY_CONFLICT` (`409`) on changed payload, and `0` duplicate logical observations in canonical reads (`P-27=100%`).
