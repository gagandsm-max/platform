# Provisioning admission implementation

Governance: BUILD-068, BUILD-096, BUILD-117; Platform_17 licence entitlement and profile contracts; Platform_20 reviewed onboarding. Technical implementation and engineering fixtures do not activate production commercial trust.

## Transaction and identity

Candidate approval creates governed inventory; it does not start monitoring. The existing candidate activation command takes a quoted revision, Idempotency-Key, operator reason and exact profile version, Sensor and credential reference. The browser session requires both onboarding.review and profile.assign; credential use is separately authorized. Tenant/entity identity is canonical and all evidence is scoped to it.

ProductionProvisioningAuthority composes the existing PostgreSQL transaction. It verifies the immutable profile digest, actual primary management endpoint, selected Sensor/credential certificate and completed authenticated discovery evidence. It separately verifies effective commercial rights and measured technical resources. It atomically reserves licence usage and physical resources, installs existing recurring assignments, persists monitoring_profile_assignment, activates both reservations and commits the candidate/request audit. Any exception rolls the entire transaction back. Expiry is checked again before commit. No HTTP or browser boolean supplies activation authority.

Lock order starts at the customer deployment licence authority, then existing tenant/candidate, selected Sensor/credential and lexical physical-resource budgets. Global licence final-slot and shared Core volume admission therefore serialize across tenants. Exact canonical entity retries do not consume a second slot. A deployment grant and tenant grant must both authorize the exact approved module/meter binding for the selected profile; technical capacity is independent.

## Customer licence verification

The recovered public-safe compatibility profile is amrudai.licence.wire.v0.1.0-s1-candidate with compact JWS ES256, typ application/vnd.amrudai.licence.grant.v2+jws and schema licence.grant.snapshot.v2.0. This records wire compatibility, not production admission. Verification checks strict shape, signature, issuer.grant purpose, key revocation/validity, deployment UUID/proof-key fingerprint/epoch, product version and effective signed snapshots. Unknown catalogue identifiers, stale/replaced grant chains and exhausted counts deny new admission. Trust, catalogue and profile bindings are empty by default. Sensor poll-grant keys are not reused.

This increment implements immediate effective COUNT grants linked to the exact previously released predecessor (unreleased revision gaps are permitted) with CANONICAL_ENTITY_COUNT accounting. Future grants, bridge/transfer protocols, overage and other accounting bases remain unsupported and fail closed. Ordinary production verification rejects a key marked synthetic. Test-only keys and grants are generated in isolated fixtures and are not included as production configuration.

Existing active usage may continue polling only within verified commercial authority and the governed fifteen-day expiry grace. New activation is denied on expiry. Future execution leases are bounded by commercial authority as well as existing execution/certificate limits. Commercial denial never touches telemetry replay, durable spool retention or deletion ACK logic. Authenticated execution completion/cancellation remains available during licence denial. Disposal does not require renewed commercial trust, but cannot release reservations while an assignment or any HELD execution lease remains; expiry alone is not proof of execution completion.

## Technical measurements and configuration

platform.provisioning.core-volumes maps explicit physical resource IDs to trusted Core filesystem paths. The probe uses actual filesystem total/usable bytes and rejects aliases to the same physical device. platform.provisioning.observation-ttl defaults to thirty seconds; it creates no resource budget without a configured path. Certified Sensor execution envelopes are trusted deployment configuration, with explicit model version, capacity, evidence digest and expiry; there are no default weights or unlimited quantities.

SENSOR_PROVISIONING_STORAGE_RESOURCE_ID explicitly binds the existing telemetry spool filesystem to its physical resource ID. The existing Sensor control reconciliation loop reports actual filesystem bytes over its mTLS client; no additional goroutine or supervisor is introduced for observation. The existing Sensor certificate determines tenant and Sensor identity. This report covers that spool filesystem only. Separate data volumes need their own actual governed observations.

SENSOR_PROVISIONING_WORKLOAD_MODEL_VERSION enables measured scheduler reporting through the same control reconciliation callback. The report contains actual running worker, queue, tracked assignment/job and configured pool counts, plus the exact applied recurring and control generation/checksum fences. Core recomputes execution units using the immutable independently qualified calibration. It rejects stale configurations and unqualified current polling plans. Legacy self-declared usedUnits observations are refused; overload measurements remain visible rather than retaining an earlier low observation.

Trusted platform.provisioning.qualified-artifacts entries supply an absolute path, independently accepted sha256 and approval-reference. Startup captures bounded bytes, verifies their pin before use, then imports those same bytes through the existing PostgreSQL transaction authority. Empty configuration imports nothing. Ordinary production construction rejects synthetic models. Profiles cannot understate the independently qualified protocol/operation/cadence/metric-volume/retry/security/storage demand. No production coefficients or calibration artifacts are supplied by this implementation. Missing or stale observations prevent activation. Storage admission applies the 80 percent protection boundary strictly, conservatively including active reservations and at least twenty percent uncertainty.

