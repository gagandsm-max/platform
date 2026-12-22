/**
 * Recurring assignment client corrections against Core codex-delivered/b9ebf393:
 * RecurringScheduleDtos (Java Integer vs Long fields), RecurringScheduleBounds (trimmed ids),
 * SensorRecurringAssignmentService (duplicate ids after trim, entity errors naming the entity)
 * and the Sensor's recurring/validate.go (snmp.operation and ICMP target classes it executes;
 * an invalid definition makes the Sensor reject the whole desired state).
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import * as client from '../.test-dist/platform/recurring-assignment-client.js';

const { RECURRING_SNMP_OPERATIONS = [], assignmentSyncState, replaceRecurringAssignments, validateAssignmentDraft } = client;

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const ENTITY_B = '018f0e0a-0000-7000-8000-0000000000e2';
const PROFILE = '018f0e0a-0000-7000-8000-0000000000f1';
const INT32_MAX = 2147483647;

const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
function recorder(handler) {
  const calls = [];
  return { calls, session: { evidenceClass: 'CONTROLLED_FIXTURE', transport: async (path, init) => { calls.push({ path, init }); return handler(path, init); } } };
}
const icmpDraft = (o = {}) => ({
  assignmentId: 'icmp-edge-1', entityId: ENTITY, monitorDefinitionId: 'icmp-liveness', schedulingClass: 'LIVENESS',
  executionClass: 'NETWORK_POLL', cadenceMs: 60000, freshnessMs: 120000, phaseVersion: 1, executionTimeoutMs: 5000,
  protocol: 'ICMP', icmp: { target: '10.0.0.5', ipVersion: 4, samples: 3, timeoutMs: 1000 }, ...o,
});
const snmp = (o = {}) => ({
  target: '10.0.0.5', port: 161, version: '3', operation: 'GET', oids: ['1.3.6.1.2.1.1.3.0'], timeoutMs: 2000,
  limits: { maxOids: 16, maxWalkEntries: 100, maxBulkRepetitions: 10, maxResults: 100, maxResultBytes: 65536 }, ...o,
});
const snmpDraft = (o = {}) => ({
  assignmentId: 'snmp-edge-1', entityId: ENTITY, monitorDefinitionId: 'snmp-if', schedulingClass: 'OPERATIONAL_DETAIL',
  executionClass: 'NETWORK_POLL', cadenceMs: 300000, freshnessMs: 600000, phaseVersion: 1, executionTimeoutMs: 30000,
  credentialProfileRef: PROFILE, protocol: 'SNMP', snmp: snmp(), ...o,
});
const response = (o = {}) => ({
  sensorId: 'sensor-a', desiredGeneration: 5, desiredChecksum: 'a'.repeat(64), appliedGeneration: 4, appliedChecksum: 'b'.repeat(64),
  appliedAt: '2026-12-07T10:00:00Z', assignments: [], ...o,
});

test('Java Integer fields are bounded at 2^31-1; Long fields are not', () => {
  assert.deepEqual(validateAssignmentDraft(icmpDraft({ phaseVersion: INT32_MAX })), []);
  assert.ok(validateAssignmentDraft(icmpDraft({ phaseVersion: INT32_MAX + 1 })).length > 0, 'phaseVersion is a Java Integer');
  for (const field of ['maxOids', 'maxWalkEntries', 'maxResults', 'maxResultBytes']) {
    const limits = { ...snmp().limits, [field]: INT32_MAX + 1 };
    assert.ok(validateAssignmentDraft(snmpDraft({ snmp: snmp({ limits }) })).length > 0, `${field} is a Java Integer`);
  }
  const bulk = { ...snmp().limits, maxBulkRepetitions: INT32_MAX + 1 };
  assert.deepEqual(validateAssignmentDraft(snmpDraft({ snmp: snmp({ limits: bulk }) })), [], 'maxBulkRepetitions is a Java Long');
});

test('snmp.operation is limited to operations the Sensor executes (case-insensitive)', () => {
  assert.deepEqual([...RECURRING_SNMP_OPERATIONS], ['GET', 'GETNEXT', 'GETBULK', 'WALK', 'BULKWALK']);
  for (const op of RECURRING_SNMP_OPERATIONS) assert.deepEqual(validateAssignmentDraft(snmpDraft({ snmp: snmp({ operation: op }) })), [], op);
  assert.deepEqual(validateAssignmentDraft(snmpDraft({ snmp: snmp({ operation: 'walk' }) })), []);
  for (const op of ['SET', 'TRAP', 'get-all']) {
    assert.ok(validateAssignmentDraft(snmpDraft({ snmp: snmp({ operation: op }) })).length > 0, op);
  }
});

test('ICMP targets the Sensor refuses (loopback, unspecified, multicast, link-local, leading zeros) are rejected', () => {
  const v4 = (target) => icmpDraft({ icmp: { target, ipVersion: 4, samples: 1, timeoutMs: 100 } });
  const v6 = (target) => icmpDraft({ icmp: { target, ipVersion: 6, samples: 1, timeoutMs: 100 } });
  for (const draft of [v4('127.0.0.1'), v4('0.0.0.0'), v4('224.0.0.1'), v4('239.1.1.1'), v4('169.254.10.1'), v4('010.0.0.1'),
    v6('::1'), v6('::'), v6('ff02::1'), v6('fe80::1'), v6('FE80::abcd')]) {
    assert.ok(validateAssignmentDraft(draft).length > 0, draft.icmp.target);
  }
  for (const draft of [v4('10.0.0.5'), v4('192.0.2.10'), v4('100.64.0.1'), v6('2001:db8::5')]) {
    assert.deepEqual(validateAssignmentDraft(draft), [], draft.icmp.target);
  }
});

test('ids are trimmed before sending, and duplicates are detected after trimming as Core does', async () => {
  const { session, calls } = recorder(() => json(response()));
  const dup = await replaceRecurringAssignments(session, TENANT, 'sensor-a', 5, [icmpDraft({ assignmentId: 'a' }), icmpDraft({ assignmentId: ' a ' })]);
  assert.equal(dup.kind, 'invalid-input');
  assert.equal(calls.length, 0);
  const ok = await replaceRecurringAssignments(session, TENANT, 'sensor-a', 5, [icmpDraft({ assignmentId: ' icmp-1 ', monitorDefinitionId: ' icmp-liveness ' })]);
  assert.equal(ok.kind, 'replaced');
  const body = JSON.parse(calls[0].init.body);
  assert.equal(body.assignments[0].assignmentId, 'icmp-1');
  assert.equal(body.assignments[0].monitorDefinitionId, 'icmp-liveness');
});

test('generation 0 means nothing has been saved for this Sensor, not "in sync"', () => {
  assert.equal(assignmentSyncState(response({ desiredGeneration: 0, desiredChecksum: null, appliedGeneration: 0, appliedChecksum: null, appliedAt: null })), 'nothing-saved');
  assert.equal(assignmentSyncState(response({ appliedGeneration: 0, appliedChecksum: null, appliedAt: null })), 'never-applied');
  assert.equal(assignmentSyncState(response()), 'pending-apply');
  assert.equal(assignmentSyncState(response({ appliedGeneration: 5, appliedChecksum: 'a'.repeat(64) })), 'in-sync');
});

test('entity scope and entity validity failures report which entity Core named', async () => {
  const cases = [
    [403, 'ERR_ENTITY_SCOPE_UNAUTHORIZED', `Entity is not authorized for this Sensor: ${ENTITY_B}`, 'forbidden'],
    [400, 'ERR_SENSOR_ENTITY_INVALID', `Entity not found in tenant: ${ENTITY_B}`, 'validation'],
  ];
  for (const [status, code, message, kind] of cases) {
    const { session } = recorder(() => json({ code, message, correlationId: 'c-1', timestamp: '2026-12-07T10:00:00Z' }, status));
    const result = await replaceRecurringAssignments(session, TENANT, 'sensor-a', 5, [icmpDraft(), icmpDraft({ assignmentId: 'b', entityId: ENTITY_B })]);
    assert.equal(result.kind, kind);
    assert.equal(result.code, code);
    assert.equal(result.entityRef, ENTITY_B);
  }
  const { session } = recorder(() => json({ code: 'ERR_RECURRING_TARGET_UNAUTHORIZED', message: 'Target differs from canonical management endpoint' }, 403));
  const target = await replaceRecurringAssignments(session, TENANT, 'sensor-a', 5, [icmpDraft()]);
  assert.equal(target.kind, 'forbidden');
  assert.equal(target.entityRef, null);
});
