/**
 * Incident lifecycle, RCA, topology and service-impact clients. Contracts mirror Core at
 * ag-oi/02bc1bd5 (IncidentAndRcaController, TopologyDependencyController, ApiExceptionHandler,
 * AuthorizationRouteMapper); request bodies carry only Java record components because Core
 * rejects unknown properties.
 */
import test from 'node:test';
import assert from 'node:assert/strict';

import {
  applyIncidentAction,
  createIncident,
  correlateIncidents,
  evaluateIncidentRca,
  getIncident,
  getIncidentFlightRecorder,
  getIncidentRca,
  getRcaRevision,
  getServiceImpact,
  getTopologyGraph,
  incidentActionBody,
  incidentActionIssues,
  incidentListPath,
  isFailure,
  listIncidentEvents,
  listIncidents,
  parseFlightRecorderRead,
  parseRcaRevision,
  parseServiceImpact,
  pinIncidentFlightRecorder,
  rerunRca,
  splitIncident,
  submitRcaFeedback,
  topologyGraphPath,
} from '../.test-dist/platform/incident-rca-client.js';
import {
  STALE_INCIDENT_MESSAGE,
  alertsLinkedByHistory,
  availableIncidentActions,
  causalRoleLabel,
  confidenceLabel,
  dependencyRows,
  evidenceRefLabel,
  incidentActionFailure,
  incidentContextHref,
  isConclusive,
  rcaOutcomeLabel,
  rcaStatusLabel,
  readIncidentContext,
  redundancyLabel,
  suggestedNextChecks,
} from '../.test-dist/platform/incident-rca-vm.js';

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e0a-0000-7000-8000-0000000000b2';
const INCIDENT = '018f0e0a-0000-7000-8000-00000000a001';
const OTHER_INCIDENT = '018f0e0a-0000-7000-8000-00000000a002';
const RCA = '018f0e0a-0000-7000-8000-00000000b001';
const ALERT = '018f0e0a-0000-7000-8000-0000000000c1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const ENTITY_2 = '018f0e0a-0000-7000-8000-0000000000e2';
const SERVICE = '018f0e0a-0000-7000-8000-00000000d001';
const ROOT = `/api/v1/tenants/${TENANT}`;

function json(body, status = 200, headers = {}) {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } });
}

function coreError(code, status) {
  return json({ code, message: 'server message', correlationId: 'corr-1', timestamp: '2026-12-07T10:00:00Z' }, status);
}

function recorder(handler) {
  const calls = [];
  return {
    calls,
    session: {
      evidenceClass: 'CONTROLLED_FIXTURE',
      transport: async (path, init) => {
        calls.push({ path, init });
        return handler(path, init, calls.length);
      },
    },
  };
}

function lowerHeaders(init) {
  const out = {};
  for (const [k, v] of Object.entries(init.headers ?? {})) out[k.toLowerCase()] = v;
  return out;
}

function incident(overrides = {}) {
  return {
    incidentId: INCIDENT,
    tenantId: TENANT,
    correlationKey: `root:${ENTITY}`,
    title: 'Core router unreachable',
    state: 'OPEN',
    priority: 'P2',
    ownerRef: null,
    rootScope: { rootEntityId: ENTITY, alertCount: 2 },
    rcaStatus: 'PENDING',
    itsmSyncState: 'NOT_CONFIGURED',
    openedAt: '2026-12-07T09:00:00Z',
    resolvedAt: null,
    closedAt: null,
    reopenOf: null,
    version: 3,
    createdAt: '2026-12-07T09:00:00Z',
    updatedAt: '2026-12-07T09:05:00Z',
    ...overrides,
  };
}

