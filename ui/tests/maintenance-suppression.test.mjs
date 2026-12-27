import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createMaintenanceWindow,
  createSuppressionRule,
  listMaintenanceWindows,
  maintenanceCreateBody,
  maintenanceDraftIssues,
  maintenanceListPath,
  parseMaintenanceWindow,
  previewMaintenanceScope,
  readScope,
  setSuppressionRuleEnabled,
  suppressionCreateBody,
  suppressionDraftIssues,
  transitionMaintenanceWindow,
} from '../.test-dist/platform/maintenance-suppression-client.js';
import {
  EFFECT_HINTS,
  EFFECT_LABELS,
  SCOPE_KIND_LABELS,
  SUPPRESSION_TYPE_LABELS,
  WINDOW_STATE_LABELS,
  suppressionTypeApplied,
} from '../.test-dist/platform/alert-operations-vm.js';
import { findInternalJargon } from '../.test-dist/platform/customer-copy.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const OTHER = '018f0e0a-0000-7000-8000-0000000000a2';
const W = '018f0e0a-0000-7000-8000-000000000901';
const R = '018f0e0a-0000-7000-8000-000000000801';
const E = '018f0e0a-0000-7000-8000-0000000000e1';

const windowBody = (over = {}) => ({
  windowId: W, tenantId: T, scope: { scopeKind: 'TENANT' }, timezone: 'UTC', startsAt: '2026-12-07T08:00:00Z',
  endsAt: '2026-12-07T10:00:00Z', effect: 'SUPPRESS_NOTIFICATIONS', state: 'ACTIVE', reason: 'upgrade', ticketRef: null, version: 1, ...over,
});
const ruleBody = (over = {}) => ({
  ruleId: R, tenantId: T, name: 'deps', type: 'DEPENDENCY', scope: {}, definition: {}, enabled: true, version: 1,
  createdAt: '2026-12-01T08:00:00Z', updatedAt: '2026-12-01T08:00:00Z', ...over,
});
const draft = (over = {}) => ({
  scope: { kind: 'TENANT' }, timezone: 'UTC', startsAt: '2026-12-08T08:00:00Z', endsAt: '2026-12-08T10:00:00Z',
  effect: 'EXPECTED_STATE', reason: ' planned ', ticketRef: '', ...over,
});
function recorder(respond) {
  const calls = [];
  return {
    calls,
    session: { evidenceClass: 'CONTROLLED_FIXTURE', transport: async (path, init) => { calls.push({ path, init }); return respond(path, init); } },
  };
}
const reply = (body, status = 200, etag) => new Response(JSON.stringify(body), {
  status, headers: { 'content-type': 'application/json', ...(etag ? { etag } : {}) },
});

test('scope parsing: empty is whole tenant, known kinds are typed, anything else is surfaced as unknown', () => {
  assert.deepEqual(readScope({}), { known: true, scope: { kind: 'TENANT' } });
  assert.deepEqual(readScope({ scopeKind: 'ENTITY', scopeId: E }), { known: true, scope: { kind: 'ENTITY', id: E } });
  assert.equal(readScope({ scopeKind: 'ENTITY' }).known, false);
  assert.equal(readScope({ scopeKind: 'SITE', scopeId: E, extra: 1 }).known, false);
  assert.equal(readScope({ tags: ['x'] }).known, false);
});

test('maintenance windows from another tenant are rejected', () => {
  assert.throws(() => parseMaintenanceWindow(windowBody({ tenantId: OTHER }), T));
  assert.throws(() => parseMaintenanceWindow(windowBody({ effect: 'SILENCE' }), T));
});

test('the state filter is sent and the response must match it', async () => {
  assert.equal(maintenanceListPath(T, 'SCHEDULED'), `/api/v1/tenants/${T}/maintenance-windows?state=SCHEDULED`);
  assert.equal(maintenanceListPath(T), `/api/v1/tenants/${T}/maintenance-windows`);
  const { session } = recorder(() => reply([windowBody({ state: 'ACTIVE' })]));
  const out = await listMaintenanceWindows(session, T, 'SCHEDULED');
  assert.equal(out.state, 'failed');
  assert.equal(out.failure.kind, 'invalid-response');
});

test('draft validation is field-keyed and mirrors the Core column limits', () => {
  assert.deepEqual(maintenanceDraftIssues(draft()), {});
  const issues = maintenanceDraftIssues(draft({
    scope: { kind: 'ENTITY', id: 'core-1' }, startsAt: 'tomorrow', endsAt: '2026-12-08T10:00:00Z', reason: ' ', ticketRef: 'x'.repeat(129), timezone: '',
  }));
  assert.deepEqual(Object.keys(issues).sort(), ['reason', 'scopeId', 'startsAt', 'ticketRef', 'timezone']);
  assert.equal(maintenanceDraftIssues(draft({ endsAt: '2026-12-08T07:00:00Z' })).endsAt, 'End must be after start');
  assert.match(maintenanceDraftIssues(draft({ reason: 'x'.repeat(1001) })).reason, /at most 1000/);
});

