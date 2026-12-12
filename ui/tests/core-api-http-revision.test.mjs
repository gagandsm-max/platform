/**
 * H3: versioned mutations never emit wildcard If-Match; only positive quoted revisions.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isPositiveSafeInteger,
  parseQuotedRevision,
  quoteRevision,
} from '../.test-dist/platform/core-api-http.js';

test('quoteRevision formats positive integers as quoted ETags and never emits *', () => {
  assert.equal(quoteRevision(1), '"1"');
  assert.equal(quoteRevision(42), '"42"');
  assert.doesNotMatch(quoteRevision(7), /\*/);
  assert.equal(parseQuotedRevision('"9"'), 9);
  assert.equal(parseQuotedRevision('*'), null);
  assert.equal(parseQuotedRevision('W/"3"'), 3);
  assert.equal(isPositiveSafeInteger(0), false);
  assert.equal(isPositiveSafeInteger(-1), false);
  assert.equal(isPositiveSafeInteger(1), true);
});
