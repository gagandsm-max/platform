import test from 'node:test';
import assert from 'node:assert/strict';
import { alertListPath, alertTabPlan, loadAlerts, parseAlertPage } from '../.test-dist/platform/alert-read.js';

const tenantId = '11111111-1111-4111-8111-111111111111';
const alertId = '22222222-2222-4222-8222-222222222222';
const entityId = '33333333-3333-4333-8333-333333333333';

const sample = {
  alertId,
  entityId,
  lifecycleState: 'NEW',
  severity: 'CRITICAL',
  semanticState: 'DOWN',
  confidence: 'HIGH',
  lastEvaluatedAt: '2026-12-27T00:05:00Z',
};

test('alert page parser keeps severity and semantic state separate', () => {
  const page = parseAlertPage({
    items: [sample],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  });
  assert.equal(page?.items[0].severity, 'CRITICAL');
  assert.equal(page?.items[0].semanticState, 'DOWN');
  assert.equal(parseAlertPage({ items: [{ alertId }], page: 1, limit: 50, total: 1, hasMore: false }), null);
});

test('alert tabs map to API filters or stay unavailable', () => {
  assert.deepEqual(alertTabPlan('All'), { kind: 'query' });
  assert.deepEqual(alertTabPlan('Assigned'), { kind: 'query', state: 'ASSIGNED' });
  for (const tab of ['Unacknowledged', 'Suppressed', 'Maintenance']) {
    const plan = alertTabPlan(tab);
    assert.equal(plan.kind, 'unavailable');
    if (plan.kind === 'unavailable') assert.match(plan.message, /unavailable/);
  }
});

test('alert list path carries state and severity filters', () => {
  assert.equal(
    alertListPath(tenantId, { state: 'NEW', severity: 'CRITICAL' }),
    `/api/v1/tenants/${tenantId}/alerts?page=1&limit=50&state=NEW&severity=CRITICAL`,
  );
});

test('a missing alert route is unavailable, not an empty console', async () => {
  const result = await loadAlerts(tenantId, {}, new AbortController().signal, async () => new Response('', { status: 404 }));
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.kind, 'unavailable');
});

test('alert read returns only rows from the Core page', async () => {
  const result = await loadAlerts(tenantId, { state: 'NEW' }, new AbortController().signal, async (path) => {
    assert.equal(String(path), `/api/v1/tenants/${tenantId}/alerts?page=1&limit=50&state=NEW`);
    return new Response(JSON.stringify({
      items: [sample],
      page: 1,
      limit: 50,
      total: 1,
      hasMore: false,
    }), { status: 200, headers: { 'Content-Type': 'application/json' } });
  });
  assert.equal(result.ok, true);
  if (result.ok) assert.equal(result.value.items[0].alertId, alertId);
});