test('create sends only Core fields and omits an empty ticket reference', async () => {
  assert.deepEqual(maintenanceCreateBody(draft({ scope: { kind: 'ENTITY', id: ` ${E} ` }, ticketRef: ' CHG-1 ' })), {
    scope: { scopeKind: 'ENTITY', scopeId: E }, timezone: 'UTC', startsAt: '2026-12-08T08:00:00Z', endsAt: '2026-12-08T10:00:00Z',
    effect: 'EXPECTED_STATE', reason: 'planned', ticketRef: 'CHG-1',
  });
  assert.equal('ticketRef' in maintenanceCreateBody(draft()), false);
  const { session, calls } = recorder(() => reply(windowBody({ state: 'SCHEDULED' }), 201, '"1"'));
  const out = await createMaintenanceWindow(session, T, draft());
  assert.equal(out.state, 'ok');
  assert.equal(calls[0].init.method, 'POST');
  const invalid = await createMaintenanceWindow(session, T, draft({ reason: '' }));
  assert.equal(invalid.state, 'failed');
  assert.equal(invalid.failure.fieldErrors.reason, 'Reason is required');
  assert.equal(calls.length, 1, 'invalid drafts are never sent');
});

test('a create ETag that disagrees with the body is not trusted', async () => {
  const { session } = recorder(() => reply(windowBody(), 201, '"2"'));
  assert.equal((await createMaintenanceWindow(session, T, draft())).state, 'failed');
});

test('preview posts the scope and returns the affected count', async () => {
  const { session, calls } = recorder(() => reply({ affectedCount: 4 }));
  const out = await previewMaintenanceScope(session, T, { kind: 'SITE', id: E });
  assert.deepEqual(out, { state: 'ok', value: 4 });
  assert.equal(calls[0].path, `/api/v1/tenants/${T}/maintenance-windows:preview`);
  assert.deepEqual(JSON.parse(calls[0].init.body), { scope: { scopeKind: 'SITE', scopeId: E } });
});

test('cancel and end early send If-Match with the window version and report 409 as stale', async () => {
  const ok = recorder(() => reply(windowBody({ state: 'CANCELLED', version: 2 })));
  const out = await transitionMaintenanceWindow(ok.session, T, W, 'cancel', 1);
  assert.equal(out.state, 'ok');
  assert.equal(out.value.state, 'CANCELLED');
  assert.equal(ok.calls[0].path, `/api/v1/tenants/${T}/maintenance-windows/${W}:cancel`);
  assert.equal(ok.calls[0].init.headers['If-Match'], '"1"');
  const stale = recorder(() => reply({ code: 'STALE_VERSION', correlationId: 'c' }, 409));
  const s = await transitionMaintenanceWindow(stale.session, T, W, 'end-early', 1);
  assert.equal(s.state, 'failed');
  assert.equal(s.failure.kind, 'stale');
  assert.equal(stale.calls[0].path.endsWith(':end-early'), true);
});

test('suppression create sends empty scope and definition rather than inventing fields', async () => {
  assert.deepEqual(suppressionCreateBody({ name: ' flap ', type: 'FLAP', enabled: false }),
    { name: 'flap', type: 'FLAP', scope: {}, definition: {}, enabled: false });
  assert.equal(suppressionDraftIssues({ name: '', type: 'DEDUP', enabled: true }).name, 'Name is required');
  assert.match(suppressionDraftIssues({ name: 'x'.repeat(161), type: 'DEDUP', enabled: true }).name, /at most 160/);
  const { session } = recorder(() => reply(ruleBody({ tenantId: OTHER }), 201, '"1"'));
  assert.equal((await createSuppressionRule(session, T, { name: 'x', type: 'DEPENDENCY', enabled: true })).state, 'failed');
});

test('enable/disable sends If-Match and verifies the resulting enablement', async () => {
  const ok = recorder(() => reply(ruleBody({ enabled: false, version: 2 }), 200, '"2"'));
  const out = await setSuppressionRuleEnabled(ok.session, T, R, false, 1);
  assert.equal(out.state, 'ok');
  assert.equal(ok.calls[0].path, `/api/v1/tenants/${T}/suppression-rules/${R}:disable`);
  assert.equal(ok.calls[0].init.headers['If-Match'], '"1"');
  const wrong = recorder(() => reply(ruleBody({ enabled: true, version: 2 }), 200, '"2"'));
  assert.equal((await setSuppressionRuleEnabled(wrong.session, T, R, false, 1)).state, 'failed');
});

test('only dependency rules are described as applied by the Core', () => {
  assert.equal(suppressionTypeApplied('DEPENDENCY'), true);
  assert.equal(suppressionTypeApplied('DEDUP'), false);
  assert.equal(suppressionTypeApplied('FLAP'), false);
});

test('maintenance and suppression labels are customer copy without internal jargon', () => {
  for (const map of [EFFECT_LABELS, EFFECT_HINTS, WINDOW_STATE_LABELS, SCOPE_KIND_LABELS, SUPPRESSION_TYPE_LABELS]) {
    for (const text of Object.values(map)) assert.deepEqual(findInternalJargon(text), [], text);
  }
  assert.deepEqual(Object.keys(EFFECT_LABELS).sort(), ['EXPECTED_STATE', 'SUPPRESS_ALERTING', 'SUPPRESS_NOTIFICATIONS']);
});
