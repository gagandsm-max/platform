import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ADDRESS_MOVED, createCredential, credentialProblem, disabledSettings, draftFrom, emptyDraft, endpointLabel,
  hostKeyState, loadCredentials, loadInventory, loadMonitors, loadPrimaryAddress, loadSshSensors, monitorStatus,
  normalizeFingerprint, parseAddress, parseMonitor, saveTarget, settingsFrom,
} from '../.test-dist/platform/ssh-monitor.js';

const id = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const T = id(1), E = id(2), C = id(3);
const KEY = `SHA256:${'A'.repeat(43)}`;
const monitor = (over = {}) => ({
  entityId: E, address: '192.0.2.10', sshPort: 22, credentialProfileId: C, sensorId: 's1', intervalSeconds: 60,
  hostKeyPolicy: 'STRICT', hostKeySha256: KEY, services: ['nginx'], enabled: true,
  lastStatus: null, lastErrorCode: null, lastRunAt: null, ...over,
});
const cred = { profileId: C, displayName: 'ro', username: 'mon', authKind: 'PASSWORD' };
const reply = (body, status = 200) => new Response(body === null ? null : JSON.stringify(body), { status });
const stub = (handler) => {
  const calls = [];
  const fetcher = async (url, init) => {
    const call = { url, method: init.method, body: init.body ? JSON.parse(init.body) : undefined };
    calls.push(call);
    return handler(call);
  };
  return { calls, fetcher };
};
const draft = { ...emptyDraft('s1'), credentialProfileId: C, hostKeySha256: KEY };

test('records keep only known fields and reject malformed data', async () => {
  assert.deepEqual(parseMonitor(monitor({ secret: 'x' })), monitor());
  assert.equal(parseMonitor(monitor({ hostKeyPolicy: 'ANY' })), null);
  assert.equal(parseMonitor(monitor({ hostKeySha256: 'md5' })), null);
  assert.equal(parseMonitor(monitor({ services: [1] })), null);
  const { fetcher } = stub(() => reply([{ ...cred, secret: 'leak' }]));
  assert.deepEqual((await loadCredentials(T, undefined, fetcher)).value, [cred]);
});

test('failures are classified and never read as empty', async () => {
  const kind = async (status, body = {}) => (await loadMonitors(T, undefined, async () => reply(body, status))).kind;
  assert.equal(await kind(401), 'signed-out');
  assert.equal(await kind(404), 'refused');
  assert.equal(await kind(500), 'unavailable');
  assert.equal(await kind(200, {}), 'invalid');
  assert.equal(await kind(404, { code: 'CREDENTIAL_PROFILE_NOT_FOUND' }), 'invalid');
  assert.deepEqual(await loadPrimaryAddress(T, E, undefined, async () => reply(null, 404)), { ok: true, value: null });
  assert.equal((await loadPrimaryAddress(T, E, undefined, async () => reply({}, 500))).ok, false);
});

test('only active SSH-capable sensors are offered and inventory pages are followed', async () => {
  const sensors = [
    { sensorId: 'a', role: 'COMBINED', status: 'ACTIVE' }, { sensorId: 'b', role: 'SYNTHETIC', status: 'ACTIVE' },
    { sensorId: 'c', role: 'NETWORK', status: 'REVOKED' },
  ];
  assert.deepEqual((await loadSshSensors(T, undefined, async () => reply(sensors))).value, [{ sensorId: 'a', role: 'COMBINED' }]);
  const { fetcher } = stub(({ url }) => {
    const page = url.includes('page=1&') ? 1 : 2;
    return reply({ items: [{ entityId: id(10 + page), displayName: 'd', entityType: 'server', lifecycleState: 'ACTIVE' }],
      page, limit: 200, total: 2, hasMore: page === 1 });
  });
  assert.equal((await loadInventory(T, undefined, fetcher)).value.devices.length, 2);
});

test('addresses and fingerprints are normalized', () => {
  assert.deepEqual(parseAddress(' 192.0.2.010 '), { addressType: 'IPV4', address: '192.0.2.10' });
  assert.equal(parseAddress('Host.Example.com.').address, 'host.example.com');
  assert.equal(parseAddress('[2001:db8::1]').addressType, 'IPV6');
  for (const bad of ['', 'host', '300.1.1.1', 'http://a.b', 'u@a.b', '1:2:3:zz', ':::']) assert.equal(parseAddress(bad), null, bad);
  assert.equal(normalizeFingerprint(`256 ${KEY} root@h (ECDSA)`), KEY);
  assert.equal(normalizeFingerprint('SHA256:short'), null);
  assert.equal(endpointLabel('2001:db8::1', 22), '[2001:db8::1]:22');
});

