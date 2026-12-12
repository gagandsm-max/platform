/**
 * Customer-facing experience contracts: effective branding, customer copy free of
 * internal engineering identifiers, failure honesty for live reads, and the Home
 * overview / alert enrichment / metric chart built only from existing Core reads.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

import { effectiveBrand, documentTitle, DEFAULT_BRAND_NAME } from '../.test-dist/platform/brand.js';
import { findInternalJargon } from '../.test-dist/platform/customer-copy.js';
import { PRIMARY_NAV_DESTINATIONS } from '../.test-dist/platform/primary-navigation.js';
import { WORKSPACES } from '../.test-dist/platform/workspace-registry.js';
import {
  buildHealthOverviewStateCopy,
  HEALTH_OVERVIEW_PRESENTATION_STATES,
} from '../.test-dist/platform/health-overview/presentation-state.js';
import {
  buildAlertConsoleVm,
  alertConsoleEmptyRowsMessage,
} from '../.test-dist/platform/alert-console-vm.js';
import { loadHealthOverviewBinding } from '../.test-dist/platform/health-overview-live-client.js';
import {
  loadAlertConsoleBinding,
  loadAlertDetail,
} from '../.test-dist/platform/alert-console-live-client.js';
import { loadHomeOverview } from '../.test-dist/platform/home-overview-client.js';
import { endBrowserSession } from '../.test-dist/platform/browser-session.js';
import {
  METRIC_SELECTOR_OPTIONS,
  metricIdForOption,
  metricOptionIndexFor,
  metricDisplayLabel,
  isAllowlistedMetricSelector,
} from '../.test-dist/platform/metric-observations.js';
import { buildMetricChart, seriesKeyOf } from '../.test-dist/platform/metric-chart.js';
import { workspaceAvailability } from '../.test-dist/platform/workspace-host-state.js';

const here = dirname(fileURLToPath(import.meta.url));
const TENANT = '018f0e0a-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e0a-0000-7000-8000-0000000000b2';
const ENTITY = '018f0e0a-0000-7000-8000-0000000000e1';
const ENTITY_2 = '018f0e0a-0000-7000-8000-0000000000e2';
const ALERT = '018f0e0a-0000-7000-8000-0000000000c1';

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function me(scopes = [TENANT]) {
  return json({ authenticated: true, subjectId: '018f0e0a-0000-7000-8000-0000000000aa', tenantScopes: scopes });
}

function alertItem(overrides = {}) {
  return {
    alertId: ALERT,
    alertKey: 'icmp-loss:edge-sw-1',
    entityId: ENTITY,
    policyId: 'policy-icmp',
    semanticState: 'SLA_DEGRADED',
    severity: 'MAJOR',
    confidence: 'HIGH',
    lifecycleState: 'OPEN',
    assigneeRef: null,
    overlayFlags: [],
    firstFiredAt: '2026-12-07T08:00:00Z',
    lastEvaluatedAt: '2026-12-07T08:05:00Z',
    evidenceRef: 'evidence://icmp/1',
    incidentId: null,
    sourceKind: 'ALERT_CURRENT',
    version: 3,
    ...overrides,
  };
}

function alertPage(items, quality = {}) {
  return {
    items,
    nextCursor: null,
    limit: 50,
    truncated: false,
    collectionRevision: 'c1-v3-u1',
    dataQuality: {
      coverage: 'COMPLETE',
      reason: null,
      evaluatedAt: '2026-12-07T08:05:00Z',
      freshness: 'FRESH',
      correlationAvailable: false,
      sourceEventStoreAvailable: false,
      storeAvailable: true,
      ...quality,
    },
  };
}

function entityBody(entityId, displayName) {
  return {
    entityId,
    tenantId: TENANT,
    entityType: 'NETWORK_DEVICE',
    displayName,
    description: null,
    lifecycleState: 'ACTIVE',
    siteId: null,
    criticality: null,
  };
}

// ---------------------------------------------------------------- branding

test('effective brand defaults to AmrudAi with theme-appropriate governed logo', () => {
  assert.equal(DEFAULT_BRAND_NAME, 'AmrudAi');
  const dark = effectiveBrand('dark');
  const light = effectiveBrand('light');
  assert.equal(dark.name, 'AmrudAi');
  assert.match(dark.logoAlt, /AmrudAi/);
  // Lead decision 2026-12-07: choose by rendered contrast, not filename. amrud_blk.png renders white
  // text on black (dark surfaces); amrud_whi.png renders dark text on white (light surfaces).
  assert.equal(dark.lockupSrc, '/brand/amrud_blk.png');
  assert.equal(light.lockupSrc, '/brand/amrud_whi.png');
  assert.equal(dark.logoSrc, '/brand/amrud_mark_on_dark.png');
  assert.equal(light.logoSrc, '/brand/amrud_mark_on_light.png');
});

function pngInfo(path) {
  const bytes = readFileSync(path);
  assert.equal(bytes.subarray(1, 4).toString('latin1'), 'PNG', path);
  return { size: bytes.length, width: bytes.readUInt32BE(16), height: bytes.readUInt32BE(20), colorType: bytes[25] };
}

test('header logo assets exist, keep the mark aspect ratio, carry alpha and are optimized', () => {
  for (const tone of ['dark', 'light']) {
    const info = pngInfo(join(here, '..', 'public', effectiveBrand(tone).logoSrc));
    assert.equal(info.colorType, 6, `${tone} header mark must be RGBA so it does not render as a tile`);
    assert.ok(info.size < 60_000, `${tone} header mark is ${info.size} bytes`);
    assert.ok(info.height >= 72, 'at least 2x the 36px display height');
    const ratio = info.width / info.height;
    assert.ok(ratio > 1.0 && ratio < 1.3, `mark aspect ratio ${ratio}`);
  }
});

test('document titles carry the commercial brand, never the internal build name', () => {
  assert.equal(documentTitle('Inventory'), 'Inventory | AmrudAi');
  assert.doesNotMatch(documentTitle('Home'), /Platform/);
  const indexHtml = readFileSync(join(here, '..', 'index.html'), 'utf8');
  assert.match(indexHtml, /<title>AmrudAi/);
  assert.doesNotMatch(indexHtml, /<title>Platform/);
});

// ------------------------------------------------------------ customer copy

test('jargon detector flags internal identifiers and accepts customer wording', () => {
  assert.ok(findInternalJargon('FOUNDATION_ACCESS is not authorization').length > 0);
  assert.ok(findInternalJargon('Navigation (Platform_09 §2.1).').length > 0);
  assert.ok(findInternalJargon('OP-ALERT-LIST bound (binding-only until live qualification)').length > 0);
  assert.ok(findInternalJargon('Authoritative empty result from available alert_current').length > 0);
  assert.ok(findInternalJargon('UI-055 · Alerts').length > 0);
  assert.deepEqual(findInternalJargon('No alerts match the current filters.'), []);
  assert.deepEqual(findInternalJargon('Missing collector evidence is not shown as device down.'), []);
});

test('navigation and workspace descriptions contain no internal identifiers', () => {
  const offenders = [];
  for (const dest of PRIMARY_NAV_DESTINATIONS) {
    for (const text of [dest.label, dest.description]) {
      const hits = findInternalJargon(text);
      if (hits.length) offenders.push(`${dest.id}: ${hits.join(',')} :: ${text}`);
    }
  }
  for (const ws of WORKSPACES) {
    for (const text of [ws.label, ws.description, ...ws.tabs, ...ws.filters]) {
      const hits = findInternalJargon(text);
      if (hits.length) offenders.push(`${ws.id}: ${hits.join(',')} :: ${text}`);
    }
  }
  assert.deepEqual(offenders, []);
});

test('health state copy for every state is customer language and keeps safety meaning', () => {
  for (const domain of ['Network', 'Infrastructure']) {
    for (const kind of HEALTH_OVERVIEW_PRESENTATION_STATES) {
      for (const dataBound of [false, true]) {
        const copy = buildHealthOverviewStateCopy(domain, kind, { dataBound });
        for (const text of [copy.title, copy.explanation, copy.nextAction, ...copy.evidence]) {
          assert.deepEqual(findInternalJargon(text), [], `${domain}/${kind}/${dataBound}: ${text}`);
        }
        assert.ok(copy.evidence.some((item) => /must not be presented as device or host down/i.test(item)));
      }
    }
  }
});

test('health copy states that visibility filtering is not access control, without internal names', () => {
  const copy = buildHealthOverviewStateCopy('Network', 'source-unavailable');
  assert.ok(copy.evidence.some((item) => /access is enforced by the server/i.test(item)));
});

test('live-bound health evidence describes the authenticated read, fixture evidence stays labelled', () => {
  const live = buildHealthOverviewStateCopy('Network', 'partial', { dataBound: true, evidenceClass: 'LIVE_AUTHORIZED_CORE' });
  assert.ok(live.evidence.some((item) => /authenticated, tenant-scoped health query/i.test(item)));
  assert.equal(live.evidence.some((item) => /not live customer telemetry/i.test(item)), false);
  const fixture = buildHealthOverviewStateCopy('Network', 'partial', { dataBound: true });
  assert.ok(fixture.evidence.some((item) => /not live customer telemetry/i.test(item)));
});

test('alert console copy is customer language for every store outcome', () => {
  const models = [
    buildAlertConsoleVm(),
    buildAlertConsoleVm({ dataBound: true, storeAvailable: false }),
    buildAlertConsoleVm({ dataBound: true, storeAvailable: true }),
  ];
  for (const vm of models) {
    assert.deepEqual(findInternalJargon(vm.evidenceLabel), [], vm.evidenceLabel);
    const msg = alertConsoleEmptyRowsMessage(vm);
    assert.deepEqual(findInternalJargon(msg), [], msg);
  }
  const authoritative = alertConsoleEmptyRowsMessage({ storeAvailable: true, authoritativeEmpty: true });
  const unavailable = alertConsoleEmptyRowsMessage({ storeAvailable: false, authoritativeEmpty: false });
  assert.match(authoritative, /no alerts match/i);
  assert.match(unavailable, /not an authoritative empty result/i);
  assert.notEqual(authoritative, unavailable);
});

function walk(dir) {
  const out = [];
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) out.push(...walk(p));
    else if (p.endsWith('.tsx')) out.push(p);
  }
  return out;
}

/** Visible text candidates in TSX: JSX text nodes and string literals outside non-visible attributes. */
function visibleTextCandidates(source) {
  const stripped = source
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^\s*\/\/.*$/gm, '')
    .replace(/^import .*$/gm, '')
    .replace(/\b(className|key|id|role|type|htmlFor|aria-controls|aria-labelledby|data-[\w-]+)=("[^"]*"|\{[^{}]*\})/g, '')
    .replace(/(===|!==|case)\s*'[^']*'/g, '');
  const out = [];
  for (const m of stripped.matchAll(/>([^<>{}]+)</g)) out.push(m[1]);
  for (const m of stripped.matchAll(/'([^'\n]*)'|"([^"\n]*)"|`([^`]*)`/g)) out.push(m[1] ?? m[2] ?? m[3]);
  return out.map((s) => s.trim()).filter(Boolean);
}

