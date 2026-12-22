/**
 * Browser clients for discovery, onboarding review, credential profiles and recurring
 * assignments. Contracts mirror Core at codex-backend/2b2fd8a (DiscoveryController,
 * OnboardingController/OnboardingPolicy, CredentialProfileController/SnmpCredentialMaterial,
 * RecurringScheduleController/RecurringScheduleBounds, ApiExceptionHandler, BrowserApiPaths).
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  DISCOVERY_METHODS,
  buildDiscoveryRequestBody,
  cancelDiscovery,
  discoveryCancelPath,
  discoveryCancelable,
  discoveryCandidatesPath,
  discoveryEvidencePath,
  discoveryRequestListPath,
  discoveryRequestPath,
  discoveryRequestsPath,
  getDiscoveryRequest,
  listDiscoveryCandidates,
  listDiscoveryEvidence,
  listDiscoveryRequests,
  submitDiscovery,
  validateDiscoveryCancelReason,
  validateDiscoveryInput,
} from '../.test-dist/platform/discovery-client.js';
import {
  ONBOARDING_STATES,
  allowedDecisions,
  decideCandidate,
  decisionRequiresExclusionReopenPermission,
  getOnboardingCandidate,
  listOnboardingCandidates,
  onboardingCandidateListPath,
  onboardingDecidePath,
  provisioningOutcome,
} from '../.test-dist/platform/onboarding-client.js';
import {
  createCredentialProfile,
  credentialProfileListPath,
  getCredentialProfile,
  legacyAcknowledgementRequired,
  listCredentialProfiles,
  revokeCredentialProfile,
  rotateCredentialProfile,
  snmpMaterialRequirements,
  validateCredentialWrite,
} from '../.test-dist/platform/credential-profile-client.js';
import {
  RECURRING_COLLECTION_EXECUTION,
  assignmentSyncState,
  getRecurringAssignments,
  recurringAssignmentsPath,
  replaceRecurringAssignments,
  validateAssignmentDraft,
} from '../.test-dist/platform/recurring-assignment-client.js';

const here = dirname(fileURLToPath(import.meta.url));
const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e0a-0000-7000-8000-0000000000b2';
const REQUEST = '018f0e0a-0000-7000-8000-0000000000d1';
const CANDIDATE = '018f0e0a-0000-7000-8000-0000000000c1';
const PROFILE = '018f0e0a-0000-7000-8000-0000000000f1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const DECISION = '018f0e0a-0000-7000-8000-00000000d0d0';
const SECRET = 'S3cr3t-Value-Never-Echo';

function json(body, status = 200, headers = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  });
}

function coreError(code, status, fieldErrors) {
  const body = { code, message: 'server message', correlationId: 'corr-1', timestamp: '2026-12-07T10:00:00Z' };
  if (fieldErrors) body.fieldErrors = fieldErrors;
  return json(body, status);
}

function recorder(handler) {
  const calls = [];
  const session = {
    evidenceClass: 'CONTROLLED_FIXTURE',
    transport: async (path, init) => {
      calls.push({ path, init });
      return handler(path, init, calls.length);
    },
  };
  return { session, calls };
}

function throwingSession() {
  return recorder(() => {
    throw new TypeError('network down');
  });
}

function lowerHeaders(init) {
  const out = {};
  for (const [k, v] of Object.entries(init.headers ?? {})) out[k.toLowerCase()] = v;
  return out;
}

function discoveryResponse(overrides = {}) {
  return {
    requestId: REQUEST,
    tenantId: TENANT,
    name: 'Branch scan',
    status: 'PENDING',
    correlationId: 'corr-1',
    idempotencyKey: 'idem-1',
    siteId: null,
    sensorPoolId: null,
    assignedSensorId: null,
    requestedMethods: ['ICMP'],
    credentialProfileRef: null,
    snmpPort: 161,
    timeoutMs: 3000,
    maxRetries: 2,
    createdBy: 'subject-1',
    createdAt: '2026-12-07T10:00:00Z',
    startedAt: null,
    completedAt: null,
    summary: { targetCount: 1 },
    failureReason: null,
    ...overrides,
  };
}

function page(items, overrides = {}) {
  return { items, page: 1, limit: 50, total: items.length, hasMore: false, ...overrides };
}

function discoveryCandidate(overrides = {}) {
  return {
    candidateId: CANDIDATE,
    tenantId: TENANT,
    requestId: REQUEST,
    targetAddress: '10.0.0.5',
    discoveredName: 'edge-1',
    sysObjectId: null,
    sysDescr: null,
    evidencedProtocols: ['ICMP'],
    attributes: {},
    confidence: 'MEDIUM',
    reviewStatus: 'PENDING_REVIEW',
    conflictDetected: false,
    conflictDetails: null,
    siteId: null,
    firstSeenAt: '2026-12-07T10:00:00Z',
    lastSeenAt: '2026-12-07T10:00:00Z',
    createdAt: '2026-12-07T10:00:00Z',
    updatedAt: '2026-12-07T10:00:00Z',
    ...overrides,
  };
}

function discoveryEvidence(overrides = {}) {
  return {
    evidenceId: '018f0e0a-0000-7000-8000-0000000000aa',
    tenantId: TENANT,
    requestId: REQUEST,
    targetId: '018f0e0a-0000-7000-8000-0000000000ab',
    sensorId: 'sensor-a',
    protocol: 'ICMP',
    method: 'ECHO',
    status: 'SUCCESS',
    reachabilityKind: 'OBSERVED',
    technicalCode: 'OK',
    attributes: { rttMs: 3 },
    durationMs: 12,
    observedAt: '2026-12-07T10:00:01Z',
    ...overrides,
  };
}

function onboardingCandidate(overrides = {}) {
  return {
    candidateId: CANDIDATE,
    tenantId: TENANT,
    sourceType: 'NETWORK_DISCOVERY',
    sourceRef: 'ref-1',
    entityId: null,
    lifecycleState: 'PENDING_APPROVAL',
    identityConflictState: 'NONE',
    discoveredName: 'edge-1',
    proposedDisplayName: null,
    proposedSiteId: null,
    revision: 7,
    firstSeenAt: '2026-12-07T10:00:00Z',
    lastSeenAt: '2026-12-07T10:00:00Z',
    ...overrides,
  };
}

function decisionResult(overrides = {}) {
  return {
    decisionId: DECISION,
    candidateId: CANDIDATE,
    decision: 'APPROVE',
    afterRevision: 8,
    lifecycleState: 'PROVISIONING',
    entityId: ENTITY,
    provisioningStatus: 'PENDING_PREFLIGHT',
    ...overrides,
  };
}

function credentialProfile(overrides = {}) {
  return {
    profileId: PROFILE,
    tenantId: TENANT,
    type: 'SNMP',
    displayName: 'Core switches v3',
    status: 'ACTIVE',
    revision: 3,
    allowedSensorIds: ['sensor-a'],
    nonsecretParameters: {
      version: '3',
      legacyAcknowledged: false,
      username: 'monitor',
      securityLevel: 'AUTH_PRIV',
      authProtocol: 'SHA256',
      privacyProtocol: 'AES',
      contextName: '',
    },
    createdBy: 'subject-1',
    updatedAt: '2026-12-07T10:00:00Z',
    ...overrides,
  };
}

function v3Write() {
  return {
    displayName: 'Core switches v3',
    allowedSensorIds: ['sensor-a'],
    material: {
      version: '3',
      username: 'monitor',
      securityLevel: 'AUTH_PRIV',
      authProtocol: 'SHA256',
      authSecret: SECRET,
      privacyProtocol: 'AES',
      privacySecret: `${SECRET}-p`,
      legacyAcknowledged: false,
    },
  };
}

function icmpDraft(overrides = {}) {
  return {
    assignmentId: 'icmp-edge-1',
    entityId: ENTITY,
    monitorDefinitionId: 'icmp-liveness',
    schedulingClass: 'LIVENESS',
    executionClass: 'NETWORK_POLL',
    cadenceMs: 60000,
    freshnessMs: 120000,
    phaseVersion: 1,
    executionTimeoutMs: 5000,
    protocol: 'ICMP',
    icmp: { target: '10.0.0.5', ipVersion: 4, samples: 3, timeoutMs: 1000 },
    ...overrides,
  };
}

function snmpDraft(overrides = {}) {
  return {
    assignmentId: 'snmp-edge-1',
    entityId: ENTITY,
    monitorDefinitionId: 'snmp-if',
    schedulingClass: 'OPERATIONAL_DETAIL',
    executionClass: 'NETWORK_POLL',
    cadenceMs: 300000,
    freshnessMs: 600000,
    phaseVersion: 1,
    executionTimeoutMs: 30000,
    credentialProfileRef: PROFILE,
    protocol: 'SNMP',
    snmp: {
      target: '10.0.0.5',
      port: 161,
      version: '3',
      operation: 'GET',
      oids: ['1.3.6.1.2.1.1.3.0'],
      timeoutMs: 2000,
      limits: { maxOids: 16, maxWalkEntries: 100, maxBulkRepetitions: 10, maxResults: 100, maxResultBytes: 65536 },
    },
    ...overrides,
  };
}

function assignmentsResponse(overrides = {}) {
  return {
    sensorId: 'sensor-a',
    desiredGeneration: 4,
    desiredChecksum: 'a'.repeat(64),
    appliedGeneration: 4,
    appliedChecksum: 'a'.repeat(64),
    appliedAt: '2026-12-07T10:00:00Z',
    assignments: [
      {
        ...icmpDraft(),
        credentialProfileRef: '',
        snmp: null,
        assignedBy: 'subject-1',
        assignedAt: '2026-12-07T09:00:00Z',
      },
    ],
    ...overrides,
  };
}

// ---------------------------------------------------------------- discovery

test('discovery path builders are exact, tenant-scoped and reject non-UUID identities', () => {
  assert.equal(discoveryRequestsPath(TENANT), `/api/v1/tenants/${TENANT}/discovery/requests`);
  assert.equal(discoveryRequestListPath(TENANT, 2, 25), `/api/v1/tenants/${TENANT}/discovery/requests?page=2&limit=25`);
  assert.equal(discoveryRequestPath(TENANT, REQUEST), `/api/v1/tenants/${TENANT}/discovery/requests/${REQUEST}`);
  assert.equal(
    discoveryCandidatesPath(TENANT, REQUEST, 1, 50),
    `/api/v1/tenants/${TENANT}/discovery/requests/${REQUEST}/candidates?page=1&limit=50`,
  );
  assert.equal(
    discoveryEvidencePath(TENANT, REQUEST, 1, 200),
    `/api/v1/tenants/${TENANT}/discovery/requests/${REQUEST}/evidence?page=1&limit=200`,
  );
  assert.equal(discoveryCancelPath(TENANT, REQUEST), `/api/v1/tenants/${TENANT}/discovery/${REQUEST}/cancel`);
  assert.throws(() => discoveryCancelPath(TENANT, '../x'));
  assert.throws(() => discoveryRequestsPath('not-a-uuid'));
  assert.throws(() => discoveryRequestPath(TENANT, '../x'));
  assert.throws(() => discoveryRequestListPath(TENANT, 0, 50));
  assert.throws(() => discoveryRequestListPath(TENANT, 1, 201));
  assert.deepEqual([...DISCOVERY_METHODS], ['ICMP', 'SNMP']);
  assert.equal(discoveryCancelable('PENDING'), true);
  assert.equal(discoveryCancelable('RUNNING'), true);
  assert.equal(discoveryCancelable('CANCELLED'), false);
  assert.equal(discoveryCancelable('COMPLETED'), false);
  assert.equal(discoveryCancelable('FAILED'), false);
});

test('cancelDiscovery posts allowlisted /discovery/{id}/cancel with reason and requires CANCELLED', async () => {
  const { session, calls } = recorder(() => json(discoveryResponse({ status: 'CANCELLED', failureReason: 'Operator stopped scan' })));
  const result = await cancelDiscovery(session, TENANT, REQUEST, 'Operator stopped scan');
  assert.equal(result.kind, 'cancelled');
  assert.equal(result.request.status, 'CANCELLED');
  assert.equal(calls.length, 1);
  assert.equal(calls[0].path, `/api/v1/tenants/${TENANT}/discovery/${REQUEST}/cancel`);
  assert.equal(calls[0].init.method, 'POST');
  assert.deepEqual(JSON.parse(calls[0].init.body), { reason: 'Operator stopped scan' });
  assert.ok(!calls[0].path.includes('/requests/'));

  const empty = await cancelDiscovery(recorder(() => json(discoveryResponse({ status: 'CANCELLED' }))).session, TENANT, REQUEST, '  ');
  assert.equal(empty.kind, 'invalid-input');
  assert.deepEqual(validateDiscoveryCancelReason(''), ['reason must contain 1..1000 characters']);

  const notCancelled = await cancelDiscovery(
    recorder(() => json(discoveryResponse({ status: 'PENDING' }))).session,
    TENANT,
    REQUEST,
    'stop',
  );
  assert.equal(notCancelled.kind, 'invalid-response');

  const terminal = await cancelDiscovery(
    recorder(() => coreError('INVALID_STATE_TRANSITION', 409)).session,
    TENANT,
    REQUEST,
    'too late',
  );
  assert.equal(terminal.kind, 'rejected');
  assert.equal(terminal.code, 'INVALID_STATE_TRANSITION');
});

test('submitDiscovery posts the allowlisted body with Idempotency-Key and no query string', async () => {
  const { session, calls } = recorder(() => json(discoveryResponse({ status: 'ASSIGNED', assignedSensorId: 'sensor-a' }), 202));
  const input = {
    name: 'Branch scan',
    targets: ['10.0.0.0/30'],
    requestedMethods: ['ICMP'],
    siteId: null,
    timeoutMs: 3000,
    createdBy: 'spoofed-actor',
    idempotencyKey: 'body-key',
  };
  const result = await submitDiscovery(session, TENANT, input, 'idem-1');
  assert.equal(result.kind, 'accepted-placed');
  assert.equal(result.request.assignedSensorId, 'sensor-a');
  assert.equal(calls.length, 1);
  const [{ path, init }] = calls;
  assert.equal(path, `/api/v1/tenants/${TENANT}/discovery/requests`);
  assert.ok(!path.includes('?'));
  assert.equal(init.method, 'POST');
  const headers = lowerHeaders(init);
  assert.equal(headers['idempotency-key'], 'idem-1');
  assert.equal(headers['content-type'], 'application/json');
  const body = JSON.parse(init.body);
  const allowed = new Set([
    'name', 'targets', 'requestedMethods', 'credentialProfileRef', 'siteId', 'sensorPoolId', 'snmpPort', 'timeoutMs', 'maxRetries',
  ]);
  for (const key of Object.keys(body)) assert.ok(allowed.has(key), `unexpected body field ${key}`);
  assert.equal(body.createdBy, undefined);
  assert.equal(body.idempotencyKey, undefined);
  assert.deepEqual(body.targets, ['10.0.0.0/30']);
  assert.deepEqual(body.requestedMethods, ['ICMP']);
  assert.deepEqual(Object.keys(buildDiscoveryRequestBody(input)).sort(), ['name', 'requestedMethods', 'targets', 'timeoutMs']);
});

test('202 PENDING without a Sensor maps to accepted-not-placed with the truthful deferral reason', async () => {
  for (const reason of ['ERR_NO_ELIGIBLE_SENSOR', 'DISCOVERY_POOL_PLACEMENT_UNAVAILABLE']) {
    const { session } = recorder(() => json(discoveryResponse({ failureReason: reason }), 202));
    const result = await submitDiscovery(session, TENANT, { name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'] }, 'k');
    assert.equal(result.kind, 'accepted-not-placed');
    assert.equal(result.reason, reason);
    assert.equal(result.request.status, 'PENDING');
    assert.equal(result.request.assignedSensorId, null);
  }
  const { session } = recorder(() => json(discoveryResponse(), 202));
  const unplaced = await submitDiscovery(session, TENANT, { name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'] }, 'k');
  assert.equal(unplaced.kind, 'accepted-not-placed');
  assert.equal(unplaced.reason, null);
});

test('discovery input validation blocks obvious shape errors before any request', async () => {
  const cases = [
    [{ name: 'n', targets: [], requestedMethods: ['ICMP'] }, 'k'],
    [{ name: 'n', targets: ['  '], requestedMethods: ['ICMP'] }, 'k'],
    [{ name: '', targets: ['10.0.0.5'], requestedMethods: ['ICMP'] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['SNMP'] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP', 'SNMP'] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ARP'] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: [] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['SNMP'], credentialProfileRef: 'not-a-uuid' }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'], snmpPort: 70000 }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'], timeoutMs: 50 }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'], maxRetries: 6 }, 'k'],
    [{ name: 'n', targets: Array.from({ length: 257 }, (_, i) => `10.0.${i >> 8}.${i & 255}`), requestedMethods: ['ICMP'] }, 'k'],
    [{ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'] }, '   '],
  ];
  for (const [input, key] of cases) {
    const { session, calls } = recorder(() => json(discoveryResponse(), 202));
    const result = await submitDiscovery(session, TENANT, input, key);
    assert.equal(result.kind, 'invalid-input', JSON.stringify(input));
    assert.ok(result.issues.length > 0);
    assert.equal(calls.length, 0);
  }
  assert.deepEqual(
    validateDiscoveryInput({ name: 'n', targets: ['10.0.0.5'], requestedMethods: ['SNMP'], credentialProfileRef: PROFILE }),
    [],
  );
});

test('submitDiscovery rejects cross-tenant or malformed responses and maps handler statuses', async () => {
  const input = { name: 'n', targets: ['10.0.0.5'], requestedMethods: ['ICMP'] };
  const cross = await submitDiscovery(recorder(() => json(discoveryResponse({ tenantId: TENANT_B }), 202)).session, TENANT, input, 'k');
  assert.equal(cross.kind, 'invalid-response');
  assert.equal(cross.code, 'CONTEXT_MISMATCH');
  const malformed = await submitDiscovery(recorder(() => json({ requestId: 'x' }, 202)).session, TENANT, input, 'k');
  assert.equal(malformed.kind, 'invalid-response');
  assert.equal(malformed.code, 'MALFORMED_RESPONSE');

  const table = [
    [coreError('VALIDATION_FAILED', 400, { targets: 'bad' }), 'validation', 'VALIDATION_FAILED'],
    [coreError('SSRF_TARGET_PROHIBITED', 400), 'validation', 'SSRF_TARGET_PROHIBITED'],
    [coreError('IDEMPOTENCY_CONFLICT', 409), 'conflict', 'IDEMPOTENCY_CONFLICT'],
    [coreError('CREDENTIAL_ACCESS_DENIED', 403), 'forbidden', 'CREDENTIAL_ACCESS_DENIED'],
    [coreError('RESOURCE_NOT_FOUND', 404), 'not-found', 'RESOURCE_NOT_FOUND'],
    [coreError('AUTH_REQUIRED', 401), 'unauthenticated', 'AUTH_REQUIRED'],
    [coreError('DATABASE_UNAVAILABLE', 503), 'unavailable', 'DATABASE_UNAVAILABLE'],
  ];
  for (const [response, kind, code] of table) {
    const result = await submitDiscovery(recorder(() => response.clone()).session, TENANT, input, 'k');
    assert.equal(result.kind, kind, code);
    assert.equal(result.code, code);
    assert.equal(result.httpStatus, response.status);
  }
  const validation = await submitDiscovery(recorder(() => coreError('VALIDATION_FAILED', 400, { targets: 'bad' })).session, TENANT, input, 'k');
  assert.deepEqual(validation.fieldErrors, { targets: 'bad' });

  const thrown = await submitDiscovery(throwingSession().session, TENANT, input, 'k');
  assert.equal(thrown.kind, 'unavailable');
  assert.equal(thrown.code, 'TRANSPORT_FAILED');
});

test('discovery reads are bodiless GETs and reject cross-tenant or mismatched records', async () => {
  const { session, calls } = recorder(() => json(page([discoveryResponse()])));
  const listed = await listDiscoveryRequests(session, TENANT, { page: 1, limit: 50 });
  assert.equal(listed.kind, 'ok');
  assert.equal(listed.page.items.length, 1);
  assert.equal(listed.page.items[0].requestId, REQUEST);
  assert.equal(calls[0].init.method, 'GET');
  assert.equal(calls[0].init.body, undefined);
  assert.equal(lowerHeaders(calls[0].init)['content-type'], undefined);
  assert.equal(calls[0].path, `/api/v1/tenants/${TENANT}/discovery/requests?page=1&limit=50`);

  const crossItem = await listDiscoveryRequests(recorder(() => json(page([discoveryResponse({ tenantId: TENANT_B })]))).session, TENANT, { page: 1, limit: 50 });
  assert.equal(crossItem.kind, 'invalid-response');
  assert.equal(crossItem.code, 'CONTEXT_MISMATCH');
  const windowMismatch = await listDiscoveryRequests(recorder(() => json(page([], { page: 2 }))).session, TENANT, { page: 1, limit: 50 });
  assert.equal(windowMismatch.kind, 'invalid-response');

  const detail = await getDiscoveryRequest(recorder(() => json(discoveryResponse())).session, TENANT, REQUEST);
  assert.equal(detail.kind, 'ok');
  assert.equal(detail.request.requestId, REQUEST);
  const otherRequest = await getDiscoveryRequest(recorder(() => json(discoveryResponse({ requestId: CANDIDATE }))).session, TENANT, REQUEST);
  assert.equal(otherRequest.kind, 'invalid-response');

  const candidates = await listDiscoveryCandidates(recorder(() => json(page([discoveryCandidate()]))).session, TENANT, REQUEST, { page: 1, limit: 50 });
  assert.equal(candidates.kind, 'ok');
  assert.equal(candidates.page.items[0].confidence, 'MEDIUM');
  const crossCandidate = await listDiscoveryCandidates(recorder(() => json(page([discoveryCandidate({ tenantId: TENANT_B })]))).session, TENANT, REQUEST, { page: 1, limit: 50 });
  assert.equal(crossCandidate.kind, 'invalid-response');
  const foreignRequest = await listDiscoveryCandidates(recorder(() => json(page([discoveryCandidate({ requestId: CANDIDATE })]))).session, TENANT, REQUEST, { page: 1, limit: 50 });
  assert.equal(foreignRequest.kind, 'invalid-response');

  const evidence = await listDiscoveryEvidence(recorder(() => json(page([discoveryEvidence()]))).session, TENANT, REQUEST, { page: 1, limit: 50 });
  assert.equal(evidence.kind, 'ok');
  assert.equal(evidence.page.items[0].reachabilityKind, 'OBSERVED');
  const crossEvidence = await listDiscoveryEvidence(recorder(() => json(page([discoveryEvidence({ tenantId: TENANT_B })]))).session, TENANT, REQUEST, { page: 1, limit: 50 });
  assert.equal(crossEvidence.kind, 'invalid-response');

  const thrown = await listDiscoveryRequests(throwingSession().session, TENANT, { page: 1, limit: 50 });
  assert.equal(thrown.kind, 'unavailable');
});

// ---------------------------------------------------------------- onboarding

test('onboarding list path restricts the state filter to the six service states', async () => {
  assert.deepEqual([...ONBOARDING_STATES], ['PENDING_APPROVAL', 'PROVISIONING', 'ACTIVE', 'UNMANAGED', 'REJECTED', 'EXCLUDED']);
  assert.equal(
    onboardingCandidateListPath(TENANT, { state: 'PENDING_APPROVAL', page: 1, limit: 50 }),
    `/api/v1/tenants/${TENANT}/onboarding/candidates?state=PENDING_APPROVAL&page=1&limit=50`,
  );
  assert.equal(onboardingCandidateListPath(TENANT, { page: 3, limit: 10 }), `/api/v1/tenants/${TENANT}/onboarding/candidates?page=3&limit=10`);
  const { session, calls } = recorder(() => json(page([onboardingCandidate()])));
  const bad = await listOnboardingCandidates(session, TENANT, { state: 'DISCOVERED', page: 1, limit: 50 });
  assert.equal(bad.kind, 'invalid-input');
  assert.equal(calls.length, 0);
  const ok = await listOnboardingCandidates(session, TENANT, { state: 'PENDING_APPROVAL', page: 1, limit: 50 });
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.page.items[0].revision, 7);
  assert.equal(calls[0].init.method, 'GET');
  const cross = await listOnboardingCandidates(recorder(() => json(page([onboardingCandidate({ tenantId: TENANT_B })]))).session, TENANT, { page: 1, limit: 50 });
  assert.equal(cross.kind, 'invalid-response');
  assert.equal(cross.code, 'CONTEXT_MISMATCH');
});

test('getOnboardingCandidate returns body revision and the quoted ETag revision', async () => {
  const ok = await getOnboardingCandidate(recorder(() => json(onboardingCandidate(), 200, { etag: '"7"' })).session, TENANT, CANDIDATE);
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.revision, 7);
  assert.equal(ok.etagRevision, 7);
  assert.equal(ok.candidate.candidateId, CANDIDATE);
  const mismatch = await getOnboardingCandidate(recorder(() => json(onboardingCandidate(), 200, { etag: '"6"' })).session, TENANT, CANDIDATE);
  assert.equal(mismatch.kind, 'invalid-response');
  const missing = await getOnboardingCandidate(recorder(() => json(onboardingCandidate())).session, TENANT, CANDIDATE);
  assert.equal(missing.kind, 'ok');
  assert.equal(missing.etagRevision, null);
  const notFound = await getOnboardingCandidate(recorder(() => coreError('RESOURCE_NOT_FOUND', 404)).session, TENANT, CANDIDATE);
  assert.equal(notFound.kind, 'not-found');
});

test('decideCandidate sends Idempotency-Key, quoted If-Match and the DecideRequest body only', async () => {
  assert.equal(onboardingDecidePath(TENANT, CANDIDATE), `/api/v1/tenants/${TENANT}/onboarding/candidates/${CANDIDATE}:decide`);
  const { session, calls } = recorder(() => json(decisionResult()));
  const result = await decideCandidate(session, TENANT, CANDIDATE, {
    decision: 'APPROVE', expectedRevision: 7, reason: 'Known branch router', displayName: 'Branch edge 1',
  }, 'decide-1');
  assert.equal(result.kind, 'decided');
  assert.equal(result.result.lifecycleState, 'PROVISIONING');
  assert.equal(result.result.provisioningStatus, 'PENDING_PREFLIGHT');
  assert.equal(provisioningOutcome(result.result), 'awaiting-preflight');
  const [{ path, init }] = calls;
  assert.equal(path, `/api/v1/tenants/${TENANT}/onboarding/candidates/${CANDIDATE}:decide`);
  assert.ok(!path.includes('?'));
  assert.equal(init.method, 'POST');
  const headers = lowerHeaders(init);
  assert.equal(headers['idempotency-key'], 'decide-1');
  assert.equal(headers['if-match'], '"7"');
  assert.equal(headers['content-type'], 'application/json');
  assert.deepEqual(JSON.parse(init.body), {
    decision: 'APPROVE', expectedRevision: 7, reason: 'Known branch router', displayName: 'Branch edge 1',
  });

  const { session: s2, calls: c2 } = recorder(() => json(decisionResult({ decision: 'REJECT', lifecycleState: 'REJECTED', entityId: null, provisioningStatus: 'NOT_REQUESTED' })));
  const rejected = await decideCandidate(s2, TENANT, CANDIDATE, { decision: 'REJECT', expectedRevision: 7, reason: 'Not ours' }, 'decide-2');
  assert.equal(rejected.kind, 'decided');
  assert.equal(provisioningOutcome(rejected.result), 'not-requested');
  assert.deepEqual(Object.keys(JSON.parse(c2[0].init.body)).sort(), ['decision', 'expectedRevision', 'reason']);

  const wrongCandidate = await decideCandidate(recorder(() => json(decisionResult({ candidateId: REQUEST }))).session, TENANT, CANDIDATE,
    { decision: 'APPROVE', expectedRevision: 7, reason: 'r' }, 'k');
  assert.equal(wrongCandidate.kind, 'invalid-response');
});

test('decideCandidate maps the handler statuses: STALE_VERSION is 409, never 412', async () => {
  const input = { decision: 'REOPEN', expectedRevision: 7, reason: 'Reverse exclusion' };
  const table = [
    [coreError('STALE_VERSION', 409), 'stale'],
    [coreError('IDEMPOTENCY_CONFLICT', 409), 'conflict'],
    [coreError('INVALID_TRANSITION', 409), 'rejected'],
    [coreError('IDENTITY_CONFLICT_REVIEW_REQUIRED', 409), 'rejected'],
    [coreError('SCOPE_NOT_AUTHORIZED', 403), 'forbidden'],
    [coreError('AUTH_REQUIRED', 401), 'unauthenticated'],
    [coreError('VALIDATION_FAILED', 400), 'validation'],
    [coreError('RESOURCE_NOT_FOUND', 404), 'not-found'],
    [coreError('DATABASE_UNAVAILABLE', 503), 'unavailable'],
    [new Response('', { status: 403 }), 'forbidden'],
  ];
  for (const [response, kind] of table) {
    const result = await decideCandidate(recorder(() => response.clone()).session, TENANT, CANDIDATE, input, 'k');
    assert.equal(result.kind, kind, `${response.status}`);
  }
  const forbidden = await decideCandidate(recorder(() => coreError('SCOPE_NOT_AUTHORIZED', 403)).session, TENANT, CANDIDATE, input, 'k');
  assert.equal(forbidden.code, 'SCOPE_NOT_AUTHORIZED');
  const thrown = await decideCandidate(throwingSession().session, TENANT, CANDIDATE, input, 'k');
  assert.equal(thrown.kind, 'unavailable');
  assert.equal(thrown.code, 'TRANSPORT_FAILED');
});

test('decideCandidate validates decision, revision, reason and displayName before sending', async () => {
  const bad = [
    { decision: 'APPROVE', expectedRevision: 7, reason: '   ' },
    { decision: 'APPROVE', expectedRevision: 7, reason: 'x'.repeat(1001) },
    { decision: 'APPROVE', expectedRevision: 0, reason: 'r' },
    { decision: 'APPROVE', expectedRevision: 1.5, reason: 'r' },
    { decision: 'ACTIVATE', expectedRevision: 7, reason: 'r' },
    { decision: 'APPROVE', expectedRevision: 7, reason: 'r', displayName: '' },
    { decision: 'APPROVE', expectedRevision: 7, reason: 'r', displayName: '   ' },
    { decision: 'APPROVE', expectedRevision: 7, reason: 'r', displayName: 'x'.repeat(256) },
  ];
  for (const input of bad) {
    const { session, calls } = recorder(() => json(decisionResult()));
    const result = await decideCandidate(session, TENANT, CANDIDATE, input, 'k');
    assert.equal(result.kind, 'invalid-input', JSON.stringify(input).slice(0, 80));
    assert.equal(calls.length, 0);
  }
  const { session, calls } = recorder(() => json(decisionResult()));
  assert.equal((await decideCandidate(session, TENANT, CANDIDATE, { decision: 'APPROVE', expectedRevision: 7, reason: 'r' }, '')).kind, 'invalid-input');
  assert.equal((await decideCandidate(session, TENANT, CANDIDATE, { decision: 'APPROVE', expectedRevision: 7, reason: 'r', displayName: 'x'.repeat(255) }, 'k')).kind, 'decided');
  assert.equal(calls.length, 1);
});

test('allowedDecisions mirrors OnboardingPolicy.transition per lifecycle state', () => {
  assert.deepEqual([...allowedDecisions('PENDING_APPROVAL', 'NONE')], ['APPROVE', 'UNMANAGED', 'REJECT', 'EXCLUDE']);
  assert.deepEqual([...allowedDecisions('PENDING_APPROVAL', 'REVIEW_REQUIRED')], ['UNMANAGED', 'REJECT', 'EXCLUDE']);
  assert.deepEqual([...allowedDecisions('PENDING_APPROVAL')], ['UNMANAGED', 'REJECT', 'EXCLUDE']);
  for (const state of ['EXCLUDED', 'REJECTED', 'UNMANAGED']) {
    assert.deepEqual([...allowedDecisions(state, 'NONE')], ['REOPEN']);
  }
  assert.deepEqual([...allowedDecisions('PROVISIONING', 'NONE')], []);
  assert.deepEqual([...allowedDecisions('ACTIVE', 'NONE')], []);
  assert.deepEqual([...allowedDecisions('SOMETHING_ELSE', 'NONE')], []);
  assert.equal(decisionRequiresExclusionReopenPermission('REOPEN'), true);
  assert.equal(decisionRequiresExclusionReopenPermission('APPROVE'), false);
});

// ---------------------------------------------------------------- credential profiles

test('credential profile list uses bounded limit/offset and parses a plain JSON array', async () => {
  assert.equal(credentialProfileListPath(TENANT, 50, 0), `/api/v1/tenants/${TENANT}/credential-profiles?limit=50&offset=0`);
  assert.throws(() => credentialProfileListPath(TENANT, 0, 0));
  assert.throws(() => credentialProfileListPath(TENANT, 101, 0));
  assert.throws(() => credentialProfileListPath(TENANT, 10, 100001));
  const { session, calls } = recorder(() => json([credentialProfile()], 200, { 'cache-control': 'no-store' }));
  const listed = await listCredentialProfiles(session, TENANT, { limit: 50, offset: 0 });
  assert.equal(listed.kind, 'ok');
  assert.equal(listed.noStore, true);
  assert.equal(listed.profiles[0].nonsecretParameters.securityLevel, 'AUTH_PRIV');
  assert.equal(calls[0].init.method, 'GET');
  assert.equal(calls[0].init.body, undefined);
  const invalid = await listCredentialProfiles(session, TENANT, { limit: 500, offset: 0 });
  assert.equal(invalid.kind, 'invalid-input');
  assert.equal(calls.length, 1);
  const cross = await listCredentialProfiles(recorder(() => json([credentialProfile({ tenantId: TENANT_B })])).session, TENANT, { limit: 50, offset: 0 });
  assert.equal(cross.kind, 'invalid-response');
  assert.equal(cross.code, 'CONTEXT_MISMATCH');
  const notArray = await listCredentialProfiles(recorder(() => json(page([credentialProfile()]))).session, TENANT, { limit: 50, offset: 0 });
  assert.equal(notArray.kind, 'invalid-response');
});

test('credential responses carrying secret-like or unknown fields are rejected, not surfaced', async () => {
  const leaks = [
    credentialProfile({ community: 'public' }),
    credentialProfile({ password: 'x' }),
    credentialProfile({ ciphertext: 'AAAA' }),
    credentialProfile({ material: { authSecret: SECRET } }),
    credentialProfile({ nonsecretParameters: { ...credentialProfile().nonsecretParameters, authSecret: SECRET } }),
    credentialProfile({ nonsecretParameters: { ...credentialProfile().nonsecretParameters, privacySecret: SECRET } }),
    credentialProfile({ nonsecretParameters: { ...credentialProfile().nonsecretParameters, community: 'public' } }),
    credentialProfile({ unexpectedField: 1 }),
  ];
  for (const leak of leaks) {
    const result = await getCredentialProfile(recorder(() => json(leak, 200, { etag: '"3"' })).session, TENANT, PROFILE);
    assert.equal(result.kind, 'invalid-response');
    assert.equal(result.code, 'SECRET_FIELD_PRESENT');
    assert.ok(!JSON.stringify(result).includes(SECRET));
    assert.ok(!JSON.stringify(result).includes('public'));
  }
  const ok = await getCredentialProfile(recorder(() => json(credentialProfile(), 200, { etag: '"3"', 'cache-control': 'no-store' })).session, TENANT, PROFILE);
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.etagRevision, 3);
  assert.equal(ok.profile.revision, 3);
});

test('create/rotate/revoke send exact paths and headers and never echo secret material', async () => {
  const { session, calls } = recorder((path) => {
    if (path.endsWith(':revoke')) return json(credentialProfile({ status: 'REVOKED', revision: 5 }), 200, { etag: '"5"' });
    if (path.endsWith(':rotate')) return json(credentialProfile({ revision: 4 }), 200, { etag: '"4"' });
    return json(credentialProfile({ revision: 1 }), 201);
  });
  const input = v3Write();
  const created = await createCredentialProfile(session, TENANT, input);
  assert.equal(created.kind, 'created');
  assert.ok(!JSON.stringify(created).includes(SECRET));
  assert.equal(calls[0].path, `/api/v1/tenants/${TENANT}/credential-profiles`);
  assert.equal(calls[0].init.method, 'POST');
  assert.equal(lowerHeaders(calls[0].init)['content-type'], 'application/json');
  const sent = JSON.parse(calls[0].init.body);
  assert.deepEqual(Object.keys(sent).sort(), ['allowedSensorIds', 'displayName', 'material']);
  assert.equal(sent.material.authSecret, SECRET);

  const rotated = await rotateCredentialProfile(session, TENANT, PROFILE, 3, v3Write());
  assert.equal(rotated.kind, 'rotated');
  assert.ok(!JSON.stringify(rotated).includes(SECRET));
  assert.equal(calls[1].path, `/api/v1/tenants/${TENANT}/credential-profiles/${PROFILE}:rotate`);
  assert.equal(lowerHeaders(calls[1].init)['if-match'], '"3"');
  assert.equal(calls[1].init.method, 'POST');

  const revoked = await revokeCredentialProfile(session, TENANT, PROFILE, 4);
  assert.equal(revoked.kind, 'revoked');
  assert.equal(revoked.profile.status, 'REVOKED');
  assert.equal(calls[2].path, `/api/v1/tenants/${TENANT}/credential-profiles/${PROFILE}:revoke`);
  assert.equal(lowerHeaders(calls[2].init)['if-match'], '"4"');
  assert.equal(calls[2].init.body, undefined);
  for (const call of calls) assert.ok(!call.path.includes('?'));

  const leakingCreate = await createCredentialProfile(recorder(() => json(credentialProfile({ community: SECRET }), 201)).session, TENANT, v3Write());
  assert.equal(leakingCreate.kind, 'invalid-response');
  assert.ok(!JSON.stringify(leakingCreate).includes(SECRET));
});

test('credential error mapping follows ApiExceptionHandler and failures never carry material', async () => {
  const table = [
    [coreError('CREDENTIAL_REVISION_CONFLICT', 409), 'stale'],
    [coreError('CREDENTIAL_ACCESS_DENIED', 403), 'forbidden'],
    [coreError('CREDENTIAL_STORE_UNAVAILABLE', 503), 'unavailable'],
    [coreError('VALIDATION_FAILED', 400), 'validation'],
    [coreError('AUTH_REQUIRED', 401), 'unauthenticated'],
    [coreError('RESOURCE_NOT_FOUND', 404), 'not-found'],
  ];
  for (const [response, kind] of table) {
    const rotated = await rotateCredentialProfile(recorder(() => response.clone()).session, TENANT, PROFILE, 3, v3Write());
    assert.equal(rotated.kind, kind);
    assert.ok(!JSON.stringify(rotated).includes(SECRET));
  }
  const thrown = await createCredentialProfile(throwingSession().session, TENANT, v3Write());
  assert.equal(thrown.kind, 'unavailable');
  assert.ok(!JSON.stringify(thrown).includes(SECRET));
  const badRevision = await revokeCredentialProfile(recorder(() => json(credentialProfile())).session, TENANT, PROFILE, 0);
  assert.equal(badRevision.kind, 'invalid-input');
});

test('SNMP material requirements and legacy acknowledgement mirror SnmpCredentialMaterial.validate', () => {
  const v2 = snmpMaterialRequirements('2c');
  assert.deepEqual([...v2.required], ['community']);
  assert.ok(v2.forbidden.includes('authSecret'));
  assert.ok(v2.forbidden.includes('username'));
  assert.equal(v2.legacyAcknowledgedRequired, true);
  assert.equal(snmpMaterialRequirements('1').legacyAcknowledgedRequired, true);

  const noAuth = snmpMaterialRequirements('3', 'NO_AUTH_NO_PRIV');
  assert.deepEqual([...noAuth.required], ['username', 'securityLevel']);
  assert.ok(noAuth.forbidden.includes('authSecret'));
  assert.ok(noAuth.forbidden.includes('community'));
  assert.equal(noAuth.legacyAcknowledgedRequired, true);

  const authNoPriv = snmpMaterialRequirements('3', 'AUTH_NO_PRIV');
  assert.deepEqual([...authNoPriv.required], ['username', 'securityLevel', 'authProtocol', 'authSecret']);
  assert.ok(authNoPriv.forbidden.includes('privacySecret'));
  assert.equal(authNoPriv.legacyAcknowledgedRequired, true);

  const authPriv = snmpMaterialRequirements('3', 'AUTH_PRIV');
  assert.deepEqual([...authPriv.required], ['username', 'securityLevel', 'authProtocol', 'authSecret', 'privacyProtocol', 'privacySecret']);
  assert.equal(authPriv.legacyAcknowledgedRequired, 'when-weak-algorithm');

  assert.equal(legacyAcknowledgementRequired({ version: '3', securityLevel: 'AUTH_PRIV', authProtocol: 'SHA256', privacyProtocol: 'AES' }), false);
  assert.equal(legacyAcknowledgementRequired({ version: '3', securityLevel: 'AUTH_PRIV', authProtocol: 'MD5', privacyProtocol: 'AES' }), true);
  assert.equal(legacyAcknowledgementRequired({ version: '3', securityLevel: 'AUTH_PRIV', authProtocol: 'SHA256', privacyProtocol: 'DES' }), true);
  assert.equal(legacyAcknowledgementRequired({ version: '2c' }), true);

  assert.deepEqual(validateCredentialWrite(v3Write()), []);
  const weak = v3Write();
  weak.material.authProtocol = 'SHA1';
  assert.ok(validateCredentialWrite(weak).length > 0);
  const v2NoAck = { displayName: 'v2', allowedSensorIds: ['sensor-a'], material: { version: '2c', community: SECRET, legacyAcknowledged: false } };
  const issues = validateCredentialWrite(v2NoAck);
  assert.ok(issues.length > 0);
  assert.ok(!JSON.stringify(issues).includes(SECRET));
  const shortSecret = v3Write();
  shortSecret.material.authSecret = 'short';
  assert.ok(validateCredentialWrite(shortSecret).length > 0);
  assert.ok(validateCredentialWrite({ ...v3Write(), allowedSensorIds: [] }).length > 0);
  assert.ok(validateCredentialWrite({ ...v3Write(), displayName: 'bad\nname' }).length > 0);
});

// ---------------------------------------------------------------- recurring assignments

test('recurring path validates sensorId against the browser allowlist pattern', async () => {
  assert.equal(recurringAssignmentsPath(TENANT, 'sensor-a.1_b'), `/api/v1/tenants/${TENANT}/sensors/sensor-a.1_b/recurring-assignments`);
  for (const bad of ['', '-lead', 'a/b', 'a b', 'x'.repeat(129), '../etc']) {
    assert.throws(() => recurringAssignmentsPath(TENANT, bad), bad);
  }
  const { session, calls } = recorder(() => json(assignmentsResponse()));
  const invalid = await getRecurringAssignments(session, TENANT, 'a/b');
  assert.equal(invalid.kind, 'invalid-input');
  assert.equal(calls.length, 0);
  const ok = await getRecurringAssignments(session, TENANT, 'sensor-a');
  assert.equal(ok.kind, 'ok');
  assert.equal(ok.assignments.desiredGeneration, 4);
  assert.equal(ok.assignments.assignments[0].icmp.samples, 3);
  assert.equal(calls[0].init.method, 'GET');
  assert.equal(calls[0].init.body, undefined);
  const otherSensor = await getRecurringAssignments(recorder(() => json(assignmentsResponse({ sensorId: 'sensor-b' }))).session, TENANT, 'sensor-a');
  assert.equal(otherSensor.kind, 'invalid-response');
  assert.equal(otherSensor.code, 'CONTEXT_MISMATCH');
});

test('replaceRecurringAssignments PUTs a full replacement with expectedGeneration CAS', async () => {
  const { session, calls } = recorder(() => json(assignmentsResponse({ desiredGeneration: 5, appliedGeneration: 4 })));
  const result = await replaceRecurringAssignments(session, TENANT, 'sensor-a', 4, [icmpDraft(), snmpDraft()]);
  assert.equal(result.kind, 'replaced');
  assert.equal(assignmentSyncState(result.assignments), 'pending-apply');
  const [{ path, init }] = calls;
  assert.equal(path, `/api/v1/tenants/${TENANT}/sensors/sensor-a/recurring-assignments`);
  assert.ok(!path.includes('?'));
  assert.equal(init.method, 'PUT');
  assert.equal(lowerHeaders(init)['content-type'], 'application/json');
  const body = JSON.parse(init.body);
  assert.deepEqual(Object.keys(body).sort(), ['assignments', 'expectedGeneration']);
  assert.equal(body.expectedGeneration, 4);
  assert.equal(body.assignments.length, 2);
  assert.equal(body.assignments[0].icmp.samples, 3);
  assert.equal(body.assignments[0].snmp, undefined);
  assert.equal(body.assignments[0].credentialProfileRef, undefined);
  assert.equal(body.assignments[1].credentialProfileRef, PROFILE);
  assert.equal(body.assignments[1].protocolParamsJson, undefined);

  const empty = await replaceRecurringAssignments(recorder(() => json(assignmentsResponse({ assignments: [] }))).session, TENANT, 'sensor-a', 4, []);
  assert.equal(empty.kind, 'replaced');
  const negative = await replaceRecurringAssignments(session, TENANT, 'sensor-a', -1, []);
  assert.equal(negative.kind, 'invalid-input');
  const duplicate = await replaceRecurringAssignments(session, TENANT, 'sensor-a', 4, [icmpDraft(), icmpDraft()]);
  assert.equal(duplicate.kind, 'invalid-input');
  assert.equal(calls.length, 1);
});

test('ICMP and schedule bounds mirror IcmpParams and RecurringScheduleBounds', () => {
  assert.deepEqual(validateAssignmentDraft(icmpDraft()), []);
  assert.deepEqual(validateAssignmentDraft(icmpDraft({ executionTimeoutMs: 10000, icmp: { target: '10.0.0.5', ipVersion: 4, samples: 8, timeoutMs: 1250 } })), []);
  assert.deepEqual(validateAssignmentDraft(snmpDraft()), []);
  const bad = [
    icmpDraft({ icmp: { target: '10.0.0.5', ipVersion: 4, samples: 9, timeoutMs: 100 } }),
    icmpDraft({ icmp: { target: '10.0.0.5', ipVersion: 4, samples: 0, timeoutMs: 100 } }),
    icmpDraft({ executionTimeoutMs: 10001, icmp: { target: '10.0.0.5', ipVersion: 4, samples: 1, timeoutMs: 100 } }),
    icmpDraft({ executionTimeoutMs: 2999, icmp: { target: '10.0.0.5', ipVersion: 4, samples: 3, timeoutMs: 1000 } }),
    icmpDraft({ icmp: { target: '10.0.0.5', ipVersion: 4, samples: 1, timeoutMs: 10001 } }),
    icmpDraft({ icmp: { target: 'edge.example.com', ipVersion: 4, samples: 1, timeoutMs: 100 } }),
    icmpDraft({ icmp: { target: '10.0.0.5', ipVersion: 6, samples: 1, timeoutMs: 100 } }),
    icmpDraft({ credentialProfileRef: PROFILE }),
    icmpDraft({ snmp: snmpDraft().snmp }),
    icmpDraft({ icmp: undefined }),
    icmpDraft({ executionClass: 'INFRA' }),
    icmpDraft({ schedulingClass: 'EVERY_SECOND' }),
    icmpDraft({ cadenceMs: 999 }),
    icmpDraft({ cadenceMs: 86400001 }),
    icmpDraft({ freshnessMs: 0 }),
    icmpDraft({ phaseVersion: 0 }),
    icmpDraft({ entityId: 'not-a-uuid' }),
    icmpDraft({ assignmentId: 'x'.repeat(129) }),
    icmpDraft({ protocol: 'HTTP' }),
    snmpDraft({ credentialProfileRef: '' }),
    snmpDraft({ icmp: icmpDraft().icmp }),
    snmpDraft({ snmp: { ...snmpDraft().snmp, version: '4' } }),
    snmpDraft({ snmp: { ...snmpDraft().snmp, oids: [] } }),
    snmpDraft({ snmp: { ...snmpDraft().snmp, port: 0 } }),
    snmpDraft({ snmp: { ...snmpDraft().snmp, timeoutMs: 60001 } }),
    snmpDraft({ snmp: { ...snmpDraft().snmp, limits: { ...snmpDraft().snmp.limits, maxResults: 0 } } }),
    snmpDraft({ executionTimeoutMs: 3600001 }),
  ];
  for (const draft of bad) {
    assert.ok(validateAssignmentDraft(draft).length > 0, JSON.stringify(draft).slice(0, 160));
  }
  assert.deepEqual(validateAssignmentDraft(icmpDraft({ icmp: { target: '2001:db8::5', ipVersion: 6, samples: 1, timeoutMs: 100 } })), []);
});

test('recurring error mapping follows ApiExceptionHandler codes', async () => {
  const table = [
    [coreError('RECURRING_SCHEDULE_SENSOR_GENERATION_CONFLICT', 409), 'stale'],
    [coreError('ERR_RECURRING_TARGET_UNAUTHORIZED', 403), 'forbidden'],
    [coreError('ERR_ENTITY_SCOPE_UNAUTHORIZED', 403), 'forbidden'],
    [coreError('ERR_RECURRING_PROTOCOL_NOT_ALLOWED', 403), 'forbidden'],
    [coreError('SENSOR_NOT_FOUND', 404), 'not-found'],
    [coreError('SENSOR_NOT_ACTIVE', 400), 'validation'],
    [coreError('ERR_SENSOR_ENTITY_INVALID', 400), 'validation'],
    [coreError('DATABASE_UNAVAILABLE', 503), 'unavailable'],
  ];
  for (const [response, kind] of table) {
    const result = await replaceRecurringAssignments(recorder(() => response.clone()).session, TENANT, 'sensor-a', 4, [icmpDraft()]);
    assert.equal(result.kind, kind);
  }
  const thrown = await replaceRecurringAssignments(throwingSession().session, TENANT, 'sensor-a', 4, [icmpDraft()]);
  assert.equal(thrown.kind, 'unavailable');
  const thrownGet = await getRecurringAssignments(throwingSession().session, TENANT, 'sensor-a');
  assert.equal(thrownGet.kind, 'unavailable');
});

test('assignmentSyncState distinguishes nothing-saved, in-sync, pending-apply and never-applied', () => {
  assert.equal(assignmentSyncState(assignmentsResponse()), 'in-sync');
  assert.equal(assignmentSyncState(assignmentsResponse({ desiredGeneration: 5 })), 'pending-apply');
  assert.equal(assignmentSyncState(assignmentsResponse({ appliedChecksum: 'b'.repeat(64) })), 'pending-apply');
  assert.equal(assignmentSyncState(assignmentsResponse({ appliedGeneration: 0, appliedChecksum: null, appliedAt: null })), 'never-applied');
  assert.equal(assignmentSyncState(assignmentsResponse({
    desiredGeneration: 0, desiredChecksum: null, appliedGeneration: 0, appliedChecksum: null, appliedAt: null, assignments: [],
  })), 'nothing-saved');
});

test('recurring collection execution is reported as blocked, never as running', () => {
  assert.equal(RECURRING_COLLECTION_EXECUTION.status, 'BLOCKED');
  assert.equal(RECURRING_COLLECTION_EXECUTION.code, 'SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE');
});

test('client modules never log and never call non-allowlisted legacy discovery mutations', () => {
  for (const file of ['discovery-client.ts', 'onboarding-client.ts', 'credential-profile-client.ts', 'recurring-assignment-client.ts', 'core-api-http.ts']) {
    const source = readFileSync(join(here, '..', 'src', 'platform', file), 'utf8');
    assert.ok(!/\bconsole\./.test(source), `${file} must not log`);
    // Codex 62e93ac BrowserApiPaths allowlists POST /discovery/{uuid}/cancel only.
    assert.ok(!source.includes(':cancel'), `${file} must not call colon-cancel`);
    assert.ok(!/discovery\/requests\/[^"'`\s]+\/cancel/.test(source), `${file} must not cancel under /requests/`);
    if (file === 'discovery-client.ts') {
      assert.match(source, /\/discovery\/\$\{encodeURIComponent\(requestId\)\}\/cancel/, 'discovery-client must wire allowlisted cancel');
      assert.ok(!/discovery\/requests\/\$\{[^}]+\}\/cancel/.test(source), 'discovery cancel must not nest under /requests/');
    } else {
      assert.ok(!source.includes('/cancel'), `${file} must not call cancel`);
    }
    assert.ok(!/localStorage|sessionStorage/.test(source), `${file} must not persist data`);
  }
});
