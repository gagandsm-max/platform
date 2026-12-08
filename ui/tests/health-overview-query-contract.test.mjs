/**
 * UI-009/UI-029 DAF-HLT path helpers and fail-closed probe semantics.
 * H9: exclusive site_id | group_id | service_id; never emits region_id.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  applyHealthQueryScopeToSearchParams,
  healthGridPath,
  healthSummaryPath,
  parseHealthQueryScope,
  pathnameWithHealthQueryScope,
  probeHealthQueryReadiness,
  stripHealthQueryScopeParams,
} from '../.test-dist/platform/health-overview-query-contract.js';

const tenant = '018f0e0a-0000-7000-8000-0000000000a1';
const SITE = '018f0e0a-0000-7000-8000-0000000000b1';
const SERVICE = '018f0e0a-0000-7000-8000-0000000000c1';
const GROUP = '018f0e0a-0000-7000-8000-0000000000d1';

test('health query contract uses tenant-scoped Platform_17 paths', () => {
  assert.equal(healthSummaryPath(tenant), `/api/v1/tenants/${tenant}/query/health:summary`);
  assert.equal(
    healthGridPath(tenant, 'network', 50),
    `/api/v1/tenants/${tenant}/query/health:grid?domain=network&limit=50`,
  );
});

test('H9 service_id and site_id scopes append exclusive query params', () => {
  assert.equal(
    healthSummaryPath(tenant, { kind: 'service', serviceId: SERVICE }),
    `/api/v1/tenants/${tenant}/query/health:summary?service_id=${SERVICE}`,
  );
  assert.equal(
    healthGridPath(tenant, 'infra', 25, { kind: 'site', siteId: SITE }),
    `/api/v1/tenants/${tenant}/query/health:grid?domain=infra&limit=25&site_id=${SITE}`,
  );
  assert.equal(
    healthGridPath(tenant, 'network', 10, { kind: 'group', groupId: GROUP }),
    `/api/v1/tenants/${tenant}/query/health:grid?domain=network&limit=10&group_id=${GROUP}`,
  );
  assert.throws(() => healthSummaryPath(tenant, { kind: 'service', serviceId: 'not-a-uuid' }));
  assert.doesNotMatch(healthSummaryPath(tenant, { kind: 'service', serviceId: SERVICE }), /region_id/);
});

test('missing Core health APIs fail closed as not-implemented', async () => {
  const readiness = await probeHealthQueryReadiness(
    async () => new Response(JSON.stringify({ code: 'RESOURCE_NOT_FOUND' }), { status: 404 }),
    tenant,
  );
  assert.equal(readiness.status, 'not-implemented');
});

test('unauthorized health probe does not fabricate aggregates', async () => {
  const readiness = await probeHealthQueryReadiness(
    async () => new Response(JSON.stringify({ code: 'AUTH_REQUIRED' }), { status: 401 }),
    tenant,
  );
  assert.equal(readiness.status, 'unauthorized');
});

test('pathnameWithHealthQueryScope preserves unrelated params and never emits region_id', () => {
  const href = pathnameWithHealthQueryScope(
    '/network-health-overview',
    { kind: 'site', siteId: SITE },
    '?tab=Summary&site_id=old',
  );
  assert.equal(href, `/network-health-overview?tab=Summary&site_id=${SITE}`);
  assert.doesNotMatch(href, /region_id/);

  const params = new URLSearchParams('group_id=x&foo=1');
  stripHealthQueryScopeParams(params);
  applyHealthQueryScopeToSearchParams(params, { kind: 'tenant' });
  assert.equal(params.toString(), 'foo=1');
});

test('parseHealthQueryScope is exclusive and rejects region_id', () => {
  assert.deepEqual(parseHealthQueryScope({}), { kind: 'tenant' });
  assert.deepEqual(parseHealthQueryScope({ site_id: SITE }), { kind: 'site', siteId: SITE });
  assert.deepEqual(parseHealthQueryScope({ service_id: SERVICE }), { kind: 'service', serviceId: SERVICE });
  assert.throws(() => parseHealthQueryScope({ region_id: SITE }));
  assert.throws(() => parseHealthQueryScope({ site_id: SITE, service_id: SERVICE }));
});