## API additions

GET /api/v1/tenants/{tenant}/monitoring-profiles/{profile}/versions/{version} requires profile.read and returns the exact immutable revision, ETag and no-store.

PUT of the same path requires profile.manage, existing authenticated/tenant-scoped browser authorization and CSRF for browser writes, If-None-Match: *, and {definition,reason}. Conflicting immutable content is rejected. No licence or capacity authority is granted by profile publication.

POST /api/v1/sensor/provisioning/resource-observations accepts only enrolled Sensor mTLS authority. SENSOR_STORAGE supplies {kind,resourceId,totalBytes,usedBytes,observedAt,validUntil}; SENSOR_CAPACITY supplies {kind,modelVersion,recurringGeneration,recurringChecksum,controlGeneration,controlChecksum,scheduler,observedAt,validUntil} and cannot supply its own envelope. Tenant/Sensor body selectors are not accepted as authority. Success is 204 with no body and no-store. The browser gateway does not expose this Sensor route.

## Qualification and deployment

V001 through V035 are preserved in the successor. V034 adds immutable profile revisions, canonical explicit profile bindings, resource observations/reservations/audit and certified envelope references. V035 adds customer licence verification, accepted artifacts/history and canonical usage reservations; no commercial rights are seeded. V036 adds immutable qualified workload models and execution measurement fences. V037 adds licence import/reconciliation audit receipts. V038 adds internal bulk onboarding coordination receipts. Migration counts and exact ordered catalogue expectations advance to thirty-eight, retaining checksum and negative controls.

Java compilation, JUnit/PostgreSQL and Go execution are separate required qualification gates. Authored aggregate PostgreSQL tests use real signature/admission/profile/capacity/transaction code; device proof and assignment installer boundaries are explicitly synthetic. These are not real Sensor/network end-to-end evidence. Production trust/catalogue, qualified model envelopes and live monitoring remain unavailable until independently reviewed and explicitly admitted. No production acceptance is claimed.

## Customer lifecycle and existing assignment reconciliation

GET /api/v1/tenants/{tenant}/licence requires licence.read and returns an opaque quoted ETag, expiry/grace state, that tenant's meter usage and count of existing recurring entities without active commercial usage. withinActivationValidity and withinPollingValidity express temporal grant validity only; they do not authorize a module, prove available quota or bypass technical admission. No signed artifact or another tenant's usage is returned.

POST of the same path requires licence.manage, exact quoted If-Match and {artifact}. The actual customer verifier accepts only the selected tenant's signed effective grant. Deployment bootstrap/import remains under its existing deployment authority: no tenant browser permission grants global deployment import. Verified import and accepted receipt commit atomically. A rejected import rolls back before a separate digest/code/actor receipt is committed. No invalid artifact bytes are retained in rejection evidence. There is no unsigned extension operation.

POST /api/v1/tenants/{tenant}/licence:reconcile requires licence.manage plus profile.assign, If-Match, Idempotency-Key and {entityId,reason}. It can account only for an existing ACTIVE canonical entity with one exact profile/Sensor recurring assignment and three retained active technical reservations. It independently rechecks current qualified capacity and signed commercial rights. Exact retries do not create another usage or reconciliation audit; changed input under the same key conflicts. Incomplete legacy assignments remain LICENCE_RECONCILIATION_REQUIRED and require governed repair; they are not silently grandfathered. Historical telemetry is unaffected.

## Internal bulk coordination boundary

BulkOnboardingService persists immutable parent input and per-item results and invokes the existing decision/activation services with fresh principal, profile and credential checks in per-item transactions. A failed child rolls back before its failure receipt is recorded. Cancellation preserves committed items. This is an internal component: the governed AsyncOperation executor, authorization-lifetime/recovery integration and customer bulk-decide/status/cancel aliases are not implemented by this component. No HTTP 202 or background execution claim is made.

Only NETWORK_POLL SNMP/ICMP profiles currently have activation providers. Agent control/enrollment, typed Flow/Syslog ingestion and recovered Windows collectors remain separate capabilities; they do not supply device-readiness proof for unsupported hypervisor, database, bare-metal/storage or NCM profiles. These dimensions remain explicitly unsupported until their actual governed providers are integrated.

Initial grants use the signed explicit null predecessor only for a genuinely unactivated scope. Never-released issuer reservations may leave numeric gaps before first release as well as between released revisions. A missing effective pointer with retained accepted history is inconsistent state, not a new scope; import refuses it without resetting the high-water or releasing usage.
