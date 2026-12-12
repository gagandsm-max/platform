/**
 * Recurring monitoring assignment view model: form validation mirrors Core b9ebf393 bounds,
 * replace semantics are explicit, conflicts keep unsaved edits, failures map to fields and
 * saved assignments are never presented as running collection.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  draftFromRecord,
  draftFromRowForm,
  eligibleProfiles,
  formatMs,
  newRowForm,
  noEligibleProfileReason,
  readFailureView,
  rebaseWorkingRows,
  replacementSummary,
  rowFormFromDraft,
  rowFormIssues,
  rowStatus,
  saveFailureView,
  sensorIdIssue,
  sensorIdsFromProfiles,
  syncStateView,
  workingRowsFromSaved,
} from '../.test-dist/platform/recurring-assignment-vm.js';
import { validateAssignmentDraft } from '../.test-dist/platform/recurring-assignment-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const E1 = '018f0e0a-0000-7000-8000-0000000000e1';
const E2 = '018f0e0a-0000-7000-8000-0000000000e2';
const P1 = '018f0e0a-0000-7000-8000-0000000000f1';
const P2 = '018f0e0a-0000-7000-8000-0000000000f2';
const ctx = { eligibleProfileIds: [P1], otherAssignmentIds: [] };

const record = (o = {}) => ({
  assignmentId: 'icmp-1', entityId: E1, monitorDefinitionId: 'icmp-liveness', schedulingClass: 'LIVENESS', executionClass: 'NETWORK_POLL',
  cadenceMs: 60000, freshnessMs: 180000, phaseVersion: 1, executionTimeoutMs: 5000, credentialProfileRef: null, protocol: 'ICMP',
  snmp: null, icmp: { target: '192.0.2.10', ipVersion: 4, samples: 3, timeoutMs: 1000 }, assignedBy: 'u', assignedAt: '2026-12-07T08:00:00Z', ...o,
});
const snmpRecord = (o = {}) => record({
  assignmentId: 'snmp-1', entityId: E2, monitorDefinitionId: 'snmp-sysuptime', schedulingClass: 'OPERATIONAL_DETAIL', protocol: 'SNMP',
  executionTimeoutMs: 30000, credentialProfileRef: P1, icmp: null,
  snmp: { target: '192.0.2.20', port: 161, version: '3', operation: 'GET', oids: ['1.3.6.1.2.1.1.3.0'], timeoutMs: 2000,
    limits: { maxOids: 128, maxWalkEntries: 1000, maxBulkRepetitions: 10, maxResults: 1000, maxResultBytes: 65536 } }, ...o,
});
const profile = (o = {}) => ({ profileId: P1, tenantId: T, type: 'SNMP', displayName: 'p', status: 'ACTIVE', revision: 1, allowedSensorIds: ['sensor-a'],
  nonsecretParameters: {}, createdBy: null, updatedAt: null, ...o });
const failure = (o) => ({ kind: 'rejected', code: null, httpStatus: null, correlationId: null, fieldErrors: {}, issues: [], entityRef: null, ...o });

test('a completed ICMP form produces a draft the client accepts, sent as ms exactly as Core validates', () => {
  const form = { ...newRowForm('ICMP', 'icmp-new'), entityId: E1, monitorDefinitionId: 'icmp-liveness', target: '192.0.2.10' };
  assert.deepEqual(rowFormIssues(form, ctx), {});
  const draft = draftFromRowForm(form);
  assert.deepEqual(validateAssignmentDraft(draft), []);
  assert.equal(draft.executionClass, 'NETWORK_POLL');
  assert.equal(draft.cadenceMs, 60000);
  assert.equal(draft.snmp, null);
  assert.equal(draft.credentialProfileRef, null);
});

test('ICMP field issues land on the field: bounds, sample budget, refused targets', () => {
  const base = { ...newRowForm('ICMP', 'icmp-new'), entityId: E1, monitorDefinitionId: 'm', target: '192.0.2.10' };
  assert.ok(rowFormIssues({ ...base, cadenceMs: '999' }, ctx).cadenceMs);
  assert.ok(rowFormIssues({ ...base, cadenceMs: '1.5' }, ctx).cadenceMs);
  assert.ok(rowFormIssues({ ...base, freshnessMs: '0' }, ctx).freshnessMs);
  assert.ok(rowFormIssues({ ...base, phaseVersion: '0' }, ctx).phaseVersion);
  assert.ok(rowFormIssues({ ...base, executionTimeoutMs: '10001' }, ctx).executionTimeoutMs, 'ICMP execution timeout <= 10000');
  assert.match(rowFormIssues({ ...base, executionTimeoutMs: '2999', samples: '3', icmpTimeoutMs: '1000' }, ctx).executionTimeoutMs, /cover samples/);
  assert.ok(rowFormIssues({ ...base, samples: '9' }, ctx).samples);
  assert.ok(rowFormIssues({ ...base, icmpTimeoutMs: '10001' }, ctx).icmpTimeoutMs);
  assert.ok(rowFormIssues({ ...base, target: '127.0.0.1' }, ctx).target);
  assert.ok(rowFormIssues({ ...base, target: 'router.example' }, ctx).target);
  assert.ok(rowFormIssues({ ...base, target: '2001:db8::1' }, ctx).target, 'IPv6 target with IPv4 version');
  assert.ok(rowFormIssues({ ...base, entityId: '' }, ctx).entity);
  assert.ok(rowFormIssues({ ...base, monitorDefinitionId: ' ' }, ctx).monitorDefinitionId);
  assert.ok(rowFormIssues(base, { ...ctx, otherAssignmentIds: ['icmp-new'] }).assignmentId);
});

test('SNMP requires an eligible credential profile and Sensor-executable operation', () => {
  const base = { ...newRowForm('SNMP', 'snmp-new'), entityId: E2, monitorDefinitionId: 'm', target: '192.0.2.20', credentialProfileRef: P1, oidsText: '1.3.6.1.2.1.1.3.0\n1.3.6.1.2.1.1.5.0' };
  assert.deepEqual(rowFormIssues(base, ctx), {});
  const draft = draftFromRowForm(base);
  assert.deepEqual(draft.snmp.oids, ['1.3.6.1.2.1.1.3.0', '1.3.6.1.2.1.1.5.0']);
  assert.equal(draft.icmp, null);
  assert.ok(rowFormIssues({ ...base, credentialProfileRef: '' }, ctx).credentialProfileRef);
  assert.match(rowFormIssues({ ...base, credentialProfileRef: P2 }, ctx).credentialProfileRef, /not active or does not allow/);
  assert.ok(rowFormIssues({ ...base, operation: 'SET' }, ctx).operation);
  assert.ok(rowFormIssues({ ...base, oidsText: '' }, ctx).oids);
  assert.ok(rowFormIssues({ ...base, oidsText: Array.from({ length: 129 }, (_, i) => `1.3.${i}`).join('\n') }, ctx).oids);
  assert.ok(rowFormIssues({ ...base, port: '0' }, ctx).port);
  assert.ok(rowFormIssues({ ...base, snmpTimeoutMs: '60001' }, ctx).snmpTimeoutMs);
  assert.ok(rowFormIssues({ ...base, maxResults: '2147483648' }, ctx).maxResults);
  assert.equal(rowFormIssues({ ...base, maxBulkRepetitions: '2147483648' }, ctx).maxBulkRepetitions, undefined);
  assert.ok(rowFormIssues({ ...base, executionTimeoutMs: '3600001' }, ctx).executionTimeoutMs);
});

test('saved records round-trip through the form without appearing changed', () => {
  for (const r of [record(), snmpRecord()]) {
    const rows = workingRowsFromSaved([r]);
    assert.equal(rowStatus(rows[0], [r]), 'saved');
    const again = draftFromRowForm(rowFormFromDraft(draftFromRecord(r)));
    assert.equal(rowStatus({ ...rows[0], draft: again }, [r]), 'saved');
  }
});

test('replacement summary is the complete list sent, with removals listed explicitly', () => {
  const saved = [record(), snmpRecord()];
  const rows = workingRowsFromSaved(saved);
  const edited = { ...rows[0], draft: { ...rows[0].draft, cadenceMs: 120000 } };
  const removed = { ...rows[1], removed: true };
  const added = { key: 'new:1', removed: false, draft: draftFromRowForm({ ...newRowForm('ICMP', 'icmp-2'), entityId: E2, monitorDefinitionId: 'm', target: '192.0.2.30' }) };
  const s = replacementSummary(saved, [edited, removed, added]);
  assert.equal(s.dirty, true);
  assert.deepEqual(s.changed.map((r) => r.draft.assignmentId), ['icmp-1']);
  assert.deepEqual(s.added.map((r) => r.draft.assignmentId), ['icmp-2']);
  assert.deepEqual(s.removed.map((r) => r.assignmentId), ['snmp-1']);
  assert.deepEqual(s.next.map((d) => d.assignmentId), ['icmp-1', 'icmp-2'], 'removed rows are not sent');
  assert.equal(rowStatus(removed, saved), 'removing');
  assert.equal(replacementSummary(saved, rows).dirty, false);
});

test('after a generation conflict, unsaved edits are kept on top of the latest saved list', () => {
  const previous = [record(), snmpRecord(), record({ assignmentId: 'icmp-gone' })];
  const latest = [record({ cadenceMs: 30000 }), snmpRecord({ cadenceMs: 600000 }), record({ assignmentId: 'icmp-other', entityId: E2 })];
  const rows = workingRowsFromSaved(previous);
  const working = [
    rows[0], // untouched: takes the latest saved values
    { ...rows[1], draft: { ...rows[1].draft, monitorDefinitionId: 'snmp-mine' } }, // edited: keeps my edit
    { ...rows[2], removed: true }, // removed by me and deleted elsewhere: disappears
    { key: 'new:1', removed: false, draft: { ...rows[0].draft, assignmentId: 'icmp-mine' } }, // my addition
  ];
  const rebased = rebaseWorkingRows(previous, latest, working);
  const byId = Object.fromEntries(rebased.map((r) => [r.draft.assignmentId, r]));
  assert.deepEqual(Object.keys(byId).sort(), ['icmp-1', 'icmp-mine', 'icmp-other', 'snmp-1']);
  assert.equal(byId['icmp-1'].draft.cadenceMs, 30000);
  assert.equal(byId['snmp-1'].draft.monitorDefinitionId, 'snmp-mine');
  assert.equal(rowStatus(byId['icmp-other'], latest), 'saved', 'an assignment added elsewhere is kept, not silently removed');
  const s = replacementSummary(latest, rebased);
  assert.deepEqual(s.removed, []);
  assert.deepEqual(s.added.map((r) => r.draft.assignmentId), ['icmp-mine']);
});

test('sync state reads as customer wording and never claims collection', () => {
  const fmt = (iso) => `at:${iso}`;
  const r = (o) => ({ sensorId: 'sensor-a', desiredGeneration: 3, desiredChecksum: 'a', appliedGeneration: 3, appliedChecksum: 'a', appliedAt: '2026-12-07T08:00:00Z', assignments: [], ...o });
  assert.equal(syncStateView(r({ desiredGeneration: 0, desiredChecksum: null, appliedGeneration: 0, appliedChecksum: null, appliedAt: null }), fmt).label, 'No assignments saved yet');
  assert.equal(syncStateView(r({ appliedGeneration: 0, appliedChecksum: null, appliedAt: null }), fmt).label, 'Never applied by this Sensor');
  const pending = syncStateView(r({ appliedGeneration: 2, appliedChecksum: 'b' }), fmt);
  assert.equal(pending.label, 'Waiting for the Sensor to apply');
  assert.match(pending.detail, /version 2 at at:2026/);
  assert.equal(syncStateView(r({}), fmt).label, 'In sync');
  for (const v of [pending, syncStateView(r({}), fmt)]) assert.doesNotMatch(`${v.label} ${v.detail}`, /collect|monitored|running|active/i);
});

test('credential profile eligibility and Sensor suggestions come only from profiles', () => {
  const profiles = [profile(), profile({ profileId: P2, status: 'REVOKED', allowedSensorIds: ['sensor-b', 'bad id'] })];
  assert.deepEqual(eligibleProfiles(profiles, 'sensor-a').map((p) => p.profileId), [P1]);
  assert.deepEqual(eligibleProfiles(profiles, 'sensor-b'), []);
  assert.match(noEligibleProfileReason(profiles, 'sensor-b'), /revoked/);
  assert.match(noEligibleProfileReason(profiles, 'sensor-z'), /No active credential profile allows this Sensor/);
  assert.match(noEligibleProfileReason([], 'sensor-a'), /no credential profiles/);
  assert.match(noEligibleProfileReason(null, 'sensor-a'), /could not be read/);
  assert.equal(noEligibleProfileReason(profiles, 'sensor-a'), null);
  assert.deepEqual(sensorIdsFromProfiles(profiles), ['sensor-a', 'sensor-b']);
  assert.equal(sensorIdIssue('sensor-a'), null);
  assert.ok(sensorIdIssue(''));
  assert.ok(sensorIdIssue('-bad'));
  assert.ok(sensorIdIssue('a/b'));
});

test('save failures map to the Sensor field, the named row and field, or a kept-edits message', () => {
  const saved = [record()];
  const rows = workingRowsFromSaved(saved);
  const added = { key: 'new:1', removed: false, draft: { ...rows[0].draft, assignmentId: 'icmp-2', entityId: E2 } };
  const working = [rows[0], added];
  const stale = saveFailureView(failure({ kind: 'stale', code: 'RECURRING_SCHEDULE_SENSOR_GENERATION_CONFLICT', httpStatus: 409 }), saved, working);
  assert.equal(stale.reload, true);
  assert.match(stale.title, /Nothing was saved/);
  assert.match(stale.message, /unsaved changes were kept/);
  const scope = saveFailureView(failure({ kind: 'forbidden', code: 'ERR_ENTITY_SCOPE_UNAUTHORIZED', entityRef: E2 }), saved, working);
  assert.deepEqual([scope.rowTarget.assignmentId, scope.rowTarget.field], ['icmp-2', 'entity']);
  const target = saveFailureView(failure({ kind: 'forbidden', code: 'ERR_RECURRING_TARGET_UNAUTHORIZED' }), saved, working);
  assert.deepEqual([target.rowTarget.assignmentId, target.rowTarget.field], ['icmp-2', 'target']);
  assert.match(target.message, /pre-activation checks/);
  const twoTouched = [{ ...rows[0], draft: { ...rows[0].draft, cadenceMs: 120000 } }, added];
  assert.equal(saveFailureView(failure({ kind: 'forbidden', code: 'ERR_RECURRING_TARGET_UNAUTHORIZED' }), saved, twoTouched).rowTarget, null);
  const protocol = saveFailureView(failure({ kind: 'forbidden', code: 'ERR_RECURRING_PROTOCOL_NOT_ALLOWED' }), saved, working);
  assert.equal(protocol.rowTarget.field, 'protocol');
  assert.ok(saveFailureView(failure({ kind: 'not-found', code: 'SENSOR_NOT_FOUND' }), saved, working).sensorIssue);
  assert.ok(saveFailureView(failure({ kind: 'validation', code: 'SENSOR_NOT_ACTIVE' }), saved, working).sensorIssue);
  const concealed = saveFailureView(failure({ kind: 'not-found', code: 'RESOURCE_NOT_FOUND' }), saved, working);
  assert.match(concealed.message, /not be permitted/);
  assert.equal(concealed.rowTarget, null);
  assert.equal(saveFailureView(failure({ kind: 'unavailable', code: 'TRANSPORT_FAILED' }), saved, working).retry, true);
  assert.equal(saveFailureView(failure({ kind: 'invalid-response', code: 'MALFORMED_RESPONSE' }), saved, working).reload, true);
});

test('read failures: unknown Sensor goes to the Sensor field; concealed 404 uses the availability notice', () => {
  assert.ok(readFailureView(failure({ kind: 'not-found', code: 'SENSOR_NOT_FOUND' })).sensorIssue);
  assert.equal(readFailureView(failure({ kind: 'not-found', code: 'RESOURCE_NOT_FOUND' })), null);
  assert.equal(readFailureView(failure({ kind: 'unavailable', code: 'DATABASE_UNAVAILABLE' })), null);
});

test('durations are shown in readable units', () => {
  assert.equal(formatMs(60000), '1 min');
  assert.equal(formatMs(5000), '5 s');
  assert.equal(formatMs(3600000), '1 h');
  assert.equal(formatMs(1500), '1,500 ms');
});
