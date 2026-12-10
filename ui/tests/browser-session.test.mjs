/**
 * Browser session transport stays on the same origin and does not store tokens.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createBrowserMonitoringTransport,
  loadCurrentPrincipal,
} from '../.test-dist/platform/browser-session.js';

test('browser monitoring transport uses the session cookie and never local storage', async () => {
  const calls = [];
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (path, init) => {
    calls.push({ path, init });
    return new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } });
  };
  const storage = [];
  const originalLocalStorage = globalThis.localStorage;
  globalThis.localStorage = {
    setItem: (key, value) => storage.push([key, value]),
    getItem: () => null,
    removeItem: () => undefined,
    clear: () => undefined,
    key: () => null,
    length: 0,
  };
  try {
    const session = createBrowserMonitoringTransport(() => undefined);
    assert.equal(session.evidenceClass, 'LIVE_AUTHORIZED_CORE');
    const response = await session.transport('/api/v1/tenants?page=1&limit=50', { method: 'GET' });
    assert.equal(response.status, 200);
    assert.equal(calls[0].path, '/browser/api/v1/tenants?page=1&limit=50');
    assert.equal(calls[0].init.credentials, 'include');
    assert.equal(storage.length, 0);
    await assert.rejects(() => session.transport('/browser/api/v1/tenants', {}));
  } finally {
    globalThis.fetch = originalFetch;
    globalThis.localStorage = originalLocalStorage;
  }
});

test('a browser 401 is authentication failure rather than an empty inventory', async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({ code: 'AUTH_REQUIRED' }), {
    status: 401,
    headers: { 'content-type': 'application/json' },
  });
  try {
    let unauthenticated = false;
    const session = createBrowserMonitoringTransport(() => {
      unauthenticated = true;
    });
    const response = await session.transport('/api/v1/tenants?page=1&limit=50', {});
    assert.equal(response.status, 401);
    assert.equal(unauthenticated, true);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test('loadCurrentPrincipal accepts subject and tenant scopes only', async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (path, init) => {
    assert.equal(path, '/browser/api/v1/me');
    assert.equal(init.credentials, 'include');
    return new Response(JSON.stringify({
      authenticated: true,
      subjectId: '018f0e0a-0000-7000-8000-0000000000aa',
      tenantScopes: ['018f0e0a-0000-7000-8000-0000000000a1'],
      permissionGrants: ['should-be-ignored-by-client-shape'],
    }), {
      status: 200,
      headers: { 'content-type': 'application/json' },
    });
  };
  try {
    const me = await loadCurrentPrincipal();
    assert.equal(me.status, 'authenticated');
    assert.equal(me.subjectId, '018f0e0a-0000-7000-8000-0000000000aa');
    assert.deepEqual(me.tenantScopes, ['018f0e0a-0000-7000-8000-0000000000a1']);
    assert.equal('permissionGrants' in me, false);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test('loadCurrentPrincipal treats malformed scopes as unavailable', async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({
    authenticated: true,
    subjectId: '018f0e0a-0000-7000-8000-0000000000aa',
    tenantScopes: [null],
  }), {
    status: 200,
    headers: { 'content-type': 'application/json' },
  });
  try {
    const me = await loadCurrentPrincipal();
    assert.equal(me.status, 'unavailable');
  } finally {
    globalThis.fetch = originalFetch;
  }
});
