import assert from 'node:assert/strict';
import test from 'node:test';
import { readFileSync } from 'node:fs';

import {
  createPollDevice,
  createSnmpCredential,
  draftFromPollDevice,
  emptyPollDeviceDraft,
  emptySnmpCredentialDraft,
  setPollDeviceEnabled,
  validatePollDeviceDraft,
  validateSnmpCredentialDraft,
} from '../.test-dist/platform/device-polling.js';

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const CRED = '018f0e0a-0000-7000-8000-0000000000c1';

test('SNMP credential validation enforces write-only secrets for v1, v2c, and v3', () => {
  const missingV2c = validateSnmpCredentialDraft(emptySnmpCredentialDraft());
  assert.equal(missingV2c.ok, false);

  const validV1 = validateSnmpCredentialDraft({
    ...emptySnmpCredentialDraft(),
    displayName: 'legacy-ro',
    profileType: 'SNMP_V1',
    secret: 'v1-community-marker',
  });
  assert.equal(validV1.ok, true);
  assert.equal(validV1.value.profileType, 'SNMP_V1');
  assert.equal(validV1.value.authKind, 'COMMUNITY');

  const validV2c = validateSnmpCredentialDraft({
    ...emptySnmpCredentialDraft(),
    displayName: 'edge-ro',
    profileType: 'SNMP_V2C',
    secret: 'community-marker',
  });
  assert.equal(validV2c.ok, true);
  assert.equal(validV2c.value.profileType, 'SNMP_V2C');
  assert.equal(validV2c.value.authKind, 'COMMUNITY');

  const missingV3Priv = validateSnmpCredentialDraft({
    ...emptySnmpCredentialDraft(),
    displayName: 'core-v3',
    profileType: 'SNMP_V3',
    authKind: 'V3_AUTH_PRIV',
    username: 'netops',
    secret: 'auth-marker',
    privSecret: '',
  });
  assert.equal(missingV3Priv.ok, false);
});

test('poll device validation enforces interval, port, SNMP credential, and Sensor assignment', async () => {
  const badInterval = validatePollDeviceDraft({
    ...emptyPollDeviceDraft('sensor-net-1', CRED),
    displayName: 'r1',
    address: '192.0.2.10',
    intervalSeconds: '5',
  });
  assert.equal(badInterval.ok, false);

  const missingCred = validatePollDeviceDraft({
    ...emptyPollDeviceDraft('sensor-net-1', ''),
    displayName: 'r1',
    address: '192.0.2.10',
    protocol: 'SNMP',
  });
  assert.equal(missingCred.ok, false);

  const defaultSnmp = validatePollDeviceDraft({
    ...emptyPollDeviceDraft('sensor-net-1', CRED),
    displayName: 'r1',
    address: '192.0.2.10',
  });
  assert.equal(defaultSnmp.ok, true);
  assert.equal(defaultSnmp.value.icmpEnabled, true);

  const snmpWithoutIcmp = validatePollDeviceDraft({
    ...emptyPollDeviceDraft('sensor-net-1', CRED),
    displayName: 'r1',
    address: '192.0.2.10',
    icmpEnabled: false,
  });
  assert.equal(snmpWithoutIcmp.ok, true);
  assert.equal(snmpWithoutIcmp.value.icmpEnabled, false);

  const calls = [];
  const fakeFetch = async (url, init) => {
    calls.push({ url, init });
    return new Response(
      JSON.stringify({
        entityId: ENTITY,
        tenantId: TENANT,
        displayName: 'r1',
        entityType: 'NETWORK_DEVICE',
        endpointId: ENTITY,
        addressType: 'IPV4',
        address: '192.0.2.10',
        sensorId: 'sensor-net-1',
        protocol: 'SNMP',
        snmpPort: 1161,
        intervalSeconds: 30,
        icmpEnabled: false,
        credentialProfileId: CRED,
        credentialDisplayName: 'edge-ro',
        credentialType: 'SNMP_V2C',
        enabled: false,
        activeGrantId: null,
        activeIcmpGrantId: null,
        assignmentGeneration: 1,
        updatedAt: '2027-01-02T00:00:00Z',
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } },
    );
  };

  const created = await createPollDevice(
    TENANT,
    {
      ...emptyPollDeviceDraft('sensor-net-1', CRED),
      displayName: 'r1',
      address: '192.0.2.10',
      snmpPort: '1161',
      intervalSeconds: '30',
    },
    fakeFetch,
  );
  assert.equal(created.ok, true);
  assert.match(calls[0].url, /\/poll-devices$/);

  const toggled = await setPollDeviceEnabled(TENANT, ENTITY, false, fakeFetch);
  assert.equal(toggled.ok, true);
  assert.match(calls[1].url, /\/poll-devices\/.*\/disable$/);

  const credRes = await createSnmpCredential(
    TENANT,
    {
      ...emptySnmpCredentialDraft(),
      displayName: 'edge-ro',
      secret: 'secret-val',
    },
    fakeFetch,
  );
  assert.equal(credRes.ok, true);
  assert.match(calls[2].url, /\/snmp-credentials$/);

  const roundTrip = draftFromPollDevice(created.value);
  assert.equal(roundTrip.snmpPort, '1161');
  assert.equal(roundTrip.sensorId, 'sensor-net-1');
  assert.equal(roundTrip.icmpEnabled, false);
});

test('DevicePollingPanel avoids forbidden Core or internal placeholder copy', () => {
  const source = readFileSync(
    new URL('../src/components/DevicePollingPanel.tsx', import.meta.url),
    'utf8',
  );
  assert.doesNotMatch(source, /\bCore\b/);
  assert.doesNotMatch(source, /UI-009/);
  assert.match(source, /type="password"/);
});