test('component source exposes no internal identifiers in visible text', () => {
  const offenders = [];
  for (const file of walk(join(here, '..', 'src'))) {
    for (const text of visibleTextCandidates(readFileSync(file, 'utf8'))) {
      const hits = findInternalJargon(text);
      if (hits.length) offenders.push(`${file.split('/src/')[1]}: ${hits.join(',')} :: ${text.slice(0, 100)}`);
    }
  }
  assert.deepEqual(offenders, []);
});

// --------------------------------------------------------- failure honesty

test('health grid failure is an error, never an empty or normal estate', async () => {
  for (const gridResponse of [
    () => json({ code: 'INTERNAL' }, 500),
    () => new Response('not json', { status: 200, headers: { 'content-type': 'text/plain' } }),
    () => { throw new TypeError('network down'); },
  ]) {
    const session = {
      evidenceClass: 'LIVE_AUTHORIZED_CORE',
      transport: async (path) => {
        if (path === '/api/v1/me') return me();
        if (path.includes('/query/health:summary')) {
          return json({
            scopeId: TENANT,
            semanticState: 'NO_DATA',
            countsByState: {},
            topRisks: [],
            dataQuality: { coverage: 'NONE', reason: 'ALERT_EVIDENCE_UNAVAILABLE', freshness: 'MISSING' },
          });
        }
        if (path.includes('/query/health:grid')) return gridResponse();
        return json({}, 404);
      },
    };
    const binding = await loadHealthOverviewBinding(session, 'network');
    assert.ok(binding, 'summary succeeded, so a binding with an explicit error state is expected');
    assert.equal(binding.dataState, 'error');
    assert.equal(binding.rows.length, 0);
    assert.equal(binding.qualityReason, 'HEALTH_GRID_UNAVAILABLE');
  }
});

