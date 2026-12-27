import assert from 'node:assert/strict';
import test from 'node:test';
import { readCurrentTenantId, isAbortFailure } from '../.test-dist/platform/core-api-http.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const session = (handler) => ({
  evidenceClass: 'CONTROLLED_FIXTURE',
  transport: async (path, init) => handler(path, init),
});

test('readCurrentTenantId returns first UUID tenant scope', async () => {
  const result = await readCurrentTenantId(session(() => new Response(JSON.stringify({
    authenticated: true,
    subjectId: 's1',
    tenantScopes: [T],
  }), { status: 200, headers: { 'content-type': 'application/json' } })));
  assert.deepEqual(result, { kind: 'ok', tenantId: T });
});

test('readCurrentTenantId maps 403 to forbidden', async () => {
  const result = await readCurrentTenantId(session(() => new Response(JSON.stringify({
    code: 'SCOPE_NOT_AUTHORIZED',
  }), { status: 403, headers: { 'content-type': 'application/json' } })));
  assert.equal(result.kind, 'forbidden');
  assert.equal(result.httpStatus, 403);
});

test('readCurrentTenantId maps transport abort to ABORTED unavailable', async () => {
  const controller = new AbortController();
  controller.abort();
  const result = await readCurrentTenantId(session(() => {
    const err = new Error('aborted');
    err.name = 'AbortError';
    throw err;
  }), controller.signal);
  assert.equal(result.kind, 'unavailable');
  assert.equal(result.code, 'ABORTED');
  assert.equal(isAbortFailure(result), true);
});

test('readCurrentTenantId rejects malformed JSON body', async () => {
  const result = await readCurrentTenantId(session(() => new Response('not-json', {
    status: 200,
    headers: { 'content-type': 'application/json' },
  })));
  assert.equal(result.kind, 'invalid-response');
});
