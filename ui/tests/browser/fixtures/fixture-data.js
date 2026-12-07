// CONTROLLED FIXTURE for browser behaviour tests only. Not live product telemetry.
// Exposes globalThis.__fixtureHandler(path, init) returning a Response for Core API paths.
(function () {
  const params = new URLSearchParams(location.search);
  const mode = params.get('mode') || 'fixture';
  const T = '018f0e0a-0000-7000-8000-0000000000a1';
  const E = ['018f0e0a-0000-7000-8000-0000000000e1', '018f0e0a-0000-7000-8000-0000000000e2', '018f0e0a-0000-7000-8000-0000000000e3'];
  const names = ['edge-sw-1 (fixture)', 'core-rtr-1 (fixture)', 'linux-app-01 (fixture)'];
  const calls = (globalThis.__fixtureCalls = { total: 0, byPath: {} });
  const json = (b, s = 200) => new Response(JSON.stringify(b), { status: s, headers: { 'content-type': 'application/json' } });
  const entity = (i) => ({ entityId: E[i], tenantId: T, entityType: i === 2 ? 'HOST' : 'NETWORK_DEVICE', displayName: names[i], description: null, lifecycleState: 'ACTIVE', siteId: null, criticality: i === 1 ? 'HIGH' : null });
  const alert = (n, i, sev, conf, sem) => ({ alertId: '018f0e0a-0000-7000-8000-0000000000c' + n, alertKey: 'fixture-alert-' + n, entityId: E[i], policyId: 'fixture-policy-' + n, semanticState: sem, severity: sev, confidence: conf, lifecycleState: 'NEW', assigneeRef: null, overlayFlags: [], firstFiredAt: '2026-12-07T08:00:00Z', lastEvaluatedAt: '2026-12-07T08:05:00Z', evidenceRef: 'fixture://evidence/' + n, incidentId: null, sourceKind: 'ALERT_CURRENT', version: 1 });
  const alerts = [alert(1, 1, 'CRITICAL', 'HIGH', 'REDUNDANCY_LOST'), alert(2, 0, 'MAJOR', 'MEDIUM', 'SLA_DEGRADED'), alert(3, 2, 'WARNING', 'LOW', 'MONITORING_DEGRADED')];
  const alertQuality = { coverage: 'UNEVALUATED', reason: 'STORAGE_ONLY_NO_EVALUATION', evaluatedAt: '2026-12-07T08:05:00Z', freshness: 'FRESH', correlationAvailable: false, sourceEventStoreAvailable: false, storeAvailable: true };
  const delay = (ms) => new Promise((r) => setTimeout(r, ms));

  globalThis.__fixtureTenant = T;
  globalThis.__fixtureHandler = async (path) => {
    const url = new URL(path, location.origin);
    const p = url.pathname;
    calls.total += 1;
    calls.byPath[p] = (calls.byPath[p] || 0) + 1;
    if (mode === 'slow') await delay(900);
    if (p === '/api/v1/me') return json({ authenticated: true, subjectId: '018f0e0a-0000-7000-8000-0000000000aa', tenantScopes: [T] });
    if (p === '/api/v1/tenants') return json({ items: [{ tenantId: T, name: 'Fixture tenant', mode: 'SINGLE', status: 'ACTIVE', timezone: 'UTC' }], page: 1, limit: Number(url.searchParams.get('limit')), total: 1, hasMore: false });
    if (p === `/api/v1/tenants/${T}/entities`) {
      const limit = Number(url.searchParams.get('limit'));
      return json({ items: [0, 1, 2].slice(0, limit).map(entity), page: 1, limit, total: 3, hasMore: limit < 3 });
    }
    for (let i = 0; i < 3; i++) {
      if (p === `/api/v1/tenants/${T}/entities/${E[i]}`) return json(entity(i));
    }
    if (p === `/api/v1/tenants/${T}/alerts`) {
      if (mode === 'flaky' && calls.byPath[p] === 1) return json({ code: 'INTERNAL' }, 500);
      return json({ items: alerts, nextCursor: null, limit: 50, truncated: false, collectionRevision: 'fixture-rev-' + calls.byPath[p], dataQuality: alertQuality });
    }
    if (p.startsWith(`/api/v1/tenants/${T}/alerts/`)) { const a = alerts.find((x) => p.endsWith(x.alertId)); return a ? json(a) : json({ code: 'NOT_FOUND' }, 404); }
    if (p === `/api/v1/tenants/${T}/query/health:summary`) return json({ scopeId: T, semanticState: 'NO_DATA', countsByState: {}, topRisks: [], dataQuality: { coverage: 'NONE', reason: 'ALERT_EVIDENCE_UNAVAILABLE', evaluatedAt: '2026-12-07T08:05:00Z', freshness: 'MISSING' } });
    if (p === `/api/v1/tenants/${T}/query/health:grid`) return json({ items: [], nextCursor: null, limit: 50, truncated: false, dataQuality: { coverage: 'NONE', reason: 'ALERT_EVIDENCE_UNAVAILABLE' } });
    return json({ code: 'NOT_FOUND' }, 404);
  };
})();