function revision(overrides = {}) {
  return {
    rcaId: RCA,
    tenantId: TENANT,
    revisionNo: 1,
    outcome: 'INCONCLUSIVE',
    likelyCause: null,
    confidence: 'LOW',
    hypotheses: [
      {
        hypothesisId: 'h-1',
        incidentId: INCIDENT,
        candidateEntityId: ENTITY,
        causalRole: 'MONITORING_FAILURE',
        status: 'INCONCLUSIVE',
        confidence: 'LOW',
        supportingEvidenceRefs: [null],
        contradictingEvidenceRefs: [],
        missingExpectedEvidence: [`collector:${ENTITY}:STALE`],
        expectedEffects: [],
        ruleSetVersion: 'rca-rules-1',
        evaluatedAt: '2026-12-07T09:10:00Z',
      },
    ],
    supportingRefs: [null],
    contradictingRefs: ['counterfactual:healthy_downstream_members:2'],
    missingRefs: [`collector:${ENTITY}:STALE`],
    impactedServiceRefs: [],
    engineVersion: 'rca-engine-1',
    ruleSetVersion: 'rca-rules-1',
    evidenceSetHash: 'AAEC',
    createdAt: '2026-12-07T09:10:00Z',
    ...overrides,
  };
}

// --- reads -------------------------------------------------------------------------------------

test('incident list reads the bare JSON array with state/priority/owner filters and bounded limit', async () => {
  assert.equal(
    incidentListPath(TENANT, { state: 'OPEN', priority: 'P1', owner: 'noc-a', page: 2, limit: 50 }),
    `${ROOT}/incidents?state=OPEN&priority=P1&owner=noc-a&limit=50&page=2`,
  );
  const { session, calls } = recorder(() => json([incident(), incident({ incidentId: OTHER_INCIDENT, title: 'Second' })]));
  const result = await listIncidents(session, TENANT, { state: 'OPEN', page: 1, limit: 2 });
  assert.equal(result.kind, 'ok');
  assert.equal(result.incidents.length, 2);
  assert.equal(result.mayHaveMore, true);
  assert.equal(result.incidents[0].rootEntityId, ENTITY);
  assert.equal(result.incidents[0].rootAlertCount, 2);
  assert.equal(calls[0].init.method, 'GET');

  const wrapped = recorder(() => json({ items: [incident()] }));
  const malformed = await listIncidents(wrapped.session, TENANT, { page: 1, limit: 50 });
  assert.ok(isFailure(malformed));
  assert.equal(malformed.kind, 'invalid-response');

  const invalid = await listIncidents(session, TENANT, { page: 1, limit: 201 });
  assert.equal(invalid.kind, 'invalid-input');
  assert.equal(calls.length, 1, 'invalid filters never reach Core');
});

test('incident reads reject another tenant and a mismatched ETag', async () => {
  const foreign = recorder(() => json([incident({ tenantId: TENANT_B })]));
  const result = await listIncidents(foreign.session, TENANT, { page: 1, limit: 50 });
  assert.equal(result.kind, 'invalid-response');

  const etag = recorder(() => json(incident({ version: 3 }), 200, { etag: '"2"' }));
  const mismatch = await getIncident(etag.session, TENANT, INCIDENT);
  assert.equal(mismatch.kind, 'invalid-response');

  const ok = recorder(() => json(incident({ version: 3 }), 200, { etag: '"3"' }));
  const read = await getIncident(ok.session, TENANT, INCIDENT);
  assert.equal(read.kind, 'ok');
  assert.equal(read.incident.version, 3);
  assert.equal(ok.calls[0].path, `${ROOT}/incidents/${INCIDENT}`);
});

test('a concealed route 404 is not-found; an unknown incident keeps its INCIDENT_NOT_FOUND code', async () => {
  const concealed = recorder(() => coreError('RESOURCE_NOT_FOUND', 404));
  const list = await listIncidents(concealed.session, TENANT, { page: 1, limit: 50 });
  assert.equal(list.kind, 'not-found');
  assert.equal(list.code, 'RESOURCE_NOT_FOUND');

  const missing = recorder(() => coreError('INCIDENT_NOT_FOUND', 404));
  const read = await getIncident(missing.session, TENANT, INCIDENT);
  assert.equal(read.kind, 'not-found');
  assert.equal(read.code, 'INCIDENT_NOT_FOUND');
});

