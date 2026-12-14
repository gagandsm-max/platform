import test from 'node:test';
import assert from 'node:assert/strict';
import {
  advanceAlertPolicy,
  alertPolicyListPath,
  createAlertPolicy,
  createAlertPolicyVersion,
  evaluateAlertPolicy,
  getAlertPolicy,
  listAlertPolicies,
  listAlertPolicyVersions,
  parsePolicyDefinition,
  parsePolicyVersion,
  serializeAdvance,
  validateAlertPolicyVersion,
} from '../.test-dist/platform/alert-policy-client.js';
import {
  ACTIVE_NEW_VERSION_BLOCKED,
  EMPTY_POLICY_DRAFT,
  conditionKeyIssues,
  definitionFromDraft,
  draftFromDefinition,
  evidenceGate,
  formFieldForPath,
  formIssuesFromServer,
  lifecycleSteps,
  policyFailure,
  policyFormIssues,
  transitionIssues,
  transitionOptions,
  usesTimeBasedCondition,
} from '../.test-dist/platform/alert-policy-vm.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const OTHER_T = '018f0e0a-0000-7000-8000-0000000000a2';
const P = '018f0e0a-0000-7000-8000-000000000301';
const now = '2026-12-07T08:00:00Z';
const summary = (o = {}) => ({ policyId: P, tenantId: T, name: 'Uplink', evidenceClass: 'X', scope: {}, lifecycleState: 'DRAFT', currentVersionNo: 1, version: 3, createdAt: now, updatedAt: now, ...o });
const definition = {
  schema_version: '1.0',
  subject_selector: { scope_kind: 'TENANT', scope_id: null, metric_ref: null, monitor_ref: null, include_descendants: false },
  evidence_class: 'X',
  root_condition: { expr_id: 'c', kind: 'STATIC', input_ref: 'cpu', fire: { operator: 'GT', threshold: 90 } },
  recovery_condition: null,
  severity_mapping: { on_true: 'MAJOR', on_false: 'CLEAR', on_unknown: 'NO_FIRE' },
  evaluation_cadence: { mode: 'FIXED_INTERVAL', interval_seconds: 60, max_staleness_seconds: 300 },
  evidence_contract_ref: 'contract-1',
  metadata: null,
};
const version = (o = {}) => ({ policyId: P, versionNo: 1, definition, evidenceContractRef: 'contract-1', stateAtCreation: 'DRAFT', backtestRef: null, shadowRef: null, activatedAt: null, activatedBy: null, createdAt: now, ...o });

function session(handler) {
  const calls = [];
  return {
    calls,
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: async (path, init) => {
      calls.push({ path, init });
      const [status, body, headers = {}] = handler(path, init);
      return new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } });
    },
  };
}

test('list path carries lifecycle, limit and page; rejects out-of-range windows', () => {
  assert.equal(alertPolicyListPath(T, { page: 2, limit: 25, lifecycle: 'SHADOW' }), `/api/v1/tenants/${T}/alert-policies?lifecycle=SHADOW&limit=25&page=2`);
  assert.throws(() => alertPolicyListPath(T, { page: 0, limit: 25 }));
  assert.throws(() => alertPolicyListPath(T, { page: 1, limit: 201 }));
  assert.throws(() => alertPolicyListPath(T, { page: 1, limit: 25, lifecycle: 'LIVE' }));
});

test('list parses the page and rejects cross-tenant records or a mismatched window', async () => {
  const ok = await listAlertPolicies(session(() => [200, { items: [summary()], page: 1, limit: 25, total: 1, hasMore: false }]), T, { page: 1, limit: 25 });
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.page.items[0].lifecycleState, 'DRAFT');
  const cross = await listAlertPolicies(session(() => [200, { items: [summary({ tenantId: OTHER_T })], page: 1, limit: 25, total: 1, hasMore: false }]), T, { page: 1, limit: 25 });
  assert.equal(cross.kind, 'invalid-response');
  assert.equal(cross.code, 'CONTEXT_MISMATCH');
  const window = await listAlertPolicies(session(() => [200, { items: [], page: 2, limit: 25, total: 0, hasMore: false }]), T, { page: 1, limit: 25 });
  assert.equal(window.code, 'CONTEXT_MISMATCH');
  const filtered = await listAlertPolicies(session(() => [200, { items: [summary()], page: 1, limit: 25, total: 1, hasMore: false }]), T, { page: 1, limit: 25, lifecycle: 'ACTIVE' });
  assert.equal(filtered.code, 'CONTEXT_MISMATCH');
});