test('alert binding resolves (never rejects) when the transport throws', async () => {
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async () => { throw new TypeError('Failed to fetch'); },
  };
  const result = await loadAlertConsoleBinding(session);
  assert.equal(result.model.dataBound, false);
  assert.equal(result.model.storeAvailable, false);
  assert.equal(result.model.presentationState, 'source-unavailable');
  assert.equal(result.model.rows.length, 0);
});

test('alert binding throwing mid-flight (list read) still resolves source-unavailable', async () => {
  let listCalls = 0;
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') return me();
      if (path.includes('/alerts?')) {
        listCalls += 1;
        if (listCalls === 1) return json(alertPage([]));
        throw new TypeError('connection reset');
      }
      return json({}, 404);
    },
  };
  const result = await loadAlertConsoleBinding(session);
  assert.equal(result.model.presentationState, 'source-unavailable');
  assert.equal(result.model.storeAvailable, false);
});

// ------------------------------------------------------ alert enrichment

test('alert rows carry entity display names from the authorized entity read, with id fallback', async () => {
  const requested = [];
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      requested.push(path);
      if (path === '/api/v1/me') return me();
      if (path.includes('/alerts?')) {
        return json(alertPage([
          alertItem(),
          alertItem({ alertId: '018f0e0a-0000-7000-8000-0000000000c2', alertKey: 'k2', entityId: ENTITY }),
          alertItem({ alertId: '018f0e0a-0000-7000-8000-0000000000c3', alertKey: 'k3', entityId: ENTITY_2 }),
        ]));
      }
      if (path === `/api/v1/tenants/${TENANT}/entities/${ENTITY}`) return json(entityBody(ENTITY, 'edge-sw-1'));
      if (path === `/api/v1/tenants/${TENANT}/entities/${ENTITY_2}`) return json({ code: 'NOT_FOUND' }, 404);
      return json({}, 404);
    },
  };
  const result = await loadAlertConsoleBinding(session);
  assert.equal(result.model.rows.length, 3);
  assert.equal(result.model.rows[0].entityName, 'edge-sw-1');
  assert.equal(result.model.rows[1].entityName, 'edge-sw-1');
  assert.equal(result.model.rows[2].entityName, null);
  assert.equal(result.model.tenantId, TENANT);
  const entityReads = requested.filter((p) => p.includes('/entities/'));
  assert.equal(entityReads.length, 2, 'each distinct entity is read once');
});