test('events are ordered by sequence and must belong to the requested incident', async () => {
  const event = (seq, type, detail = {}) => ({
    eventId: `018f0e0a-0000-7000-8000-0000000ee0${String(seq).padStart(2, '0')}`,
    tenantId: TENANT,
    incidentId: INCIDENT,
    seq,
    type,
    actor: 'noc-a',
    reason: null,
    detail,
    occurredAt: '2026-12-07T09:00:00Z',
  });
  const { session } = recorder(() => json([event(2, 'ACKNOWLEDGED'), event(1, 'OPENED')]));
  const result = await listIncidentEvents(session, TENANT, INCIDENT);
  assert.deepEqual(result.events.map((e) => e.seq), [1, 2]);

  const other = recorder(() => json([{ ...event(1, 'OPENED'), incidentId: OTHER_INCIDENT }]));
  assert.equal((await listIncidentEvents(other.session, TENANT, INCIDENT)).kind, 'invalid-response');

  const linked = alertsLinkedByHistory([
    event(1, 'ALERT_LINKED', { alertId: ALERT }),
    event(2, 'ALERT_LINKED', { alertId: ENTITY_2 }),
    event(3, 'ALERT_UNLINKED', { alertId: ENTITY_2 }),
  ].map((e) => ({ ...e, detail: e.detail })));
  assert.deepEqual(linked, [ALERT]);
});

test('RCA read distinguishes "not analysed yet" (RCA_NOT_FOUND) from a concealed route', async () => {
  const notYet = recorder(() => coreError('RCA_NOT_FOUND', 404));
  assert.deepEqual(await getIncidentRca(notYet.session, TENANT, INCIDENT), { kind: 'not-evaluated' });

  const concealed = recorder(() => coreError('RESOURCE_NOT_FOUND', 404));
  const hidden = await getIncidentRca(concealed.session, TENANT, INCIDENT);
  assert.equal(hidden.kind, 'not-found');

  const body = {
    investigation: { rcaId: RCA, tenantId: TENANT, incidentId: INCIDENT, state: 'INCONCLUSIVE', currentRevisionNo: 2, version: 2 },
    revisions: [revision({ revisionNo: 1 }), revision({ revisionNo: 2 })],
  };
  const ok = recorder(() => json(body));
  const read = await getIncidentRca(ok.session, TENANT, INCIDENT);
  assert.equal(read.kind, 'ok');
  assert.deepEqual(read.revisions.map((r) => r.revisionNo), [2, 1], 'newest revision first');
  assert.equal(read.revisions[0].supportingRefs[0], null, 'null supporting refs are preserved');
});

test('RCA revision detail checks the strong ETag and revision number', async () => {
  const ok = recorder(() => json(revision({ revisionNo: 2 }), 200, { etag: '"2"' }));
  const read = await getRcaRevision(ok.session, TENANT, RCA, 2);
  assert.equal(read.kind, 'ok');
  assert.equal(ok.calls[0].path, `${ROOT}/rca/${RCA}/revisions/2`);

  const wrong = recorder(() => json(revision({ revisionNo: 1 }), 200, { etag: '"1"' }));
  assert.equal((await getRcaRevision(wrong.session, TENANT, RCA, 2)).kind, 'invalid-response');
});

