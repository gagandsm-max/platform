import test from 'node:test';
import assert from 'node:assert/strict';
import { availabilityFromRead, knownBoundary, FEATURE_AVAILABILITY_LABEL } from '../.test-dist/platform/feature-availability.js';

const failure = (kind, code = null) => ({ kind, code, httpStatus: null, correlationId: null, fieldErrors: {}, issues: [] });

test('availability states are distinct customer labels', () => {
  const labels = Object.values(FEATURE_AVAILABILITY_LABEL);
  assert.equal(new Set(labels).size, 5);
  assert.deepEqual(Object.keys(FEATURE_AVAILABILITY_LABEL).sort(), ['blocked', 'live', 'pending', 'unavailable', 'unconfigured']);
});

test('a concealed 404 is unavailable and never claims the feature is absent or permitted', () => {
  const s = availabilityFromRead('Incidents', failure('not-found', 'RESOURCE_NOT_FOUND'));
  assert.equal(s.availability, 'unavailable');
  assert.match(s.detail, /not be enabled on this Core yet, or your account may not be permitted/);
  assert.equal(s.code, 'RESOURCE_NOT_FOUND');
});

test('only a successful read is live', () => {
  assert.equal(availabilityFromRead('Incidents', null).availability, 'live');
  for (const kind of ['forbidden', 'unauthenticated', 'unavailable', 'invalid-response', 'conflict']) {
    assert.equal(availabilityFromRead('Incidents', failure(kind)).availability, 'unavailable', kind);
  }
});

test('known delivered-backend boundaries keep their stable codes', () => {
  assert.equal(knownBoundary('recurring-execution').availability, 'blocked');
  assert.equal(knownBoundary('recurring-execution').code, 'SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE');
  assert.equal(knownBoundary('provisioning-preflight').availability, 'pending');
  assert.equal(knownBoundary('provisioning-preflight').code, 'PENDING_PREFLIGHT');
});
