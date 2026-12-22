/**
 * Live health binder maps NO_DATA without inventing DEVICE_DOWN.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { loadHealthOverviewBinding } from '../.test-dist/platform/health-overview-live-client.js';

test('binds NO_DATA summary/grid without device-down fabrication', async () => {
  const tenant = '018f0e0a-0000-7000-8000-0000000000a1';
  const entity = '018f0e0a-0000-7000-8000-0000000000e1';
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') {
        return new Response(JSON.stringify({
          authenticated: true,
          subjectId: '018f0e0a-0000-7000-8000-0000000000aa',
          tenantScopes: [tenant],
        }), { status: 200, headers: { 'content-type': 'application/json' } });
      }
      if (path.includes('/query/health:summary')) {
        return new Response(JSON.stringify({
          scopeId: tenant,
          semanticState: 'NO_DATA',
          countsByState: {},
          topRisks: [],
          dataQuality: {
            coverage: 'NONE',
            reason: 'ALERT_EVIDENCE_UNAVAILABLE',
            evaluatedAt: '2026-12-03T00:00:00Z',
            freshness: 'MISSING',
          },
        }), { status: 200, headers: { 'content-type': 'application/json' } });
      }
      if (path.includes('/query/health:grid')) {
        return new Response(JSON.stringify({
          items: [{
            id: entity,
            name: 'edge-sw-1',
            semanticState: 'NO_DATA',
            openAlerts: null,
            openIncidents: null,
            collectorHealth: 'UNKNOWN',
            freshness: 'MISSING',
          }],
          nextCursor: null,
          limit: 50,
          truncated: false,
          dataQuality: { coverage: 'NONE', reason: 'ALERT_EVIDENCE_UNAVAILABLE' },
        }), { status: 200, headers: { 'content-type': 'application/json' } });
      }
      return new Response('{}', { status: 404 });
    },
  };

  const binding = await loadHealthOverviewBinding(session, 'network');
  assert.ok(binding);
  assert.equal(binding.dataState, 'partial');
  assert.equal(binding.rows.length, 1);
  assert.equal(binding.rows[0].status, 'NO_MONITORING_DATA');
  assert.equal(binding.rows[0].status.includes('DOWN'), false);
  assert.match(binding.panels[0].valueLabel, /NO_DATA/);
  assert.equal(binding.qualityReason, 'ALERT_EVIDENCE_UNAVAILABLE');
  assert.equal(binding.coverage, 'NONE');
  assert.equal(binding.freshness, 'MISSING');
  assert.equal(binding.semanticState, 'NO_DATA');
});

test('refuses to bind collapsed DOWN semantic summaries', async () => {
  const tenant = '018f0e0a-0000-7000-8000-0000000000a1';
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') {
        return new Response(JSON.stringify({
          authenticated: true,
          subjectId: 's',
          tenantScopes: [tenant],
        }), { status: 200, headers: { 'content-type': 'application/json' } });
      }
      return new Response(JSON.stringify({
        scopeId: tenant,
        semanticState: 'DOWN',
        countsByState: { DOWN: 1 },
        topRisks: [],
        dataQuality: { coverage: 'NONE', reason: 'X' },
      }), { status: 200, headers: { 'content-type': 'application/json' } });
    },
  };
  const binding = await loadHealthOverviewBinding(session, 'network');
  assert.equal(binding, null);
});