test('topology graph and service impact parse Java shapes', async () => {
  assert.equal(topologyGraphPath(TENANT, { entityId: ENTITY }), `${ROOT}/query/topology:graph?entity_id=${ENTITY}`);
  const edge = {
    edgeId: '018f0e0a-0000-7000-8000-00000000f001', tenantId: TENANT, srcEntityId: ENTITY, dstEntityId: ENTITY_2,
    relationship: 'DEPENDS_ON', provenance: 'DISCOVERED', confidence: 'HIGH', observedAt: '2026-12-07T09:00:00Z',
    freshnessTtlSeconds: 600, active: true, version: 1, createdAt: '2026-12-07T09:00:00Z', updatedAt: '2026-12-07T09:00:00Z',
  };
  const topo = recorder(() => json({ edges: [edge], asOf: '2026-12-07T09:05:00Z' }));
  const graph = await getTopologyGraph(topo.session, TENANT, { entityId: ENTITY });
  assert.equal(graph.kind, 'ok');
  const rows = dependencyRows(graph.graph.edges, { [ENTITY]: 'edge-sw-1' });
  assert.equal(rows[0].from, 'edge-sw-1');
  assert.equal(rows[0].to, 'Entity (name not available)');
  assert.equal(rows[0].freshUntil, '2026-12-07T09:10:00.000Z');

  const impact = recorder(() => json([{
    serviceId: SERVICE, name: 'Payments', criticality: 'HIGH', redundancyStatus: 'COMPONENT_FAILURE_REDUNDANCY_HEALTHY',
    semanticState: 'REDUNDANCY_LOST', healthyMembers: 1, unevaluatedMembers: 1, requiredMinHealthy: 1,
    restorationVerified: false, impactedEntityIds: [ENTITY],
  }]));
  const read = await getServiceImpact(impact.session, TENANT, SERVICE);
  assert.equal(read.kind, 'ok');
  assert.equal(impact.calls[0].path, `${ROOT}/services/${SERVICE}/impact`);
  assert.equal(read.impacts[0].unevaluatedMembers, 1);
  assert.equal(read.impacts[0].restorationVerified, false);
  assert.ok(!/down/i.test(redundancyLabel(read.impacts[0].redundancyStatus)), 'redundancy loss is not rendered as down');
});

test('service impact defaults missing Inc6 fields and refuses causal similar-incident memory', () => {
  const legacy = parseServiceImpact({
    serviceId: SERVICE, name: 'Legacy', redundancyStatus: 'HEALTHY', semanticState: 'UP',
    healthyMembers: 2, requiredMinHealthy: 1, impactedEntityIds: [],
  });
  assert.equal(legacy.unevaluatedMembers, null);
  assert.equal(legacy.restorationVerified, null);
  const explicitZero = parseServiceImpact({
    serviceId: SERVICE, name: 'Zero', redundancyStatus: 'HEALTHY', semanticState: 'UP',
    healthyMembers: 2, unevaluatedMembers: 0, requiredMinHealthy: 1, restorationVerified: true,
    impactedEntityIds: [],
  });
  assert.equal(explicitZero.unevaluatedMembers, 0);
  assert.equal(explicitZero.restorationVerified, true);

  const rev = parseRcaRevision({
    rcaId: RCA, tenantId: TENANT, revisionNo: 1, outcome: 'CONCLUDED', confidence: 'HIGH',
    likelyCause: {
      entityId: ENTITY, causalRole: 'PRIMARY_CAUSE', summary: 'x',
      advisorySimilarIncidents: [{
        incidentId: OTHER_INCIDENT, state: 'RESOLVED', rcaStatus: 'CONCLUDED', matchedEntityCount: 2,
        advisoryOnly: true, causalAuthority: false,
      }],
    },
    hypotheses: [], supportingRefs: [], contradictingRefs: [], missingRefs: [],
    impactedServiceRefs: [], engineVersion: 'e', ruleSetVersion: 'r', evidenceSetHash: 'aa',
    createdAt: '2026-12-08T00:00:00Z',
  }, TENANT, RCA);
  assert.equal(rev.likelyCause.advisorySimilarIncidents.length, 1);
  assert.equal(rev.likelyCause.advisorySimilarIncidents[0].advisoryOnly, true);
  assert.equal(rev.likelyCause.advisorySimilarIncidents[0].causalAuthority, false);

  assert.throws(() => parseRcaRevision({
    rcaId: RCA, tenantId: TENANT, revisionNo: 1, outcome: 'CONCLUDED', confidence: 'HIGH',
    likelyCause: {
      entityId: ENTITY, causalRole: 'PRIMARY_CAUSE', summary: 'x',
      advisorySimilarIncidents: [{
        incidentId: OTHER_INCIDENT, matchedEntityCount: 1, advisoryOnly: false, causalAuthority: true,
      }],
    },
    hypotheses: [], supportingRefs: [], contradictingRefs: [], missingRefs: [],
    impactedServiceRefs: [],
  }, TENANT, RCA));
});

