import test from 'node:test';
import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { build as viteBuild } from 'vite';
import react from '@vitejs/plugin-react';
import {
  FLOW_EMPTY_STATE,
  flowBytes,
  flowCount,
  flowProtocolLabel,
  flowTabPlan,
  flowTalkerPath,
  flowWindow,
  loadTopTalkers,
  parseFlowTalkerPage,
} from '../.test-dist/platform/flow-read.js';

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

test('a refused Top Talkers read is access denied, not an empty window', async () => {
  for (const status of [403, 404]) {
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
      async () => new Response('', { status }),
    );
    assert.equal(result.ok, false);
    if (!result.ok) {
      assert.equal(result.kind, 'not-found');
      assert.match(result.message, /^Access denied/);
    }
  }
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

const query = {
  from: '2026-12-28T09:00:00Z',
  to: '2026-12-28T10:00:00Z',
  dimension: 'source',
  metric: 'bytes',
  limit: 20,
};
const load = (body, status = 200, q = query) =>
  loadTopTalkers(tenantId, q, new AbortController().signal, async () =>
    new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } }),
  );

test('a page for another dimension, metric or shape is rejected', async () => {
  assert.equal((await load(page)).ok, true);
  for (const bad of [
    { ...page, dimension: 'DESTINATION' },
    { ...page, metric: 'PACKETS' },
    { ...page, from: 'yesterday' },
    { ...page, items: [{ ...sample, srcIp: null }] },
  ]) {
    const result = await load(bad);
    assert.equal(result.ok, false);
    assert.equal(result.kind, 'invalid');
  }
  assert.equal((await load({ ...page, items: [sample, sample] }, 200, { ...query, limit: 1 })).ok, false);
  assert.equal((await load({}, 401)).kind, 'unauthorized');
  assert.equal((await load({}, 503)).kind, 'unavailable');
});

test('counters and protocols are formatted for reading', () => {
  assert.equal(flowCount('18446744073709551615'), '18,446,744,073,709,551,615');
  assert.equal(flowBytes('512'), '512 B');
  assert.equal(flowBytes('1536'), '1.5 KiB');
  assert.equal(flowProtocolLabel(6), 'TCP');
  assert.equal(flowProtocolLabel(253), 'IP protocol 253');
});

test('rendered Top Talkers states: loading, empty, error and rows', async () => {
  const result = await viteBuild({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    logLevel: 'silent',
    plugins: [react()],
    build: {
      write: false,
      ssr: 'src/components/FlowTopTalkers.tsx',
      rollupOptions: { external: ['react', 'react-dom', 'react-dom/server', 'react/jsx-runtime'] },
    },
  });
  const outPath = fileURLToPath(new URL('../.test-dist/render-flow.mjs', import.meta.url));
  writeFileSync(outPath, result.output[0].code, 'utf8');
  const { FlowTalkersResult } = await import(pathToFileURL(outPath).href);
  const render = (state, demoMode = true) =>
    renderToStaticMarkup(createElement(FlowTalkersResult, { state, demoMode, onRetry: () => {} }));
  const ready = (overrides = {}) => ({
    kind: 'ready',
    dimension: 'source',
    metric: 'bytes',
    page: { ...page, ...overrides },
  });

  assert.match(render({ kind: 'loading' }), /role="status">Loading top talkers/);
  assert.match(render({ kind: 'no-tenant' }), /No tenants available/);

  const empty = render(ready({ items: [] }));
  assert.match(empty, /No flow data for 2026-12-28 09:00 UTC to 2026-12-28 10:00 UTC/);
  assert.doesNotMatch(empty, /<table|Core/);
  assert.ok(render(ready({ items: [] }), false).includes(FLOW_EMPTY_STATE));

  const failed = render({ kind: 'failed', failure: 'unavailable', message: 'Core failed' });
  assert.match(failed, /role="alert"/);
  assert.match(failed, /Unable to load top talkers/);
  assert.match(failed, /Try again/);
  assert.doesNotMatch(failed, /<table|No flow data|Core/);
  assert.doesNotMatch(render({ kind: 'failed', failure: 'unauthorized', message: '' }), /Try again/);

  for (const demoMode of [true, false]) {
    const denied = render({ kind: 'failed', failure: 'not-found', message: 'Core failed' }, demoMode);
    assert.match(denied, /role="alert"/);
    assert.match(denied, /Access denied\. Your account does not have permission to view top talkers/);
    assert.doesNotMatch(denied, /Try again|<button|<table|No flow data|Unable to load/);
  }

  const rows = render(ready({ truncated: true, items: [{ ...sample, observedBytes: '2048', observedPackets: '12000' }] }));
  assert.match(rows, /Top sources by bytes/);
  assert.match(rows, /198\.51\.100\.10/);
  assert.match(rows, /2\.0 KiB/);
  assert.match(rows, /12,000/);
  assert.match(rows, /More traffic exists/);
  assert.doesNotMatch(rows, /Destination|Protocol/);

  const conversation = render({
    kind: 'ready',
    dimension: 'conversation',
    metric: 'packets',
    page: { ...page, items: [{ ...sample, dstIp: '203.0.113.5', srcPort: 50000, dstPort: 443, proto: 6 }] },
  });
  assert.match(conversation, /203\.0\.113\.5/);
  assert.match(conversation, /TCP/);
});
