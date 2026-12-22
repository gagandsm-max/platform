/**
 * Async bulk onboarding client — snake_case Status, 200|202 submit/cancel.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  BULK_ONBOARDING_MAX_ITEMS,
  bulkDecidePath,
  bulkOperationCancelPath,
  bulkOperationPath,
  cancelBulkOnboarding,
  getBulkOnboardingStatus,
  isBulkOperationActive,
  parseBulkOnboardingStatus,
  submitBulkDecide,
  validateBulkDecideInput,
} from '../.test-dist/platform/bulk-onboarding-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const OP = '018f0e0a-0000-7000-8000-0000000000b2';
const C1 = '018f0e0a-0000-7000-8000-0000000000c1';
const C2 = '018f0e0a-0000-7000-8000-0000000000c2';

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

function statusBody(overrides = {}) {
  return {
    operation_id: OP,
    version: 1,
    state: 'QUEUED',
    correlation_id: 'corr-1',
    status_url: `/api/v1/tenants/${T}/operations/${OP}`,
    cancel_requested: false,
    total_count: 2,
    success_count: 0,
    failed_count: 0,
    skipped_count: 0,
    error_code: null,
    results: [],
    ...overrides,
  };
}

test('paths are browser-allowlisted shapes without query strings', () => {
  assert.equal(bulkDecidePath(T), `/api/v1/tenants/${T}/onboarding/candidates:bulk-decide`);
  assert.equal(bulkOperationPath(T, OP), `/api/v1/tenants/${T}/operations/${OP}`);
  assert.equal(bulkOperationCancelPath(T, OP), `/api/v1/tenants/${T}/operations/${OP}:cancel`);
});

test('validateBulkDecideInput enforces decisions, reason, uniqueness and max items', () => {
  assert.deepEqual(validateBulkDecideInput({
    items: [{ candidateId: C1, expectedRevision: 1 }],
    decision: 'APPROVE',
    reason: 'ok',
  }), []);
  assert.ok(validateBulkDecideInput({
    items: [{ candidateId: C1, expectedRevision: 1 }],
    decision: 'REOPEN',
    reason: 'no',
  }).some((i) => i.includes('decision')));
  assert.ok(validateBulkDecideInput({
    items: Array.from({ length: BULK_ONBOARDING_MAX_ITEMS + 1 }, (_, n) => ({
      candidateId: `018f0e0a-0000-7000-8000-${String(n).padStart(12, '0')}`,
      expectedRevision: 1,
    })),
    decision: 'REJECT',
    reason: 'too many',
  }).some((i) => i.includes('at most')));
  assert.ok(validateBulkDecideInput({
    items: [
      { candidateId: C1, expectedRevision: 1 },
      { candidateId: C1, expectedRevision: 2 },
    ],
    decision: 'EXCLUDE',
    reason: 'dup',
  }).some((i) => i.includes('unique')));
});

test('parseBulkOnboardingStatus accepts snake_case wire and quoted ETag', () => {
  const response = json(statusBody({
    state: 'PARTIAL',
    success_count: 1,
    failed_count: 1,
    results: [{
      index: 0,
      candidate_id: C1,
      result: 'APPLIED',
      error_code: null,
      after_revision: 3,
    }],
  }), 200, { etag: '"2"' });
  // Rebuild with etag matching version in body for parser
  const body = statusBody({
    version: 2,
    state: 'PARTIAL',
    success_count: 1,
    failed_count: 1,
    results: [{
      index: 0,
      candidate_id: C1,
      result: 'APPLIED',
      error_code: null,
      after_revision: 3,
    }],
  });
  const parsed = parseBulkOnboardingStatus(body, OP, new Response(null, { headers: { etag: '"2"' } }));
  assert.equal(parsed.operationId, OP);
  assert.equal(parsed.state, 'PARTIAL');
  assert.equal(parsed.successCount, 1);
  assert.equal(parsed.results[0].candidateId, C1);
  assert.equal(parsed.results[0].afterRevision, 3);
  assert.equal(parsed.etagRevision, 2);
  void response;
});

test('isBulkOperationActive only for QUEUED and RUNNING', () => {
  assert.equal(isBulkOperationActive('QUEUED'), true);
  assert.equal(isBulkOperationActive('RUNNING'), true);
  assert.equal(isBulkOperationActive('SUCCEEDED'), false);
  assert.equal(isBulkOperationActive('CANCELLED'), false);
});

test('submitBulkDecide posts snake_case items and accepts 202', async () => {
  let seen = null;
  const result = await submitBulkDecide(session((path, init) => {
    seen = { path, method: init.method, headers: init.headers, body: JSON.parse(init.body) };
    return json(statusBody(), 202, { etag: '"1"', location: `/api/v1/tenants/${T}/operations/${OP}` });
  }), T, {
    items: [
      { candidateId: C1, expectedRevision: 4 },
      { candidateId: C2, expectedRevision: 5 },
    ],
    decision: 'APPROVE',
    reason: 'bulk approve lab',
    displayName: 'Lab batch',
  }, 'idem-1');
  assert.equal(result.kind, 'ok');
  assert.equal(seen.path, `/api/v1/tenants/${T}/onboarding/candidates:bulk-decide`);
  assert.equal(seen.method, 'POST');
  assert.equal(seen.headers['Idempotency-Key'], 'idem-1');
  assert.deepEqual(seen.body.items, [
    { id: C1, expected_revision: 4 },
    { id: C2, expected_revision: 5 },
  ]);
  assert.deepEqual(seen.body.enrichment, { display_name: 'Lab batch' });
  assert.equal(result.status.state, 'QUEUED');
  assert.equal(result.status.httpStatus, 202);
});

test('submitBulkDecide refuses empty selection client-side', async () => {
  let called = false;
  const result = await submitBulkDecide(session(() => {
    called = true;
    return json({}, 200);
  }), T, { items: [], decision: 'REJECT', reason: 'x' }, 'k');
  assert.equal(called, false);
  assert.equal(result.kind, 'invalid-input');
});

test('getBulkOnboardingStatus GETs operations path', async () => {
  const result = await getBulkOnboardingStatus(session((path, init) => {
    assert.equal(path, `/api/v1/tenants/${T}/operations/${OP}`);
    assert.equal(init.method, 'GET');
    return json(statusBody({ state: 'SUCCEEDED', success_count: 2 }), 200, { etag: '"1"' });
  }), T, OP);
  assert.equal(result.kind, 'ok');
  assert.equal(result.status.state, 'SUCCEEDED');
});

test('cancelBulkOnboarding sends If-Match and reason; accepts 202', async () => {
  let seen = null;
  const result = await cancelBulkOnboarding(session((path, init) => {
    seen = { path, method: init.method, headers: init.headers, body: JSON.parse(init.body) };
    return json(statusBody({ version: 2, cancel_requested: true, state: 'RUNNING' }), 202, { etag: '"2"' });
  }), T, OP, 1, 'stop remaining', 'cancel-1');
  assert.equal(result.kind, 'ok');
  assert.equal(seen.path, `/api/v1/tenants/${T}/operations/${OP}:cancel`);
  assert.equal(seen.headers['If-Match'], '"1"');
  assert.equal(seen.headers['Idempotency-Key'], 'cancel-1');
  assert.deepEqual(seen.body, { reason: 'stop remaining' });
  assert.equal(result.status.cancelRequested, true);
});

test('maps ASYNC_EXECUTOR_UNAVAILABLE as rejected', async () => {
  const result = await submitBulkDecide(session(() => json({ code: 'ASYNC_EXECUTOR_UNAVAILABLE' }, 409)), T, {
    items: [{ candidateId: C1, expectedRevision: 1 }],
    decision: 'UNMANAGED',
    reason: 'leave',
  }, 'idem-2');
  assert.equal(result.kind, 'rejected');
  assert.equal(result.code, 'ASYNC_EXECUTOR_UNAVAILABLE');
});