// --- writes ------------------------------------------------------------------------------------

test('lifecycle actions send If-Match with the strong version and only the Java record fields', async () => {
  const { session, calls } = recorder(() => json(incident({ state: 'RESOLVED', version: 4 }), 200, { etag: '"4"' }));
  const result = await applyIncidentAction(session, TENANT, INCIDENT, 3, {
    action: 'resolve', reason: '  Fixed upstream  ', manualOverride: false, evidenceRefs: [],
  });
  assert.equal(result.kind, 'applied');
  assert.equal(calls[0].path, `${ROOT}/incidents/${INCIDENT}:resolve`);
  assert.equal(calls[0].init.method, 'POST');
  assert.equal(lowerHeaders(calls[0].init)['if-match'], '"3"');
  assert.deepEqual(JSON.parse(calls[0].init.body), { expectedVersion: 3, reason: 'Fixed upstream', manualOverride: false, evidenceRefs: [] });

  assert.deepEqual(incidentActionBody({ action: 'note', note: ' hi ' }, 5), { expectedVersion: 5, note: 'hi' });
  assert.deepEqual(incidentActionBody({ action: 'assign', assigneeRef: 'noc-a', reason: '' }, 5), { expectedVersion: 5, assigneeRef: 'noc-a', reason: null });
  assert.deepEqual(incidentActionBody({ action: 'merge', sourceIncidentIds: [OTHER_INCIDENT], reason: 'dup' }, 5),
    { expectedVersion: 5, sourceIncidentIds: [OTHER_INCIDENT], reason: 'dup' });
});

test('reason-required actions and malformed inputs never reach Core', async () => {
  assert.ok(incidentActionIssues({ action: 'close', reason: '  ' }).includes('reason is required'));
  assert.ok(incidentActionIssues({ action: 'link-alert', alertId: 'nope' }).length > 0);
  const { session, calls } = recorder(() => json(incident()));
  const result = await applyIncidentAction(session, TENANT, INCIDENT, 3, { action: 'reopen', reason: '' });
  assert.equal(result.kind, 'invalid-input');
  assert.equal(calls.length, 0);
});

test('409 STALE_VERSION is a stale failure with reload copy that says nothing was applied', async () => {
  const { session } = recorder(() => coreError('STALE_VERSION', 409));
  const result = await applyIncidentAction(session, TENANT, INCIDENT, 3, { action: 'acknowledge' });
  assert.equal(result.kind, 'stale');
  const copy = incidentActionFailure(result, 'acknowledge');
  assert.equal(copy.follow, 'reload');
  assert.equal(copy.message, STALE_INCIDENT_MESSAGE);
  assert.match(copy.message, /Nothing was applied/);
});

