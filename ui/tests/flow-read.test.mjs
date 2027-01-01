import test from 'node:test';
import assert from 'node:assert/strict';
import {
  FLOW_EMPTY_STATE,
  flowTabPlan,
  flowTalkerPath,
  flowWindow,
  loadTopTalkers,
  parseFlowTalkerPage,
} from '../.test-dist/platform/flow-read.js';
import { demoModeEnabled } from '../.test-dist/platform/demo-mode.js';

const tenantId = '018f0e0a-0000-7000-8000-0000000000a1';

const sample = {
  key: '198.51.100.10',
  srcIp: '198.51.100.10',
  dstIp: null,
  srcPort: null,
  dstPort: null,
  proto: null,
  observedBytes: '18446744073709551615',
  observedPackets: '10',
  flowCount: '1',
};

const page = {
  tenantId,
  from: '2026-12-28T09:00:00Z',
  to: '2026-12-28T10:00:00Z',
  dimension: 'SOURCE',
  metric: 'BYTES',
  limit: 20,
  sourceView: 'platform.flow_record',
  counterClass: 'observed',
  truncated: false,
  items: [sample],
};

test('flow tabs map to Top Talkers dimensions or stay unavailable', () => {
  assert.deepEqual(flowTabPlan('Sources'), { kind: 'query', dimension: 'source' });
  assert.deepEqual(flowTabPlan('Overview'), { kind: 'query', dimension: 'source' });
  assert.deepEqual(flowTabPlan('Destinations'), { kind: 'query', dimension: 'destination' });
  assert.deepEqual(flowTabPlan('Conversations'), { kind: 'query', dimension: 'conversation' });
  assert.deepEqual(flowTabPlan('Protocols'), { kind: 'query', dimension: 'port_protocol' });
  for (const tab of ['Sites', 'Interfaces', 'ASN', 'Traffic Matrix']) {
    const plan = flowTabPlan(tab);
    assert.equal(plan.kind, 'unavailable');
    if (plan.kind === 'unavailable') assert.match(plan.message, /unavailable/);
  }
});

test('flow window stays within the 24 hour API bound', () => {
  const window = flowWindow(24, Date.parse('2026-12-28T10:00:00Z'));
  assert.equal(window.to, '2026-12-28T10:00:00.000Z');
  assert.equal(window.from, '2026-12-27T10:00:00.000Z');
});

test('talker path carries the bounded query and keeps counters off the client', () => {
  assert.equal(
    flowTalkerPath(tenantId, {
      from: '2026-12-28T09:00:00Z',
      to: '2026-12-28T10:00:00Z',
      dimension: 'source',
      metric: 'bytes',
      limit: 20,
    }),
    `/api/v1/tenants/${tenantId}/flows/top-talkers?from=2026-12-28T09%3A00%3A00Z&to=2026-12-28T10%3A00%3A00Z&dimension=source&metric=bytes&limit=20`,
  );
});

test('parser keeps full UInt64 counters as strings and rejects numeric counters', () => {
  const parsed = parseFlowTalkerPage(page, tenantId);
  assert.equal(parsed?.items[0].observedBytes, '18446744073709551615');
  assert.equal(parsed?.counterClass, 'observed');
  assert.equal(
    parseFlowTalkerPage({ ...page, items: [{ ...sample, observedBytes: 10 }] }, tenantId),
    null,
  );
  assert.equal(parseFlowTalkerPage({ ...page, counterClass: 'estimated' }, tenantId), null);
  assert.equal(parseFlowTalkerPage({ ...page, tenantId: '018f0e0a-0000-7000-8000-0000000000b2' }, tenantId), null);
  assert.equal(parseFlowTalkerPage({ ...page, sourceView: 'platform.flow_record_raw' }, tenantId), null);
});

test('a missing Top Talkers route is unavailable, not an empty window', async () => {
  const result = await loadTopTalkers(
    tenantId,
    {
      from: '2026-12-28T09:00:00Z',
      to: '2026-12-28T10:00:00Z',
      dimension: 'source',
      metric: 'bytes',
      limit: 20,
    },
    new AbortController().signal,
    async () => new Response('', { status: 404 }),
  );
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.kind, 'unavailable');
});

test('an authorized empty Top Talkers page is a normal empty window', async () => {
  const result = await loadTopTalkers(
    tenantId,
    {
      from: '2026-12-28T09:00:00Z',
      to: '2026-12-28T10:00:00Z',
      dimension: 'source',
      metric: 'bytes',
      limit: 20,
    },
    new AbortController().signal,
    async () =>
      new Response(JSON.stringify({ ...page, items: [] }), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      }),
  );
  assert.equal(result.ok, true);
  if (result.ok) assert.equal(result.value.items.length, 0);
  assert.match(FLOW_EMPTY_STATE, /not a device-down state/);
});

test('demo mode stays off unless the build flag is an explicit on value', () => {
  assert.equal(demoModeEnabled(undefined), false);
  assert.equal(demoModeEnabled(''), false);
});
