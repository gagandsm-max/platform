# Stage 1 polling path

POC / NOT_CERTIFIED. Source trace of `main` at `ea871eb5e9ebc7db5b74e9ec67c9f639504fd3dd`. The isolated lab files referenced here are in open PR #496 (`tests/poc_lab_isolated/`), and the smoke runner is in open PR #499 (`tests/stage1_smoke/`). This is a source trace; the lab was not started for it.

## Update at current implementation

At `35d114d6dd23d65169a2fe27ee76af9b111ad833`, main contains the lab operator login, Sensor identity alignment, and default-off SNMP polling path described in [CORE_POLL_ASSIGNMENTS.md](CORE_POLL_ASSIGNMENTS.md). The isolated lab and smoke runner are now on main. The sections below preserve the original trace and plan; the current implementation takes precedence where they differ.

- `LabPollAssignmentService` adds the assigned entity to `platform.sensor_allowed_entity` with an additive insert in the same transaction, preserving existing entries.
- Each Sensor is limited to eight deliverable assignments. Core refuses to enable this API outside the lab environment. Licence and entitlement checks, together with Sensor placement and capacity checks, remain mandatory before enabling assignment publication for product use.
- Assignment mutations are serialized per tenant. Core allocates a strictly increasing generation and uses it for both the grant generation and the Sensor assignment version. The Sensor scheduler key is `lab-poll:snmp:<entityId>`, independent of the grant ID. Replacement retires the previous assignment, and the Sensor rejects stale or conflicting generations.
- After revocation, reassignment, or expiry, the previous Sensor can upload telemetry for one drain window: 15 minutes by default, configurable from 1 to 60 minutes. After that window, Core rejects the batch with `ERR_SENSOR_POLL_DRAIN_EXPIRED`.
- ICMP assignments remain rejected on this main revision. Core ICMP ingestion is proposed in #522. The lab still requires rebuilt and repinned Core and Sensor images.

## Conclusion

Current `main` can register a device, execute an SNMP or ICMP job, and store and read numeric SNMP telemetry. Nothing connects registration to execution. The missing pieces are an operator action that publishes polling assignments, a Core-to-Sensor delivery route, and Sensor admission of recurring jobs. ICMP additionally needs Core ingestion and metric-read support.

## Existing path

| Step | What exists on `main` | State |
|---|---|---|
| 1. Register device | `POST /api/v1/tenants/{tenantId}/entities` (`EntityController`, `EntityService`). An omitted lifecycle state becomes `DISCOVERED`; the operator can register with `ACTIVE`. | Stores inventory only. |
| 2. Register address | `POST /api/v1/tenants/{tenantId}/entities/{entityId}/management-endpoints` (`EntityManagementEndpointController`). Public creation is manual. The address is an IPv4, IPv6, or multi-label FQDN; the endpoint has no port field. | Stores the address only. |
| 3. Core recurring assignments | There is no `core/.../domain/recurring` package and no recurring-assignment service or API on `main`. Earlier recurring work exists on other branches and is not part of this trace. | Missing. |
| 4. Desired state | `SensorControlDesiredStateController`: mTLS `GET /api/v1/sensor/control/desired-state` returns 204 when nothing is published; `PUT .../applied-state` records acknowledgement. `SensorControlDesiredStateService.setDesiredConfiguration` is internal and has no caller in Core main code. | `SensorRuntimeDesiredConfig` carries only log level, scheduler, and transport settings. Its contract says it must never carry identity, endpoints, TLS material, credentials, Capability Pack payloads, policy, or upgrade instructions. |
| 5. Poll grants | V015 `platform.sensor_poll_grant`; `SensorPollGrantIssuer` writes one bounded ICMP or SNMP grant inside a caller transaction. V017 records audit intent; V018 defines Sensor execution incarnations. | No Core main caller constructs the issuer or delivers a grant. The issuer documents delivery, renewal, and typed admission as remaining work. |
| 6. Core scheduling | `sensorcontrol/scheduling`: `DeterministicPollingPhase`, `PollGrantSlotWindow`, `PollingScheduleMath`. | Pure calculations. |
| 7. Sensor bootstrap | `sensor/cmd/sensor/runtime_bootstrap.go` registers real SNMP and ICMP executors for the `NETWORK` role. Lines 28–29 and 132–135 state that bootstrap admits no recurring work and that BUILD-021 owns admission. `sensor/cmd/sensor/main.go` lines 167–168 repeat this. | No production caller submits jobs to `runtime.Runtime.Submit`. |
| 8. Sensor scheduler | `sensor/internal/scheduler/scheduler.go` accepts `NETWORK_POLL` jobs with tenant, entity, assignment key, assignment version, and lease expiry. It rejects stale versions, expired leases, duplicates with conflicting content, and work beyond capacity. `RetireAssignment` cancels active work and keeps a fencing tombstone. | Executes one-shot jobs; it does not create recurring jobs itself. |
| 9. SNMP executor | `sensor/internal/protocol/snmp` and `sensor/internal/integration/snmp`. The scheduler payload contains the target, port, version, OIDs, limits, and credentials. The integration layer pins the resolved destination and writes `SNMP_OBSERVATION_BATCH` to the durable spool. | Works when given a job. |
| 10. ICMP executor | `sensor/internal/protocol/icmp` and `sensor/internal/integration/icmp`. Requires an IP literal and writes `icmp_observation_v1`. | Works when given a job. |
| 11. Upload and ingest | `sensor/internal/uploader` sends spool records over mTLS to `POST /api/v1/telemetry`. `SensorIngestionService` and `IngestionValidator` check Sensor identity, tenant, entity scope, sequence, and checksum, then publish to Kafka. `ClickHouseTelemetryConsumer` stores the result. | Numeric SNMP observations are accepted. |
| 12. Read | `GET /api/v1/tenants/{tenantId}/entities/{entityId}/metric-observations`. `AllowedMetricSelector` admits SNMP ifOperStatus (`.1.3.6.1.2.1.2.2.1.8.<n>`, `NUMERIC`), ifHCInOctets (`.1.3.6.1.2.1.31.1.1.1.6.<n>`, `COUNTER64`), and ifHCOutOctets (`.1.3.6.1.2.1.31.1.1.1.10.<n>`, `COUNTER64`), plus Agent metrics and the SNMP-derived percentages `system.cpu.utilization` and `system.memory.utilization`. | No ICMP metric is readable. |