test('settings always pin a host key and enforce limits', () => {
  const ok = settingsFrom({ ...draft, services: 'nginx, sshd nginx' }, true).value;
  assert.equal(ok.hostKeyPolicy, 'STRICT');
  assert.deepEqual(ok.services, ['nginx', 'sshd']);
  for (const bad of [{ hostKeySha256: '' }, { sshPort: '0' }, { intervalSeconds: '30' }, { sensorId: '' },
    { credentialProfileId: '' }, { services: "a;b" }, { services: Array.from({ length: 33 }, (_, i) => `s${i}`).join(' ') }]) {
    assert.equal(settingsFrom({ ...draft, ...bad }, true).ok, false, JSON.stringify(bad));
  }
  const legacy = monitor({ hostKeyPolicy: 'ACCEPT_NEW', hostKeySha256: null });
  assert.equal(settingsFrom(draftFrom(legacy), true).ok, false);
  assert.equal(disabledSettings(legacy).enabled, false);
  assert.equal(disabledSettings(legacy).hostKeyPolicy, 'ACCEPT_NEW');
});

test('credentials are validated and an echoed secret is dropped', async () => {
  const input = { displayName: 'ro', username: 'mon', authKind: 'PASSWORD', secret: 'hunter22' };
  assert.equal(credentialProblem(input), null);
  assert.ok(credentialProblem({ ...input, secret: '' }));
  assert.ok(credentialProblem({ ...input, authKind: 'PRIVATE_KEY' }));
  const echoed = await createCredential(T, input, async () => reply({ message: 'bad hunter22' }, 400));
  assert.equal(echoed.message.includes('hunter22'), false);
  const saved = await createCredential(T, input, async () => reply({ ...cred, secret: 'hunter22' }, 201));
  assert.deepEqual(saved.value, cred);
});

test('a new server is created once even when a later step fails', async () => {
  const settings = settingsFrom(draft, true).value;
  let refuse = true;
  const { calls, fetcher } = stub(({ url, method }) => {
    if (url.endsWith('/entities')) return reply({ entityId: E }, 201);
    if (url.endsWith('/management-endpoints')) return reply({ address: '192.0.2.10' }, 201);
    if (url.endsWith('/primary')) return reply({ address: '192.0.2.10' });
    if (method === 'PUT') return refuse ? reply({ message: 'no' }, 400) : reply(monitor());
    throw new Error(url);
  });
  const start = { entityId: null, name: 'web', address: '192.0.2.10', newAddress: parseAddress('192.0.2.10') };
  const first = await saveTarget(T, start, settings, fetcher);
  assert.equal(first.result.ok, false);
  assert.equal(first.target.entityId, E);
  refuse = false;
  assert.equal((await saveTarget(T, first.target, settings, fetcher)).result.ok, true);
  assert.equal(calls.filter((c) => c.method === 'POST').length, 2);
  assert.equal(calls[1].body.primary, true);
});

test('a changed address stops the save', async () => {
  const { calls, fetcher } = stub(() => reply({ address: '192.0.2.99' }));
  const out = await saveTarget(T, { entityId: E, name: 'web', address: '192.0.2.10', newAddress: null },
    settingsFrom(draft, true).value, fetcher);
  assert.equal(out.result.message, ADDRESS_MOVED);
  assert.equal(out.target.address, '192.0.2.99');
  assert.equal(calls.some((c) => c.method === 'PUT'), false);
});

test('status wording', () => {
  assert.equal(monitorStatus(monitor()), 'Waiting for first reading');
  assert.equal(monitorStatus(monitor({ enabled: false })), 'Disabled');
  assert.equal(monitorStatus(monitor({ lastStatus: 'OK' })), 'Collecting');
  assert.equal(monitorStatus(monitor({ lastStatus: 'FAILED', lastErrorCode: 'SSHMON_HOST_KEY_MISMATCH' })), 'Host key does not match');
  assert.equal(monitorStatus(monitor({ lastStatus: 'FAILED', lastErrorCode: 'SSHMON_X' })), 'Failed (SSHMON_X)');
  assert.equal(hostKeyState(monitor({ hostKeyPolicy: 'ACCEPT_NEW' })), 'Accepted on first use');
});
