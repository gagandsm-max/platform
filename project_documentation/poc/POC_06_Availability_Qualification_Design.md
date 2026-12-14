# POC-06 — Availability Qualification Design (Version 0.1 DRAFT, 12 Dec 2026)

Author: Claude (POC Lead). Verifier: ChatGPT (must challenge before build). Baseline: C385 85441a2029d3bd80bcd41c6f02151e1c74df629f (development only). Status: PROPOSED. Stage A work only. Label: POC / NOT_CERTIFIED.

> Status note (14 Dec 2026): this is a design proposal, not an implemented or accepted design. Antigravity's draft PR #447 implements AVL-13A..13H in `ThresholdEvaluator` with a different, smaller structure; the independent review decides which parts of this design still apply (notably rule 6, cross-vantage corroboration).

## 1. Problem (verified at C385 unless marked)
- DOWN is produced only in `ThresholdEvaluator` L108-111 and L610-617: evidenceClass contains DEVICE_DOWN, severity CRITICAL, and (kind == COMPOSITE or evidenceClass contains CORROBORATED). A label or an expression shape is treated as corroboration. Contradicts POC-01 s4 and Platform_02 s20.
- `EvaluationContext` carries only `samples` (Map of `MetricSample`: metricId, numericValue, counterValue, quality, observedAt, unit), collector health, prior alert state, eval state. `MetricSample` has no source, vantage or failure-domain identity. Numeric values cannot establish corroboration.
- Typed ICMP is decoded at ingest and stored (`CanonicalTypedObservation`: tenant, sensor, entity, sequence, timestamp, recordType, quality, status, payloadJson) and readable through `ClickHouseTypedEvidenceReader` with `TypedEvidenceQuery` (families ICMP, FLOW, SYSLOG; window at most 24 h; limit 1 to 100). Nothing in `domain/alert` or `domain/health` uses it (Codex Phase 0c, author claim). TCP is not a typed family.
- `HealthQueryService` L428-438: an open alert's semantic state overrides freshness and collector state, so a DOWN alert keeps projecting DOWN. Per ChatGPT, `AlertGenerationService` L565-628 leaves an alert unchanged on an UNKNOWN outcome (author claim, to confirm).
- No default availability policy found (likely; not exhaustive).

## 2. Contract to satisfy (POC-01 s4; Platform_02 s20; Platform_22 s4-6)
DOWN only if all hold: at least P-04 (3) consecutive failed cycles on distinct observations; fresh GOOD-quality failure evidence from at least two distinct qualified sources; healthy collector and Sensor; vantage not suspect; no credible contradictory evidence; failure domains not all shared. Evidence from one Sensor over one path shares failure domains. Same-Sensor reference probe is supporting only. Otherwise UNKNOWN or MONITORING_DEGRADED. Recovery needs P-05 consecutive fresh good cycles (value to be frozen). No Data is not Device Down.

## 3. Design (smallest change; no new service, no new datastore)
3.1 `AvailabilityQualifier`: a pure, deterministic class in `domain.alert` (no I/O, no clock other than the evaluation time passed in). Input `AvailabilityEvidence` (list of `EvidenceItem`: tenantId, entityId, family ICMP or SNMP, observationId = sequenceId, sourceId, vantageId = sensorId, failureDomains, outcome SUCCESS / FAILURE / INCONCLUSIVE, quality, observedAt) plus collector health and parameters (P-04, freshness window, P-05). Output `QualificationResult`: state (DOWN_QUALIFIED, UP_QUALIFIED, UNKNOWN, MONITORING_DEGRADED), reasons, distinct qualified sources, failed cycle count, shared failure domains, contradictions.
Rules, applied in this order, fail closed:
 1. Discard items whose tenant or entity differs from the target; count them.
 2. Items that are not GOOD quality or not fresh are unqualified (never counted as success or failure).
 3. Collapse duplicates by observationId. One observation counts once. Cycles are distinct observation windows, not repeated reads.
 4. Collector or Sensor OFFLINE or DEGRADED gives MONITORING_DEGRADED, never DOWN.
 5. Any fresh GOOD success from any qualified source inside the window gives requalification: not DOWN; the contradiction is recorded.
 6. A DOWN needs failure from at least two distinct qualified sources, at least one from a vantage that does not share failure domains with the primary (cross-vantage). Same-vantage corroboration, even with a healthy reference target, withholds DOWN (UNKNOWN or MONITORING_DEGRADED).
 7. Recovery to UP needs P-05 consecutive fresh GOOD successes.
