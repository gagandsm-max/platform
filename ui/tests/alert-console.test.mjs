import test from 'node:test';
import assert from 'node:assert/strict';
import { findWorkspaceByPath } from '../.test-dist/platform/navigation.js';
import { alertListPath, probeAlertQueryReadiness } from '../.test-dist/platform/alert-console-contract.js';
import {
  buildAlertConsoleVm,
  alertConsoleEmptyRowsMessage,
  alertConsoleFiltersForTab,
  alertConsoleTabPinsLifecycle,
  alertConsoleVisibleQualitySummary,
  ALERT_CONSOLE_UNSUPPORTED,
} from '../.test-dist/platform/alert-console-vm.js';
import { loadAlertConsoleBinding } from '../.test-dist/platform/alert-console-live-client.js';

const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

test('UI-055 registry remains INTEGRATED as binding-only without implying Normal data', () => {
  const workspace = findWorkspaceByPath('/alert-console');
  assert.ok(workspace);
  assert.equal(workspace.id, 'ui-055');
  assert.equal(workspace.backendCapability, 'INTEGRATED');
  const unbound = buildAlertConsoleVm({ capabilityStatus: 'INTEGRATED', bindingOnly: true });
  assert.notEqual(unbound.presentationState, 'normal');
  assert.equal(unbound.storeAvailable, false);
  assert.equal(unbound.authoritativeEmpty, false);
  assert.equal(unbound.rows.length, 0);
});

test('workspace tabs map onto exact OP-ALERT-LIST state/overlay filters', () => {
  assert.deepEqual(alertConsoleFiltersForTab('All'), { state: '', overlay: '' });
  assert.deepEqual(alertConsoleFiltersForTab('Unacknowledged'), { state: 'NEW', overlay: '' });
  assert.deepEqual(alertConsoleFiltersForTab('Assigned'), { state: 'ASSIGNED', overlay: '' });
  assert.deepEqual(alertConsoleFiltersForTab('Suppressed'), { state: '', overlay: 'SUPPRESSED_DEPENDENCY' });
  assert.deepEqual(alertConsoleFiltersForTab('Maintenance'), { state: '', overlay: 'SUPPRESSED_MAINTENANCE' });
});

test('constrained Alert Console tabs pin lifecycle so Clear severity cannot widen to All (FE53-R1)', () => {
  assert.equal(alertConsoleTabPinsLifecycle('All'), false);
  assert.equal(alertConsoleTabPinsLifecycle('Unacknowledged'), true);
  assert.equal(alertConsoleTabPinsLifecycle('Assigned'), true);
  assert.equal(alertConsoleTabPinsLifecycle('Suppressed'), true);
  assert.equal(alertConsoleTabPinsLifecycle('Maintenance'), true);
});

test('alert list path encodes lifecycle severity pagination filters', () => {
  const path = alertListPath(TENANT, {
    state: 'NEW',
    severity: 'CRITICAL',
    confidence: 'HIGH',
    cursor: '2',
    limit: 25,
  });
  const url = new URL(path, 'https://core.invalid');
  assert.equal(url.pathname, `/api/v1/tenants/${TENANT}/alerts`);
  assert.equal(url.searchParams.get('state'), 'NEW');
  assert.equal(url.searchParams.get('severity'), 'CRITICAL');
  assert.equal(url.searchParams.get('confidence'), 'HIGH');
  assert.equal(url.searchParams.get('cursor'), '2');
  assert.equal(url.searchParams.get('limit'), '25');
});

