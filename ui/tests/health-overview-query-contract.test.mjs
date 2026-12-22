/**
 * UI-009/UI-029 DAF-HLT path helpers and fail-closed probe semantics.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  healthGridPath,
  healthSummaryPath,
  probeHealthQueryReadiness,
} from '../.test-dist/platform/health-overview-query-contract.js';

test('health query contract uses tenant-scoped Platform_17 paths', () => {
  const tenant = '018f0e0a-0000-7000-8000-0000000000a1';
  assert.equal(healthSummaryPath(tenant), `/api/v1/tenants/${tenant}/query/health:summary`);
  assert.equal(
    healthGridPath(tenant, 'network', 50),
    `/api/v1/tenants/${tenant}/query/health:grid?domain=network&limit=50`,
  );
});

test('missing Core health APIs fail closed as not-implemented', async () => {
  const readiness = await probeHealthQueryReadiness(
    async () => new Response(JSON.stringify({ code: 'RESOURCE_NOT_FOUND' }), { status: 404 }),
    '018f0e0a-0000-7000-8000-0000000000a1',
  );
  assert.equal(readiness.status, 'not-implemented');
});

test('unauthorized health probe does not fabricate aggregates', async () => {
  const readiness = await probeHealthQueryReadiness(
    async () => new Response(JSON.stringify({ code: 'AUTH_REQUIRED' }), { status: 401 }),
    '018f0e0a-0000-7000-8000-0000000000a1',
  );
  assert.equal(readiness.status, 'unauthorized');
});
