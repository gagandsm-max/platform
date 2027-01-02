import test from 'node:test';
import assert from 'node:assert/strict';
import {
  interfacePlot,
  loadInterfaceInventory,
  loadInterfaceSeries,
  parseInterfaceInventory,
} from '../.test-dist/platform/interface-read.js';

const tenantId = '11111111-1111-4111-8111-111111111111';
const entityId = '22222222-2222-4222-8222-222222222222';
const from = '2026-12-28T09:00:00Z';
const to = '2026-12-28T10:00:00Z';
const json = (body, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

const inventory = () => ({
  tenantId,
  entityId,
  from,
  to,
  truncated: true,
  identityKind: 'STORED_TELEMETRY_OBSERVATION',
  items: [
    {
      source: 'SNMP',
      ifIndex: 7,
      interfaceName: null,
      lastObservedAt: '2026-12-28T09:30:00Z',
      metrics: [
        { metricId: '.1.3.6.1.2.1.2.2.1.8.7', valueKind: 'NUMERIC' },
        { metricId: '.1.3.6.1.2.1.31.1.1.1.6.7', valueKind: 'COUNTER64' },
      ],
    },
    {
      source: 'AGENT',
      ifIndex: null,
      interfaceName: 'eth0',
      lastObservedAt: '2026-12-28T09:30:00Z',
      metrics: [{ metricId: 'system.network.rx.bytes', valueKind: 'COUNTER64' }],
    },
  ],
});

test('interface inventory reads the selected tenant and device without a known index', async () => {
  const seen = [];
  const result = await loadInterfaceInventory(tenantId, entityId, from, to, new AbortController().signal, async (path) => {
    seen.push(String(path));
    return json(inventory());
  });
  assert.equal(result.ok, true);
  assert.match(seen[0], new RegExp(`^/api/v1/tenants/${tenantId}/entities/${entityId}/interfaces\\?`));
  assert.equal(result.value.truncated, true);
  assert.equal(result.value.items[0].metrics[0].valueKind, 'COUNTER64');
});

test('interface inventory rejects another tenant and mismatched interface metrics', () => {
  assert.equal(parseInterfaceInventory({ ...inventory(), tenantId: entityId }, tenantId, entityId), null);
  const bad = inventory();
  bad.items[0].metrics[0].metricId = '.1.3.6.1.2.1.2.2.1.8.8';
  assert.equal(parseInterfaceInventory(bad, tenantId, entityId), null);
});

test('interface counters preserve exact 64-bit values', async () => {
  const data = parseInterfaceInventory(inventory(), tenantId, entityId);
  const item = data.items[0];
  const metric = item.metrics[0];
  const result = await loadInterfaceSeries(tenantId, entityId, item, metric, data, new AbortController().signal, async (path) => {
    const params = new URL(String(path), 'https://example.invalid').searchParams;
    assert.equal(params.get('metricId'), '.1.3.6.1.2.1.31.1.1.1.6.7');
    assert.equal(params.get('valueKind'), 'COUNTER64');
    return json({
      tenantId, entityId, metricId: metric.metricId, valueKind: 'COUNTER64',
      observationState: 'OK', freshness: 'FRESH', qualityNote: null, truncated: false,
      observations: [
        { timestamp: '2026-12-28T09:10:00Z', counterValue: '18446744073709551613', quality: 1, sensorId: 's1' },
        { timestamp: '2026-12-28T09:20:00Z', counterValue: '18446744073709551615', quality: 1, sensorId: 's1' },
      ],
    });
  });
  assert.equal(result.ok, true);
  assert.equal(result.value.points[1].value, '18446744073709551615');
  const plot = interfacePlot(result.value.points, 'COUNTER64', 320, 80);
  assert.equal(plot.coordinates[0].y, 80);
  assert.equal(plot.coordinates[1].y, 0);
});

test('agent interface chart keeps only the selected interface labels', async () => {
  const data = parseInterfaceInventory(inventory(), tenantId, entityId);
  const item = data.items[1];
  const metric = item.metrics[0];
  const result = await loadInterfaceSeries(tenantId, entityId, item, metric, data, new AbortController().signal, async () =>
    json({
      tenantId, entityId, metricId: metric.metricId, valueKind: 'COUNTER64',
      observationState: 'OK', freshness: 'FRESH', truncated: true,
      observations: [
        { timestamp: '2026-12-28T09:10:00Z', counterValue: '10', quality: 1, labels: { interface: 'eth0' } },
        { timestamp: '2026-12-28T09:10:00Z', counterValue: '20', quality: 1, labels: { interface: 'eth1' } },
        { timestamp: '2026-12-28T09:10:00Z', counterValue: '30', quality: 1 },
      ],
    }));
  assert.equal(result.ok, true);
  assert.deepEqual(result.value.points.map((p) => p.value), ['10']);
  assert.equal(result.value.truncated, true);
});

test('denied interface inventory remains a failure', async () => {
  const result = await loadInterfaceInventory(tenantId, entityId, from, to, new AbortController().signal,
    async () => json({}, 403));
  assert.equal(result.ok, false);
  assert.equal(result.kind, 'not-found');
});

test('interface inventory accepts SNMPv1 32-bit octets metrics as NUMERIC', () => {
  const v1Payload = {
    ...inventory(),
    items: [
      {
        source: 'SNMP',
        ifIndex: 1,
        interfaceName: null,
        lastObservedAt: '2026-12-28T09:30:00Z',
        metrics: [
          { metricId: '.1.3.6.1.2.1.2.2.1.8.1', valueKind: 'NUMERIC' },
          { metricId: '.1.3.6.1.2.1.2.2.1.10.1', valueKind: 'NUMERIC' },
          { metricId: '.1.3.6.1.2.1.2.2.1.16.1', valueKind: 'NUMERIC' },
        ],
      },
    ],
  };
  const parsed = parseInterfaceInventory(v1Payload, tenantId, entityId);
  assert.ok(parsed);
  assert.equal(parsed.items[0].metrics.length, 3);
});
