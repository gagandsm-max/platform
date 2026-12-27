/**
 * Shared customer data-state semantics (Lead decision 2026-12-07, Platform_09 §3.2):
 * an unavailable or unbound provider is never an empty estate, and loading, authorized
 * empty, unavailable, stale, partial, permission restriction, session expiry, NO_DATA and
 * measured zero stay distinct. Customer labels never surface raw engineering codes.
 */
import test from 'node:test';
import assert from 'node:assert/strict';

import {
  classifyDataState,
  DATA_STATE_COPY,
  CUSTOMER_DATA_STATES,
} from '../.test-dist/platform/data-state-semantics.js';
import {
  coverageLabel,
  freshnessLabel,
  qualityReasonLabel,
  codeLabel,
} from '../.test-dist/platform/customer-labels.js';
import { foundationDataStateForCapability } from '../.test-dist/platform/workspace-host-state.js';
import { observationStateToPageKind } from '../.test-dist/platform/metric-observations.js';
import { SCREEN_STATE_LABELS } from '../.test-dist/platform/screen-state.js';
import { findInternalJargon } from '../.test-dist/platform/customer-copy.js';

test('unbound and unavailable providers are never an empty estate', () => {
  assert.equal(classifyDataState({ bound: false }), 'source-unavailable');
  assert.equal(classifyDataState({ bound: false, itemCount: 0 }), 'source-unavailable');
  assert.equal(classifyDataState({ bound: true, outcome: 'unavailable' }), 'source-unavailable');
  assert.equal(foundationDataStateForCapability('PENDING_BACKEND'), 'source-unavailable');
  assert.equal(foundationDataStateForCapability('INTEGRATED'), 'source-unavailable');
});

test('every governed distinction resolves to its own state', () => {
  assert.equal(classifyDataState({ bound: true, loading: true }), 'loading');
  assert.equal(classifyDataState({ bound: false, loading: true }), 'loading');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 0 }), 'empty');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 3 }), 'normal');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 3, freshness: 'STALE' }), 'stale');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 3, coverage: 'PARTIAL' }), 'partial');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 3, truncated: true }), 'partial');
  assert.equal(classifyDataState({ bound: true, outcome: 'forbidden' }), 'permission-restricted');
  assert.equal(classifyDataState({ bound: true, outcome: 'unauthenticated' }), 'session-expired');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', semanticState: 'NO_DATA' }), 'no-data');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', freshness: 'MISSING', itemCount: 2 }), 'no-data');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', coverage: 'NONE', itemCount: 0 }), 'no-data');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', measured: 'zero' }), 'measured-zero');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', measured: 'none' }), 'no-data');
  assert.equal(classifyDataState({ bound: true, outcome: 'not-found' }), 'not-found');
  assert.equal(classifyDataState({ bound: true, outcome: 'error' }), 'error');
});

test('stale and partial never become empty, and NO_DATA is never measured zero', () => {
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 0, freshness: 'STALE' }), 'stale');
  assert.equal(classifyDataState({ bound: true, outcome: 'ok', itemCount: 0, coverage: 'PARTIAL' }), 'partial');
  assert.notEqual(classifyDataState({ bound: true, outcome: 'ok', semanticState: 'NO_DATA', measured: 'zero' }), 'measured-zero');
});

test('server NO_DATA observation state is no-data, not an empty result', () => {
  assert.equal(observationStateToPageKind('NO_DATA'), 'no-data');
  assert.equal(observationStateToPageKind('SOURCE_UNAVAILABLE'), 'source-unavailable');
});

test('every customer data state has a label and jargon-free customer copy', () => {
  for (const kind of CUSTOMER_DATA_STATES) {
    assert.ok(SCREEN_STATE_LABELS[kind], `label for ${kind}`);
    const copy = DATA_STATE_COPY[kind];
    assert.ok(copy && copy.title && copy.message, `copy for ${kind}`);
    assert.deepEqual(findInternalJargon(`${copy.title} ${copy.message}`), [], kind);
    assert.doesNotMatch(`${copy.title} ${copy.message}`, /\b[A-Z]+_[A-Z_]+\b/, kind);
  }
  assert.match(DATA_STATE_COPY['source-unavailable'].message, /not an empty/i);
  assert.match(DATA_STATE_COPY['no-data'].message, /not the same as (down|zero)/i);
  assert.match(DATA_STATE_COPY.empty.message, /authoritative/i);
});

test('coverage, freshness and reason codes become customer language', () => {
  assert.equal(coverageLabel('UNEVALUATED'), 'Not yet evaluated');
  assert.equal(coverageLabel('NONE'), 'No evidence');
  assert.equal(coverageLabel('PARTIAL'), 'Partial');
  assert.equal(coverageLabel(null), 'Not reported');
  assert.equal(freshnessLabel('FRESH'), 'Up to date');
  assert.equal(freshnessLabel('STALE'), 'Out of date');
  assert.equal(freshnessLabel('MISSING'), 'No recent data');
  assert.equal(freshnessLabel('UNEVALUATED'), 'Not yet evaluated');
  assert.equal(qualityReasonLabel('STORAGE_ONLY_NO_EVALUATION'), 'Stored alerts only; alert rules have not evaluated them yet');
  assert.equal(qualityReasonLabel('EMPTY_STORAGE_NO_EVALUATION'), 'No stored alerts; alert rules have not run yet');
  assert.equal(qualityReasonLabel('ALERT_EVIDENCE_UNAVAILABLE'), 'Alert evidence is not available');
  assert.equal(qualityReasonLabel('HEALTH_GRID_UNAVAILABLE'), 'Per-device health could not be loaded');
});

