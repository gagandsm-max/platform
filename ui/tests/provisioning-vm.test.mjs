/**
 * Provisioning & Discovery view-model: decision availability, customer failure wording,
 * discovery placement messaging, form validation and secret handling.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { knownBoundary } from '../.test-dist/platform/feature-availability.js';

import {
  APPROVED_AWAITING_PREFLIGHT_MESSAGE,
  DECISION_LABELS,
  EMPTY_CREDENTIAL_DRAFT,
  EMPTY_DISCOVERY_DRAFT,
  STALE_CANDIDATE_MESSAGE,
  clearCredentialSecrets,
  credentialFailure,
  credentialFormIssues,
  credentialFieldIssues,
  credentialInputFromDraft,
  decisionFailure,
  decisionFormIssues,
  decisionInputFromDraft,
  decisionPanelModel,
  decisionResultMessage,
  discoveryFormIssues,
  discoveryInputFromDraft,
  discoveryCancelFailure,
  discoveryCancelMessage,
  discoveryStatusView,
  discoverySubmitMessage,
  lifecycleLabel,
  parseListText,
  readFailureCopy,
  readDataState,
  snmpAvailability,
  technicalSummary,
} from '../.test-dist/platform/provisioning-vm.js';

const fail = (kind, extra = {}) => ({ kind, code: null, httpStatus: null, correlationId: null, fieldErrors: {}, issues: [], ...extra });
const result = (lifecycleState, provisioningStatus, decision = 'APPROVE') => ({
  decisionId: '018f0e0a-0000-7000-8000-0000000000d1',
  candidateId: '018f0e0a-0000-7000-8000-0000000000b1',
  decision,
  afterRevision: 2,
  lifecycleState,
  entityId: null,
  provisioningStatus,
});
const profile = (status) => ({
  profileId: '018f0e0a-0000-7000-8000-0000000000f1', tenantId: '018f0e0a-0000-7000-8000-0000000000a1', type: 'SNMP',
  displayName: 'core', status, revision: 1, allowedSensorIds: ['s1'], nonsecretParameters: {}, createdBy: null, updatedAt: null,
});

test('decision panel offers only allowed decisions and explains identity-conflict blocking', () => {
  const clean = decisionPanelModel({ lifecycleState: 'PENDING_APPROVAL', identityConflictState: 'NONE' });
  assert.deepEqual([...clean.decisions], ['APPROVE', 'UNMANAGED', 'REJECT', 'EXCLUDE']);
  assert.equal(clean.approveBlockedByConflict, false);
  assert.equal(clean.note, null);

  const conflict = decisionPanelModel({ lifecycleState: 'PENDING_APPROVAL', identityConflictState: 'HOSTNAME_COLLISION' });
  assert.ok(!conflict.decisions.includes('APPROVE'));
  assert.equal(conflict.approveBlockedByConflict, true);
  assert.match(conflict.note, /identity conflict is reconciled/);
});

test('reopen is the only decision for closed candidates and names the exclusion-reopen permission', () => {
  for (const state of ['EXCLUDED', 'REJECTED', 'UNMANAGED']) {
    const model = decisionPanelModel({ lifecycleState: state, identityConflictState: 'NONE' });
    assert.deepEqual([...model.decisions], ['REOPEN']);
    assert.equal(model.reopenRequiresPermission, true);
    assert.match(model.note, /exclusion-reopen permission/);
  }
});

test('approved and active candidates have no decisions and never claim activity unless ACTIVE', () => {
  const provisioning = decisionPanelModel({ lifecycleState: 'PROVISIONING', identityConflictState: 'NONE' });
  assert.equal(provisioning.decisions.length, 0);
  assert.match(provisioning.note, /pre-activation checks/);
  assert.doesNotMatch(provisioning.note, /\bis actively monitored\b/);
  assert.notEqual(lifecycleLabel('PROVISIONING'), 'Active');
  assert.equal(lifecycleLabel('ACTIVE'), 'Active');
  assert.equal(lifecycleLabel('SOMETHING_NEW'), 'Something new');
});

test('every decision requires a reason of 1..1000 characters', () => {
  const allowed = ['APPROVE', 'REJECT'];
  assert.match(decisionFormIssues({ decision: 'APPROVE', reason: '   ', displayName: '' }, allowed).reason, /Enter a reason/);
  assert.match(decisionFormIssues({ decision: 'REJECT', reason: 'x'.repeat(1001), displayName: '' }, allowed).reason, /1000/);
  assert.match(decisionFormIssues({ decision: null, reason: 'ok', displayName: '' }, allowed).decision, /Choose a decision/);
  assert.match(decisionFormIssues({ decision: 'EXCLUDE', reason: 'ok', displayName: '' }, allowed).decision, /Choose a decision/);
  assert.match(decisionFormIssues({ decision: 'APPROVE', reason: 'ok', displayName: 'n'.repeat(256) }, allowed).displayName, /255/);
  assert.deepEqual(decisionFormIssues({ decision: 'APPROVE', reason: 'Known switch', displayName: '' }, allowed), {});
});

test('decision input carries the loaded revision and a display name only for APPROVE', () => {
  const approve = decisionInputFromDraft({ decision: 'APPROVE', reason: '  ok  ', displayName: ' edge-1 ' }, 7);
  assert.deepEqual(approve, { decision: 'APPROVE', expectedRevision: 7, reason: 'ok', displayName: 'edge-1' });
  const reject = decisionInputFromDraft({ decision: 'REJECT', reason: 'no', displayName: 'ignored' }, 3);
  assert.equal(reject.displayName, null);
  assert.equal(decisionInputFromDraft({ decision: 'APPROVE', reason: 'ok', displayName: '  ' }, 1).displayName, null);
  assert.equal(DECISION_LABELS.EXCLUDE, 'Exclude permanently');
});

test('approval result states truthfully that monitoring is not yet active', () => {
  const message = decisionResultMessage(result('PROVISIONING', 'PENDING_PREFLIGHT'));
  assert.equal(message, APPROVED_AWAITING_PREFLIGHT_MESSAGE);
  assert.equal(message, 'Approved. Monitoring setup is waiting for pre-activation checks; this device is not yet actively monitored.');
  assert.doesNotMatch(decisionResultMessage(result('PROVISIONING', 'NOT_REQUESTED')), /\bis actively monitored\b/);
  assert.match(decisionResultMessage(result('ACTIVE', 'NOT_REQUESTED')), /actively monitored/);
  assert.match(decisionResultMessage(result('EXCLUDED', 'NOT_REQUESTED', 'EXCLUDE')), /Excluded permanently/);
  assert.match(decisionResultMessage(result('PENDING_APPROVAL', 'NOT_REQUESTED', 'REOPEN')), /back in the review queue/);
});

test('decision failures map to customer guidance with the right next action', () => {
  const stale = decisionFailure(fail('stale', { code: 'STALE_VERSION', httpStatus: 409 }), 'APPROVE');
  assert.equal(stale.message, STALE_CANDIDATE_MESSAGE);
  assert.equal(stale.message, 'This candidate changed since you opened it. Reload to see the latest before deciding.');
  assert.equal(stale.action, 'reload');
  assert.equal(decisionFailure(fail('stale', { httpStatus: 412 }), 'REJECT').action, 'reload');

  const hidden = decisionFailure(fail('not-found', { httpStatus: 404 }), 'APPROVE');
  assert.equal(hidden.state, 'permission-restricted');
  assert.match(hidden.message, /role does not allow|no longer exists/);
  assert.match(decisionFailure(fail('forbidden', { httpStatus: 403 }), 'REOPEN').message, /exclusion-reopen permission/);

  const expired = decisionFailure(fail('unauthenticated', { httpStatus: 401 }), 'APPROVE');
  assert.equal(expired.state, 'session-expired');
  assert.match(expired.message, /Sign in again/);

  const down = decisionFailure(fail('unavailable', { code: 'TRANSPORT_FAILED' }), 'APPROVE');
  assert.equal(down.action, 'retry');
  assert.match(down.message, /Try again/);
  assert.equal(decisionFailure(fail('invalid-response', { code: 'MALFORMED_RESPONSE' }), 'APPROVE').action, 'reload');
  for (const f of [stale, hidden, expired, down]) {
    assert.doesNotMatch(f.title + f.message, /STALE_VERSION|TRANSPORT_FAILED|HTTP \d/);
  }
});

test('technical summary keeps raw status, code and correlation for the details disclosure', () => {
  const summary = technicalSummary(fail('stale', { code: 'STALE_VERSION', httpStatus: 409, correlationId: 'corr-1', issues: ['x'] }));
  assert.match(summary, /HTTP 409/);
  assert.match(summary, /STALE_VERSION/);
  assert.match(summary, /corr-1/);
  assert.equal(technicalSummary(null), null);
});

test('read failures follow the shared data-state semantics', () => {
  assert.equal(readDataState({ loading: true, failure: null, itemCount: null }, 'collection'), 'loading');
  assert.equal(readDataState({ loading: false, failure: null, itemCount: 0 }, 'collection'), 'empty');
  assert.equal(readDataState({ loading: false, failure: null, itemCount: 2 }, 'collection'), 'normal');
  assert.equal(readDataState({ loading: false, failure: fail('unauthenticated'), itemCount: null }, 'collection'), 'session-expired');
  assert.equal(readDataState({ loading: false, failure: fail('forbidden'), itemCount: null }, 'collection'), 'permission-restricted');
  assert.equal(readDataState({ loading: false, failure: fail('not-found'), itemCount: null }, 'collection'), 'permission-restricted');
  assert.equal(readDataState({ loading: false, failure: fail('not-found'), itemCount: null }, 'item'), 'not-found');
  assert.equal(readDataState({ loading: false, failure: fail('unavailable'), itemCount: null }, 'collection'), 'source-unavailable');
  assert.equal(readDataState({ loading: false, failure: fail('invalid-response'), itemCount: null }, 'collection'), 'error');
  const copy = readFailureCopy(fail('unavailable'), 'collection');
  assert.equal(copy.title, 'Data source not connected');
  assert.equal(copy.action, 'retry');
  assert.match(readFailureCopy(fail('not-found'), 'item').message, /role does not allow/);
});

test('list text splits on newlines and commas and drops blanks', () => {
  assert.deepEqual(parseListText(' 10.0.0.1, 10.0.1.0/24\n\n  host-a \n,'), ['10.0.0.1', '10.0.1.0/24', 'host-a']);
  assert.deepEqual(parseListText(''), []);
});

test('discovery form validation is customer-worded and enforces client bounds', () => {
  const issues = discoveryFormIssues({ ...EMPTY_DISCOVERY_DRAFT, icmp: false, snmp: false, timeoutMs: '50', maxRetries: '9', siteId: 'site-1' });
  assert.match(issues.name, /Enter a name/);
  assert.match(issues.targets, /at least one/);
  assert.match(issues.methods, /at least one discovery method/);
  assert.match(issues.timeoutMs, /100 to 60000/);
  assert.match(issues.maxRetries, /0 to 5/);
  assert.match(issues.siteId, /Site ID/);
  const snmp = discoveryFormIssues({ ...EMPTY_DISCOVERY_DRAFT, name: 'n', targetsText: '10.0.0.1', snmp: true, credentialProfileId: '' });
  assert.match(snmp.credentialProfile, /credential profile/);
  const many = discoveryFormIssues({ ...EMPTY_DISCOVERY_DRAFT, name: 'n', targetsText: Array.from({ length: 257 }, (_, i) => `10.0.${i >> 8}.${i & 255}`).join('\n') });
  assert.match(many.targets, /256/);
  assert.deepEqual(discoveryFormIssues({ ...EMPTY_DISCOVERY_DRAFT, name: 'lab', targetsText: '10.0.0.0/30' }), {});
});

test('discovery input omits blank optional fields and SNMP credential when SNMP is off', () => {
  const input = discoveryInputFromDraft({ ...EMPTY_DISCOVERY_DRAFT, name: ' lab ', targetsText: '10.0.0.1', credentialProfileId: '018f0e0a-0000-7000-8000-0000000000f1' });
  assert.deepEqual(input, { name: 'lab', targets: ['10.0.0.1'], requestedMethods: ['ICMP'], credentialProfileRef: null, siteId: null, sensorPoolId: null, timeoutMs: null, maxRetries: null });
  const snmp = discoveryInputFromDraft({ ...EMPTY_DISCOVERY_DRAFT, name: 'lab', targetsText: '10.0.0.1', icmp: false, snmp: true, credentialProfileId: '018f0e0a-0000-7000-8000-0000000000f1', timeoutMs: '2000', maxRetries: '1' });
  assert.deepEqual(snmp.requestedMethods, ['SNMP']);
  assert.equal(snmp.credentialProfileRef, '018f0e0a-0000-7000-8000-0000000000f1');
  assert.equal(snmp.timeoutMs, 2000);
  assert.equal(snmp.maxRetries, 1);
});

test('SNMP availability depends on loaded active credential profiles', () => {
  assert.equal(snmpAvailability(null).enabled, false);
  assert.match(snmpAvailability(null).reason, /could not be loaded/);
  assert.equal(snmpAvailability([profile('REVOKED')]).enabled, false);
  assert.match(snmpAvailability([]).reason, /active credential profile/);
  const ok = snmpAvailability([profile('ACTIVE'), profile('REVOKED')]);
  assert.equal(ok.enabled, true);
  assert.equal(ok.usable.length, 1);
});

test('placement deferral is accepted-and-waiting, never running or completed', () => {
  for (const reason of ['ERR_NO_ELIGIBLE_SENSOR', 'DISCOVERY_POOL_PLACEMENT_UNAVAILABLE']) {
    const view = discoveryStatusView({ status: 'PENDING', failureReason: reason, assignedSensorId: null });
    assert.equal(view.label, 'Accepted, waiting for an eligible Sensor');
    assert.equal(view.waitingForSensor, true);
    assert.doesNotMatch(view.label + view.detail, /running|completed/i);
    const request = { status: 'PENDING', failureReason: reason, assignedSensorId: null };
    const message = discoverySubmitMessage({ kind: 'accepted-not-placed', request, reason });
    assert.match(message, /^Accepted, waiting for an eligible Sensor/);
    assert.doesNotMatch(message, /running|completed/i);
  }
  assert.doesNotMatch(discoveryStatusView({ status: 'ASSIGNED', failureReason: null, assignedSensorId: 's1' }).label, /running/i);
  assert.equal(discoveryStatusView({ status: 'RUNNING', failureReason: null, assignedSensorId: 's1' }).label, 'Running');
  assert.match(discoveryStatusView({ status: 'FAILED', failureReason: 'SNMP_TIMEOUT', assignedSensorId: 's1' }).detail, /Snmp timeout/);
  assert.match(discoverySubmitMessage({ kind: 'accepted-placed', request: { status: 'ASSIGNED', failureReason: null, assignedSensorId: 's1' } }), /assigned to a Sensor/);
  assert.equal(discoveryStatusView({ status: 'CANCELLED', failureReason: 'Operator stopped', assignedSensorId: null }).label, 'Cancelled');
  assert.match(discoveryCancelMessage({ name: 'Branch scan' }), /was cancelled/);
  assert.match(
    discoveryCancelFailure(fail('rejected', { code: 'INVALID_STATE_TRANSITION' })).message,
    /Completed or failed/,
  );
});

test('credential input sends only the material fields for the chosen version and level', () => {
  const v2 = credentialInputFromDraft({ ...EMPTY_CREDENTIAL_DRAFT, displayName: 'lab', sensorIdsText: 's1, s2', version: '2c', community: 'c0mmunity', username: 'stray', legacyAcknowledged: true });
  assert.deepEqual(v2.allowedSensorIds, ['s1', 's2']);
  assert.deepEqual(v2.material, { version: '2c', community: 'c0mmunity', legacyAcknowledged: true });
  const v3 = credentialInputFromDraft({ ...EMPTY_CREDENTIAL_DRAFT, displayName: 'lab', sensorIdsText: 's1', version: '3', username: 'ops', securityLevel: 'AUTH_NO_PRIV', authProtocol: 'SHA256', authSecret: 'authpass1', privacyProtocol: 'AES', privacySecret: 'privpass1', community: 'stray' });
  assert.deepEqual(v3.material, { version: '3', username: 'ops', securityLevel: 'AUTH_NO_PRIV', authProtocol: 'SHA256', authSecret: 'authpass1', legacyAcknowledged: false });
});

test('credential validation is customer-worded and secrets are cleared after submit', () => {
  const issues = credentialFormIssues({ ...EMPTY_CREDENTIAL_DRAFT, version: '3', securityLevel: 'AUTH_PRIV', username: 'ops', authProtocol: 'SHA256', authSecret: 'short', privacyProtocol: 'AES', privacySecret: 'privpass1' });
  assert.ok(issues.some((i) => /^Name/.test(i)));
  assert.ok(issues.some((i) => /Allowed Sensor IDs/.test(i)));
  assert.ok(issues.some((i) => /Authentication passphrase must be at least 8/.test(i)));
  assert.ok(issues.every((i) => !/material\.|allowedSensorIds|displayName/.test(i)), issues.join(' | '));
  const legacy = credentialFormIssues({ ...EMPTY_CREDENTIAL_DRAFT, displayName: 'lab', sensorIdsText: 's1', version: '2c', community: 'c' });
  assert.ok(legacy.some((i) => /legacy security acknowledgement/.test(i)), legacy.join(' | '));

  const cleared = clearCredentialSecrets({ ...EMPTY_CREDENTIAL_DRAFT, displayName: 'lab', community: 'c', authSecret: 'a', privacySecret: 'p' });
  assert.equal(cleared.community, '');
  assert.equal(cleared.authSecret, '');
  assert.equal(cleared.privacySecret, '');
  assert.equal(cleared.displayName, 'lab');
});

test('credential failures explain revision conflicts and discarded unsafe responses', () => {
  const stale = credentialFailure(fail('stale', { code: 'CREDENTIAL_REVISION_CONFLICT', httpStatus: 409 }), 'rotate');
  assert.match(stale.message, /changed since you opened it/);
  assert.equal(stale.action, 'reload');
  const secret = credentialFailure(fail('invalid-response', { code: 'SECRET_FIELD_PRESENT' }), 'read');
  assert.match(secret.message, /discarded/);
  assert.doesNotMatch(secret.message, /SECRET_FIELD_PRESENT/);
});

test('recurring monitoring shows saved assignments as blocked from collection, citing Sensors and the execution boundary', () => {
  const boundary = knownBoundary('recurring-execution');
  assert.equal(boundary.availability, 'blocked');
  assert.match(boundary.title, /not running/);
  assert.match(boundary.detail, /Sensor/);
  assert.match(boundary.detail, /No collected values are shown/);
  assert.equal(boundary.code, 'SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE');
  const preflight = knownBoundary('provisioning-preflight');
  assert.equal(preflight.availability, 'pending');
  assert.equal(preflight.code, 'PENDING_PREFLIGHT');
});

test('credential issues attach to the field they describe, never to a secret value', () => {
  const fields = credentialFieldIssues({ ...EMPTY_CREDENTIAL_DRAFT, version: '3', securityLevel: 'AUTH_PRIV', authSecret: 'short', privacySecret: 'privpass1' });
  assert.ok(fields.name, 'name issue');
  assert.ok(fields.sensors, 'sensor issue');
  assert.ok(fields.username, 'username issue');
  assert.ok(fields['auth-secret'], 'auth passphrase issue');
  for (const message of Object.values(fields)) {
    assert.doesNotMatch(message, /short|privpass1/);
    assert.doesNotMatch(message, /material\.|displayName|allowedSensorIds/);
  }
  const legacy = credentialFieldIssues({ ...EMPTY_CREDENTIAL_DRAFT, displayName: 'lab', sensorIdsText: 's1', version: '2c', community: 'community1' });
  assert.ok(legacy.legacy, 'legacy acknowledgement issue');
  assert.deepEqual(Object.keys(credentialFieldIssues({ ...EMPTY_CREDENTIAL_DRAFT, displayName: 'lab', sensorIdsText: 's1', version: '3', username: 'ops', authSecret: 'authpass1', privacySecret: 'privpass1' })), []);
  for (const version of ['1', '2c', '3']) {
    for (const securityLevel of ['AUTH_PRIV', 'AUTH_NO_PRIV', 'NO_AUTH_NO_PRIV']) {
      for (const authProtocol of ['SHA256', 'MD5', 'SHA']) {
        for (const privacyProtocol of ['AES', 'DES']) {
          for (const filled of [false, true]) {
            const value = filled ? 'secretpass1' : '';
            const draft = { ...EMPTY_CREDENTIAL_DRAFT, version, securityLevel, authProtocol, privacyProtocol,
              displayName: filled ? 'lab' : '', sensorIdsText: filled ? 's1' : '', community: value, username: filled ? 'ops' : '',
              authSecret: value, privacySecret: value, contextName: filled ? 'ctx' : '', legacyAcknowledged: filled };
            assert.equal(credentialFieldIssues(draft).form, undefined, JSON.stringify({ version, securityLevel, authProtocol, privacyProtocol, filled }));
          }
        }
      }
    }
  }
});
