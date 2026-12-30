# Stage 1 Core polling assignments

POC / NOT_CERTIFIED. This API is disabled by default. Enable it only in the isolated lab by setting `PLATFORM_LAB_POLLING_ENABLED=true` and `PLATFORM_ENV=poc-lab`. Core refuses to start when the feature is enabled in any other environment or in a production profile.

## Operator API

`/api/v1/tenants/{tenantId}/entities/{entityId}/poll-assignments`

- `PUT` publishes or replaces the entity's SNMP assignment. Requires `entity.update` on that entity.
- `GET` lists the entity's currently deliverable assignments. Requires `entity.read`.
- `DELETE` revokes the entity's assignment and returns 204. Requires `entity.update`. Repeating the request is safe.

Example `PUT` body:

```json
{
  "sensorId": "sensor-net-01",
  "endpointId": "<management endpoint UUID>",
  "protocol": "SNMP",
  "port": 1161
}
```

The request body must be JSON and no larger than 4096 bytes. Duplicate fields and trailing content are rejected.

The entity and endpoint must be `ACTIVE`, and the Sensor must be an `ACTIVE` `NETWORK` Sensor in the same tenant. `port` defaults to 161. Core adds only that entity to the Sensor's allowlist and issues a grant through `SensorPollGrantIssuer` in the same transaction. An identical request returns the existing grant while it remains deliverable.

Each grant lasts 24 hours. The fixed plan polls interface 1 every 30 seconds for ifOperStatus, ifHCInOctets, and ifHCOutOctets, and reads HOST-RESOURCES-MIB processor load and memory use when the device provides them. Each Sensor can have at most eight deliverable assignments. The grant stores the plan and port in `profile_plan_id` as `stage1-lab-snmp-interface-1-port-<port>`, with `profile_plan_version` `stage1-lab-v1`. No database migration is required.

Revocation stops delivery of the assignment. After revocation, reassignment, or natural expiry, the previous Sensor can upload telemetry for that entity during one drain window. `PLATFORM_LAB_POLLING_DRAIN_MINUTES` sets the window to an integer from 1 to 60 minutes; the default is 15. Core refuses to start with a value outside this range.

The window starts when the assignment ends. Repeated revocation does not extend it. At or after the deadline, Core rejects the entire incoming batch with HTTP 403 and `ERR_SENSOR_POLL_DRAIN_EXPIRED`, before reserving or publishing it. The stored entity allowlist entry remains, but it no longer authorizes telemetry after the deadline. The fence is derived from the grant ledger and remains effective if lab polling is disabled. An operator can explicitly assign the entity to that Sensor again, creating a new grant.

## Sensor API

`GET /api/v1/sensor/control/poll-assignments` derives the tenant and Sensor from the mTLS certificate. It returns 204 when there is nothing to poll. Otherwise it returns `schemaVersion` 1, `tenantId`, `sensorId`, and `assignments`. Delivery omits expired or revoked grants, inactive Sensors, entities, or endpoints, changed endpoint addresses, and entities outside the Sensor's scope. The response contains no credentials. Desired-state v1 is unchanged.

## Sensor admission

Set `PLATFORM_LAB_POLLING_ENABLED=true` and `PLATFORM_ENV=poc-lab` on the `NETWORK` Sensor, with SNMP enabled. Set `PLATFORM_LAB_SNMP_COMMUNITY_FILE` to the absolute path of a read-only mounted file containing the SNMPv2c community. The file must grant no permissions to group or other users, for example mode 0400. The Sensor refuses to start if polling is enabled outside the lab.

The Sensor refreshes assignments every 10 seconds and submits SNMP jobs every 30 seconds through the existing runtime and scheduler. Removed assignments, expired grants, and failed refreshes stop polling. ICMP assignments are rejected until Core can ingest ICMP evidence.

## Lab smoke run

The per-run override in `tests/stage1_smoke/run_smoke.sh` enables this path for Core and `sensor-net-01`. It creates a private SNMP community file readable by the Sensor container user and removes it during cleanup. The runner registers the simulator's address on the isolated lab network as a management endpoint and assigns that endpoint to `sensor-net-01`. The metric step requires a nonempty observation list for the simulator's `ifOperStatus` from the existing metric read API.

The pinned Core and Sensor images predate this implementation. Rebuild both images from a revision containing the Core polling, Sensor polling and entity transaction changes, and repin them before running the lab. The base lab compose keeps polling disabled.