test('entity name from another tenant is rejected, not displayed', async () => {
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') return me();
      if (path.includes('/alerts?')) return json(alertPage([alertItem()]));
      if (path.includes('/entities/')) return json({ ...entityBody(ENTITY, 'foreign'), tenantId: TENANT_B });
      return json({}, 404);
    },
  };
  const result = await loadAlertConsoleBinding(session);
  assert.equal(result.model.rows[0].entityName, null);
});

test('alert detail reads the single-alert endpoint and exposes evidence fields', async () => {
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === `/api/v1/tenants/${TENANT}/alerts/${ALERT}`) return json(alertItem({ overlayFlags: ['MAINTENANCE'] }));
      return json({}, 404);
    },
  };
  const detail = await loadAlertDetail(session, TENANT, ALERT);
  assert.equal(detail.state, 'ready');
  assert.equal(detail.alert.alertId, ALERT);
  assert.equal(detail.alert.policyId, 'policy-icmp');
  assert.equal(detail.alert.evidenceRef, 'evidence://icmp/1');
  assert.deepEqual(detail.alert.overlayFlags, ['MAINTENANCE']);
});

test('alert detail failures are explicit states and never reject', async () => {
  const cases = [
    [() => json({ code: 'NOT_FOUND' }, 404), 'not-found'],
    [() => json({ code: 'FORBIDDEN' }, 403), 'forbidden'],
    [() => json({ code: 'X' }, 500), 'unavailable'],
    [() => { throw new TypeError('down'); }, 'unavailable'],
    [() => json(alertItem({ alertId: '018f0e0a-0000-7000-8000-0000000000ff' })), 'unavailable'],
  ];
  for (const [respond, expected] of cases) {
    const detail = await loadAlertDetail({ evidenceClass: 'LIVE_AUTHORIZED_CORE', transport: async () => respond() }, TENANT, ALERT);
    assert.equal(detail.state, expected);
  }
});

// ------------------------------------------------------------ Home overview

test('home overview aggregates real inventory, alert and health reads', async () => {
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') return me();
      if (path.startsWith(`/api/v1/tenants/${TENANT}/entities?`)) {
        return json({ items: [entityBody(ENTITY, 'edge-sw-1')], page: 1, limit: 1, total: 37, hasMore: true });
      }
      if (path.includes('/alerts?')) {
        return json(alertPage([
          alertItem(),
          alertItem({ alertId: '018f0e0a-0000-7000-8000-0000000000c2', alertKey: 'k2', severity: 'CRITICAL' }),
        ]));
      }
      if (path.includes('/query/health:summary')) {
        return json({
          scopeId: TENANT,
          semanticState: 'NO_DATA',
          countsByState: {},
          topRisks: [],
          dataQuality: { coverage: 'NONE', reason: 'ALERT_EVIDENCE_UNAVAILABLE', freshness: 'MISSING' },
        });
      }
      return json({}, 404);
    },
  };
  const home = await loadHomeOverview(session);
  assert.equal(home.tenantId, TENANT);
  assert.deepEqual(home.inventory, { state: 'ready', total: 37 });
  assert.equal(home.alerts.state, 'ready');
  assert.equal(home.alerts.count, 2);
  assert.equal(home.alerts.more, false);
  assert.deepEqual(home.alerts.bySeverity, { CRITICAL: 1, MAJOR: 1 });
  assert.equal(home.health.state, 'ready');
  assert.equal(home.health.semanticState, 'NO_DATA');
  assert.equal(home.health.coverage, 'NONE');
});

test('home overview carries the session evidence class so fixture data is never labelled live', async () => {
  for (const evidenceClass of ['CONTROLLED_FIXTURE', 'LIVE_AUTHORIZED_CORE']) {
    const home = await loadHomeOverview({ evidenceClass, transport: async () => me([]) });
    assert.equal(home.evidenceClass, evidenceClass);
  }
});