test('unknown codes are humanized, never shown raw', () => {
  for (const label of [coverageLabel('SOMETHING_NEW'), freshnessLabel('ODD_STATE'), qualityReasonLabel('X_Y_Z'), codeLabel('PENDING_PREFLIGHT')]) {
    assert.doesNotMatch(label, /_/);
    assert.notEqual(label, label.toUpperCase());
  }
  assert.equal(codeLabel('PENDING_PREFLIGHT'), 'Pending preflight');
});

import { loadHealthOverviewBinding } from '../.test-dist/platform/health-overview-live-client.js';

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const DEVICE = '018f0e0a-0000-7000-8000-0000000000e1';
const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });

function healthSession({ coverage, items }) {
  return {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') return json({ authenticated: true, subjectId: 's', tenantScopes: [TENANT] });
      if (path.includes('health:summary')) {
        return json({ scopeId: TENANT, semanticState: coverage === 'NONE' ? 'NO_DATA' : 'OK', countsByState: {}, topRisks: [], dataQuality: { coverage, reason: null, freshness: 'FRESH' } });
      }
      if (path.includes('health:grid')) {
        return json({ items, nextCursor: null, limit: 50, truncated: false, dataQuality: { coverage, reason: null } });
      }
      return json({}, 404);
    },
  };
}

test('live health with no evidence coverage is no-data, never an empty estate', async () => {
  const binding = await loadHealthOverviewBinding(healthSession({ coverage: 'NONE', items: [] }), 'network');
  assert.equal(binding.dataState, 'no-data');
});

test('live health with evaluated coverage and no rows is an authoritative empty scope', async () => {
  const binding = await loadHealthOverviewBinding(healthSession({ coverage: 'FULL', items: [] }), 'network');
  assert.equal(binding.dataState, 'empty');
});

test('live health with rows but no evidence coverage is partial', async () => {
  const row = { id: DEVICE, name: 'edge-sw-1', semanticState: 'NO_DATA', openAlerts: null, openIncidents: null, collectorHealth: 'UNKNOWN', freshness: 'MISSING' };
  const binding = await loadHealthOverviewBinding(healthSession({ coverage: 'NONE', items: [row] }), 'network');
  assert.equal(binding.dataState, 'partial');
});

import { alertConsoleCustomerQualitySummary, alertConsoleVisibleQualitySummary } from '../.test-dist/platform/alert-console-vm.js';

test('alert quality is summarized in customer language while raw diagnostics stay available', () => {
  const vm = {
    dataBound: true,
    qualityReason: 'STORAGE_ONLY_NO_EVALUATION',
    coverage: 'UNEVALUATED',
    freshness: 'FRESH',
    collectionRevision: 'c1-v3-u1',
  };
  const customer = alertConsoleCustomerQualitySummary(vm);
  assert.equal(customer, 'Alert evaluation: Not yet evaluated. Data: Up to date. Stored alerts only; alert rules have not evaluated them yet.');
  assert.doesNotMatch(customer, /[A-Z]{3,}_|UNEVALUATED|revision/);
  assert.match(alertConsoleVisibleQualitySummary(vm), /STORAGE_ONLY_NO_EVALUATION/);
  assert.equal(alertConsoleCustomerQualitySummary({ ...vm, dataBound: false }), null);
});

import { loadAlertConsoleBinding } from '../.test-dist/platform/alert-console-live-client.js';

test('alert reads separate session expiry and permission restriction from generic errors', async () => {
  for (const [status, expected] of [[401, 'session-expired'], [403, 'permission-restricted'], [500, 'source-unavailable']]) {
    for (const failReadiness of [true, false]) {
      let alertReads = 0;
      const session = {
        evidenceClass: 'LIVE_AUTHORIZED_CORE',
        transport: async (path) => {
          if (path === '/api/v1/me') return json({ authenticated: true, subjectId: 's', tenantScopes: [TENANT] });
          if (path.includes('/alerts')) {
            alertReads += 1;
            if (failReadiness || alertReads > 1) return json({ code: 'X' }, status);
            return json({ items: [], nextCursor: null, limit: 1, truncated: false, collectionRevision: 'r', dataQuality: { coverage: 'UNEVALUATED', reason: 'EMPTY_STORAGE_NO_EVALUATION', freshness: 'UNEVALUATED', storeAvailable: true } });
          }
          return json({}, 404);
        },
      };
      const { model } = await loadAlertConsoleBinding(session, {}, { resolveEntityNames: false });
      assert.equal(model.presentationState, expected, `${status} readiness=${failReadiness}`);
      assert.doesNotMatch(model.evidenceLabel, /HTTP|unauthorized|forbidden\)/);
    }
  }
});

test('unknown or unevaluated coverage is never an authoritative empty result', () => {
  for (const coverage of ['UNEVALUATED', 'SOMETHING_NEW']) {
    assert.equal(classifyDataState({ bound: true, coverage, itemCount: 0 }), 'no-data', coverage);
    assert.equal(classifyDataState({ bound: true, coverage, itemCount: 3 }), 'partial', coverage);
  }
  for (const coverage of ['FULL', 'COMPLETE']) {
    assert.equal(classifyDataState({ bound: true, coverage, itemCount: 0 }), 'empty', coverage);
    assert.equal(classifyDataState({ bound: true, coverage, itemCount: 3 }), 'normal', coverage);
  }
  assert.equal(classifyDataState({ bound: true, itemCount: 0 }), 'empty');
});
