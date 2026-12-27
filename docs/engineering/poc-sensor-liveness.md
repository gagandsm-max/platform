# POC ENR01: authenticated Sensor contact display

POC / NOT_CERTIFIED. Product parent C385
`85441a2029d3bd80bcd41c6f02151e1c74df629f`. No Stage B authority.

The production Sensor now sends the existing mTLS control heartbeat from the
existing control-reconcile iteration, including its first startup iteration.
The request state is UNKNOWN, with no telemetry, invented tenant, polling grant,
capability claim or applied-version assertion. There is no new timer/worker.
The call inherits cancellation, has a five-second deadline and checks ACCEPTED,
authenticated=true and the exact Sensor identity. Failure emits only the stable
SENSOR_HEARTBEAT_INCOMPLETE code; it does not change scheduler/upload authority.

Core first resolves the existing current enrolled certificate authority. Only
that resolved tenant/Sensor pair can record a server-receipt timestamp; request
body identity/time claims are ignored. Heartbeat response fields remain the v1
wire contract. The authenticated Core log adds the public certificate subject,
bounded to512 characters and stripped of literal CR/LF/tab. Private keys,
credentials and request bodies are not logged.

## Additive tenant inventory fields

Both existing Sensor list and detail responses add:

- `lastSeenAt`: last recorded authenticated heartbeat receipt, UTC millisecond
  precision; null/absent when no usable observation exists.
- `livenessStatus`: ONLINE when that contact is at most60 seconds old and the
  enrolled principal is ACTIVE; STALE for an older retained contact; UNKNOWN for
  missing/invalid/future/unavailable cache data or an inactive principal.

Existing `status` remains enrollment authority. `capabilityState=NOT_REPORTED`
and `executionCapabilityVerified=false` remain unchanged. A heartbeat is
connectivity evidence only: it proves no poll, protocol capability, operational
target health, licence entitlement, applied control state or Device Down.
Existing tenant/RBAC route permission checks are unchanged. UI owners should
label this as heartbeat contact and show unknown/stale explicitly; display work
and actual UI proof remain outstanding.

## Storage and failure behavior

The existing Valkey instance holds reconstructable contact observations under
`platform:sensor-contact:v1:<tenant>:<sensor>`, expiring after180 seconds. A small
Lua compare-and-write keeps the greatest receipt timestamp atomically so a
delayed older request cannot regress it. Bulk reads are bounded to200 Sensors.
Reads do not write or renew contact. No authoritative lifecycle, commercial,
polling, telemetry ACK or alert state is stored or changed here. Cache loss
becomes UNKNOWN and is reconstructed by a later authenticated heartbeat.

Core display writes use one best-effort worker with a bounded16-entry queue;
overflow drops the optional observation with SENSOR_LIVENESS_OBSERVATION_DROPPED.
Correlation ID is carried without request bodies/credentials. Shutdown cancels
pending display work and bounds its wait to1s. Missing observations remain UNKNOWN.
Store failures emit SENSOR_LIVENESS_STORE_UNAVAILABLE without exception details.
The heartbeat immediately acknowledges its actual authenticated connection; it does
not claim a successful cached observation. Cache calls use the existing bounded
Valkey client timeout (currently5s) on the optional worker, so Valkey cannot stall
the control-response thread. Real fault/load behavior still requires Stage B
evidence. Inventory display reads use that existing timeout. The Sensor heartbeat itself is
bounded to5s. Custom reconcile intervals longer than the display freshness bound
will truthfully produce STALE intervals; no universal availability claim is made.

## Evidence and limits

Failing-first controller tests on unchanged C385 reached the endpoints and failed
on missing liveness fields and certificate-subject logging. An isolated test
configuration error in an earlier attempt is retained as NOT_RUN product
evidence. The frozen pre-fix Go wiring test also fails because the existing
reconcile loop never called a control heartbeat.

Mocked controller/cache tests cover actual receipt propagation, enrollment-only
UNKNOWN, rejected/no-certificate no-refresh, no read refresh, corrupt/future/stale
values, cache failures, tenant keys and bounds. Existing HTTP security and Sensor
inventory regressions run separately. Cache stubs are not execution of Redis or
the Lua script. Go tests cover startup wiring, cancellation/deadline, response
identity/authentication and the absence of operational/polling claims.

NOT_RUN: real Valkey Lua concurrency/expiry/outage, production Core/Sensor TLS,
actual startup/heartbeat cadence, certificate rejection logs, two restarts and
duplicate checks, browser display, packaged service behavior, complete ENR01,
INTEG_TEST/VERIFY/soak. Only a reviewed frozen candidate under Stage B GO can
qualify those. No own-code verification or merge readiness is asserted.

Rollback requires no database migration: remove the additive display/hook and
let ephemeral keys expire. Older Sensors without a heartbeat remain UNKNOWN;
older Core heartbeat wire compatibility is unchanged. No Mother Reference,
licensing code, new OSS dependency, datastore or service was added.