test('a concealed 404 on the first read is a not-found failure, not an empty list', async () => {
  const r = await listAlertPolicies(session(() => [404, { code: 'RESOURCE_NOT_FOUND', correlationId: 'c1' }]), T, { page: 1, limit: 25 });
  assert.equal(r.kind, 'not-found');
  assert.equal(r.correlationId, 'c1');
});

test('detail requires the ETag to match the policy version', async () => {
  const ok = await getAlertPolicy(session(() => [200, summary(), { etag: '"3"' }]), T, P);
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.etagVersion, 3);
  const bad = await getAlertPolicy(session(() => [200, summary(), { etag: '"4"' }]), T, P);
  assert.equal(bad.code, 'CONTEXT_MISMATCH');
});

test('create posts name, empty scope and the snake_case definition; 201 with ETag', async () => {
  const s = session(() => [201, summary({ version: 1 }), { etag: '"1"' }]);
  const r = await createAlertPolicy(s, T, { name: '  Uplink  ', definition });
  assert.equal(r.kind, 'created');
  assert.equal(r.policy.lifecycleState, 'DRAFT');
  assert.equal(s.calls[0].init.method, 'POST');
  assert.equal(s.calls[0].path, `/api/v1/tenants/${T}/alert-policies`);
  assert.deepEqual(JSON.parse(s.calls[0].init.body), { name: 'Uplink', scope: {}, definition });
  const v = await createAlertPolicy(session(() => [400, { code: 'VALIDATION_FAILED', fieldErrors: { 'subject_selector.scope_id': 'scope_id is required for non-TENANT scope' } }]), T, { name: 'x', definition });
  assert.equal(v.kind, 'validation');
  assert.deepEqual(v.fieldErrors, { 'subject_selector.scope_id': 'scope_id is required for non-TENANT scope' });
  assert.equal((await createAlertPolicy(s, T, { name: ' ', definition })).kind, 'invalid-input');
});

test('create rejects a non-DRAFT 201 body as invalid-response CONTEXT_MISMATCH', async () => {
  const active = await createAlertPolicy(session(() => [201, summary({ lifecycleState: 'ACTIVE', version: 1 }), { etag: '"1"' }]), T, { name: 'Silent active', definition });
  assert.equal(active.kind, 'invalid-response');
  assert.equal(active.code, 'CONTEXT_MISMATCH');
  const shadow = await createAlertPolicy(session(() => [201, summary({ lifecycleState: 'SHADOW', version: 1 }), { etag: '"1"' }]), T, { name: 'Silent shadow', definition });
  assert.equal(shadow.kind, 'invalid-response');
  assert.equal(shadow.code, 'CONTEXT_MISMATCH');
});

test('new version and advance always send If-Match with the issued version; STALE_VERSION is stale', async () => {
  const s = session(() => [201, version({ versionNo: 2 })]);
  const created = await createAlertPolicyVersion(s, T, P, 3, definition);
  assert.equal(created.kind, 'version-created');
  assert.equal(s.calls[0].init.headers['If-Match'], '"3"');
  assert.deepEqual(JSON.parse(s.calls[0].init.body), { expectedVersion: 3, definition });
  const a = session(() => [200, summary({ lifecycleState: 'BACKTEST', version: 4 }), { etag: '"4"' }]);
  const adv = await advanceAlertPolicy(a, T, P, { versionNo: 1, toState: 'BACKTEST', evidenceRef: ' bt-1 ', expectedVersion: 3 });
  assert.equal(adv.kind, 'advanced');
  assert.equal(a.calls[0].path, `/api/v1/tenants/${T}/alert-policies/${P}:advance`);
  assert.equal(a.calls[0].init.headers['If-Match'], '"3"');
  assert.deepEqual(JSON.parse(a.calls[0].init.body), { versionNo: 1, toState: 'BACKTEST', evidenceRef: 'bt-1', expectedVersion: 3 });
  const stale = await advanceAlertPolicy(session(() => [409, { code: 'STALE_VERSION' }]), T, P, { versionNo: 1, toState: 'RETIRED', evidenceRef: null, expectedVersion: 3 });
  assert.equal(stale.kind, 'stale');
  const evidence = await advanceAlertPolicy(session(() => [400, { code: 'EVIDENCE_REQUIRED' }]), T, P, { versionNo: 1, toState: 'ACTIVE', evidenceRef: null, expectedVersion: 3 });
  assert.equal(evidence.kind, 'validation');
  assert.equal(evidence.code, 'EVIDENCE_REQUIRED');
  assert.equal((await advanceAlertPolicy(a, T, P, { versionNo: 1, toState: 'ACTIVE', evidenceRef: null, expectedVersion: 0 })).kind, 'invalid-input');
  assert.equal(serializeAdvance({ versionNo: 1, toState: 'ACTIVE', evidenceRef: '  ', expectedVersion: 2 }), '{"versionNo":1,"toState":"ACTIVE","evidenceRef":null,"expectedVersion":2}');
});

