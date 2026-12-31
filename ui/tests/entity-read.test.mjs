import test from 'node:test';
import assert from 'node:assert/strict';
import {
  classifyStatus,
  deviceListPath,
  loadDevices,
  loadTenants,
  parseEntityPage,
  parseTenantPage,
  tenantOptionLabel,
} from '../.test-dist/platform/entity-read.js';

const tenantId = '11111111-1111-4111-8111-111111111111';
const entityId = '22222222-2222-4222-8222-222222222222';

test('entity page parser accepts the Core list contract and rejects a broken row', () => {
  const page = parseEntityPage({
    items: [{
      entityId,
      displayName: 'edge-switch',
      entityType: 'network-device',
      lifecycleState: 'ACTIVE',
      criticality: 'high',
      lastSeenAt: '2026-12-27T00:00:00Z',
    }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  });
  assert.equal(page?.items[0].displayName, 'edge-switch');
  assert.equal(parseEntityPage({ items: [{ displayName: 'missing-id' }], page: 1, limit: 50, total: 1, hasMore: false }), null);
});

test('tenant page parser requires tenant id and name', () => {
  const page = parseTenantPage({
    items: [{ tenantId, name: 'pilot' }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  });
  assert.equal(page?.items[0].name, 'pilot');
  assert.equal(parseTenantPage({ items: [{ name: 'pilot' }], page: 1, limit: 50, total: 1, hasMore: false }), null);
});

test('401 and 404 are not treated as an empty device list', async () => {
  assert.equal(classifyStatus(401), 'unauthorized');
  assert.equal(classifyStatus(404), 'not-found');
  const unauthorized = await loadDevices(tenantId, new AbortController().signal, async () => new Response('', { status: 401 }));
  assert.equal(unauthorized.ok, false);
  if (!unauthorized.ok) assert.equal(unauthorized.kind, 'unauthorized');
});

test('device read calls the tenant entity list and keeps returned rows', async () => {
  const seen = [];
  const result = await loadDevices(tenantId, new AbortController().signal, async (path) => {
    seen.push(String(path));
    return new Response(JSON.stringify({
      items: [{
        entityId,
        displayName: 'edge-switch',
        entityType: 'network-device',
        lifecycleState: 'ACTIVE',
        criticality: 'high',
        lastSeenAt: null,
      }],
      page: 1,
      limit: 50,
      total: 1,
      hasMore: false,
    }), { status: 200, headers: { 'Content-Type': 'application/json' } });
  });
  assert.equal(seen[0], `/api/v1/tenants/${tenantId}/entities?page=1&limit=50`);
  assert.equal(deviceListPath(tenantId, 2), `/api/v1/tenants/${tenantId}/entities?page=2&limit=50`);
  assert.equal(result.ok, true);
  if (result.ok) assert.equal(result.value.items[0].displayName, 'edge-switch');
});

test('device read requests the selected entity page', async () => {
  const seen = [];
  const result = await loadDevices(tenantId, new AbortController().signal, async (path) => {
    seen.push(String(path));
    return new Response(JSON.stringify({
      items: [],
      page: 2,
      limit: 50,
      total: 51,
      hasMore: false,
    }), { status: 200, headers: { 'Content-Type': 'application/json' } });
  }, 2);
  assert.equal(seen[0], `/api/v1/tenants/${tenantId}/entities?page=2&limit=50`);
  assert.equal(result.ok, true);
  if (result.ok) assert.equal(result.value.page, 2);
});

test('a missing tenant-list route is unavailable, not an empty estate', async () => {
  const result = await loadTenants(new AbortController().signal, async () => new Response('', { status: 404 }));
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.kind, 'unavailable');
});

test('a body read failure after headers is unavailable, not an unhandled rejection', async () => {
  const result = await loadDevices(tenantId, new AbortController().signal, async () => ({
    status: 200,
    headers: { get: (name) => (name.toLowerCase() === 'content-type' ? 'application/json' : null) },
    text: async () => {
      throw new Error('body dropped');
    },
  }));
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.kind, 'unavailable');
});

test('an abort while the body is read stays an unavailable cancellation', async () => {
  const controller = new AbortController();
  const result = await loadDevices(tenantId, controller.signal, async () => ({
    status: 200,
    headers: { get: (name) => (name.toLowerCase() === 'content-type' ? 'application/json' : null) },
    text: async () => {
      controller.abort();
      const error = new Error('aborted');
      error.name = 'AbortError';
      throw error;
    },
  }));
  assert.equal(result.ok, false);
  if (!result.ok) {
    assert.equal(result.kind, 'unavailable');
    assert.match(result.message, /cancelled/);
  }
});

test('duplicate tenant names include a short tenant id', () => {
  const tenants = [
    { tenantId, name: 'pilot' },
    { tenantId: '33333333-3333-4333-8333-333333333333', name: 'pilot' },
    { tenantId: '44444444-4444-4444-8444-444444444444', name: 'other' },
  ];
  assert.equal(tenantOptionLabel(tenants, tenants[0]), 'pilot (11111111)');
  assert.equal(tenantOptionLabel(tenants, tenants[2]), 'other');
});

test('a non-JSON success body is unavailable, not an empty device list', async () => {
  const result = await loadDevices(tenantId, new AbortController().signal, async () =>
    new Response('<html></html>', { status: 200, headers: { 'Content-Type': 'text/html' } }));
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.kind, 'unavailable');
});
