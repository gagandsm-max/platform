/**
 * Immutable monitoring-profile browser contract (Codex cfa7).
 */
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  getMonitoringProfileVersion,
  monitoringProfileVersionPath,
  parseMonitoringProfileSnapshot,
  publishMonitoringProfileVersion,
} from '../.test-dist/platform/monitoring-profile-client.js';

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const PROFILE = '018f0e0a-0000-7000-8000-0000000000b2';

const snapshotBody = {
  tenantId: TENANT,
  profileId: PROFILE,
  version: 2,
  digest: 'sha256:abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789',
  definition: {
    maximumPreflightAgeMs: 30_000,
    monitors: [
      {
        monitorDefinitionId: 'mon-icmp-1',
        protocol: 'ICMP',
        cadenceMs: 60_000,
        schedulingClass: 'NETWORK',
        executionClass: 'NETWORK_POLL',
        freshnessMs: 120_000,
        phaseVersion: 1,
        executionTimeoutMs: 5_000,
        snmp: null,
        icmp: { ipVersion: 4, samples: 3, timeoutMs: 1_000 },
      },
    ],
    demand: {
      coreResourceId: 'core-vol-a',
      coreBytes: 1024,
      sensorStorageResourceId: 'sensor-spool',
      sensorBytes: 2048,
      sensorUnits: '1.5',
      costModelVersion: 'cost.v1',
      uncertaintyMultiplier: '1.20',
    },
  },
};

test('monitoringProfileVersionPath encodes exact version', () => {
  assert.equal(
    monitoringProfileVersionPath(TENANT, PROFILE, 2),
    `/api/v1/tenants/${TENANT}/monitoring-profiles/${PROFILE}/versions/2`,
  );
  assert.throws(() => monitoringProfileVersionPath(TENANT, PROFILE, 0));
});

test('parseMonitoringProfileSnapshot rejects cross-tenant or version drift', () => {
  const parsed = parseMonitoringProfileSnapshot(snapshotBody, TENANT, PROFILE, 2, '"digest"');
  assert.equal(parsed.version, 2);
  assert.equal(parsed.monitors.length, 1);
  assert.equal(parsed.demand.costModelVersion, 'cost.v1');
  assert.throws(() => parseMonitoringProfileSnapshot(snapshotBody, TENANT, PROFILE, 3, null));
  assert.throws(() => parseMonitoringProfileSnapshot(
    { ...snapshotBody, tenantId: '99999999-9999-4999-8999-999999999999' },
    TENANT,
    PROFILE,
    2,
    null,
  ));
});

test('getMonitoringProfileVersion GETs allowlisted path and never calls Sensor observation', async () => {
  const calls = [];
  const session = {
    transport: async (path, init) => {
      calls.push({ path, method: init?.method ?? 'GET' });
      return new Response(JSON.stringify(snapshotBody), {
        status: 200,
        headers: { 'content-type': 'application/json', ETag: '"sha256:abc"', 'cache-control': 'no-store' },
      });
    },
  };
  const result = await getMonitoringProfileVersion(session, TENANT, PROFILE, 2);
  assert.equal(result.kind, 'ok');
  assert.equal(result.profile.digest.startsWith('sha256:'), true);
  assert.equal(calls.length, 1);
  assert.match(calls[0].path, /monitoring-profiles/);
  assert.doesNotMatch(calls[0].path, /resource-observation|sensor\/provisioning/);
});

test('publishMonitoringProfileVersion sends If-None-Match star for immutable create', async () => {
  let headers = null;
  const session = {
    transport: async (_path, init) => {
      headers = init?.headers ?? {};
      return new Response(JSON.stringify(snapshotBody), {
        status: 200,
        headers: { 'content-type': 'application/json', ETag: '"sha256:abc"', 'cache-control': 'no-store' },
      });
    },
  };
  const result = await publishMonitoringProfileVersion(
    session,
    TENANT,
    PROFILE,
    2,
    snapshotBody.definition,
    'publish for activation tests',
  );
  assert.equal(result.kind, 'ok');
  assert.equal(headers['If-None-Match'] ?? headers['if-none-match'], '*');
});