test('versions are parsed newest first and must belong to the requested policy', async () => {
  const r = await listAlertPolicyVersions(session(() => [200, [version({ versionNo: 1 }), version({ versionNo: 2 })]]), T, P);
  assert.deepEqual(r.versions.map((v) => v.versionNo), [2, 1]);
  assert.throws(() => parsePolicyVersion(version({ policyId: '018f0e0a-0000-7000-8000-000000000399' }), P));
  assert.throws(() => parsePolicyVersion(version({ stateAtCreation: 'LIVE' }), P));
});

test('validate and evaluate parse their results and keep server failures typed', async () => {
  const ok = await validateAlertPolicyVersion(session(() => [200, { ok: true, policyId: P, versionNo: 1 }]), T, P, 1);
  assert.equal(ok.kind, 'validated');
  const bad = await validateAlertPolicyVersion(session(() => [400, { code: 'NESTED_GROUP_NOT_SUPPORTED_V1', fieldErrors: { 'root_condition.child': 'NESTED_GROUP_NOT_SUPPORTED_V1' } }]), T, P, 1);
  assert.equal(bad.code, 'NESTED_GROUP_NOT_SUPPORTED_V1');
  const s = session(() => [200, { policyId: P, versionNo: 1, evaluatedEntities: 0, alertsCreated: 0, alertsUpdated: 0, alertsResolved: 0, alertIds: [] }]);
  const ev = await evaluateAlertPolicy(s, T, P);
  assert.equal(ev.kind, 'evaluated');
  assert.equal(ev.result.evaluatedEntities, 0);
  assert.equal(s.calls[0].init.body, undefined);
  const notActive = await evaluateAlertPolicy(session(() => [409, { code: 'INVALID_TRANSITION' }]), T, P);
  assert.equal(notActive.kind, 'rejected');
  assert.match(policyFailure(notActive, 'evaluate').message, /Only an active policy can be evaluated/);
});

test('lifecycle steps and next transitions follow AlertPolicyService', () => {
  assert.deepEqual(lifecycleSteps('SHADOW').map((s) => s.status), ['complete', 'complete', 'current', 'upcoming']);
  assert.ok(lifecycleSteps('RETIRED').every((s) => s.status === 'upcoming'));
  assert.deepEqual(transitionOptions('DRAFT').map((o) => o.toState), ['BACKTEST', 'RETIRED']);
  assert.deepEqual(transitionOptions('BACKTEST').map((o) => o.toState), ['SHADOW', 'RETIRED']);
  assert.deepEqual(transitionOptions('SHADOW').map((o) => o.toState), ['ACTIVE', 'RETIRED']);
  assert.deepEqual(transitionOptions('ACTIVE').map((o) => o.toState), ['RETIRED']);
  assert.deepEqual(transitionOptions('RETIRED'), []);
  assert.ok(transitionOptions('SHADOW').every((o) => o.confirm));
});

