/**
 * Sensor inventory + execution-admission clients against Codex 62e93ac DTO shapes.
 */
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  listSensors,
  listSensorsQuery,
  selectableSensors,
  sensorLabel,
  sensorsPath,
} from '../.test-dist/platform/sensor-inventory-client.js';
import {
  executionAdmissionPath,
  getExecutionAdmission,
} from '../.test-dist/platform/execution-admission-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const SITE = '018f0e0a-0000-7000-8000-0000000000b1';

const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status,
  headers: { 'Content-Type': 'application/json', ETag: '"1"' },
});

const sessionOf = (handler) => ({
  evidenceClass: 'CONTROLLED_FIXTURE',
  transport: async (path, init) => handler(path, init || {}),
});

test('sensors path and query match SensorInventoryController bounds', () => {
  assert.equal(sensorsPath(T), `/api/v1/tenants/${T}/sensors`);
  assert.equal(listSensorsQuery(1, 50), 'page=1&limit=50');
  assert.throws(() => listSensorsQuery(0, 50));
  assert.throws(() => listSensorsQuery(1, 201));
});

test('listSensors parses PageResult and rejects cross-tenant rows', async () => {
  const session = sessionOf((path) => {
    assert.match(path, new RegExp(`/sensors\\?page=1&limit=50$`));
    return json({
      items: [{
        sensorId: 'fixture-sensor-1',
        tenantId: T,
        siteId: SITE,
        role: 'NETWORK',
        status: 'ACTIVE',
        capabilityState: 'NOT_REPORTED',
      }],
      page: 1,
      limit: 50,
      total: 1,
      hasMore: false,
    });
  });
  const result = await listSensors(session, T, { page: 1, limit: 50 });
  assert.equal(result.kind, 'ok');
  assert.equal(result.page.items[0].sensorId, 'fixture-sensor-1');
  assert.equal(result.page.items[0].capabilityState, 'NOT_REPORTED');
  assert.equal(selectableSensors(result.page.items).length, 1);
  assert.match(sensorLabel(result.page.items[0]), /NETWORK/);

  const bad = sessionOf(() => json({
    items: [{
      sensorId: 'fixture-sensor-1',
      tenantId: '018f0e0a-0000-7000-8000-0000000000ff',
      siteId: null,
      role: 'NETWORK',
      status: 'ACTIVE',
      capabilityState: 'NOT_REPORTED',
    }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  }));
  const rejected = await listSensors(bad, T, { page: 1, limit: 50 });
  assert.equal(rejected.kind, 'invalid-response');
});

test('selectableSensors keeps only ACTIVE rows and never invents', () => {
  const rows = selectableSensors([
    { sensorId: 'a', tenantId: T, siteId: null, role: 'NETWORK', status: 'ACTIVE', capabilityState: 'NOT_REPORTED' },
    { sensorId: 'b', tenantId: T, siteId: null, role: 'NETWORK', status: 'DISABLED', capabilityState: 'NOT_REPORTED' },
    { sensorId: 'c', tenantId: T, siteId: null, role: 'NETWORK', status: 'REVOKED', capabilityState: 'NOT_REPORTED' },
  ]);
  assert.deepEqual(rows.map((r) => r.sensorId), ['a']);
});

test('execution admission path and false-authorized contract', async () => {
  assert.equal(
    executionAdmissionPath(T, 'fixture-sensor-1'),
    `/api/v1/tenants/${T}/sensors/fixture-sensor-1/recurring-assignments/execution-admission`,
  );
  const session = sessionOf((path) => {
    assert.match(path, /execution-admission$/);
    return json({
      state: 'CORE_LEASE_REQUIRED',
      provider: 'POSTGRESQL',
      unexpiredLeaseRecords: 2,
      unresolvedPriorExecutionCustody: 1,
      executionAdmissionAuthorized: false,
    });
  });
  const result = await getExecutionAdmission(session, T, 'fixture-sensor-1');
  assert.equal(result.kind, 'ok');
  assert.equal(result.admission.executionAdmissionAuthorized, false);
  assert.equal(result.admission.unexpiredLeaseRecords, 2);

  const lie = sessionOf(() => json({
    state: 'CORE_LEASE_REQUIRED',
    provider: 'POSTGRESQL',
    unexpiredLeaseRecords: 0,
    unresolvedPriorExecutionCustody: 0,
    executionAdmissionAuthorized: true,
  }));
  const rejected = await getExecutionAdmission(lie, T, 'fixture-sensor-1');
  assert.equal(rejected.kind, 'invalid-response');
});
