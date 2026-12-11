/**
 * CUR-UI-FUNCTIONAL-CLOSURE-07 original VERT definitions.
 * Controller and contract execution with controlled fixtures.
 * VERT-021 browser execution and VERT-023 live Core authentication are not claimed here.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  COUNTER64_ABOVE_SAFE_INTEGER,
  FIXTURE_ENTITY,
  FIXTURE_ENTITY_ALT,
  FIXTURE_TENANT_A,
  FIXTURE_TENANT_B,
  FIXTURE_WINDOW,
  counter64SuccessBody,
  numericSuccessBody,
} from './fixtures/metric-observations.fixture.mjs';
import {
  UNSUPPORTED_MONITORING_CAPABILITIES,
  evidenceLabel,
} from '../.test-dist/platform/entity-monitoring.js';
import {
  EntityMonitoringController,
  formatObservationRow,
} from '../.test-dist/platform/entity-monitoring-state.js';
import {
  assertRegistryIntegrity,
  workspacePathForId,
} from '../.test-dist/platform/navigation.js';

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function page(items, pageNumber, limit, total, hasMore) {
  return { items, page: pageNumber, limit, total, hasMore };
}

function tenant(id, name) {
  return {
    tenantId: id,
    name,
    mode: 'SINGLE',
    status: 'ACTIVE',
    timezone: 'UTC',
  };
}

function entity(id, tenantId, name) {
  return {
    entityId: id,
    tenantId,
    entityType: 'NETWORK_DEVICE',
    displayName: name,
    description: null,
    lifecycleState: 'ACTIVE',
    siteId: null,
    criticality: 'HIGH',
  };
}

async function until(controller, predicate) {
  const started = Date.now();
  while (!predicate(controller.getView())) {
    if (Date.now() - started > 2000) {
      throw new Error(`timed out waiting for view ${JSON.stringify(controller.getView())}`);
    }
    await new Promise((resolve) => setTimeout(resolve, 10));
  }
}

test('VERT-001 authorized tenant response renders the returned tenant', async () => {
  const transport = (path) => {
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([
        tenant(FIXTURE_TENANT_A, 'North'),
      ], 1, 50, 1, false)));
    }
    if (path.startsWith(`/api/v1/tenants/${FIXTURE_TENANT_A}/entities?`)) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'Edge-A'),
      ], 1, 50, 1, false)));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  await until(controller, (view) => view.phase === 'ready' && view.tenants?.items?.length === 1);
  assert.equal(controller.getView().tenants.items[0].name, 'North');
  assert.equal(controller.getView().tenants.items[0].tenantId, FIXTURE_TENANT_A);
  assert.equal(controller.getView().evidenceLabel, evidenceLabel('CONTROLLED_FIXTURE'));
  // Inventory auto-selects the first authorized tenant and loads entities.
  await until(controller, (view) => view.selectedTenantId === FIXTURE_TENANT_A && view.entities);
  assert.equal(controller.getView().entities.items[0].displayName, 'Edge-A');
});

test('CUR16 inventory auto-selects first authorized tenant entity page', async () => {
  const paths = [];
  const transport = (path) => {
    paths.push(path);
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([
        tenant(FIXTURE_TENANT_A, 'North'),
        tenant(FIXTURE_TENANT_B, 'South'),
      ], 1, 50, 2, false)));
    }
    if (path.startsWith(`/api/v1/tenants/${FIXTURE_TENANT_A}/entities?`)) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'Auto-Edge'),
      ], 1, 50, 1, false)));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  await until(controller, (view) => view.entities?.items?.[0]?.displayName === 'Auto-Edge');
  assert.equal(controller.getView().selectedTenantId, FIXTURE_TENANT_A);
  assert.ok(paths.some((path) => path === `/api/v1/tenants/${FIXTURE_TENANT_A}/entities?page=1&limit=50`));
  assert.equal(paths.some((path) => path.includes(FIXTURE_TENANT_B)), false);
});

test('VERT-002 empty tenant inventory stays empty', async () => {
  const controller = new EntityMonitoringController();
  controller.setSession({
    transport: () => Promise.resolve(jsonResponse(page([], 1, 50, 0, false))),
    evidenceClass: 'CONTROLLED_FIXTURE',
  });
  await until(controller, (view) => view.phase === 'empty');
  assert.equal(controller.getView().tenants.items.length, 0);
  assert.match(controller.getView().errorMessage, /empty/);
  assert.equal(controller.getView().errorCode, null);
});

test('VERT-003 tenant selection updates the entity query', async () => {
  const paths = [];
  const transport = (path) => {
    paths.push(path);
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([
        tenant(FIXTURE_TENANT_A, 'North'),
        tenant(FIXTURE_TENANT_B, 'South'),
      ], 1, 50, 2, false)));
    }
    if (path.includes(`/tenants/${FIXTURE_TENANT_A}/entities`)) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'North-Edge'),
      ], 1, 50, 1, false)));
    }
    if (path.includes(`/tenants/${FIXTURE_TENANT_B}/entities`)) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_B, 'Edge'),
      ], 1, 50, 1, false)));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  // Auto-select loads tenant A first; then operator switches to B.
  await until(controller, (view) => view.selectedTenantId === FIXTURE_TENANT_A && view.entities);
  controller.selectTenant(FIXTURE_TENANT_B);
  await until(controller, (view) => view.selectedTenantId === FIXTURE_TENANT_B && view.entities);
  assert.ok(paths.some((path) => path === `/api/v1/tenants/${FIXTURE_TENANT_B}/entities?page=1&limit=50`));
  assert.equal(controller.getView().entities.items[0].displayName, 'Edge');
});

test('VERT-004 entity inventory pagination requests the next page', async () => {
  const transport = (path) => {
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([tenant(FIXTURE_TENANT_A, 'North')], 1, 50, 1, false)));
    }
    if (path.endsWith('page=1&limit=50')) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'One'),
      ], 1, 50, 51, true)));
    }
    if (path.endsWith('page=2&limit=50')) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY_ALT, FIXTURE_TENANT_A, 'Two'),
      ], 2, 50, 51, false)));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  await until(controller, (view) => view.phase === 'ready');
  controller.selectTenant(FIXTURE_TENANT_A);
  await until(controller, (view) => view.entities?.page === 1);
  controller.setEntityPage(2);
  await until(controller, (view) => view.entities?.page === 2);
  assert.equal(controller.getView().entities.items[0].entityId, FIXTURE_ENTITY_ALT);
  assert.equal(controller.getView().entities.hasMore, false);
  assert.equal(controller.getView().lastRequestPath, `/api/v1/tenants/${FIXTURE_TENANT_A}/entities?page=2&limit=50`);
});

test('VERT-005 entity selection retains the exact identity across pages', async () => {
  const transport = (path) => {
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([tenant(FIXTURE_TENANT_A, 'North')], 1, 50, 1, false)));
    }
    if (path === `/api/v1/tenants/${FIXTURE_TENANT_A}/entities/${FIXTURE_ENTITY}`) {
      return Promise.resolve(jsonResponse(entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'One')));
    }
    if (path.endsWith('page=1&limit=50')) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'One'),
      ], 1, 50, 51, true)));
    }
    return Promise.resolve(jsonResponse(page([
      entity(FIXTURE_ENTITY_ALT, FIXTURE_TENANT_A, 'Two'),
    ], 2, 50, 51, false)));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  await until(controller, (view) => view.phase === 'ready');
  controller.selectTenant(FIXTURE_TENANT_A);
  await until(controller, (view) => view.entities?.page === 1);
  controller.selectEntity(FIXTURE_ENTITY);
  await until(controller, (view) => view.entityDetail?.entityId === FIXTURE_ENTITY);
  controller.setEntityPage(2);
  await until(controller, (view) => view.entities?.page === 2);
  assert.equal(controller.getView().selectedEntityId, FIXTURE_ENTITY);
  assert.equal(controller.getView().entityDetail.entityId, FIXTURE_ENTITY);
  assert.equal(controller.getView().entities.items[0].entityId, FIXTURE_ENTITY_ALT);
});

test('VERT-006 supported metric query reaches the metric-observations interface', async () => {
  const controller = await readyForQuery();
  controller.executeQuery();
  await until(controller, (view) => view.observation);
  const url = new URL(controller.getView().lastRequestPath, 'https://core.invalid');
  assert.equal(
    url.pathname,
    `/api/v1/tenants/${FIXTURE_TENANT_A}/entities/${FIXTURE_ENTITY}/metric-observations`,
  );
  assert.equal(url.searchParams.get('metricId'), 'system.cpu.utilization');
  assert.equal(url.searchParams.get('valueKind'), 'NUMERIC');
});

test('VERT-007 invalid query parameters are rejected without a request', async () => {
  const calls = [];
  const controller = await readyForQuery((path) => {
    calls.push(path);
  });
  const before = calls.length;
  controller.setDraft({ metricId: 'cpu.util', valueKind: 'NUMERIC' });
  controller.executeQuery();
  assert.equal(controller.getView().errorCode, 'VALIDATION');
  assert.match(controller.getView().errorMessage, /not supported/);
  assert.equal(calls.length, before);
  controller.setDraft({
    metricId: 'system.cpu.utilization',
    valueKind: 'NUMERIC',
    from: FIXTURE_WINDOW.to,
    to: FIXTURE_WINDOW.from,
  });
  controller.executeQuery();
  await until(controller, (view) => view.errorCode === 'VALIDATION' && /after from/.test(view.errorMessage ?? ''));
  assert.equal(calls.filter((path) => path.includes('/metric-observations')).length, 0);
  assert.equal(calls.length, before);
});

test('VERT-008 time-range selection controls the observation query', async () => {
  const controller = await readyForQuery();
  controller.setDraft({ from: '2026-10-21T12:00:00.000Z', to: '2026-10-21T12:30:00.000Z' });
  controller.executeQuery();
  await until(controller, (view) => view.lastRequestPath?.includes('metric-observations'));
  const url = new URL(controller.getView().lastRequestPath, 'https://core.invalid');
  assert.equal(url.searchParams.get('from'), '2026-10-21T12:00:00.000Z');
  assert.equal(url.searchParams.get('to'), '2026-10-21T12:30:00.000Z');
});

test('VERT-009 ordinary numeric values render as supplied', () => {
  const row = formatObservationRow({
    timestamp: '2026-10-21T10:15:00.000Z',
    value: 42.5,
    counterValue: null,
    quality: 1,
    flags: 0,
    sensorId: 'sensor-fixture-1',
    sequenceId: 'seq-n1',
    sourceProtocol: 'AGENT',
    unit: null,
  });
  assert.equal(row.displayValue, '42.5');
  assert.equal(row.unit, null);
  assert.equal(row.valueKind, 'numeric');
  assert.notEqual(row.displayValue, '0');
});

test('VERT-010 large Counter64 values keep their original decimal text', () => {
  const row = formatObservationRow({
    timestamp: '2026-10-21T10:30:00.000Z',
    value: null,
    counterValue: COUNTER64_ABOVE_SAFE_INTEGER,
    quality: 1,
    flags: 0,
    sensorId: 'sensor-fixture-1',
    sequenceId: 'seq-1',
    sourceProtocol: 'SNMP',
    unit: null,
  });
  assert.equal(row.displayValue, '18446744073709551615');
  assert.notEqual(row.displayValue, String(Number(COUNTER64_ABOVE_SAFE_INTEGER)));
});

test('VERT-011 timestamps and source identity stay on the row', async () => {
  const controller = await readyForQuery(null, () => counter64SuccessBody());
  controller.setDraft({
    metricId: '.1.3.6.1.2.1.31.1.1.1.6.1',
    valueKind: 'COUNTER64',
    from: FIXTURE_WINDOW.from,
    to: FIXTURE_WINDOW.to,
  });
  controller.executeQuery();
  await until(controller, (view) => view.observationRows.length === 1);
  const row = controller.getView().observationRows[0];
  assert.equal(row.timestamp, '2026-10-21T10:30:00.000Z');
  assert.equal(row.sensorId, 'sensor-fixture-1');
  assert.equal(row.sequenceId, 'seq-1');
  assert.equal(row.sourceProtocol, 'SNMP');
});

test('VERT-012 missing observations do not become zero measurements', async () => {
  const body = numericSuccessBody({
    truncated: false,
    returned: 0,
    observationState: 'NO_DATA',
    freshness: 'MISSING',
    observations: [],
    qualityNote: 'No stored observations for this window.',
  });
  const controller = await readyForQuery(null, () => body);
  controller.executeQuery();
  await until(controller, (view) => view.phase === 'empty' && view.observationState === 'NO_DATA');
  assert.equal(controller.getView().observationRows.length, 0);
  assert.match(controller.getView().errorMessage, /not zero measurements/);
  assert.equal(JSON.stringify(controller.getView().observationRows).includes('"displayValue":"0"'), false);
});

test('VERT-013 partial and stale evidence remain separate fields', async () => {
  const body = numericSuccessBody({
    observationState: 'MONITORING_DEGRADED',
    freshness: 'STALE',
    truncated: false,
  });
  const controller = await readyForQuery(null, () => body);
  controller.executeQuery();
  await until(controller, (view) => view.observation);
  assert.equal(controller.getView().observationState, 'MONITORING_DEGRADED');
  assert.equal(controller.getView().freshness, 'STALE');
  assert.notEqual(controller.getView().observationState, controller.getView().freshness);
});

test('VERT-014 failed requests produce an error state', async () => {
  const controller = await readyForQuery(null, () => {
    throw new Error('unused');
  }, 500);
  controller.executeQuery();
  await until(controller, (view) => view.phase === 'error');
  assert.equal(controller.getView().errorCode, 'SERVER_ERROR');
  assert.equal(controller.getView().observation, null);
});

test('VERT-015 retry recovers after a temporary failure', async () => {
  let attempts = 0;
  const controller = await readyForQuery(null, () => numericSuccessBody({ truncated: false }), () => {
    attempts += 1;
    return attempts === 1 ? 503 : 200;
  });
  controller.executeQuery();
  await until(controller, (view) => view.phase === 'error' && view.retryAvailable);
  controller.retry();
  await until(controller, (view) => view.phase === 'ready' && view.observation);
  assert.equal(attempts, 2);
  assert.equal(controller.getView().errorCode, null);
});

test('VERT-016 an older response cannot replace the current tenant selection', async () => {
  let releaseFirst;
  const transport = (path) => {
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([
        tenant(FIXTURE_TENANT_A, 'North'),
        tenant(FIXTURE_TENANT_B, 'South'),
      ], 1, 50, 2, false)));
    }
    if (path.includes(FIXTURE_TENANT_A)) {
      return new Promise((resolve) => {
        releaseFirst = () => resolve(jsonResponse(page([
          entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'Late'),
        ], 1, 50, 1, false)));
      });
    }
    return Promise.resolve(jsonResponse(page([
      entity(FIXTURE_ENTITY_ALT, FIXTURE_TENANT_B, 'Current'),
    ], 1, 50, 1, false)));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  // Auto-select already starts a delayed tenant-A entity fetch.
  await until(controller, (view) => view.loadingTarget === 'entities' && view.selectedTenantId === FIXTURE_TENANT_A);
  controller.selectTenant(FIXTURE_TENANT_B);
  await until(controller, (view) => view.selectedTenantId === FIXTURE_TENANT_B && view.entities);
  releaseFirst();
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.equal(controller.getView().selectedTenantId, FIXTURE_TENANT_B);
  assert.equal(controller.getView().entities.items[0].displayName, 'Current');
});

test('VERT-017 authorization failure is not an empty success', async () => {
  const controller = new EntityMonitoringController();
  controller.setSession({
    transport: () => Promise.resolve(jsonResponse({ code: 'UNAUTHORIZED' }, 401)),
    evidenceClass: 'CONTROLLED_FIXTURE',
  });
  await until(controller, (view) => view.phase === 'error');
  assert.equal(controller.getView().errorCode, 'UNAUTHORIZED');
  assert.match(controller.getView().errorMessage, /not an empty inventory/);
  assert.equal(controller.getView().tenants, null);
  assert.notEqual(controller.getView().phase, 'empty');
});

test('VERT-018 loading and empty states are distinct', async () => {
  let release;
  const controller = new EntityMonitoringController();
  controller.setSession({
    transport: () => new Promise((resolve) => {
      release = () => resolve(jsonResponse(page([], 1, 50, 0, false)));
    }),
    evidenceClass: 'CONTROLLED_FIXTURE',
  });
  await until(controller, (view) => view.phase === 'loading');
  assert.equal(controller.getView().loadingTarget, 'tenants');
  assert.notEqual(controller.getView().phase, 'empty');
  release();
  await until(controller, (view) => view.phase === 'empty');
  assert.equal(controller.getView().loadingTarget, null);
});

test('VERT-019 truncation stays visible', async () => {
  const controller = await readyForQuery(null, () => numericSuccessBody());
  controller.executeQuery();
  await until(controller, (view) => view.truncated === true);
  assert.equal(controller.getView().observation.truncated, true);
  assert.equal(controller.getView().observation.limit, 100);
});

test('VERT-020 existing navigation registry remains intact', () => {
  assert.doesNotThrow(() => assertRegistryIntegrity());
  assert.equal(workspacePathForId('ui-009'), '/network-health-overview');
  assert.equal(workspacePathForId('ui-010'), '/network-device-detail');
  assert.equal(workspacePathForId('ui-029'), '/infrastructure-health-overview');
});

test('CUR-13 entity inventory filters encode q, lifecycleState and siteId', async () => {
  const paths = [];
  const siteId = '018f0e0a-0000-7000-8000-0000000000b1';
  const transport = (path) => {
    paths.push(path);
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([tenant(FIXTURE_TENANT_A, 'North')], 1, 50, 1, false)));
    }
    return Promise.resolve(jsonResponse(page([
      entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'edge-sw-1'),
    ], 1, 50, 1, false)));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  await until(controller, (view) => view.phase === 'ready');
  controller.selectTenant(FIXTURE_TENANT_A);
  await until(controller, (view) => view.entities);
  controller.setEntityFilters({ q: 'edge', lifecycleState: 'ACTIVE', siteId });
  await until(controller, (view) => view.entityFilters.q === 'edge' && view.entities);
  const filtered = paths.find((path) => path.includes('lifecycleState=ACTIVE'));
  assert.ok(filtered);
  const url = new URL(filtered, 'https://core.invalid');
  assert.equal(url.searchParams.get('q'), 'edge');
  assert.equal(url.searchParams.get('lifecycleState'), 'ACTIVE');
  assert.equal(url.searchParams.get('siteId'), siteId);
  assert.equal(url.searchParams.get('page'), '1');
  assert.equal(url.searchParams.get('limit'), '50');
});

test('CUR-13 observation freshness is exposed separately from reachability', async () => {
  const controller = await readyForQuery(null, () => numericSuccessBody({
    truncated: false,
    freshness: 'STALE',
  }));
  controller.executeQuery();
  await until(controller, (view) => view.dataFreshnessState === 'stale');
  assert.equal(controller.getView().dataFreshnessState, 'stale');
  assert.equal(controller.getView().freshness, 'STALE');
  assert.notEqual(controller.getView().observationState, controller.getView().dataFreshnessState);
  assert.notEqual(controller.getView().dataFreshnessState, 'DOWN');
});
test('VERT-022 controlled fixture data is not labelled as live telemetry', async () => {
  const controller = await readyForQuery();
  controller.executeQuery();
  await until(controller, (view) => view.observation);
  assert.equal(controller.getView().evidenceClass, 'CONTROLLED_FIXTURE');
  assert.match(controller.getView().evidenceLabel, /not live product telemetry/);
  assert.equal(controller.getView().liveIntegration, 'NOT_EXECUTED');
});

test('VERT-024 unsupported capabilities stay unavailable', () => {
  const controller = new EntityMonitoringController();
  assert.deepEqual(controller.getView().unsupported, UNSUPPORTED_MONITORING_CAPABILITIES);
  assert.ok(controller.getView().unsupported.some((item) => item.includes('Alert totals')));
  assert.equal(controller.getView().phase, 'unbound');
});

async function readyForQuery(onPath, observationBody, observationStatus) {
  const transport = (path) => {
    if (onPath) {
      onPath(path);
    }
    if (path.startsWith('/api/v1/tenants?')) {
      return Promise.resolve(jsonResponse(page([tenant(FIXTURE_TENANT_A, 'North')], 1, 50, 1, false)));
    }
    if (path === `/api/v1/tenants/${FIXTURE_TENANT_A}/entities?page=1&limit=50`) {
      return Promise.resolve(jsonResponse(page([
        entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'Edge'),
      ], 1, 50, 1, false)));
    }
    if (path === `/api/v1/tenants/${FIXTURE_TENANT_A}/entities/${FIXTURE_ENTITY}`) {
      return Promise.resolve(jsonResponse(entity(FIXTURE_ENTITY, FIXTURE_TENANT_A, 'Edge')));
    }
    if (path.includes('/metric-observations')) {
      const status = typeof observationStatus === 'function' ? observationStatus() : (observationStatus ?? 200);
      if (status !== 200) {
        return Promise.resolve(jsonResponse({ code: 'SERVER_ERROR' }, status));
      }
      const from = new URL(path, 'https://core.invalid').searchParams.get('from');
      const to = new URL(path, 'https://core.invalid').searchParams.get('to');
      const metricId = new URL(path, 'https://core.invalid').searchParams.get('metricId');
      const valueKind = new URL(path, 'https://core.invalid').searchParams.get('valueKind');
      const body = observationBody
        ? observationBody()
        : numericSuccessBody({ truncated: false, from, to, metricId, valueKind });
      return Promise.resolve(jsonResponse({ ...body, from, to, metricId, valueKind }));
    }
    return Promise.resolve(jsonResponse({ code: 'NOT_FOUND' }, 404));
  };
  const controller = new EntityMonitoringController();
  controller.setSession({ transport, evidenceClass: 'CONTROLLED_FIXTURE' });
  await until(controller, (view) => view.phase === 'ready');
  controller.selectTenant(FIXTURE_TENANT_A);
  await until(controller, (view) => view.entities);
  controller.selectEntity(FIXTURE_ENTITY);
  await until(controller, (view) => view.entityDetail);
  return controller;
}


test('AUD-CUR-019 display binds API unit and does not invent percent', () => {
  const withUnit = formatObservationRow({
    timestamp: '2026-12-04T10:00:00.000Z',
    value: 42.5,
    counterValue: null,
    quality: 1,
    flags: 0,
    sensorId: 'sensor-fixture-1',
    sequenceId: 'seq-n1',
    sourceProtocol: 'AGENT',
    unit: '%',
  });
  assert.equal(withUnit.displayValue, '42.5 %');
  assert.equal(withUnit.unit, '%');

  const bytes = formatObservationRow({
    timestamp: '2026-12-04T10:00:00.000Z',
    value: 2048,
    counterValue: null,
    quality: 1,
    flags: 0,
    sensorId: 'sensor-fixture-1',
    sequenceId: 'seq-n2',
    sourceProtocol: 'AGENT',
    unit: 'bytes',
  });
  assert.equal(bytes.displayValue, '2048 bytes');
  assert.notEqual(bytes.unit, '%');
});