## Gates

No licence check was found in the registration, desired-state, poll-grant, Sensor scheduler, or telemetry ingestion path described above. The effective gates are identity, trust, scope, and missing wiring.

1. **Operator identity.** Tenant APIs require an authenticated operator. SMOKE 1 received 401 because the lab has no identity provider.
2. **Sensor trust.** Sensor routes derive tenant and Sensor identity from the mTLS certificate. `DevSensorEnrollmentBootstrap` binds `sensor-net-01` and `sensor-infra-01` to the development tenant. The #496 lab compose sets different Sensor IDs, so Core rejects telemetry from those Sensors with an identity mismatch.
3. **Sensor entity scope.** Development enrolment sets `allow_all_tenant_entities=false`. Both `SensorPollGrantIssuer` and telemetry ingestion then require the entity in `platform.sensor_allowed_entity`. `SensorControlService.replaceEntityAllowlist` has no caller in Core main code. Aligning Sensor IDs alone therefore does not authorize any newly registered device.
4. **Poll grant.** The issuer requires an active Sensor, an entity within its scope, an active endpoint of the same tenant and entity, and a finite window containing the issuance time. The grant snapshots the endpoint address.
5. **Sensor runtime.** The runtime accepts work only when ready or degraded. SNMP and ICMP reject loopback targets by default and always reject link-local, multicast, and unspecified addresses. The spool enforces storage protection.
6. **Ingestion shape.** Core rejects an entire batch if any record is unsupported, and the Sensor retains the rejected batch, blocking later records. SNMP polls must request only numeric OIDs that return values. ICMP evidence is not accepted: `IcmpObservationDecoder` exists but is not called by `IngestionValidator`.

## Minimum changes

### 1. Prerequisites

- Operator login for the lab, with normal Core tenant authorization.
- Set the lab Sensor IDs to `sensor-net-01` and `sensor-infra-01`. Treat desired-state 204 as normal before any runtime configuration is published.

### 2. Core publishes polling assignments

Add a default-off feature flag, allowed only in the lab environment and refused in production profiles.

