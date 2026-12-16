/**
 * Sites read + onboarding :activate clients against Codex 62e93ac contracts.
 */
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  getSite,
  listSites,
  listSitesQuery,
  sitePath,
  sitesPath,
} from '../.test-dist/platform/sites-client.js';
import {
  activateCandidate,
  activationEligible,
  onboardingActivatePath,
  parseActivationResult,
  validateActivationInput,
} from '../.test-dist/platform/onboarding-client.js';
import {
  activationBlockerLabel,
  activationFormIssues,
  activationInputFromDraft,
  activationResultMessage,
  decisionPanelModel,
} from '../.test-dist/platform/provisioning-vm.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const SITE = '018f0e0a-0000-7000-8000-0000000000c8';
const CANDIDATE = '018f0e0a-0000-7000-8000-0000000000b4';
const PROFILE = '018f0e0a-0000-7000-8000-0000000000f9';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e8';
const REQUEST = '018f0e0a-0000-7000-8000-0000000000a9';

const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status,
  headers: { 'Content-Type': 'application/json' },
});

const sessionOf = (handler) => ({
  evidenceClass: 'CONTROLLED_FIXTURE',
  transport: async (path, init) => handler(path, init || {}),
});

test('sites path and query match SiteController bounds', () => {
  assert.equal(sitesPath(T), `/api/v1/tenants/${T}/sites`);
  assert.equal(sitePath(T, SITE), `/api/v1/tenants/${T}/sites/${SITE}`);
  assert.equal(listSitesQuery(1, 50), 'page=1&limit=50');
  assert.throws(() => listSitesQuery(0, 50));
  assert.throws(() => listSitesQuery(1, 201));
});