test('home overview never turns an unavailable source into zero', async () => {
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') return me();
      if (path.includes('/entities?')) return json({ code: 'X' }, 503);
      if (path.includes('/alerts?')) return json(alertPage([], { storeAvailable: false, reason: 'ALERT_STORE_UNAVAILABLE' }));
      if (path.includes('/query/health:summary')) throw new TypeError('down');
      return json({}, 404);
    },
  };
  const home = await loadHomeOverview(session);
  assert.equal(home.inventory.state, 'unavailable');
  assert.equal(home.alerts.state, 'unavailable');
  assert.equal(home.health.state, 'unavailable');
  assert.equal('total' in home.inventory, false);
  assert.equal('count' in home.alerts, false);
});

test('home overview without an authorized tenant is explicit and issues no tenant reads', async () => {
  const requested = [];
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      requested.push(path);
      if (path === '/api/v1/me') return me([]);
      return json({}, 404);
    },
  };
  const home = await loadHomeOverview(session);
  assert.equal(home.tenantId, null);
  assert.equal(home.inventory.state, 'unavailable');
  assert.deepEqual(requested, ['/api/v1/me']);
});

test('home overview reports more alerts when the page is truncated', async () => {
  const session = {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      if (path === '/api/v1/me') return me();
      if (path.includes('/alerts?')) return json({ ...alertPage([alertItem()]), truncated: true, nextCursor: 'c2' });
      if (path.includes('/entities?')) return json({ items: [], page: 1, limit: 1, total: 0, hasMore: false });
      return json({}, 404);
    },
  };
  const home = await loadHomeOverview(session);
  assert.equal(home.alerts.more, true);
  assert.deepEqual(home.inventory, { state: 'ready', total: 0 });
});

// ------------------------------------------------------------------ logout

test('logout reports failure instead of navigating when the server is unreachable', async () => {
  const navigations = [];
  const failed = await endBrowserSession({
    fetchImpl: async () => { throw new TypeError('down'); },
    navigate: (url) => navigations.push(url),
  });
  assert.equal(failed.status, 'failed');
  assert.deepEqual(navigations, []);
  const rejected = await endBrowserSession({
    fetchImpl: async () => new Response('', { status: 500 }),
    navigate: (url) => navigations.push(url),
  });
  assert.equal(rejected.status, 'failed');
  const ok = await endBrowserSession({
    fetchImpl: async () => new Response(null, { status: 204 }),
    navigate: (url) => navigations.push(url),
  });
  assert.equal(ok.status, 'signed-out');
  assert.deepEqual(navigations, ['/']);
});

// ----------------------------------------------------- metrics and charts

test('metric options cover exactly the Core-allowlisted selectors', () => {
  const agentIds = METRIC_SELECTOR_OPTIONS.filter((o) => !o.requiresInstance).map((o) => o.metricId).sort();
  assert.deepEqual(agentIds, [
    'system.cpu.utilization',
    'system.disk.read.bytes',
    'system.disk.write.bytes',
    'system.filesystem.utilization',
    'system.memory.utilization',
    'system.network.rx.bytes',
    'system.network.tx.bytes',
    'system.thermal.zone.temp_c',
  ]);
  const snmpArcs = METRIC_SELECTOR_OPTIONS.filter((o) => o.requiresInstance).map((o) => o.metricId).sort();
  assert.deepEqual(snmpArcs, ['.1.3.6.1.2.1.2.2.1.8', '.1.3.6.1.2.1.31.1.1.1.10', '.1.3.6.1.2.1.31.1.1.1.6']);
  for (const option of METRIC_SELECTOR_OPTIONS) {
    const id = metricIdForOption(option, '7');
    assert.equal(isAllowlistedMetricSelector(id, option.valueKind), true, `${option.label} -> ${id}`);
    assert.deepEqual(findInternalJargon(option.label), []);
  }
  assert.equal(isAllowlistedMetricSelector('system.disk.read.bytes', 'NUMERIC'), false);
  assert.equal(isAllowlistedMetricSelector('system.thermal.zone.temp_c', 'COUNTER64'), false);
  assert.throws(() => metricIdForOption(METRIC_SELECTOR_OPTIONS.find((o) => o.requiresInstance), '0'));
});

function obs(timestamp, value, counterValue = null) {
  return { timestamp, value, counterValue, quality: 0, flags: 0, sensorId: null, sequenceId: null, sourceProtocol: null, labels: null, unit: null };
}

