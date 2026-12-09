/**
 * Sensor inventory + execution-admission clients against Codex d94ccb9f DTO shapes
 * (additive fields compatible with omitted 62e93ac payloads).
 */
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  getSensor,
  listSensors,
  listSensorsQuery,
  selectableSensors,
  sensorDetailPath,
  preferSensorsWithCapability,
  sensorLabel,
  sensorSupportsCapability,
  sensorSupportsProtocol,
  sensorsPath,
} from '../.test-dist/platform/sensor-inventory-client.js';
import {
  executionAdmissionPath,
  getExecutionAdmission,
} from '../.test-dist/platform/execution-admission-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const SITE = '018f0e0a-0000-7000-8000-0000000000b1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000c1';
const LEASE = '018f0e0a-0000-7000-8000-0000000000d1';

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
  assert.equal(sensorDetailPath(T, 'fixture-sensor-1'), `/api/v1/tenants/${T}/sensors/fixture-sensor-1`);
  assert.equal(listSensorsQuery(1, 50), 'page=1&limit=50');
  assert.throws(() => listSensorsQuery(0, 50));
  assert.throws(() => listSensorsQuery(1, 201));
});

test('listSensors parses additive roleCapabilities and rejects verified=true', async () => {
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
        roleCapabilities: ['DISCOVERY', 'ICMP', 'SNMP'],
        executionCapabilityVerified: false,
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
  assert.deepEqual(result.page.items[0].roleCapabilities, ['DISCOVERY', 'ICMP', 'SNMP']);
  assert.equal(result.page.items[0].executionCapabilityVerified, false);
  assert.equal(sensorSupportsProtocol(result.page.items[0], 'ICMP'), true);
  assert.equal(sensorSupportsProtocol(result.page.items[0], 'SNMP'), true);
  assert.equal(selectableSensors(result.page.items).length, 1);
  assert.match(sensorLabel(result.page.items[0]), /ICMP/);

  const legacy = sessionOf(() => json({
    items: [{
      sensorId: 'fixture-sensor-1',
      tenantId: T,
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
  const legacyResult = await listSensors(legacy, T, { page: 1, limit: 50 });
  assert.equal(legacyResult.kind, 'ok');
  assert.deepEqual(legacyResult.page.items[0].roleCapabilities, []);
  assert.equal(legacyResult.page.items[0].executionCapabilityVerified, false);
  assert.equal(sensorSupportsProtocol(legacyResult.page.items[0], 'ICMP'), null);

  const bad = sessionOf(() => json({
    items: [{
      sensorId: 'fixture-sensor-1',
      tenantId: '018f0e0a-0000-7000-8000-0000000000ff',
      siteId: null,
      role: 'NETWORK',
      status: 'ACTIVE',
      capabilityState: 'NOT_REPORTED',
      roleCapabilities: [],
      executionCapabilityVerified: false,
    }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  }));
  const rejected = await listSensors(bad, T, { page: 1, limit: 50 });
  assert.equal(rejected.kind, 'invalid-response');

  const verifiedLie = sessionOf(() => json({
    items: [{
      sensorId: 'fixture-sensor-1',
      tenantId: T,
      siteId: null,
      role: 'NETWORK',
      status: 'ACTIVE',
      capabilityState: 'NOT_REPORTED',
      roleCapabilities: ['ICMP'],
      executionCapabilityVerified: true,
    }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  }));
  const verifiedRejected = await listSensors(verifiedLie, T, { page: 1, limit: 50 });
  assert.equal(verifiedRejected.kind, 'invalid-response');
});

test('getSensor reads tenant-filtered detail', async () => {
  const session = sessionOf((path) => {
    assert.equal(path, `/api/v1/tenants/${T}/sensors/fixture-sensor-1`);
    return json({
      sensorId: 'fixture-sensor-1',
      tenantId: T,
      siteId: SITE,
      role: 'INFRASTRUCTURE',
      status: 'ACTIVE',
      capabilityState: 'NOT_REPORTED',
      roleCapabilities: ['SSH', 'WINRM'],
      executionCapabilityVerified: false,
    });
  });
  const result = await getSensor(session, T, 'fixture-sensor-1');
  assert.equal(result.kind, 'ok');
  assert.equal(result.sensor.role, 'INFRASTRUCTURE');
  assert.equal(sensorSupportsProtocol(result.sensor, 'ICMP'), false);
  assert.equal(sensorSupportsProtocol(result.sensor, 'SNMP'), false);
});

test('selectableSensors keeps only ACTIVE rows and never invents', () => {
  const rows = selectableSensors([
    { sensorId: 'a', tenantId: T, siteId: null, role: 'NETWORK', status: 'ACTIVE', capabilityState: 'NOT_REPORTED', roleCapabilities: ['ICMP'], executionCapabilityVerified: false },
    { sensorId: 'b', tenantId: T, siteId: null, role: 'NETWORK', status: 'DISABLED', capabilityState: 'NOT_REPORTED', roleCapabilities: ['ICMP'], executionCapabilityVerified: false },
    { sensorId: 'c', tenantId: T, siteId: null, role: 'NETWORK', status: 'REVOKED', capabilityState: 'NOT_REPORTED', roleCapabilities: ['ICMP'], executionCapabilityVerified: false },
  ]);
  assert.deepEqual(rows.map((r) => r.sensorId), ['a']);
});

test('preferSensorsWithCapability ranks DISCOVERY-capable Sensors first without inventing', () => {
  const infra = {
    sensorId: 'infra-1', tenantId: T, siteId: null, role: 'INFRASTRUCTURE', status: 'ACTIVE',
    capabilityState: 'NOT_REPORTED', roleCapabilities: ['SSH', 'WINRM'], executionCapabilityVerified: false,
  };
  const network = {
    sensorId: 'net-1', tenantId: T, siteId: null, role: 'NETWORK', status: 'ACTIVE',
    capabilityState: 'NOT_REPORTED', roleCapabilities: ['DISCOVERY', 'ICMP', 'SNMP'], executionCapabilityVerified: false,
  };
  const ranked = preferSensorsWithCapability([infra, network], 'DISCOVERY');
  assert.deepEqual(ranked.map((r) => r.sensorId), ['net-1', 'infra-1']);
  assert.equal(sensorSupportsCapability(network, 'DISCOVERY'), true);
  assert.equal(sensorSupportsCapability(infra, 'DISCOVERY'), false);
  const unknown = preferSensorsWithCapability([
    { ...infra, roleCapabilities: [] },
    { ...network, roleCapabilities: [] },
  ], 'DISCOVERY');
  assert.deepEqual(unknown.map((r) => r.sensorId), ['infra-1', 'net-1']);
});

test('execution admission path and additive custody observations', async () => {
  assert.equal(
    executionAdmissionPath(T, 'fixture-sensor-1'),
    `/api/v1/tenants/${T}/sensors/fixture-sensor-1/recurring-assignments/execution-admission`,
  );
  const session = sessionOf((path) => {
    assert.match(path, /execution-admission$/);
    return json({
      state: 'CORE_LEASE_REQUIRED',
      provider: 'POSTGRESQL',
      observedAt: '2026-12-08T06:50:28.740716Z',
      unexpiredLeaseRecords: 2,
      unresolvedPriorExecutionCustody: 1,
      heldLeaseRecords: [{
        leaseId: LEASE,
        entityId: ENTITY,
        monitorId: 'icmp-reachability',
        protocol: 'ICMP',
        fence: 3,
        slotDue: '2026-12-08T06:49:00Z',
        expiresAt: '2026-12-08T06:51:00Z',
        status: 'HELD',
      }],
      heldLeaseRecordsTruncated: false,
      executionOutcome: 'NOT_ESTABLISHED_BY_LEASE_RECORDS',
      executionAdmissionAuthorized: false,
    });
  });
  const result = await getExecutionAdmission(session, T, 'fixture-sensor-1');
  assert.equal(result.kind, 'ok');
  assert.equal(result.admission.executionAdmissionAuthorized, false);
  assert.equal(result.admission.unexpiredLeaseRecords, 2);
  assert.equal(result.admission.observedAt, '2026-12-08T06:50:28.740716Z');
  assert.equal(result.admission.heldLeaseRecords.length, 1);
  assert.equal(result.admission.heldLeaseRecords[0].protocol, 'ICMP');
  assert.equal(result.admission.executionOutcome, 'NOT_ESTABLISHED_BY_LEASE_RECORDS');

  const legacy = sessionOf(() => json({
    state: 'CORE_LEASE_REQUIRED',
    provider: 'POSTGRESQL',
    unexpiredLeaseRecords: 0,
    unresolvedPriorExecutionCustody: 0,
    executionAdmissionAuthorized: false,
  }));
  const legacyResult = await getExecutionAdmission(legacy, T, 'fixture-sensor-1');
  assert.equal(legacyResult.kind, 'ok');
  assert.equal(legacyResult.admission.heldLeaseRecords.length, 0);
  assert.equal(legacyResult.admission.executionOutcome, null);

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
