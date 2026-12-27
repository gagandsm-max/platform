/**
 * ICMP typed-evidence client against EntityTypedEvidenceController / BrowserApiPaths at 62e93ac.
 */
import test from 'node:test';
import assert from 'node:assert/strict';

import {
  TYPED_EVIDENCE_FAMILIES,
  getTypedEvidence,
  typedEvidencePath,
  typedEvidenceQueryString,
  typedEvidenceStateMessage,
  validateTypedEvidenceQuery,
} from '../.test-dist/platform/typed-evidence-client.js';

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e0a-0000-7000-8000-0000000000b2';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const FROM = '2026-12-07T08:00:00.000Z';
const TO = '2026-12-07T09:00:00.000Z';

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function recorder(handler) {
  const calls = [];
  const session = {
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: async (path, init) => {
      calls.push({ path, init });
      return handler(path, init);
    },
  };
  return { session, calls };
}

function observation(overrides = {}) {
  return {
    observationKind: 'TYPED_EVIDENCE',
    schemaVersion: 1,
    tenantId: TENANT,
    sensorId: 'fixture-sensor-1',
    entityId: ENTITY,
    sequenceId: 'seq-1',
    timestamp: FROM,
    recordType: 'icmp_observation_v1',
    sourceProtocol: 'ICMP',
    quality: 'GOOD',
    status: 'COMPLETE',
    payloadJson: '{}',
    ...overrides,
  };
}

function evidence(overrides = {}) {
  return {
    tenantId: TENANT,
    entityId: ENTITY,
    family: 'ICMP',
    from: FROM,
    to: TO,
    limit: 50,
    state: 'NO_DATA',
    observations: [],
    ...overrides,
  };
}

test('typed evidence path and query match Core bounds (ICMP only, <=24h, limit 1..100)', () => {
  assert.deepEqual([...TYPED_EVIDENCE_FAMILIES], ['ICMP']);
  assert.equal(typedEvidencePath(TENANT, ENTITY), `/api/v1/tenants/${TENANT}/entities/${ENTITY}/typed-evidence`);
  assert.throws(() => typedEvidencePath(TENANT, 'not-uuid'));
  assert.deepEqual(validateTypedEvidenceQuery({ family: 'ICMP', from: FROM, to: TO, limit: 50 }), []);
  assert.ok(validateTypedEvidenceQuery({ family: 'FLOW', from: FROM, to: TO }).length > 0);
  assert.ok(validateTypedEvidenceQuery({
    family: 'ICMP',
    from: FROM,
    to: '2026-12-09T08:00:00.000Z',
  }).some((i) => /24 hours/.test(i)));
  assert.match(
    typedEvidenceQueryString({ family: 'ICMP', from: FROM, to: TO, limit: 10 }),
    /family=ICMP/,
  );
  assert.match(typedEvidenceStateMessage('NO_DATA'), /not device down/i);
  assert.doesNotMatch(typedEvidenceStateMessage('NO_DATA'), /DEVICE_DOWN|down\b.*assert/i);
});

test('getTypedEvidence GETs allowlisted path and accepts NO_DATA without claiming device down', async () => {
  const { session, calls } = recorder(() => json(evidence()));
  const result = await getTypedEvidence(session, TENANT, ENTITY, { family: 'ICMP', from: FROM, to: TO });
  assert.equal(result.kind, 'ok');
  assert.equal(result.evidence.state, 'NO_DATA');
  assert.equal(result.evidence.observations.length, 0);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].init.method, 'GET');
  assert.match(calls[0].path, new RegExp(`/entities/${ENTITY}/typed-evidence\\?`));
  assert.match(calls[0].path, /family=ICMP/);
  assert.doesNotMatch(typedEvidenceStateMessage(result.evidence.state), /device is down|DEVICE_DOWN/i);
});

test('getTypedEvidence parses OBSERVED rows and rejects cross-tenant or FLOW exposure', async () => {
  const observed = evidence({
    state: 'OBSERVED',
    observations: [observation()],
  });
  const ok = await getTypedEvidence(recorder(() => json(observed)).session, TENANT, ENTITY, {
    family: 'ICMP', from: FROM, to: TO,
  });
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.evidence.observations[0].recordType, 'icmp_observation_v1');

  const cross = await getTypedEvidence(recorder(() => json(evidence({ tenantId: TENANT_B }))).session, TENANT, ENTITY, {
    family: 'ICMP', from: FROM, to: TO,
  });
  assert.equal(cross.kind, 'invalid-response');

  const flow = await getTypedEvidence(recorder(() => json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403)).session, TENANT, ENTITY, {
    family: 'ICMP', from: FROM, to: TO,
  });
  assert.equal(flow.kind, 'forbidden');

  const blocked = await getTypedEvidence(recorder(() => json(evidence())).session, TENANT, ENTITY, {
    family: 'FLOW', from: FROM, to: TO,
  });
  assert.equal(blocked.kind, 'invalid-input');
});
