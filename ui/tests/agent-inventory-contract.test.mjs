/**
 * Agent inventory client against Codex c732afb7 / composition DTO shapes.
 * Opaque IDs (e.g. branch/@ node) must parse in list and resolve via ?agentId=.
 */
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  AGENT_PATH_SAFE_ID_PATTERN,
  agentDetailPath,
  agentLabel,
  agentsPath,
  getAgent,
  isOpaqueAgentId,
  isPathSafeAgentId,
  listAgents,
  listAgentsQuery,
} from '../.test-dist/platform/agent-inventory-client.js';

const T = '018f0e0a-0000-7000-8000-0000000000a1';
const SITE = '018f0e0a-0000-7000-8000-0000000000b1';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000c1';
const OPAQUE = 'branch/@ node';

const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status,
  headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' },
});

const sessionOf = (handler) => ({
  evidenceClass: 'CONTROLLED_FIXTURE',
  transport: async (path, init) => handler(path, init || {}),
});

const sample = (agentId) => ({
  agentId,
  tenantId: T,
  siteId: SITE,
  controlStatus: 'ACTIVE',
  entityId: ENTITY,
  bindingState: 'BOUND',
  systemName: 'linux-app-01 (fixture)',
  firstEnrolledAt: '2026-12-07T08:00:00Z',
  lastHeartbeatAt: '2026-12-07T08:05:00Z',
  sensorId: 'fixture-sensor-1',
  assignmentGeneration: 3,
  assignmentStatus: 'ACTIVE',
});

test('agents path and query match AgentInventoryController bounds', () => {
  assert.equal(agentsPath(T), `/api/v1/tenants/${T}/agents`);
  assert.equal(agentDetailPath(T, 'fixture-agent-1'), `/api/v1/tenants/${T}/agents/fixture-agent-1`);
  assert.equal(listAgentsQuery(1, 50), 'page=1&limit=50');
  assert.equal(
    listAgentsQuery(1, 50, OPAQUE),
    `page=1&limit=50&agentId=${encodeURIComponent(OPAQUE)}`,
  );
  assert.equal(isPathSafeAgentId('fixture-agent-1'), true);
  assert.equal(isPathSafeAgentId(OPAQUE), false);
  assert.equal(isOpaqueAgentId(OPAQUE), true);
  assert.equal(isOpaqueAgentId(''), false);
  assert.equal(isOpaqueAgentId(' x '), false);
  assert.equal(AGENT_PATH_SAFE_ID_PATTERN.test('../evil'), false);
  assert.throws(() => agentDetailPath(T, OPAQUE));
  assert.throws(() => listAgentsQuery(0, 50));
  assert.throws(() => listAgentsQuery(1, 201));
});

test('listAgents parses mixed path-safe and opaque IDs without rejecting the page', async () => {
  const session = sessionOf((path) => {
    assert.match(path, /\/agents\?page=1&limit=50$/);
    return json({
      items: [sample('fixture-agent-1'), sample(OPAQUE)],
      page: 1,
      limit: 50,
      total: 2,
      hasMore: false,
    });
  });
  const result = await listAgents(session, T, { page: 1, limit: 50 });
  assert.equal(result.kind, 'ok');
  assert.equal(result.page.items.length, 2);
  assert.equal(result.page.items[0].agentId, 'fixture-agent-1');
  assert.equal(result.page.items[1].agentId, OPAQUE);
  assert.match(agentLabel(result.page.items[1]), /control inventory/);
  assert.doesNotMatch(agentLabel(result.page.items[1]), /DOWN|CPU|buffer/i);

  const cross = sessionOf(() => json({
    items: [{ ...sample('fixture-agent-1'), tenantId: '018f0e0a-0000-7000-8000-0000000000ff' }],
    page: 1,
    limit: 50,
    total: 1,
    hasMore: false,
  }));
  const bad = await listAgents(cross, T, { page: 1, limit: 50 });
  assert.notEqual(bad.kind, 'ok');
});