test('available empty store is authoritative empty not source-unavailable', async () => {
  const transport = (path) => {
    if (path === '/api/v1/me') {
      return Promise.resolve(jsonResponse({
        authenticated: true,
        subjectId: '018f0e0a-0000-7000-8000-0000000000aa',
        tenantScopes: [TENANT],
      }));
    }
    if (path.startsWith(`/api/v1/tenants/${TENANT}/alerts`)) {
      return Promise.resolve(jsonResponse({
        items: [],
        nextCursor: null,
        limit: 50,
        truncated: false,
        collectionRevision: 'c0-v0-u0',
        dataQuality: {
          coverage: 'UNEVALUATED',
          reason: 'EMPTY_STORAGE_NO_EVALUATION',
          freshness: 'UNEVALUATED',
          correlationAvailable: false,
          sourceEventStoreAvailable: false,
          storeAvailable: true,
        },
      }));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const result = await loadAlertConsoleBinding({
    transport,
    evidenceClass: 'CONTROLLED_FIXTURE',
  });
  assert.equal(result.model.dataBound, true);
  assert.equal(result.model.storeAvailable, true);
  assert.equal(result.model.authoritativeEmpty, true);
  assert.equal(result.model.presentationState, 'empty');
  assert.equal(result.model.qualityReason, 'EMPTY_STORAGE_NO_EVALUATION');
  assert.notEqual(result.model.qualityReason, 'FULL');
});

test('missing quality metadata never implies available store or authoritative zero', async () => {
  const transport = (path) => {
    if (path === '/api/v1/me') {
      return Promise.resolve(jsonResponse({
        authenticated: true,
        subjectId: 's',
        tenantScopes: [TENANT],
      }));
    }
    return Promise.resolve(jsonResponse({ items: [] }));
  };
  const result = await loadAlertConsoleBinding({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  assert.equal(result.model.storeAvailable, false);
  assert.equal(result.model.authoritativeEmpty, false);
  assert.equal(result.model.presentationState, 'source-unavailable');
  assert.equal(result.model.qualityReason, 'MALFORMED_QUALITY');
});

test('malformed rows are counted and never reported as authoritative empty', async () => {
  const transport = (path) => {
    if (path === '/api/v1/me') {
      return Promise.resolve(jsonResponse({
        authenticated: true,
        subjectId: 's',
        tenantScopes: [TENANT],
      }));
    }
    return Promise.resolve(jsonResponse({
      items: [{
        alertId: '018f0e0a-0000-7000-8000-0000000000c1',
        alertKey: 'fake',
        sourceKind: 'INCIDENT_FUSION',
        severity: 'CRITICAL',
        confidence: 'HIGH',
        lifecycleState: 'NEW',
        semanticState: 'DOWN',
        entityId: '018f0e0a-0000-7000-8000-0000000000e1',
        version: 1,
      }],
      dataQuality: {
        coverage: 'FULL',
        reason: null,
        storeAvailable: true,
        correlationAvailable: false,
        sourceEventStoreAvailable: false,
      },
    }));
  };
  const result = await loadAlertConsoleBinding({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  assert.equal(result.model.rows.length, 0);
  assert.equal(result.model.discardedMalformedCount, 1);
  assert.equal(result.model.authoritativeEmpty, false);
  assert.equal(result.model.presentationState, 'error');
  assert.ok(ALERT_CONSOLE_UNSUPPORTED.includes('Incident correlation / merge'));
});

test('probeAlertQueryReadiness maps 501 to not-implemented', async () => {
  const readiness = await probeAlertQueryReadiness(
    () => Promise.resolve(new Response('', { status: 501 })),
    TENANT,
  );
  assert.equal(readiness.status, 'not-implemented');
});

test('populated store is STORAGE_ONLY_NO_EVALUATION and never FULL coverage', async () => {
  const transport = (path) => {
    if (path === '/api/v1/me') {
      return Promise.resolve(jsonResponse({
        authenticated: true,
        subjectId: '018f0e0a-0000-7000-8000-0000000000aa',
        tenantScopes: [TENANT],
      }));
    }
    if (path.startsWith(`/api/v1/tenants/${TENANT}/alerts`)) {
      return Promise.resolve(jsonResponse({
        items: [{
          alertId: '018f0e0a-0000-7000-8000-0000000000c9',
          alertKey: 'fixture/synthetic-router-a1/cpu',
          entityId: '018f0e0a-0000-7000-8000-0000000000e1',
          policyId: '018f0e0a-0000-7000-8000-0000000000f1',
          policyVersionNo: 1,
          semanticState: 'DEGRADED',
          severity: 'MAJOR',
          confidence: 'HIGH',
          lifecycleState: 'NEW',
          assigneeRef: null,
          overlayFlags: [],
          occurrenceCount: 1,
          firstFiredAt: '2026-12-03T12:00:00Z',
          lastEvaluatedAt: '2026-12-03T12:00:00Z',
          evidenceRef: 'fixture-ev-1',
          incidentId: null,
          sourceKind: 'ALERT_CURRENT',
          version: 1,
        }],
        nextCursor: null,
        limit: 50,
        truncated: false,
        collectionRevision: 'c1-v1-u1733227200000',
        dataQuality: {
          coverage: 'UNEVALUATED',
          reason: 'STORAGE_ONLY_NO_EVALUATION',
          freshness: 'UNEVALUATED',
          correlationAvailable: false,
          sourceEventStoreAvailable: false,
          storeAvailable: true,
        },
      }));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const result = await loadAlertConsoleBinding({
    transport,
    evidenceClass: 'CONTROLLED_FIXTURE',
  });
  assert.equal(result.model.dataBound, true);
  assert.equal(result.model.storeAvailable, true);
  assert.equal(result.model.authoritativeEmpty, false);
  assert.equal(result.model.rows.length, 1);
  assert.equal(result.model.qualityReason, 'STORAGE_ONLY_NO_EVALUATION');
  assert.equal(result.model.freshness, 'UNEVALUATED');
  assert.equal(result.model.coverage, 'UNEVALUATED');
  assert.equal(result.model.collectionRevision, 'c1-v1-u1733227200000');
  assert.notEqual(result.model.qualityReason, 'FULL');
  assert.notEqual(result.model.presentationState, 'empty');
  // AUD-CUR-003 / AUD-AG-003: populated normal rows must still expose visible unevaluated quality.
  assert.equal(result.model.presentationState, 'normal');
  const visible = alertConsoleVisibleQualitySummary(result.model);
  assert.ok(visible, 'visible evidence-quality summary must exist for populated STORAGE_ONLY');
  assert.match(visible, /STORAGE_ONLY_NO_EVALUATION/);
  assert.match(visible, /UNEVALUATED/);
  assert.match(visible, /c1-v1-u1733227200000/);
});

test('visible quality summary remains present when presentationState is normal', () => {
  // Failing-first: PageState banner is skipped for normal; quality must still be user-visible.
  const vm = buildAlertConsoleVm({
    capabilityStatus: 'INTEGRATED',
    bindingOnly: true,
    dataBound: true,
    storeAvailable: true,
    qualityReason: 'STORAGE_ONLY_NO_EVALUATION',
    freshness: 'UNEVALUATED',
    coverage: 'UNEVALUATED',
    collectionRevision: 'c1-v3-u1796299230000',
    rows: [{
      alertId: '018f0e0a-0000-7000-8000-0000000000c9',
      alertKey: 'fixture/synthetic-router-a1/cpu',
      entityId: '018f0e0a-0000-7000-8000-0000000000e1',
      severity: 'MAJOR',
      confidence: 'HIGH',
      lifecycleState: 'NEW',
      semanticState: 'DEGRADED',
      firstFiredAt: '2026-12-03T12:00:00Z',
      lastEvaluatedAt: '2026-12-03T12:00:00Z',
      incidentId: null,
      sourceKind: 'ALERT_CURRENT',
      version: 3,
    }],
  });
  assert.equal(vm.presentationState, 'normal');
  const visible = alertConsoleVisibleQualitySummary(vm);
  assert.ok(visible);
  assert.match(visible, /STORAGE_ONLY_NO_EVALUATION/);
  assert.match(visible, /coverage UNEVALUATED/);
  assert.match(visible, /freshness UNEVALUATED/);
  assert.match(visible, /collection revision c1-v3-u1796299230000/);
});

test('authoritative empty for EMPTY_STORAGE remains UNEVALUATED and never FULL coverage', async () => {
  // Failing-first contract probe (Master 7382145042): storage-authoritative empty
  // must not be collapsed into evaluated-zero / FULL coverage claims.
  const transport = (path) => {
    if (path === '/api/v1/me') {
      return Promise.resolve(jsonResponse({
        authenticated: true,
        subjectId: '018f0e0a-0000-7000-8000-0000000000aa',
        tenantScopes: [TENANT],
      }));
    }
    return Promise.resolve(jsonResponse({
      items: [],
      collectionRevision: 'c0-v0-u0',
      dataQuality: {
        coverage: 'UNEVALUATED',
        reason: 'EMPTY_STORAGE_NO_EVALUATION',
        freshness: 'UNEVALUATED',
        correlationAvailable: false,
        sourceEventStoreAvailable: false,
        storeAvailable: true,
      },
    }));
  };
  const result = await loadAlertConsoleBinding({
    transport,
    evidenceClass: 'CONTROLLED_FIXTURE',
  });
  assert.equal(result.model.authoritativeEmpty, true);
  assert.equal(result.model.presentationState, 'empty');
  assert.equal(result.model.storeAvailable, true);
  assert.equal(result.model.qualityReason, 'EMPTY_STORAGE_NO_EVALUATION');
  assert.equal(result.model.freshness, 'UNEVALUATED');
  assert.notEqual(result.model.qualityReason, 'FULL');
  assert.notEqual(result.model.freshness, 'CURRENT');
  const vm = buildAlertConsoleVm({
    capabilityStatus: 'INTEGRATED',
    bindingOnly: true,
    dataBound: true,
    storeAvailable: true,
    qualityReason: 'EMPTY_STORAGE_NO_EVALUATION',
    freshness: 'UNEVALUATED',
    rows: [],
  });
  assert.equal(vm.authoritativeEmpty, true);
  assert.equal(vm.qualityReason, 'EMPTY_STORAGE_NO_EVALUATION');
  assert.notEqual(vm.qualityReason, 'FULL');
});

test('CUR17 empty-row copy never treats unavailable store as authoritative empty', () => {
  const unavailable = buildAlertConsoleVm({
    capabilityStatus: 'INTEGRATED',
    dataBound: true,
    storeAvailable: false,
    rows: [],
  });
  assert.equal(unavailable.authoritativeEmpty, false);
  const unavailableMsg = alertConsoleEmptyRowsMessage(unavailable);
  assert.match(unavailableMsg, /not an authoritative empty result/i);
  assert.doesNotMatch(unavailableMsg, /Empty is authoritative when the store is unavailable/i);

  const availableEmpty = buildAlertConsoleVm({
    capabilityStatus: 'INTEGRATED',
    dataBound: true,
    storeAvailable: true,
    rows: [],
  });
  assert.equal(availableEmpty.authoritativeEmpty, true);
  assert.match(alertConsoleEmptyRowsMessage(availableEmpty), /alert store is available, so this is an authoritative empty result/i);
});