- Add an authenticated operator endpoint, `PUT /api/v1/tenants/{tenantId}/entities/{entityId}/poll-assignments`, and a matching read and delete. The operator selects a Sensor, a management endpoint, and `SNMP` or `ICMP`.
- Require an `ACTIVE` entity and endpoint, an `ACTIVE` `NETWORK` Sensor in the same tenant, and an authorized operator.
- Add only that entity to the Sensor's allowlist in the same transaction, using an additive insert that preserves every existing allowlist entry. Do not call `replaceEntityAllowlist` with only the new entity. Keep `allow_all_tenant_entities` unchanged.
- Limit the lab to eight deliverable assignments per Sensor. Before enabling assignment publication for product use, require licence and entitlement checks and Sensor placement and capacity checks.
- Issue a finite grant through `SensorPollGrantIssuer`. Serialize assignment mutations per tenant and allocate a strictly increasing generation from the existing grants. Use that generation for both the grant generation and the Sensor job's assignment version. Use a fixed, versioned plan: SNMP GET of ifOperStatus, ifHCInOctets, and ifHCOutOctets for interface 1, plus HOST-RESOURCES-MIB processor load and memory when present, or a small ICMP probe. Interface indexes remain temporal protocol indexes.
- The SNMP port is part of the assignment because management endpoints do not store ports. The lab smoke override runs the simulator on UDP 1161.
- Deliver current assignments through a separate mTLS route, `GET /api/v1/sensor/control/poll-assignments`, derived from the authenticated Sensor. This preserves the existing desired-state v1 contract, which excludes endpoints. If the Lead prefers one channel, the same data would require a new desired-state version.
- On each delivery, omit assignments whose grant expired or was revoked, or whose entity or endpoint is no longer active. Return 204 when there is nothing to poll.

### 3. Sensor admits bounded recurring work

- Add a default-off loop in `sensor/cmd/sensor`, started from `main.go` for the `NETWORK` role only when the lab flag and lab environment are both set. Bootstrap itself continues to register executors without admitting work.
- The loop fetches assignments, validates the Sensor identity and required fields, builds existing scheduler payloads, and submits through `Runtime.Submit`.
- Proposed lab values: poll every 30 seconds, refresh assignments every 10 seconds, at most a small fixed number of assignments. Each job lease ends before the next poll and no later than the grant end. The lab scheduler tracks 24 jobs and prunes expired job records on submission, so long job leases would exhaust that capacity.
- Use a stable scheduler assignment key per protocol and entity, independent of the grant ID. On replacement, retire the old assignment before submitting the newer generation, and reject stale or conflicting generations.
- Remove or retire assignments that disappear from a successful response. Stop submitting when grants expire.
- Read SNMP credentials from a read-only mounted file on the Sensor. Core sends no credential. The lab simulator D01 uses SNMPv2c; production credential brokering remains separate work.

### 4. ICMP ingestion and read

- Add typed ICMP handling to `IngestionValidator`, using the existing decoder, and store packet loss and, when replies were received, average round-trip time.
- Add those metric selectors to `AllowedMetricSelector`.
- Preserve failed or unknown ICMP collection as unknown evidence; do not turn it into a device-down verdict.
- Land this before enabling ICMP polling, because one rejected ICMP record blocks the shared spool, including SNMP records.

### 5. Lab operation

- Run the simulator as D01. The base lab compose defaults to D10, which does not serve SNMP. The smoke override already selects D01.
- Register two active entities. Register each management endpoint with the simulator's current address on the lab network, or give the simulator a multi-label network alias for SNMP. The single-label Compose service name is not a valid FQDN endpoint, and ICMP requires an IP literal.
- Publish one SNMP assignment and one ICMP assignment to `sensor-net-01`.
- Read the SNMP result with `.1.3.6.1.2.1.2.2.1.8.1` and `valueKind=NUMERIC`. The current smoke query uses `ifInOctets` / `COUNTER`, which the read API rejects.
- Rebuild and repin Core and Sensor images for the lab run.

## Lab-only and product changes

| Change | Classification |
|---|---|
| Lab operator identity configuration and lab compose wiring | Lab-only |
| Lab Sensor ID alignment and smoke description of 204 | Lab-only |
| Enabling publication and admission flags in lab compose | Lab-only |
| Mounting the simulator SNMP credential into the Sensor | Lab-only; production needs credential profiles and brokering |
| Fixed SNMP plan for interface 1 and fixed lab cadence | Lab-only defaults |
| Operator assignment API, per-entity Sensor scope, grant issuance | Product code, initially disabled outside the lab |
| mTLS delivery of poll assignments | Product code, initially disabled outside the lab |
| Sensor recurring admission through the existing runtime and scheduler | Product code, initially disabled outside the lab |
| ICMP ingestion and metric-read selectors | Product code |
| Simulator, network alias, and rebuilt lab image pins | Lab-only |

## Verification

- Unit tests for publication: unauthorized operator, cross-tenant entity, inactive entity or endpoint, inactive Sensor, and Sensor outside scope.
- Sensor tests: disabled by default, refused in production, SNMP and ICMP payloads accepted by existing executors, revocation, expiry, and more consecutive polls than the tracked-job limit.
- Ingestion test using an envelope produced in the Sensor's format.
- Live acceptance is a later smoke run by the lab operator: register, publish, and read at least two successive observations through the existing metric read API.
