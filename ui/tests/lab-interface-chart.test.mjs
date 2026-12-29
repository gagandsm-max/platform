import test from 'node:test';
import assert from 'node:assert/strict';
import { loadDevices, loadTenants } from '../.test-dist/platform/entity-read.js';
import {
  loadInterfaceInventory,
  loadInterfaceSeries,
  parseInterfaceInventory,
  parseInterfaceSeries,
} from '../.test-dist/platform/interface-read.js';

// Shapes follow the Core read contracts used by the isolated lab smoke read.
// The lab SNMP device is registered as poc-sim-d01 and polled for ifOperStatus ifIndex 1.
// This fixture is a contract mock. It is not a captured live response body.
const tenantId = '018f0e0a-0000-7000-8000-000000000001';
const entityId = '018f0e0a-0000-7000-8000-0000000000d1';
const from = '2026-12-29T06:00:00Z';
const to = '2026-12-29T07:00:00Z';
const metricId = '.1.3.6.1.2.1.2.2.1.8.1';

const json = (body, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

const page = (items) => ({
  items,
  page: 1,
  limit: 50,
  total: items.length,
  hasMore: false,
});

test('lab chart reads follow tenant, device, interface, and ifOperStatus responses', async () => {
  const seen = [];
  const fetcher = async (path) => {
    const url = String(path);
    seen.push(url);
    if (url.startsWith('/api/v1/tenants?')) {
      return json(page([{ tenantId, name: 'default', mode: 'SINGLE', status: 'ACTIVE', timezone: 'UTC' }]));
    }
    if (url.startsWith(`/api/v1/tenants/${tenantId}/entities?`)) {
      return json(page([
        {
          entityId,
          tenantId,
          entityType: 'NETWORK_DEVICE',
          displayName: 'poc-sim-d01',
          lifecycleState: 'ACTIVE',
          criticality: null,
          lastSeenAt: null,
        },
        {
          entityId: '018f0e0a-0000-7000-8000-0000000000d2',
          tenantId,
          entityType: 'HOST',
          displayName: 'poc-icmp-d10',
          lifecycleState: 'ACTIVE',
          criticality: null,
          lastSeenAt: null,
        },
      ]));
    }
    if (url.includes(`/entities/${entityId}/interfaces?`)) {
      return json({
        tenantId,
        entityId,
        from,
        to,
        limit: 500,
        returned: 1,
        truncated: false,
        identityKind: 'STORED_TELEMETRY_OBSERVATION',
        observationState: 'OBSERVED',
        items: [
          {
            source: 'SNMP',
            ifIndex: 1,
            interfaceName: null,
            lastObservedAt: '2026-12-29T06:40:00Z',
            metrics: [{ metricId, valueKind: 'NUMERIC' }],
          },
        ],
      });
    }
    if (url.includes(`/entities/${entityId}/metric-observations?`)) {
      const params = new URL(url, 'https://example.invalid').searchParams;
      assert.equal(params.get('metricId'), metricId);
      assert.equal(params.get('valueKind'), 'NUMERIC');
      return json({
        tenantId,
        entityId,
        metricId,
        valueKind: 'NUMERIC',
        from,
        to,
        limit: 500,
        returned: 2,
        truncated: false,
        observationState: 'OK',
        freshness: 'FRESH',
        qualityNote: null,
        provenance: {
          sourceView: 'platform.metric_numeric',
          ordering: 'ts DESC',
          provenanceClass: 'clickhouse-canonical-final-view',
        },
        observations: [
          {
            timestamp: '2026-12-29T06:30:00Z',
            value: 1,
            quality: 1,
            flags: 0,
            sensorId: 'sensor-net-01',
            sequenceId: '1',
            sourceProtocol: 'snmp',
          },
          {
            timestamp: '2026-12-29T06:40:00Z',
            value: 1,
            quality: 1,
            flags: 0,
            sensorId: 'sensor-net-01',
            sequenceId: '2',
            sourceProtocol: 'snmp',
          },
        ],
      });
    }
    return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
  };

  const tenants = await loadTenants(new AbortController().signal, fetcher);
  assert.equal(tenants.ok, true);
  assert.equal(tenants.value.items[0].tenantId, tenantId);

  const devices = await loadDevices(tenantId, new AbortController().signal, fetcher);
  assert.equal(devices.ok, true);
  assert.equal(devices.value.items[0].displayName, 'poc-sim-d01');

  const inventory = await loadInterfaceInventory(
    tenantId,
    entityId,
    from,
    to,
    new AbortController().signal,
    fetcher,
  );
  assert.equal(inventory.ok, true);
  assert.equal(inventory.value.items[0].ifIndex, 1);
  assert.equal(inventory.value.items[0].metrics[0].metricId, metricId);

  const series = await loadInterfaceSeries(
    tenantId,
    entityId,
    inventory.value.items[0],
    inventory.value.items[0].metrics[0],
    inventory.value,
    new AbortController().signal,
    fetcher,
  );
  assert.equal(series.ok, true);
  assert.deepEqual(series.value.points.map((point) => point.value), ['1', '1']);
  assert.equal(series.value.observationState, 'OK');
  assert.equal(seen.length, 4);
});

test('an unauthenticated lab interface read is not an empty interface list', async () => {
  const result = await loadInterfaceInventory(
    tenantId,
    entityId,
    from,
    to,
    new AbortController().signal,
    async () => json({ code: 'UNAUTHENTICATED' }, 401),
  );
  assert.equal(result.ok, false);
  assert.equal(result.kind, 'unauthorized');
});

test('ifOperStatus chart parser accepts Core value and rejects a numericValue field', () => {
  const inventory = parseInterfaceInventory({
    tenantId,
    entityId,
    from,
    to,
    truncated: false,
    identityKind: 'STORED_TELEMETRY_OBSERVATION',
    items: [{
      source: 'SNMP',
      ifIndex: 1,
      interfaceName: null,
      lastObservedAt: '2026-12-29T06:40:00Z',
      metrics: [{ metricId, valueKind: 'NUMERIC' }],
    }],
  }, tenantId, entityId);
  assert.ok(inventory);
  const item = inventory.items[0];
  const metric = item.metrics[0];
  const accepted = parseInterfaceSeries({
    tenantId,
    entityId,
    metricId,
    valueKind: 'NUMERIC',
    observationState: 'OK',
    freshness: 'FRESH',
    truncated: false,
    observations: [{ timestamp: '2026-12-29T06:40:00Z', value: 1, quality: 1, sensorId: 'sensor-net-01' }],
  }, item, metric, tenantId, entityId);
  assert.equal(accepted?.points[0].value, '1');
  assert.equal(parseInterfaceSeries({
    tenantId,
    entityId,
    metricId,
    valueKind: 'NUMERIC',
    observationState: 'OK',
    freshness: 'FRESH',
    truncated: false,
    observations: [{ timestamp: '2026-12-29T06:40:00Z', numericValue: 1, quality: 1 }],
  }, item, metric, tenantId, entityId), null);
});
