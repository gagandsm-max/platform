/**
 * Management-endpoint client against EntityManagementEndpointController /
 * EntityManagementEndpointDtos.ManagementEndpointResponse (Codex Core).
 * Never invents addresses; 404 on /primary is not-found (missing or not browser-exposed).
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import * as client from '../.test-dist/platform/management-endpoint-client.js';

const {
  MANAGEMENT_ENDPOINT_ADDRESS_TYPES,
  MANAGEMENT_ENDPOINT_SOURCES,
  MANAGEMENT_ENDPOINT_STATES,
  getPrimaryManagementEndpoint,
  listManagementEndpoints,
  managementEndpointPrimaryPath,
  managementEndpointsPath,
  parseManagementEndpoint,
  primaryAssignmentTarget,
} = client;

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const OTHER = '018f0e0a-0000-7000-8000-0000000000e2';
const ENDPOINT = '018f0e0a-0000-7000-8000-0000000000f9';

const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status,
  headers: { 'content-type': 'application/json' },
});

function recorder(handler) {
  const calls = [];
  return {
    calls,
    session: {
      evidenceClass: 'CONTROLLED_FIXTURE',
      transport: async (path, init) => {
        calls.push({ path, init });
        return handler(path, init);
      },
    },
  };
}

const dto = (o = {}) => ({
  endpointId: ENDPOINT,
  tenantId: TENANT,
  entityId: ENTITY,
  addressType: 'IPV4',
  address: '192.0.2.10',
  state: 'ACTIVE',
  source: 'MANUAL',
  primary: true,
  createdBy: 'actor',
  createdAt: '2026-12-07T08:00:00Z',
  updatedBy: 'actor',
  updatedAt: '2026-12-07T08:00:00Z',
  ...o,
});

test('PATH helpers encode tenant and entity under /management-endpoints', () => {
  assert.equal(
    managementEndpointsPath(TENANT, ENTITY),
    `/api/v1/tenants/${TENANT}/entities/${ENTITY}/management-endpoints`,
  );
  assert.equal(
    managementEndpointPrimaryPath(TENANT, ENTITY),
    `/api/v1/tenants/${TENANT}/entities/${ENTITY}/management-endpoints/primary`,
  );
  assert.throws(() => managementEndpointsPath('not-a-uuid', ENTITY));
  assert.throws(() => managementEndpointPrimaryPath(TENANT, 'bad'));
});

test('parse rejects mismatched tenant/entity, blank address and unknown enums', () => {
  assert.throws(() => parseManagementEndpoint(dto({ tenantId: OTHER }), TENANT, ENTITY));
  assert.throws(() => parseManagementEndpoint(dto({ entityId: OTHER }), TENANT, ENTITY));
  assert.throws(() => parseManagementEndpoint(dto({ address: '   ' }), TENANT, ENTITY));
  assert.throws(() => parseManagementEndpoint(dto({ addressType: 'MAC' }), TENANT, ENTITY));
  assert.throws(() => parseManagementEndpoint(dto({ state: 'DOWN' }), TENANT, ENTITY));
  assert.throws(() => parseManagementEndpoint(dto({ source: 'IMPORT' }), TENANT, ENTITY));
  assert.deepEqual([...MANAGEMENT_ENDPOINT_ADDRESS_TYPES], ['IPV4', 'IPV6', 'FQDN']);
  assert.deepEqual([...MANAGEMENT_ENDPOINT_STATES], ['ACTIVE', 'INACTIVE']);
  assert.deepEqual([...MANAGEMENT_ENDPOINT_SOURCES], ['MANUAL', 'DISCOVERY', 'PROVISIONING']);
});

test('primaryAssignmentTarget autofills only ACTIVE primary with a recorded address', () => {
  assert.deepEqual(primaryAssignmentTarget(parseManagementEndpoint(dto(), TENANT, ENTITY)), {
    kind: 'ready', address: '192.0.2.10', addressType: 'IPV4', ipVersion: '4',
  });
  assert.deepEqual(
    primaryAssignmentTarget(parseManagementEndpoint(dto({ addressType: 'IPV6', address: '2001:db8::1' }), TENANT, ENTITY)),
    { kind: 'ready', address: '2001:db8::1', addressType: 'IPV6', ipVersion: '6' },
  );
  assert.deepEqual(
    primaryAssignmentTarget(parseManagementEndpoint(dto({ addressType: 'FQDN', address: 'edge.example.test' }), TENANT, ENTITY)),
    { kind: 'ready', address: 'edge.example.test', addressType: 'FQDN', ipVersion: null },
  );
  assert.equal(primaryAssignmentTarget(parseManagementEndpoint(dto({ state: 'INACTIVE' }), TENANT, ENTITY)).kind, 'unavailable');
  assert.equal(primaryAssignmentTarget(parseManagementEndpoint(dto({ primary: false }), TENANT, ENTITY)).kind, 'unavailable');
  assert.equal(primaryAssignmentTarget(null).kind, 'unavailable');
});

test('getPrimaryManagementEndpoint returns ok for ACTIVE primary and never invents on 404', async () => {
  const { session, calls } = recorder(() => json(dto()));
  const ok = await getPrimaryManagementEndpoint(session, TENANT, ENTITY);
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.endpoint.address, '192.0.2.10');
  assert.equal(calls[0].path, managementEndpointPrimaryPath(TENANT, ENTITY));
  assert.equal(calls[0].init.method, 'GET');

  const missing = recorder(() => json({ code: 'RESOURCE_NOT_FOUND', message: 'Resource not found' }, 404));
  const notFound = await getPrimaryManagementEndpoint(missing.session, TENANT, ENTITY);
  assert.equal(notFound.kind, 'not-found');
  assert.equal(notFound.failure.kind, 'not-found');
  assert.equal(primaryAssignmentTarget(null).kind, 'unavailable');

  const empty = recorder(() => new Response(null, { status: 404 }));
  const bare = await getPrimaryManagementEndpoint(empty.session, TENANT, ENTITY);
  assert.equal(bare.kind, 'not-found');
});

test('listManagementEndpoints parses arrays and maps transport failures as unavailable', async () => {
  const { session } = recorder(() => json([dto(), dto({
    endpointId: '018f0e0a-0000-7000-8000-0000000000fa',
    address: '192.0.2.11',
    primary: false,
    state: 'INACTIVE',
  })]));
  const listed = await listManagementEndpoints(session, TENANT, ENTITY);
  assert.equal(listed.kind, 'ok');
  assert.equal(listed.endpoints.length, 2);
  assert.equal(listed.endpoints[1].primary, false);

  const boom = recorder(async () => { throw new TypeError('network down'); });
  const failed = await listManagementEndpoints(boom.session, TENANT, ENTITY);
  assert.equal(failed.kind, 'unavailable');
  assert.equal(failed.code, 'TRANSPORT_FAILED');
});

test('invalid tenant/entity never calls transport and never invents an address', async () => {
  const { session, calls } = recorder(() => json(dto()));
  const bad = await getPrimaryManagementEndpoint(session, 'tenant', ENTITY);
  assert.equal(bad.kind, 'invalid-input');
  assert.equal(calls.length, 0);
});