test('activation needs both evidence refs on the version, plus a reason and acknowledgement', () => {
  const activate = transitionOptions('SHADOW')[0];
  const none = evidenceGate(activate, version());
  assert.deepEqual(none.missing, ['backtest', 'shadow']);
  const both = evidenceGate(activate, version({ backtestRef: 'bt', shadowRef: 'sh' }));
  assert.equal(both.satisfied, true);
  const issues = transitionIssues(activate, { evidenceRef: '', reason: ' ', acknowledged: false }, both);
  assert.deepEqual(Object.keys(issues).sort(), ['acknowledged', 'reason']);
  assert.ok(transitionIssues(activate, { evidenceRef: '', reason: 'ok', acknowledged: true }, none).gate);
  const backtest = transitionOptions('DRAFT')[0];
  assert.ok(transitionIssues(backtest, { evidenceRef: '', reason: '', acknowledged: false }, evidenceGate(backtest, version())).evidenceRef);
  const shadow = transitionOptions('BACKTEST')[0];
  assert.deepEqual(evidenceGate(shadow, version()).missing, ['backtest']);
});

test('the guided form builds the exact AlertPolicyDefinitionV1 and round-trips from a definition', () => {
  const draft = { ...EMPTY_POLICY_DRAFT, name: 'n', evidenceClass: 'X', evidenceContractRef: 'contract-1', inputRef: 'cpu', exprId: 'c', threshold: '90', onTrue: 'MAJOR', onUnknown: 'NO_FIRE' };
  assert.deepEqual(policyFormIssues(draft, { requireName: true }), {});
  assert.deepEqual(definitionFromDraft(draft), definition);
  const back = draftFromDefinition(definition);
  assert.equal(back.conditionMode, 'STATIC');
  assert.equal(back.threshold, '90');
  const wrapped = { ...draft, wrapper: 'DURATION', wrapperExprId: 'hold', durationSeconds: '300', unknownBehavior: 'RESET', unknownGraceSeconds: '0', operator: 'INSIDE', thresholdHigh: '95' };
  const def = definitionFromDraft(wrapped);
  assert.deepEqual(def.root_condition, {
    expr_id: 'hold', kind: 'DURATION', duration_seconds: 300, unknown_behavior: 'RESET', unknown_grace_seconds: 0,
    child: { expr_id: 'c', kind: 'STATIC', input_ref: 'cpu', fire: { operator: 'INSIDE', threshold: 90, threshold_high: 95, lower_inclusive: true, upper_inclusive: true } },
  });
  assert.equal(draftFromDefinition(def).wrapper, 'DURATION');
  const composite = { ...definition, root_condition: { expr_id: 'a', kind: 'COMPOSITE', operator: 'AND', children: [] } };
  assert.equal(draftFromDefinition(composite).conditionMode, 'ADVANCED');
  assert.ok(usesTimeBasedCondition(def.root_condition));
  assert.equal(usesTimeBasedCondition(definition.root_condition), false);
});

test('local checks mirror the validator', () => {
  const base = { ...EMPTY_POLICY_DRAFT, name: 'n', evidenceClass: 'X', evidenceContractRef: 'c', inputRef: 'cpu', threshold: '1' };
  assert.ok(policyFormIssues({ ...base, scopeKind: 'SITE' }, { requireName: true }).scopeId);
  assert.ok(policyFormIssues({ ...base, scopeId: '018f0e0a-0000-7000-8000-000000000001' }, { requireName: true }).scopeId);
  assert.ok(policyFormIssues({ ...base, cadenceMode: 'ON_EVIDENCE', intervalSeconds: '60' }, { requireName: true }).intervalSeconds);
  assert.ok(policyFormIssues({ ...base, conditionMode: 'RATE', operator: 'INSIDE', minimumIntervalSeconds: '10' }, { requireName: true }).operator);
  assert.ok(policyFormIssues({ ...base, wrapper: 'DURATION', durationSeconds: '5', unknownBehavior: 'RESET', unknownGraceSeconds: '3' }, { requireName: true }).unknownGraceSeconds);
  assert.ok(policyFormIssues({ ...base, wrapper: 'CONSECUTIVE', requiredTrueCount: '0', unknownBehavior: 'RESET' }, { requireName: true }).requiredTrueCount);
  assert.ok(policyFormIssues({ ...base, name: 'x'.repeat(161) }, { requireName: true }).name);
  assert.equal(policyFormIssues({ ...base, name: '' }, { requireName: false }).name, undefined);
  assert.ok(policyFormIssues({ ...base, conditionMode: 'ADVANCED', rootConditionJson: '{"kind":"STATIC","thresold":1}' }, { requireName: true }).rootConditionJson.includes('thresold'));
  assert.deepEqual(conditionKeyIssues({ kind: 'COMPOSITE', expr_id: 'a', operator: 'AND', children: [{ kind: 'STATIC', fire: { operator: 'GT', threshold: 1, bogus: 1 } }] }, 'root_condition'),
    ['root_condition.children[0].fire: "bogus" is not a comparison field']);
});