test('numeric chart plots exact measured values only and skips missing points', () => {
  const chart = buildMetricChart([
    obs('2026-12-07T08:00:00Z', 10),
    obs('2026-12-07T08:01:00Z', null),
    obs('2026-12-07T08:02:00Z', 30),
  ], 'NUMERIC', { width: 200, height: 100 });
  assert.equal(chart.kind, 'series');
  assert.equal(chart.points.length, 2);
  assert.equal(chart.min, 10);
  assert.equal(chart.max, 30);
  assert.equal(chart.skipped, 1);
  assert.deepEqual(chart.points.map((p) => p.value), [10, 30]);
  assert.equal(chart.points[0].x, 0);
  assert.equal(chart.points[1].x, 200);
});

test('counter chart derives per-second rate exactly and marks resets as gaps', () => {
  const chart = buildMetricChart([
    obs('2026-12-07T08:00:00Z', null, '18446744073709551000'),
    obs('2026-12-07T08:00:10Z', null, '18446744073709551500'),
    obs('2026-12-07T08:00:20Z', null, '100'),
    obs('2026-12-07T08:00:30Z', null, '1100'),
  ], 'COUNTER64', { width: 300, height: 100 });
  assert.equal(chart.kind, 'series');
  assert.equal(chart.unitSuffix, '/s');
  assert.deepEqual(chart.points.map((p) => p.value), [50, 100]);
  assert.equal(chart.resets, 1);
  assert.equal(chart.points[0].gapBefore, false);
  assert.equal(chart.points[1].gapBefore, true);
  assert.equal((chart.path.match(/M/g) ?? []).length, 2);
});

test('chart with fewer than two plottable points is explicit, not a flat line', () => {
  assert.equal(buildMetricChart([obs('2026-12-07T08:00:00Z', 5)], 'NUMERIC', { width: 10, height: 10 }).kind, 'insufficient');
  assert.equal(buildMetricChart([], 'COUNTER64', { width: 10, height: 10 }).kind, 'insufficient');
});

// ------------------------------------------------- review follow-ups (CUR-UI-1 R1)

function lobs(timestamp, labels, value, counterValue = null) {
  return { ...obs(timestamp, value, counterValue), labels };
}

test('dimensional series sharing one metric key are never mixed into one line', () => {
  const items = [
    lobs('2026-12-07T08:00:00Z', { device: 'eth0' }, null, '1000'),
    lobs('2026-12-07T08:00:00Z', { device: 'lo' }, null, '50'),
    lobs('2026-12-07T08:00:10Z', { device: 'eth0' }, null, '2000'),
    lobs('2026-12-07T08:00:10Z', { device: 'lo' }, null, '60'),
    lobs('2026-12-07T08:00:20Z', { device: 'eth0' }, null, '4000'),
    lobs('2026-12-07T08:00:20Z', { device: 'lo' }, null, '70'),
  ];
  const unselected = buildMetricChart(items, 'COUNTER64', { width: 100, height: 50 });
  assert.equal(unselected.kind, 'multi-series');
  assert.deepEqual(unselected.series.map((s) => s.key), ['device=eth0', 'device=lo']);
  const eth0 = buildMetricChart(items, 'COUNTER64', { width: 100, height: 50 }, 'device=eth0');
  assert.equal(eth0.kind, 'series');
  assert.deepEqual(eth0.points.map((p) => p.value), [100, 200]);
  assert.equal(eth0.resets, 0);
  const lo = buildMetricChart(items, 'COUNTER64', { width: 100, height: 50 }, 'device=lo');
  assert.deepEqual(lo.points.map((p) => p.value), [1, 1]);
});

test('a skipped sample breaks the line instead of bridging it', () => {
  const chart = buildMetricChart([
    obs('2026-12-07T08:00:00Z', 1),
    obs('2026-12-07T08:01:00Z', 2),
    obs('2026-12-07T08:02:00Z', null),
    obs('2026-12-07T08:03:00Z', 4),
  ], 'NUMERIC', { width: 100, height: 50 });
  assert.deepEqual(chart.points.map((p) => p.gapBefore), [false, false, true]);
});

test('a skipped counter sample restarts the rate baseline instead of averaging across the gap', () => {
  const chart = buildMetricChart([
    obs('2026-12-07T08:00:00Z', null, '0'),
    obs('2026-12-07T08:01:00Z', null, '600'),
    obs('2026-12-07T08:02:00Z', null, 'not-a-counter'),
    obs('2026-12-07T08:03:00Z', null, '60600'),
    obs('2026-12-07T08:04:00Z', null, '61200'),
  ], 'COUNTER64', { width: 100, height: 50 });
  assert.equal(chart.kind, 'series');
  assert.equal(chart.skipped, 1);
  assert.deepEqual(chart.points.map((p) => p.value), [10, 10]);
  assert.deepEqual(chart.points.map((p) => p.timestamp), ['2026-12-07T08:01:00Z', '2026-12-07T08:04:00Z']);
  assert.equal(chart.points[1].gapBefore, true);
});

