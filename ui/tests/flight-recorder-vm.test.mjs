/**
 * Flight Recorder pin outcome copy — AG-FE96-01 / FE96-01.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { isProvenPinRejection, pinFailureOutcome } from '../.test-dist/platform/flight-recorder-vm.js';

const failure = (kind, code = 'X') => ({
  kind,
  code,
  httpStatus: kind === 'forbidden' ? 403 : kind === 'not-found' ? 404 : kind === 'unavailable' ? null : 500,
  correlationId: 'corr-pin-1',
  fieldErrors: {},
  issues: [],
});

test('proven pre-execution rejections keep definitive nothing-saved wording', () => {
  for (const kind of ['forbidden', 'unauthenticated', 'not-found', 'invalid-input']) {
    assert.equal(isProvenPinRejection(failure(kind)), true);
    const copy = pinFailureOutcome(failure(kind));
    assert.match(copy.message, /Nothing was saved/);
    assert.equal(copy.shouldRefresh, false);
    assert.doesNotMatch(copy.message, /unconfirmed/i);
  }
});

test('transport/unavailable/invalid-response after pin POST are unconfirmed and refresh', () => {
  for (const kind of ['unavailable', 'invalid-response', 'conflict', 'rejected', 'stale', 'validation']) {
    assert.equal(isProvenPinRejection(failure(kind)), false);
    const copy = pinFailureOutcome(failure(kind));
    assert.match(copy.message, /unconfirmed/i);
    assert.match(copy.message, /Refresh pinned windows before retrying/i);
    assert.doesNotMatch(copy.message, /Nothing was saved/);
    assert.equal(copy.shouldRefresh, true);
    assert.ok(copy.technical);
  }
});
