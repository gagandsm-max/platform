/**
 * Operational intelligence status/run client (AG 1c33f20d).
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  parseOperationalIntelligenceStatus,
  parsePipelineCycleResult,
  getOperationalIntelligenceStatus,
  runOperationalIntelligenceNow,
  isOiFailure,
} from '../.test-dist/platform/operational-intelligence-client.js';
import { revokeReportArtifact } from '../.test-dist/platform/reporting-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const R1 = '018f0e0a-0000-7000-8000-000000000101';

const statusBody = (over = {}) => ({
  tenantId: T,
  lastStatus: 'IDLE',
  lastRunAt: '',
  lastTelemetryAt: '',
  lastErrorCode: '',
  policiesEvaluated: 0,
  alertsTouched: 0,
  incidentsTouched: 0,
  rcaEvaluated: 0,
  reportsExecuted: 0,
  leaseActive: false,
  pendingTelemetryTriggers: 0,
  ...over,
});

test('status parse treats empty Core strings as null and keeps zero counters', () => {
  const s = parseOperationalIntelligenceStatus(statusBody(), T);
  assert.equal(s.lastRunAt, null);
  assert.equal(s.lastTelemetryAt, null);
  assert.equal(s.lastErrorCode, null);
  assert.equal(s.policiesEvaluated, 0);
  assert.equal(s.leaseActive, false);
  assert.equal(s.selfObservability.cyclesStarted, null);
});

test('status parse surfaces Inc6 self-observability counters when present', () => {
  const s = parseOperationalIntelligenceStatus(statusBody({
    cyclesStarted: 4,
    cyclesSucceeded: 2,
    cyclesPartial: 1,
    cyclesFailed: 1,
    catchupDeferredCount: 3,
    prefetchDriftRetries: 1,
    droppedOverflowEvents: 0,
    overflowTelemetryTriggers: 2,
    lastCycleDurationMs: 120,
  }), T);
  assert.equal(s.selfObservability.cyclesStarted, 4);
  assert.equal(s.selfObservability.catchupDeferredCount, 3);
  assert.equal(s.selfObservability.lastCycleDurationMs, 120);
});

test('status parse rejects foreign tenant', () => {
  assert.throws(() => parseOperationalIntelligenceStatus(statusBody({ tenantId: '018f0e0a-0000-7000-8000-0000000000ff' }), T));
});

test('cycle result parse requires completedAt and matching tenant', () => {
  const cycle = parsePipelineCycleResult({
    tenantId: T,
    status: 'SUCCEEDED',
    policiesEvaluated: 2,
    alertsTouched: 1,
    incidentsTouched: 0,
    rcaEvaluated: 1,
    reportsExecuted: 0,
    completedAt: '2026-12-08T04:00:00Z',
  }, T);
  assert.equal(cycle.policiesEvaluated, 2);
  assert.throws(() => parsePipelineCycleResult({
    tenantId: T,
    status: 'SUCCEEDED',
    policiesEvaluated: 0,
    alertsTouched: 0,
    incidentsTouched: 0,
    rcaEvaluated: 0,
    reportsExecuted: 0,
  }, T));
});

function session(handler) {
  return {
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: async (path, init) => handler(path, init),
  };
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
}

test('getOperationalIntelligenceStatus maps concealed 404 to not-found', async () => {
  const result = await getOperationalIntelligenceStatus(session(() => json({ code: 'RESOURCE_NOT_FOUND' }, 404)), T);
  assert.equal(isOiFailure(result), true);
  assert.equal(result.kind, 'not-found');
});

test('runOperationalIntelligenceNow omits bypassCadence query and maps lease 409 to stale', async () => {
  let seen = null;
  const result = await runOperationalIntelligenceNow(session((path, init) => {
    seen = { path, method: init.method };
    return json({ code: 'STALE_VERSION', message: 'lease held' }, 409);
  }), T, true);
  assert.match(seen.path, /operational-intelligence:run$/);
  assert.equal(seen.path.includes('?'), false);
  assert.equal(seen.method, 'POST');
  assert.equal(isOiFailure(result), true);
  assert.equal(result.kind, 'stale');
});

test('runOperationalIntelligenceNow refuses bypassCadence=false on browser path', async () => {
  let called = false;
  const result = await runOperationalIntelligenceNow(session(() => {
    called = true;
    return json({}, 200);
  }), T, false);
  assert.equal(called, false);
  assert.equal(isOiFailure(result), true);
  assert.equal(result.kind, 'invalid-input');
});

test('runOperationalIntelligenceNow returns cycle counters on 200', async () => {
  const result = await runOperationalIntelligenceNow(session(() => json({
    tenantId: T,
    status: 'PARTIAL',
    policiesEvaluated: 3,
    alertsTouched: 2,
    incidentsTouched: 1,
    rcaEvaluated: 0,
    reportsExecuted: 1,
    completedAt: '2026-12-08T05:00:00Z',
  })), T);
  assert.equal(isOiFailure(result), false);
  assert.equal(result.value.status, 'PARTIAL');
  assert.equal(result.value.reportsExecuted, 1);
});

test('revokeReportArtifact posts artifact:revoke and treats 200 as ok', async () => {
  let path = null;
  const result = await revokeReportArtifact(session((p, init) => {
    path = p;
    assert.equal(init.method, 'POST');
    return json({ revoked: true });
  }), T, R1);
  assert.match(path, /\/artifact:revoke$/);
  assert.equal(result.kind, 'ok');
});

test('PARTIAL cycle status is distinct from SUCCEEDED in the parsed result', () => {
  const cycle = parsePipelineCycleResult({
    tenantId: T,
    status: 'PARTIAL',
    policiesEvaluated: 1,
    alertsTouched: 0,
    incidentsTouched: 0,
    rcaEvaluated: 0,
    reportsExecuted: 0,
    completedAt: '2026-12-08T06:00:00Z',
  }, T);
  assert.equal(cycle.status, 'PARTIAL');
  assert.notEqual(cycle.status, 'SUCCEEDED');
});