test('interface index beyond the Core bound is rejected', () => {
  const snmp = METRIC_SELECTOR_OPTIONS.find((o) => o.requiresInstance);
  assert.throws(() => metricIdForOption(snmp, '2147483648'));
  assert.equal(metricIdForOption(snmp, '2147483647').endsWith('.2147483647'), true);
});

function coreRealisticSession({ alertItems, entityTotal = 5, onPath = () => {} }) {
  return {
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => {
      onPath(path);
      if (path === '/api/v1/me') return me();
      if (path.includes('/entities?')) return json({ items: [], page: 1, limit: 1, total: entityTotal, hasMore: entityTotal > 0 });
      if (path.includes('/alerts?')) {
        return json(alertPage(alertItems, {
          coverage: 'UNEVALUATED',
          reason: alertItems.length === 0 ? 'EMPTY_STORAGE_NO_EVALUATION' : 'STORAGE_ONLY_NO_EVALUATION',
          freshness: 'UNEVALUATED',
        }));
      }
      return json({}, 404);
    },
  };
}

test('home counts only open alerts and exposes unevaluated coverage', async () => {
  const home = await loadHomeOverview(coreRealisticSession({
    alertItems: [
      alertItem({ lifecycleState: 'NEW' }),
      alertItem({ alertId: '018f0e0a-0000-7000-8000-0000000000c2', alertKey: 'k2', lifecycleState: 'RESOLVED' }),
      alertItem({ alertId: '018f0e0a-0000-7000-8000-0000000000c3', alertKey: 'k3', lifecycleState: 'CLOSED', severity: 'CRITICAL' }),
    ],
  }));
  assert.equal(home.alerts.state, 'ready');
  assert.equal(home.alerts.count, 1);
  assert.deepEqual(home.alerts.bySeverity, { MAJOR: 1 });
  assert.equal(home.alerts.coverage, 'UNEVALUATED');
  assert.equal(home.alerts.reason, 'STORAGE_ONLY_NO_EVALUATION');
  assert.equal(home.alerts.evaluated, false);
});

test('home with empty unevaluated alert storage is not reported as evaluated zero', async () => {
  const home = await loadHomeOverview(coreRealisticSession({ alertItems: [] }));
  assert.equal(home.alerts.count, 0);
  assert.equal(home.alerts.evaluated, false);
  assert.equal(home.alerts.reason, 'EMPTY_STORAGE_NO_EVALUATION');
});

test('home alert evaluation fails closed for coverage values Core does not define', async () => {
  for (const coverage of ['PARTIAL', 'FULL', 'COMPLETE', 'UNKNOWN', null]) {
    const home = await loadHomeOverview({
      evidenceClass: 'LIVE_AUTHORIZED_CORE',
      transport: async (path) => {
        if (path === '/api/v1/me') return me();
        if (path.includes('/entities?')) return json({ items: [], page: 1, limit: 1, total: 0, hasMore: false });
        if (path.includes('/alerts?')) return json(alertPage([], { coverage, reason: null, freshness: 'FRESH' }));
        return json({}, 404);
      },
    });
    assert.equal(home.alerts.evaluated, false, `coverage ${coverage}`);
  }
});

test('home inventory counts active entities and all reads use one resolved tenant', async () => {
  const paths = [];
  const home = await loadHomeOverview(coreRealisticSession({ alertItems: [], onPath: (p) => paths.push(p) }));
  const inventoryPath = paths.find((p) => p.includes('/entities?'));
  assert.match(inventoryPath, /lifecycleState=ACTIVE/);
  assert.deepEqual(home.inventory, { state: 'ready', total: 5 });
  assert.equal(paths.filter((p) => p === '/api/v1/me').length, 1);
  assert.ok(paths.filter((p) => p.includes('/tenants/')).every((p) => p.includes(`/tenants/${TENANT}/`)));
});

test('alert detail distinguishes an expired session from missing access', async () => {
  const detail = await loadAlertDetail({ evidenceClass: 'LIVE_AUTHORIZED_CORE', transport: async () => json({ code: 'AUTH_REQUIRED' }, 401) }, TENANT, ALERT);
  assert.equal(detail.state, 'unauthenticated');
});

test('workspace availability badge never says live for fixture or absent sessions', () => {
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: 'LIVE_AUTHORIZED_CORE' }), 'live');
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: 'CONTROLLED_FIXTURE' }), 'fixture');
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: null }), 'sign-in');
  assert.equal(workspaceAvailability({ liveSurface: false, capabilityPending: true, evidenceClass: 'LIVE_AUTHORIZED_CORE' }), 'pending');
});