test('listSites and getSite parse SiteResponse and reject cross-tenant rows', async () => {
  const session = sessionOf((path) => {
    if (path.includes(`/${SITE}`)) {
      return json({
        siteId: SITE,
        tenantId: T,
        parentSiteId: null,
        name: 'Lab rack 4',
        description: null,
        timezone: 'UTC',
        createdAt: '2026-12-07T08:00:00Z',
        updatedAt: '2026-12-07T08:00:00Z',
      });
    }
    assert.match(path, /\/sites\?page=1&limit=50$/);
    return json({
      items: [{
        siteId: SITE,
        tenantId: T,
        parentSiteId: null,
        name: 'Lab rack 4',
        description: null,
        timezone: 'UTC',
        createdAt: '2026-12-07T08:00:00Z',
        updatedAt: '2026-12-07T08:00:00Z',
      }],
      page: 1,
      limit: 50,
      total: 1,
      hasMore: false,
    });
  });
  const listed = await listSites(session, T, { page: 1, limit: 50 });
  assert.equal(listed.kind, 'ok');
  assert.equal(listed.page.items[0].name, 'Lab rack 4');
  const got = await getSite(session, T, SITE);
  assert.equal(got.kind, 'ok');
  assert.equal(got.site.siteId, SITE);

  const bad = sessionOf(() => json({
    items: [{
      siteId: SITE,
      tenantId: '018f0e0a-0000-7000-8000-0000000000ff',
      parentSiteId: null,
      name: 'x',
      description: null,
      timezone: null,
      createdAt: null,
      updatedAt: null,
    }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  }));
  assert.equal((await listSites(bad, T, { page: 1, limit: 50 })).kind, 'invalid-response');
});

test('activationEligible requires PROVISIONING + NONE + entityId', () => {
  assert.equal(activationEligible({
    lifecycleState: 'PROVISIONING',
    identityConflictState: 'NONE',
    entityId: ENTITY,
  }), true);
  assert.equal(activationEligible({
    lifecycleState: 'PROVISIONING',
    identityConflictState: 'NONE',
    entityId: null,
  }), false);
  assert.equal(activationEligible({
    lifecycleState: 'PENDING_APPROVAL',
    identityConflictState: 'NONE',
    entityId: ENTITY,
  }), false);
  assert.equal(activationEligible({
    lifecycleState: 'PROVISIONING',
    identityConflictState: 'HOSTNAME_COLLISION',
    entityId: ENTITY,
  }), false);
});

test('validateActivationInput and activateCandidate POST :activate with PREFLIGHT blockers', async () => {
  assert.equal(onboardingActivatePath(T, CANDIDATE), `/api/v1/tenants/${T}/onboarding/candidates/${CANDIDATE}:activate`);
  assert.deepEqual(validateActivationInput({
    expectedRevision: 4,
    reason: 'Lab activation',
    selection: { profileId: PROFILE, profileVersion: 1, sensorId: 'fixture-sensor-1', credentialProfileRef: null },
  }), []);
  assert.ok(validateActivationInput({
    expectedRevision: 4,
    reason: '',
    selection: { profileId: 'not-uuid', profileVersion: 0, sensorId: '', credentialProfileRef: 'x' },
  }).length >= 4);

  let sent;
  const session = sessionOf((path, init) => {
    sent = { path, method: init.method, headers: init.headers, body: JSON.parse(init.body) };
    return json({
      requestId: REQUEST,
      candidateId: CANDIDATE,
      candidateRevision: 4,
      state: 'PREFLIGHT',
      blockers: ['PROVISIONING_AUTHORITY_UNAVAILABLE'],
    });
  });
  const result = await activateCandidate(session, T, CANDIDATE, {
    expectedRevision: 4,
    reason: 'Lab activation',
    selection: { profileId: PROFILE, profileVersion: 1, sensorId: 'fixture-sensor-1', credentialProfileRef: null },
  }, 'activate-key-1');
  assert.equal(result.kind, 'activated');
  assert.equal(result.result.state, 'PREFLIGHT');
  assert.deepEqual(result.result.blockers, ['PROVISIONING_AUTHORITY_UNAVAILABLE']);
  assert.equal(sent.method, 'POST');
  assert.equal(sent.headers['If-Match'], '"4"');
  assert.equal(sent.headers['Idempotency-Key'], 'activate-key-1');
  assert.equal(sent.body.selection.sensorId, 'fixture-sensor-1');
  assert.equal(sent.body.selection.credentialProfileRef, null);
});

test('parseActivationResult rejects ACTIVE with blockers and PREFLIGHT without blockers', () => {
  assert.throws(() => parseActivationResult({
    requestId: REQUEST,
    candidateId: CANDIDATE,
    candidateRevision: 5,
    state: 'ACTIVE',
    blockers: ['X'],
  }, CANDIDATE));
  assert.throws(() => parseActivationResult({
    requestId: REQUEST,
    candidateId: CANDIDATE,
    candidateRevision: 4,
    state: 'PREFLIGHT',
    blockers: [],
  }, CANDIDATE));
});

test('activation form/vm copy never claims ACTIVE for PREFLIGHT', () => {
  const draft = {
    profileId: PROFILE,
    profileVersion: '1',
    sensorId: 'fixture-sensor-1',
    credentialProfileRef: '',
    reason: 'Enable monitoring for lab router',
  };
  assert.deepEqual(activationFormIssues(draft), {});
  const input = activationInputFromDraft(draft, 4);
  assert.equal(input.selection.credentialProfileRef, null);
  const message = activationResultMessage({
    requestId: REQUEST,
    candidateId: CANDIDATE,
    candidateRevision: 4,
    state: 'PREFLIGHT',
    blockers: ['PROVISIONING_AUTHORITY_UNAVAILABLE'],
  });
  assert.match(message, /PREFLIGHT/);
  assert.doesNotMatch(message, /now actively monitored/);
  assert.match(activationBlockerLabel('PROVISIONING_AUTHORITY_UNAVAILABLE'), /not monitored/);

  const panel = decisionPanelModel({
    lifecycleState: 'PROVISIONING',
    identityConflictState: 'NONE',
    entityId: ENTITY,
  });
  assert.equal(panel.decisions.length, 0);
  assert.match(panel.note, /Request activation below/);
  assert.match(panel.note, /not actively monitored/);
});