test('409 RECOVERY_NOT_QUALIFIED offers an explicit override; REOPEN_WINDOW_EXPIRED does not retry', async () => {
  const recovery = recorder(() => coreError('RECOVERY_NOT_QUALIFIED', 409));
  const result = await applyIncidentAction(recovery.session, TENANT, INCIDENT, 3, {
    action: 'resolve', reason: 'fixed', manualOverride: false, evidenceRefs: [],
  });
  assert.equal(result.kind, 'rejected');
  assert.equal(result.code, 'RECOVERY_NOT_QUALIFIED');
  const copy = incidentActionFailure(result, 'resolve');
  assert.equal(copy.follow, 'override');
  assert.match(copy.message, /Nothing was applied/);

  const expired = recorder(() => coreError('REOPEN_WINDOW_EXPIRED', 409));
  const reopen = await applyIncidentAction(expired.session, TENANT, INCIDENT, 3, { action: 'reopen', reason: 'again' });
  const expiredCopy = incidentActionFailure(reopen, 'reopen');
  assert.equal(expiredCopy.follow, 'none');
  assert.match(expiredCopy.message, /7 days/);
});

test('split answers [survivor, created]; create answers 201; correlate posts without a body', async () => {
  const split = recorder(() => json([incident(), incident({ incidentId: OTHER_INCIDENT, title: 'Split', rootScope: { splitFrom: INCIDENT }, version: 1 })]));
  const result = await splitIncident(split.session, TENANT, INCIDENT, 3, { alertIds: [ALERT], newTitle: '', reason: 'different cause' });
  assert.equal(result.kind, 'split');
  assert.equal(result.created.incidentId, OTHER_INCIDENT);
  assert.equal(result.created.splitFrom, INCIDENT);
  assert.equal(lowerHeaders(split.calls[0].init)['if-match'], '"3"');
  assert.deepEqual(JSON.parse(split.calls[0].init.body), { expectedVersion: 3, alertIds: [ALERT], newTitle: null, reason: 'different cause' });

  const create = recorder(() => json(incident({ version: 1 }), 201, { etag: '"1"' }));
  const created = await createIncident(create.session, TENANT, { title: 'Manual', priority: 'P3', linkedAlertIds: [], reason: 'phone call' });
  assert.equal(created.kind, 'created');
  assert.deepEqual(JSON.parse(create.calls[0].init.body), { title: 'Manual', priority: 'P3', linkedAlertIds: null, reason: 'phone call' });

  const wrongStatus = recorder(() => json(incident({ version: 1 }), 200));
  assert.ok(isFailure(await createIncident(wrongStatus.session, TENANT, { title: 'Manual', priority: 'P3', linkedAlertIds: [], reason: 'x' })));

  const correlate = recorder(() => json([incident()]));
  const grouped = await correlateIncidents(correlate.session, TENANT);
  assert.equal(grouped.kind, 'correlated');
  assert.equal(correlate.calls[0].path, `${ROOT}/incidents:correlate`);
  assert.equal(correlate.calls[0].init.method, 'POST');
});

test('evaluate (200), rerun (202) and feedback use the revision-scoped Java routes', async () => {
  const evaluate = recorder(() => json(revision()));
  assert.equal((await evaluateIncidentRca(evaluate.session, TENANT, INCIDENT)).kind, 'evaluated');
  assert.equal(evaluate.calls[0].path, `${ROOT}/incidents/${INCIDENT}/rca:evaluate`);

  const rerun = recorder(() => json(revision({ revisionNo: 2 }), 202, { etag: '"2"' }));
  const rerunResult = await rerunRca(rerun.session, TENANT, RCA);
  assert.equal(rerunResult.kind, 'rerun');
  assert.equal(rerun.calls[0].path, `${ROOT}/rca/${RCA}:rerun`);

  const notAccepted = recorder(() => json(revision({ revisionNo: 2 }), 200, { etag: '"2"' }));
  assert.ok(isFailure(await rerunRca(notAccepted.session, TENANT, RCA)), 'rerun requires 202');

  const feedback = recorder(() => json({
    feedbackId: '018f0e0a-0000-7000-8000-00000000fb01', tenantId: TENANT, rcaId: RCA, revisionNo: 2,
    verdict: 'PARTIAL', reasonCode: null, note: 'collector was down', actorId: 'noc-a', createdAt: '2026-12-07T09:20:00Z',
  }));
  const recorded = await submitRcaFeedback(feedback.session, TENANT, RCA, 2, { verdict: 'PARTIAL', reasonCode: null, note: ' collector was down ' });
  assert.equal(recorded.kind, 'recorded');
  assert.equal(feedback.calls[0].path, `${ROOT}/rca/${RCA}/revisions/2:feedback`);
  assert.deepEqual(JSON.parse(feedback.calls[0].init.body), { verdict: 'PARTIAL', reasonCode: null, note: 'collector was down' });

  const invalid = await submitRcaFeedback(feedback.session, TENANT, RCA, 2, { verdict: 'MAYBE', reasonCode: null, note: null });
  assert.equal(invalid.kind, 'invalid-input');
  assert.equal(feedback.calls.length, 1);
});