test('metric label and option are derived from the returned metric, not the dropdown', () => {
  assert.equal(metricDisplayLabel('system.cpu.utilization', 'NUMERIC'), 'CPU utilization (%)');
  assert.equal(metricDisplayLabel('.1.3.6.1.2.1.31.1.1.1.10.7', 'COUNTER64'), 'Interface outbound octets (SNMP ifHCOutOctets), interface 7');
  assert.equal(metricDisplayLabel('system.cpu.utilization', 'COUNTER64'), 'system.cpu.utilization');
  const out = metricOptionIndexFor('.1.3.6.1.2.1.31.1.1.1.10.7', 'COUNTER64');
  assert.equal(METRIC_SELECTOR_OPTIONS[out].metricId, '.1.3.6.1.2.1.31.1.1.1.10');
  assert.equal(metricOptionIndexFor('unknown.metric', 'NUMERIC'), -1);
});

test('home overview explains unavailable sources in customer language without HTTP codes', async () => {
  for (const [status, pattern] of [[401, /session has expired/], [403, /role does not include access/], [503, /could not be reached/]]) {
    const home = await loadHomeOverview({
      evidenceClass: 'LIVE_AUTHORIZED_CORE',
      transport: async (path) => (path === '/api/v1/me' ? me() : json({}, status)),
    });
    for (const source of [home.inventory, home.health]) {
      assert.equal(source.state, 'unavailable');
      assert.match(source.reason, pattern);
      assert.doesNotMatch(source.reason, /HTTP|\b\d{3}\b/);
    }
  }
});

// ------------------------------------------------- review follow-ups (AUD review of ac2a2aa3)

test('a collection outage with no stored rows breaks the line instead of bridging it', () => {
  const chart = buildMetricChart([
    obs('2026-12-07T08:00:00Z', 1),
    obs('2026-12-07T08:01:00Z', 2),
    obs('2026-12-07T08:02:00Z', 3),
    obs('2026-12-07T08:30:00Z', 4),
    obs('2026-12-07T08:31:00Z', 5),
  ], 'NUMERIC', { width: 100, height: 50 });
  assert.equal(chart.kind, 'series');
  assert.deepEqual(chart.points.map((p) => p.gapBefore), [false, false, false, true, false]);
  assert.equal((chart.path.match(/M/g) ?? []).length, 2);
});

test('a counter rate is never averaged across a collection outage', () => {
  const chart = buildMetricChart([
    obs('2026-12-07T08:00:00Z', null, '0'),
    obs('2026-12-07T08:00:10Z', null, '100'),
    obs('2026-12-07T08:00:20Z', null, '200'),
    obs('2026-12-07T08:10:00Z', null, '90000'),
    obs('2026-12-07T08:10:10Z', null, '90100'),
  ], 'COUNTER64', { width: 100, height: 50 });
  assert.equal(chart.kind, 'series');
  assert.deepEqual(chart.points.map((p) => p.value), [10, 10, 10]);
  assert.deepEqual(chart.points.map((p) => p.gapBefore), [false, false, true]);
});

test('series keys cannot collide when label values contain separators', () => {
  const a = seriesKeyOf(lobs('2026-12-07T08:00:00Z', { a: 'x,b=y' }, 1));
  const b = seriesKeyOf(lobs('2026-12-07T08:00:00Z', { a: 'x', b: 'y' }, 1));
  assert.notEqual(a, b);
  assert.equal(seriesKeyOf(lobs('2026-12-07T08:00:00Z', { device: 'eth0' }, 1)), 'device=eth0');
});

test('availability badge follows the evidence actually displayed and fails closed', () => {
  const live = 'LIVE_AUTHORIZED_CORE';
  const fixture = 'CONTROLLED_FIXTURE';
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: live, displayedEvidenceClass: fixture }), 'fixture');
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: live, displayedEvidenceClass: live }), 'live');
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: live, sourceUnavailable: true }), 'unavailable');
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: fixture, displayedEvidenceClass: live }), 'fixture');
  assert.equal(workspaceAvailability({ liveSurface: false, capabilityPending: false, evidenceClass: live }), 'pending');
});

test('availability badge is neutral while the displayed evidence is still loading', () => {
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: 'LIVE_AUTHORIZED_CORE', displayLoading: true }), 'loading');
  assert.equal(workspaceAvailability({ liveSurface: true, capabilityPending: false, evidenceClass: 'CONTROLLED_FIXTURE', displayLoading: true }), 'fixture');
});

test('home overview explains a concealed 404 as access or existence, not a retry', async () => {
  const home = await loadHomeOverview({
    evidenceClass: 'LIVE_AUTHORIZED_CORE',
    transport: async (path) => (path === '/api/v1/me' ? me() : json({ code: 'RESOURCE_NOT_FOUND' }, 404)),
  });
  for (const source of [home.inventory, home.health]) {
    assert.equal(source.state, 'unavailable');
    assert.match(source.reason, /not available to your account/);
    assert.doesNotMatch(source.reason, /Try again/);
  }
});
