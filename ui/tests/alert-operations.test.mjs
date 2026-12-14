import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ACK_NO_OP_STATES,
  BULK_MAX,
  NOTE_MAX,
  MUTE_REASON_MAX,
  alertActionIssues,
  alertActionRequest,
  applyAlertAction,
  bulkAlertAction,
  parseAlertRecord,
  parseBulkResults,
  parseLifecycleEvents,
  readAlert,
  unmuteAlert,
  unmuteRequest,
} from '../.test-dist/platform/alert-operations-client.js';
import {
  OPERATIONS,
  actionSuccessCopy,
  describeLifecycleEvent,
  lifecycleLabel,
  operationFailureCopy,
  overlayLabel,
} from '../.test-dist/platform/alert-operations-vm.js';
import { ALERT_CONSOLE_UNSUPPORTED } from '../.test-dist/platform/alert-console-vm.js';
import { findInternalJargon } from '../.test-dist/platform/customer-copy.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const A = '018f0e0a-0000-7000-8000-0000000000c1';
const B = '018f0e0a-0000-7000-8000-0000000000c2';

const alertBody = (over = {}) => ({
  alertId: A, alertKey: 'fixture-alert-1', entityId: '018f0e0a-0000-7000-8000-0000000000e1',
  policyId: '018f0e0a-0000-7000-8000-000000000710', policyVersionNo: 1, semanticState: 'REDUNDANCY_LOST',
  severity: 'CRITICAL', confidence: 'HIGH', lifecycleState: 'NEW', assigneeRef: null, overlayFlags: [],
  occurrenceCount: 1, firstFiredAt: '2026-12-07T08:00:00Z', lastEvaluatedAt: '2026-12-07T08:05:00Z',
  evidenceRef: null, incidentId: null, sourceKind: 'ALERT_CURRENT', version: 1, ...over,
});

function recorder(respond) {
  const calls = [];
  const session = {
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: async (path, init) => { calls.push({ path, init }); return respond(path, init); },
  };
  return { session, calls };
}
const reply = (body, status = 200, etag) => new Response(JSON.stringify(body), {
  status, headers: { 'content-type': 'application/json', ...(etag ? { etag } : {}) },
});
const failure = (kind, code = null, httpStatus = null) =>
  ({ kind, code, httpStatus, correlationId: 'corr-1', fieldErrors: {}, issues: [] });

test('bulk and acknowledgement mutations are no longer listed as unsupported in the alert console', () => {
  assert.ok(!ALERT_CONSOLE_UNSUPPORTED.includes('Alert acknowledgement mutations'));
  assert.ok(!ALERT_CONSOLE_UNSUPPORTED.includes('Bulk alert actions'));
  assert.ok(ALERT_CONSOLE_UNSUPPORTED.includes('Incident correlation / merge'));
});

