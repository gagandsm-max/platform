/**
 * Licence client — GET/POST /licence with quoted 64-hex If-Match.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  getLicence,
  isLicenceFailure,
  loadLicenceArtifact,
  licencePath,
  parseLicenceView,
  quoteLicenceVersion,
} from '../.test-dist/platform/licence-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const V = 'a'.repeat(64);

function session(handler) {
  return {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path, init) => handler(path, init),
  };
}

function json(body, status = 200, headers = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  });
}

test('quoteLicenceVersion requires 64-hex and quotes strongly', () => {
  assert.equal(quoteLicenceVersion(V), `"${V}"`);
  assert.throws(() => quoteLicenceVersion('*'));
  assert.throws(() => quoteLicenceVersion('1'));
});

test('parseLicenceView keeps meters and LICENCE_MISSING without inventing expiry', () => {
  const view = parseLicenceView({
    tenantId: T,
    state: 'LICENCE_MISSING',
    version: V,
    expiryAt: null,
    graceUntil: null,
    withinActivationValidity: false,
    withinPollingValidity: false,
    meters: [],
    unreconciledEntities: 2,
    authorityCode: 'LICENCE_MISSING',
  }, T, `"${V}"`);
  assert.equal(view.state, 'LICENCE_MISSING');
  assert.equal(view.expiryAt, null);
  assert.equal(view.unreconciledEntities, 2);
  assert.equal(view.meters.length, 0);
});

test('getLicence uses allowlisted path and maps stale 409', async () => {
  assert.equal(licencePath(T), `/api/v1/tenants/${T}/licence`);
  const result = await getLicence(session(() => json({ code: 'STALE_VERSION' }, 409)), T);
  assert.equal(isLicenceFailure(result), true);
  assert.equal(result.kind, 'stale');
});

test('loadLicenceArtifact posts artifact with exact If-Match digest', async () => {
  let seen = null;
  const result = await loadLicenceArtifact(session((path, init) => {
    seen = { path, method: init.method, headers: init.headers, body: JSON.parse(init.body) };
    return json({
      tenantId: T,
      state: 'ACTIVE',
      version: 'b'.repeat(64),
      expiryAt: '2027-01-01T00:00:00Z',
      graceUntil: '2027-01-16T00:00:00Z',
      withinActivationValidity: true,
      withinPollingValidity: true,
      meters: [{ meterKey: 'entities', unit: 'count', licensed: 100, unlimited: false, used: 12 }],
      unreconciledEntities: 0,
      authorityCode: null,
    }, 200, { etag: `"${'b'.repeat(64)}"` });
  }), T, '  signed-jws  ', V);
  assert.equal(isLicenceFailure(result), false);
  assert.equal(seen.path, `/api/v1/tenants/${T}/licence`);
  assert.equal(seen.method, 'POST');
  assert.equal(seen.headers['If-Match'], `"${V}"`);
  assert.deepEqual(seen.body, { artifact: 'signed-jws' });
  assert.equal(result.value.state, 'ACTIVE');
  assert.equal(result.value.meters[0].used, 12);
});

test('loadLicenceArtifact refuses wildcard expected versions', async () => {
  let called = false;
  const result = await loadLicenceArtifact(session(() => {
    called = true;
    return json({}, 200);
  }), T, 'signed', '*');
  assert.equal(called, false);
  assert.equal(result.kind, 'invalid-input');
});