// --- presentation ------------------------------------------------------------------------------

test('RCA wording keeps INCONCLUSIVE first-class and never states a hypothesis as a confirmed cause', () => {
  assert.equal(rcaOutcomeLabel('INCONCLUSIVE'), 'Inconclusive');
  assert.equal(rcaOutcomeLabel('PARTIAL_EVIDENCE'), 'Partial evidence');
  assert.equal(rcaStatusLabel('PENDING'), 'Not analysed yet');
  assert.match(causalRoleLabel('PRIMARY_CAUSE'), /^Possible/);
  assert.match(causalRoleLabel('MONITORING_FAILURE'), /not a confirmed device fault/);
  assert.notEqual(confidenceLabel('HIGH'), rcaOutcomeLabel('CONCLUDED'), 'confidence and outcome are separate');
  assert.equal(isConclusive({ outcome: 'INCONCLUSIVE' }), false);
  assert.notEqual(rcaOutcomeLabel('SOMETHING_NEW'), 'SOMETHING_NEW', 'unknown codes are not shown raw');
});

test('evidence references read in customer language and suggested checks come from missing/contradicting evidence', () => {
  const names = { [ENTITY]: 'core-rtr-1' };
  assert.match(evidenceRefLabel(`collector:${ENTITY}:STALE`, names), /Collector for core-rtr-1 is not healthy/);
  assert.match(evidenceRefLabel('counterfactual:healthy_downstream_members:2'), /2 dependent components are still healthy/);
  assert.match(evidenceRefLabel('incident:no_linked_alerts'), /No alerts are linked/);
  assert.equal(evidenceRefLabel(null), 'Alert without a recorded evidence reference');

  const parsed = {
    outcome: 'CONCLUDED', likelyCause: { entityId: ENTITY, causalRole: 'PRIMARY_CAUSE', summary: null },
    hypotheses: [], missingRefs: [`collector:${ENTITY}:STALE`], contradictingRefs: ['counterfactual:healthy_downstream_members:1'],
  };
  const checks = suggestedNextChecks(parsed, names);
  assert.ok(checks.some((c) => /independent check before treating it as down/.test(c)));
  assert.ok(checks.some((c) => /dependent components are still healthy/.test(c)));
  assert.ok(checks.some((c) => /not confirmed/.test(c)));
});

test('available actions follow the Java lifecycle', () => {
  assert.ok(availableIncidentActions('OPEN').includes('acknowledge'));
  assert.ok(!availableIncidentActions('ACKNOWLEDGED').includes('acknowledge'));
  assert.ok(availableIncidentActions('OPEN').includes('resolve'));
  assert.ok(!availableIncidentActions('OPEN').includes('reopen'));
  assert.deepEqual([...availableIncidentActions('CLOSED')].sort(), ['note', 'reopen', 'unlink-alert']);
  assert.ok(availableIncidentActions('RESOLVED').includes('close'));
});