3.2 `AvailabilityEvidenceAssembler`: builds `AvailabilityEvidence` once per evaluation tick, per entity, from the existing typed ICMP reader plus the existing telemetry snapshot. Reads happen in the prefetch phase before the policy lock (existing behaviour in `AlertGenerationService.evaluatePolicyInternal`, L395-412). Memoised per tick across policies. Bounded by entities times one ICMP query; no per-policy query storm. Raw typed observations are never converted to numeric metrics.
3.3 `EvaluationContext` gains one nullable component `qualification`; the existing 7-argument constructor is kept so existing tests compile unchanged.
3.4 `ThresholdEvaluator`: DOWN requires `ctx.qualification().state() == DOWN_QUALIFIED`. The label test and the COMPOSITE test are removed as DOWN conditions. Inputs named `availability.*` resolve from the qualification (TRUE for DOWN_QUALIFIED, FALSE for UP_QUALIFIED, otherwise UNKNOWN), not from samples. Without a qualification, a DEVICE_DOWN policy can reach at most DEGRADED or UNKNOWN.
3.5 `AlertPolicyValidator`: a policy whose evidenceClass contains DEVICE_DOWN may reference only `availability.*` inputs; otherwise admission fails. This closes the label bypass at admission, not only at evaluation.
3.6 Open DOWN lifecycle (ChatGPT L4): in `AlertGenerationService`, when evaluation of an entity with an open DOWN alert no longer qualifies DOWN (stale, contradicted, invalid, collector degraded), update the alert's current semantic state to UNKNOWN, STALE or MONITORING_DEGRADED, keep the lifecycle open, and append a history event with the reason. `HealthQueryService` stays unchanged because it already projects the alert's semantic state. A fresh qualified recovery resolves through the existing recovery path.
3.7 POC policy: created through `AlertPolicyController` POST (`/api/v1/tenants/{tenantId}/alert-policies`), versioned, evidence contract `AVAILABILITY_QUALIFIED_V1`, evidenceClass `DEVICE_DOWN` with no CORROBORATED text. Never a direct database insert.

## 4. Rejected alternatives
A second availability engine; a bare distinct-source count; converting ICMP to a numeric 0/1 sample; a new typed TCP family in December; one ClickHouse query per policy per entity per tick; waiving shared-failure-domain protection.

## 5. Existing-test conflicts
Any existing test asserting that a composite or labelled policy yields DOWN encodes the defect. Its assertion may not be edited silently. Each such case is a TEST_CHANGE proposal with Lead and Verifier approval, before the product change.

## 6. Test mapping
13A label text: unit on evaluator. 13B composite shape and single-child admission: evaluator plus validator. 13C duplicate observation or source: qualifier. 13D contradiction before and after DOWN: qualifier plus persisted alert and API. 13E stale or low-quality: qualifier. 13F qualified DOWN exactly once: qualifier plus alert. 13G no other path to DOWN: enumerate classes and kinds. 13H shared failure domains: qualifier with same-vantage fixtures.

## 7. Open design risks (must be answered before build)
R-a Cross-vantage corroboration needs a second Sensor probing the same entity. The lease and fencing model may allow only one assignee per entity. Unverified. If not possible, DOWN is withheld and the Founder decides on scope reduction (never fake DOWN).
R-b `IcmpEvidence` fields, status and quality vocabularies are unread.
R-c `AlertCurrent` update path and event history are unread.
R-d How P-04 and P-05 are represented in `ThresholdExprV1` is unread.
R-e Which existing tests assert DOWN is unknown (WP-A1 step 5).

## 8. Effort (Lead estimate, not measured)
Qualifier with unit tests 1.5 to 2 person-days; assembler and context 1 to 2; evaluator and validator 1; alert downgrade and API checks 1; integration fixtures 1 to 1.5. Total about 5.5 to 7.5, inside ChatGPT's 5.5 to 11.5. Excludes TCP and any settlement protocol.