test('getAgent uses path for safe IDs and exact query filter for opaque IDs', async () => {
  const pathHits = [];
  const session = sessionOf((path) => {
    pathHits.push(path);
    if (path.includes(`/agents/${encodeURIComponent('fixture-agent-1')}`) && !path.includes('?')) {
      return json(sample('fixture-agent-1'));
    }
    if (path.includes(`agentId=${encodeURIComponent(OPAQUE)}`)) {
      return json({
        items: [sample(OPAQUE)],
        page: 1,
        limit: 1,
        total: 1,
        hasMore: false,
      });
    }
    return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
  });

  const safe = await getAgent(session, T, 'fixture-agent-1');
  assert.equal(safe.kind, 'ok');
  assert.equal(safe.agent.agentId, 'fixture-agent-1');
  assert.ok(pathHits.some((p) => p.endsWith('/agents/fixture-agent-1')));

  const opaque = await getAgent(session, T, OPAQUE);
  assert.equal(opaque.kind, 'ok');
  assert.equal(opaque.agent.agentId, OPAQUE);
  assert.ok(pathHits.some((p) => p.includes(`agentId=${encodeURIComponent(OPAQUE)}`)));
  assert.ok(!pathHits.some((p) => p.includes('/agents/branch')));
});

test('getAgent parses nullable fields and surfaces concealed 404 as not-found', async () => {
  const session = sessionOf((path) => {
    assert.match(path, /\/agents\/fixture-agent-1$/);
    return json({
      ...sample('fixture-agent-1'),
      siteId: null,
      entityId: null,
      bindingState: null,
      systemName: null,
      firstEnrolledAt: null,
      lastHeartbeatAt: null,
      sensorId: null,
      assignmentGeneration: null,
      assignmentStatus: null,
    });
  });
  const result = await getAgent(session, T, 'fixture-agent-1');
  assert.equal(result.kind, 'ok');
  assert.equal(result.agent.systemName, null);
  assert.equal(result.agent.assignmentGeneration, null);

  const missing = sessionOf(() => json({ code: 'RESOURCE_NOT_FOUND', message: 'Agent not found' }, 404));
  const denied = await getAgent(missing, T, 'fixture-agent-1');
  assert.equal(denied.kind, 'not-found');
});

test('getAgent rejects same-tenant wrong agentId on path-safe and opaque detail paths', async () => {
  const wrongSafe = sessionOf(() => json(sample('fixture-agent-other')));
  const safeMismatch = await getAgent(wrongSafe, T, 'fixture-agent-1');
  assert.equal(safeMismatch.kind, 'invalid-response');
  assert.equal(safeMismatch.code, 'CONTEXT_MISMATCH');

  const wrongOpaque = sessionOf((path) => {
    assert.match(path, /agentId=/);
    return json({
      items: [sample('other/@ node')],
      page: 1,
      limit: 1,
      total: 1,
      hasMore: false,
    });
  });
  const opaqueMismatch = await getAgent(wrongOpaque, T, OPAQUE);
  assert.equal(opaqueMismatch.kind, 'invalid-response');
  assert.equal(opaqueMismatch.code, 'CONTEXT_MISMATCH');
});

test('getAgent opaque miss is not-found; listAgents reports 403 without inventing rows', async () => {
  const miss = sessionOf((path) => {
    assert.match(path, /agentId=/);
    return json({ items: [], page: 1, limit: 1, total: 0, hasMore: false });
  });
  const missing = await getAgent(miss, T, OPAQUE);
  assert.equal(missing.kind, 'not-found');

  const denied = sessionOf(() => json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403));
  const result = await listAgents(denied, T, { page: 1, limit: 50 });
  assert.equal(result.kind, 'forbidden');
});

test('listAgents page window supports hasMore for pagination', async () => {
  const session = sessionOf((path) => {
    assert.match(path, /page=2&limit=50/);
    return json({
      items: [sample('fixture-agent-51')],
      page: 2,
      limit: 50,
      total: 51,
      hasMore: false,
    });
  });
  const result = await listAgents(session, T, { page: 2, limit: 50 });
  assert.equal(result.kind, 'ok');
  assert.equal(result.page.page, 2);
  assert.equal(result.page.total, 51);
  assert.equal(result.page.hasMore, false);
  assert.equal(result.page.items[0].agentId, 'fixture-agent-51');
});
