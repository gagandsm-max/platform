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

test('browser transport forwards mutation bodies with CSRF and refuses a body on reads', async () => {
  const originalFetch = globalThis.fetch;
  const originalDocument = globalThis.document;
  const calls = [];
  globalThis.fetch = async (path, init) => {
    calls.push({ path, init });
    return new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } });
  };
  globalThis.document = { cookie: 'other=1; XSRF-TOKEN=csrf-123' };
  try {
    const session = createBrowserMonitoringTransport(() => undefined);
    const body = JSON.stringify({ decision: 'APPROVE', expectedRevision: 3, reason: 'ok' });
    await session.transport('/api/v1/tenants/t/onboarding/candidates/c:decide', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': 'k-1', 'If-Match': '"3"' },
      body,
    });
    assert.equal(calls[0].init.method, 'POST');
    assert.equal(calls[0].init.body, body);
    assert.equal(calls[0].init.headers['X-XSRF-TOKEN'], 'csrf-123');
    assert.equal(calls[0].init.headers['Idempotency-Key'], 'k-1');
    assert.equal(calls[0].init.headers['If-Match'], '"3"');
    await assert.rejects(() => session.transport('/api/v1/me', { method: 'GET', body: '{}' }));
    assert.equal(calls.length, 1);
  } finally {
    globalThis.fetch = originalFetch;
    globalThis.document = originalDocument;
  }
});

test('browser transport refuses a mutation when the CSRF token is missing', async () => {
  const originalFetch = globalThis.fetch;
  const originalDocument = globalThis.document;
  let called = 0;
  globalThis.fetch = async () => {
    called += 1;
    return new Response('{}', { status: 200 });
  };
  globalThis.document = { cookie: 'other=1' };
  try {
    const session = createBrowserMonitoringTransport(() => undefined);
    await assert.rejects(() => session.transport('/api/v1/tenants/t/discovery/requests', { method: 'POST', body: '{}' }), /CSRF/);
    assert.equal(called, 0);
  } finally {
    globalThis.fetch = originalFetch;
    globalThis.document = originalDocument;
  }
});