test('server field paths map onto the form field that produced them', () => {
  const plain = { conditionMode: 'STATIC', wrapper: 'NONE' };
  const wrapped = { conditionMode: 'STATIC', wrapper: 'DURATION' };
  assert.equal(formFieldForPath('subject_selector.scope_id', plain), 'scopeId');
  assert.equal(formFieldForPath('root_condition.fire.threshold', plain), 'threshold');
  assert.equal(formFieldForPath('root_condition.comparison.operator', plain), 'operator');
  assert.equal(formFieldForPath('root_condition.duration_seconds', wrapped), 'durationSeconds');
  assert.equal(formFieldForPath('root_condition.child.input_ref', wrapped), 'inputRef');
  assert.equal(formFieldForPath('root_condition.children[0].kind', { conditionMode: 'ADVANCED', wrapper: 'NONE' }), 'rootConditionJson');
  assert.equal(formFieldForPath('recovery_condition.expr_id', plain), 'recoveryConditionJson');
  assert.equal(formFieldForPath('definition', plain), 'form');
  const grouped = formIssuesFromServer({ 'root_condition.child.children[0]': 'NESTED_GROUP_NOT_SUPPORTED_V1', evidence_class: 'evidence_class is required' }, { conditionMode: 'ADVANCED', wrapper: 'NONE' });
  assert.match(grouped.rootConditionJson, /root_condition\.child\.children\[0\]: NESTED_GROUP/);
  assert.match(grouped.evidenceClass, /^Rejected by the Core: evidence_class is required$/);
});

test('failure copy says nothing was applied and keeps raw codes out of the message', () => {
  const f = (kind, code = null, fieldErrors = {}) => ({ kind, code, httpStatus: 409, correlationId: null, fieldErrors, issues: [] });
  const stale = policyFailure(f('stale', 'STALE_VERSION'), 'advance');
  assert.match(stale.message, /Nothing was applied\. The latest version has been reloaded/);
  assert.equal(stale.action, 'reload');
  const ev = policyFailure(f('validation', 'EVIDENCE_REQUIRED'), 'advance');
  assert.equal(ev.title, 'Evidence required');
  for (const c of [stale, ev, policyFailure(f('not-found'), 'advance'), policyFailure(f('rejected', 'INVALID_TRANSITION'), 'advance')]) {
    assert.doesNotMatch(c.message, /[A-Z]{3,}_[A-Z]+/);
  }
  assert.match(policyFailure(f('not-found'), 'advance').message, /may not be permitted/);
  assert.match(ACTIVE_NEW_VERSION_BLOCKED, /without backtest or shadow/);
});

// POC WP-F1 (LEAD-AUTHORED): the editor must preserve an API-configured recovery_stability_count.
test('recovery_stability_count survives parse -> draft -> definition and absent stays absent', () => {
  const withCount = { ...definition, evaluation_cadence: { ...definition.evaluation_cadence, recovery_stability_count: 3 } };
  const parsed = parsePolicyDefinition(JSON.parse(JSON.stringify(withCount)));
  assert.equal(parsed.evaluation_cadence.recovery_stability_count, 3);
  assert.equal(definitionFromDraft(draftFromDefinition(parsed)).evaluation_cadence.recovery_stability_count, 3);
  assert.deepEqual(definitionFromDraft(draftFromDefinition(parsed)), withCount);
  const plain = definitionFromDraft(draftFromDefinition(parsePolicyDefinition(JSON.parse(JSON.stringify(definition)))));
  assert.equal(Object.prototype.hasOwnProperty.call(plain.evaluation_cadence, 'recovery_stability_count'), false);
  assert.deepEqual(plain, definition);
});