test('drill-down context keeps incident, priority and owner and drops unsafe values', () => {
  const href = incidentContextHref('/incident-detail', { incidentId: INCIDENT, priority: 'P1', owner: 'noc-a' });
  assert.equal(href, `/incident-detail?incident=${INCIDENT}&priority=P1&owner=noc-a`);
  const context = readIncidentContext(`?incident=${INCIDENT.toUpperCase()}&priority=P9&owner=%20noc-a%20`);
  assert.deepEqual(context, { incidentId: INCIDENT, priority: '', owner: 'noc-a' });
  assert.equal(readIncidentContext('?incident=../../etc').incidentId, null);
});

const WINDOW = '018f0e0a-0000-7000-8000-00000000f001';
const EVENT = '018f0e0a-0000-7000-8000-00000000f002';

test('flight-recorder parse keeps PARTIAL missing sources and timeline without inventing completeness', () => {
  const read = parseFlightRecorderRead({
    bundle: {
      evidenceWindowId: WINDOW,
      tenantId: TENANT,
      incidentId: INCIDENT,
      triggerType: 'ON_DEMAND',
      requestedBy: 'noc@example',
      windowStart: '2026-12-10T05:00:00Z',
      windowEnd: '2026-12-10T05:15:00Z',
      state: 'PARTIAL',
      completenessScore: 40,
      missingSources: ['PACKET_EVIDENCE'],
      timeline: [{
        occurredAt: '2026-12-10T05:01:00Z',
        stream: 'ALERT',
        sourceRef: 'alert:1',
        summary: 'Alert opened',
        provenance: 'CORE',
        quality: 'OBSERVED',
      }],
      capturedAt: '2026-12-10T05:15:01Z',
    },
    pinnedManifests: [],
  }, TENANT, INCIDENT);
  assert.equal(read.bundle.state, 'PARTIAL');
  assert.deepEqual(read.bundle.missingSources, ['PACKET_EVIDENCE']);
  assert.equal(read.bundle.timeline.length, 1);
});

test('getIncidentFlightRecorder and pin use allowlisted paths; 404 stays not-found', async () => {
  const getRec = recorder(() => json({
    bundle: {
      evidenceWindowId: WINDOW,
      tenantId: TENANT,
      incidentId: INCIDENT,
      triggerType: 'ON_DEMAND',
      requestedBy: 'system',
      windowStart: null,
      windowEnd: null,
      state: 'COMPLETE',
      completenessScore: 100,
      missingSources: [],
      timeline: [],
      capturedAt: '2026-12-10T05:15:01Z',
    },
    pinnedManifests: [],
  }));
  const ok = await getIncidentFlightRecorder(getRec.session, TENANT, INCIDENT);
  assert.match(getRec.calls[0].path, /\/incidents\/.+\/flight-recorder$/);
  assert.equal(ok.kind, 'ok');

  const missRec = recorder(() => new Response(null, { status: 404 }));
  const missing = await getIncidentFlightRecorder(missRec.session, TENANT, INCIDENT);
  assert.equal(missing.kind, 'not-found');

  const pinRec = recorder((_path, init) => {
    assert.equal(init.method, 'POST');
    return json({
      evidenceWindowId: WINDOW,
      eventId: EVENT,
      manifestHash: 'a'.repeat(64),
      state: 'COMPLETE',
      completenessScore: 100,
      missingSources: [],
      bundle: {
        evidenceWindowId: WINDOW,
        tenantId: TENANT,
        incidentId: INCIDENT,
        triggerType: 'PINNED',
        requestedBy: 'noc',
        windowStart: null,
        windowEnd: null,
        state: 'COMPLETE',
        completenessScore: 100,
        missingSources: [],
        timeline: [],
        capturedAt: '2026-12-10T05:16:00Z',
      },
    }, 201);
  });
  const pinned = await pinIncidentFlightRecorder(pinRec.session, TENANT, INCIDENT);
  assert.match(pinRec.calls[0].path, /\/flight-recorder:pin$/);
  assert.equal(pinned.kind, 'pinned');
});