test('item actions send the strong item ETag in If-Match and the same expectedVersion in the body', () => {
  const { path, init } = alertActionRequest(T, A, { kind: 'close', reason: '  done  ' }, 7);
  assert.equal(path, `/api/v1/tenants/${T}/alerts/${A}:close`);
  assert.equal(init.method, 'POST');
  assert.equal(init.headers['If-Match'], '"7"');
  assert.doesNotMatch(init.headers['If-Match'], /^W\//);
  assert.deepEqual(JSON.parse(init.body), { expectedVersion: 7, reason: 'done' });
  assert.ok(!path.includes('?'), 'gateway admits POST without a query string only');
});

test('assign, note and mute bodies carry only Core-defined fields', () => {
  assert.deepEqual(JSON.parse(alertActionRequest(T, A, { kind: 'assign', assigneeRef: ' noc ' }, 2).init.body),
    { expectedVersion: 2, assigneeRef: 'noc' });
  assert.deepEqual(JSON.parse(alertActionRequest(T, A, { kind: 'note', note: 'hello' }, 3).init.body),
    { expectedVersion: 3, note: 'hello' });
  assert.deepEqual(JSON.parse(alertActionRequest(T, A, { kind: 'mute', until: '2030-01-01T00:00:00Z', reason: 'r' }, 4).init.body),
    { expectedVersion: 4, until: '2030-01-01T00:00:00Z', reason: 'r' });
  assert.deepEqual(JSON.parse(alertActionRequest(T, A, { kind: 'acknowledge' }, 1).init.body), { expectedVersion: 1 });
});

test('client validation mirrors the Core limits and never sends invalid actions', async () => {
  const now = Date.parse('2026-12-07T08:00:00Z');
  assert.deepEqual(alertActionIssues({ kind: 'assign', assigneeRef: '  ' }, now), ['Assignee is required']);
  assert.match(alertActionIssues({ kind: 'assign', assigneeRef: 'x'.repeat(257) }, now)[0], /at most 256/);
  assert.deepEqual(alertActionIssues({ kind: 'note', note: '' }, now), ['Note is required']);
  assert.deepEqual(alertActionIssues({ kind: 'note', note: 'x'.repeat(NOTE_MAX) }, now), []);
  assert.match(alertActionIssues({ kind: 'note', note: 'x'.repeat(NOTE_MAX + 1) }, now)[0], /at most 2000/);
  assert.deepEqual(alertActionIssues({ kind: 'close', reason: ' ' }, now), ['Reason is required']);
  assert.deepEqual(alertActionIssues({ kind: 'resolve', reason: '' }, now), ['Reason is required']);
  assert.deepEqual(alertActionIssues({ kind: 'mute', until: '2026-12-07T07:00:00Z', reason: 'r' }, now), ['Mute end must be in the future']);
  assert.deepEqual(alertActionIssues({ kind: 'mute', until: '2026-12-07 09:00', reason: 'r' }, now), ['Mute end must be a valid date and time']);
  assert.match(alertActionIssues({ kind: 'mute', until: '2026-12-08T00:00:00Z', reason: 'x'.repeat(MUTE_REASON_MAX + 1) }, now)[0], /at most 1000/);
  const { session, calls } = recorder(() => reply(alertBody()));
  const out = await applyAlertAction(session, T, A, { kind: 'close', reason: '' }, 1);
  assert.equal(out.state, 'failed');
  assert.equal(out.failure.kind, 'invalid-input');
  assert.equal(calls.length, 0);
});

test('an applied action returns the server state; an unchanged version is reported as a no-op', async () => {
  const { session } = recorder(() => reply(alertBody({ lifecycleState: 'ACKNOWLEDGED', version: 2 }), 200, '"2"'));
  const applied = await applyAlertAction(session, T, A, { kind: 'acknowledge' }, 1);
  assert.equal(applied.state, 'applied');
  assert.equal(applied.alert.lifecycleState, 'ACKNOWLEDGED');
  assert.equal(applied.noChange, false);
  const noop = recorder(() => reply(alertBody({ lifecycleState: 'ACKNOWLEDGED', version: 2 }), 200, '"2"'));
  const same = await applyAlertAction(noop.session, T, A, { kind: 'acknowledge' }, 2);
  assert.equal(same.noChange, true);
  assert.deepEqual([...ACK_NO_OP_STATES], ['ACKNOWLEDGED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED']);
});

test('a detail ETag that disagrees with the body version is rejected rather than trusted', async () => {
  const { session } = recorder(() => reply(alertBody({ version: 3 }), 200, '"2"'));
  const out = await readAlert(session, T, A);
  assert.equal(out.state, 'failed');
  assert.equal(out.failure.kind, 'invalid-response');
});

test('alert records are strict about identity and source', () => {
  assert.throws(() => parseAlertRecord(alertBody({ alertId: B }), A));
  assert.throws(() => parseAlertRecord(alertBody({ sourceKind: 'SOMETHING_ELSE' }), A));
  assert.throws(() => parseAlertRecord(alertBody({ version: 0 }), A));
  assert.deepEqual(parseAlertRecord(alertBody({ overlayFlags: ['MUTED'] }), A).overlayFlags, ['MUTED']);
});

test('409 STALE_VERSION is a stale outcome that reloads and states nothing was applied', async () => {
  const { session } = recorder(() => reply({ code: 'STALE_VERSION', correlationId: 'c' }, 409));
  const out = await applyAlertAction(session, T, A, { kind: 'acknowledge' }, 1);
  assert.equal(out.state, 'failed');
  assert.equal(out.failure.kind, 'stale');
  const copy = operationFailureCopy(out.failure, 'acknowledge');
  assert.equal(copy.reload, true);
  assert.equal(copy.definitelyNotApplied, true);
  assert.match(copy.message, /nothing was applied/);
});

test('409 ALERT_CLOSED is stated as closed, not as a generic error', async () => {
  const { session } = recorder(() => reply({ code: 'ALERT_CLOSED', correlationId: 'c' }, 409));
  const out = await applyAlertAction(session, T, A, { kind: 'resolve', reason: 'r' }, 1);
  assert.equal(out.state, 'failed');
  const copy = operationFailureCopy(out.failure, 'resolve');
  assert.match(copy.title, /alert is closed/);
  assert.match(copy.message, /nothing was applied/);
  assert.equal(copy.reload, true);
});

test('permission outcomes are explicit: 403 names the permission, a concealed 404 never claims absence', () => {
  const forbidden = operationFailureCopy(failure('forbidden', 'SCOPE_NOT_AUTHORIZED', 403), 'assign');
  assert.match(forbidden.message, /not permitted to assign alerts/);
  assert.match(forbidden.technical, /alerts\.assign/);
  const concealed = operationFailureCopy(failure('not-found', 'RESOURCE_NOT_FOUND', 404), 'close');
  assert.match(concealed.message, /may not be enabled on this Core yet, or your account may not be permitted to resolve or close alerts/);
  assert.equal(concealed.definitelyNotApplied, true);
  const gone = operationFailureCopy(failure('not-found', 'ALERT_NOT_FOUND', 404), 'note');
  assert.match(gone.message, /no longer exists/);
});

test('unmute is a DELETE without If-Match; a 404 is reported as still muted (gateway-blocked)', async () => {
  const plain = unmuteRequest(T, A);
  assert.equal(plain.path, `/api/v1/tenants/${T}/alerts/${A}/mute`);
  assert.equal(plain.init.method, 'DELETE');
  assert.equal(plain.init.headers['If-Match'], undefined);
  assert.equal(unmuteRequest(T, A, 'carrier fixed').path, `/api/v1/tenants/${T}/alerts/${A}/mute?reason=carrier+fixed`);
  const { session } = recorder(() => reply({ code: 'RESOURCE_NOT_FOUND', correlationId: 'c' }, 404));
  const out = await unmuteAlert(session, T, A, 'x');
  assert.equal(out.state, 'failed');
  const copy = operationFailureCopy(out.failure, 'unmute');
  assert.match(copy.title, /still muted/);
  assert.match(copy.message, /not reachable from your browser/);
});

test('transport loss and unverifiable responses are "Result unknown", never success or not-applied', () => {
  for (const f of [failure('unavailable', null, null), failure('unavailable', null, 500), failure('invalid-response')]) {
    const copy = operationFailureCopy(f, 'close');
    assert.equal(copy.title, 'Result unknown');
    assert.equal(copy.definitelyNotApplied, false);
  }
  assert.equal(operationFailureCopy(failure('unavailable', null, 503), 'close').definitelyNotApplied, true);
});

test('bulk acknowledge posts item versions and reports per-item APPLIED/FAILED', async () => {
  const { session, calls } = recorder(() => reply([
    { alertId: A, result: 'APPLIED', errorCode: null, version: 2 },
    { alertId: B, result: 'FAILED', errorCode: 'STALE_VERSION', version: null },
  ], 202));
  const out = await bulkAlertAction(session, T, 'ACKNOWLEDGE', [{ alertId: A, expectedVersion: 1 }, { alertId: B, expectedVersion: 1 }]);
  assert.equal(out.state, 'ok');
  assert.deepEqual(out.value.map((r) => [r.result, r.errorCode, r.noChange]), [['APPLIED', null, false], ['FAILED', 'STALE_VERSION', false]]);
  assert.equal(calls[0].path, `/api/v1/tenants/${T}/alerts:bulk-action`);
  assert.deepEqual(JSON.parse(calls[0].init.body), { items: [{ alertId: A, expectedVersion: 1 }, { alertId: B, expectedVersion: 1 }], action: 'ACKNOWLEDGE' });
});

test('bulk targets are bounded to 1..100 unique alerts and results must match the submission', async () => {
  const { session, calls } = recorder(() => reply([]));
  assert.equal((await bulkAlertAction(session, T, 'ACKNOWLEDGE', [])).state, 'failed');
  const many = Array.from({ length: BULK_MAX + 1 }, (_, i) => ({ alertId: `018f0e0a-0000-7000-8000-${String(i).padStart(12, '0')}`, expectedVersion: 1 }));
  assert.equal((await bulkAlertAction(session, T, 'ACKNOWLEDGE', many)).state, 'failed');
  assert.equal((await bulkAlertAction(session, T, 'ACKNOWLEDGE', [{ alertId: A, expectedVersion: 1 }, { alertId: A, expectedVersion: 1 }])).state, 'failed');
  assert.equal(calls.length, 0);
  const targets = [{ alertId: A, expectedVersion: 1 }];
  assert.throws(() => parseBulkResults([], targets));
  assert.throws(() => parseBulkResults([{ alertId: B, result: 'APPLIED', errorCode: null, version: 2 }], targets));
  assert.throws(() => parseBulkResults([{ alertId: A, result: 'APPLIED', errorCode: null, version: null }], targets));
  assert.throws(() => parseBulkResults([{ alertId: A, result: 'FAILED', errorCode: null, version: null }], targets));
  assert.equal(parseBulkResults([{ alertId: A, result: 'APPLIED', errorCode: null, version: 1 }], targets)[0].noChange, true);
});

test('lifecycle events are ordered by sequence and described in customer language', () => {
  const events = parseLifecycleEvents([
    { eventId: '018f0e0a-0000-7000-8000-00000000e002', seq: 2, fromState: 'NEW', toState: 'ACKNOWLEDGED', actorType: 'USER', actorId: 'op', reason: null, detail: {}, occurredAt: '2026-12-07T08:01:00Z' },
    { eventId: '018f0e0a-0000-7000-8000-00000000e001', seq: 1, fromState: 'NEW', toState: 'NEW', actorType: 'SYSTEM', actorId: 'eval', reason: 'Raised', detail: {}, occurredAt: '2026-12-07T08:00:00Z' },
  ]);
  assert.deepEqual(events.map((e) => e.seq), [1, 2]);
  assert.deepEqual(describeLifecycleEvent(events[1]), { summary: 'New → Acknowledged', detail: null });
  assert.equal(describeLifecycleEvent(events[0]).summary, 'Updated while new');
  assert.equal(lifecycleLabel('MONITORING_RECOVERY'), 'Monitoring recovery');
  assert.equal(overlayLabel('MUTED'), 'Muted');
});

test('success copy states the server state and version, including muted overlays and no-ops', () => {
  const r = { lifecycleState: 'NEW', overlayFlags: ['MUTED'], version: 3, assigneeRef: null };
  assert.deepEqual(actionSuccessCopy('mute', r, false), { title: 'Muted', message: 'The Core reports this alert as New, muted (version 3).' });
  assert.match(actionSuccessCopy('acknowledge', { ...r, lifecycleState: 'RESOLVED', overlayFlags: [] }, true).title, /Already in effect/);
});

test('alert operation copy contains no internal jargon', () => {
  const texts = [];
  const kinds = [['invalid-input'], ['validation'], ['stale', 'STALE_VERSION'], ['unauthenticated'], ['forbidden', 'SCOPE_NOT_AUTHORIZED'],
    ['not-found', 'RESOURCE_NOT_FOUND'], ['not-found', 'ALERT_NOT_FOUND'], ['conflict', 'ALERT_CLOSED'], ['conflict', 'INVALID_TRANSITION'],
    ['unavailable'], ['invalid-response']];
  for (const op of Object.keys(OPERATIONS)) {
    for (const [kind, code] of kinds) {
      const c = operationFailureCopy(failure(kind, code ?? null), op);
      texts.push(c.title, c.message);
    }
  }
  for (const t of texts) assert.deepEqual(findInternalJargon(t), [], t);
});
