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
  const entity = (i) => ({ entityId: E[i], tenantId: T, entityType: i === 2 ? 'HOST' : 'NETWORK_DEVICE', displayName: names[i], description: null, lifecycleState: 'ACTIVE', siteId: i === 0 ? SITE : null, criticality: i === 1 ? 'HIGH' : null });
  const alert = (n, i, sev, conf, sem) => ({ alertId: '018f0e0a-0000-7000-8000-0000000000c' + n, alertKey: 'fixture-alert-' + n, entityId: E[i], policyId: 'fixture-policy-' + n, semanticState: sem, severity: sev, confidence: conf, lifecycleState: 'NEW', assigneeRef: null, overlayFlags: [], firstFiredAt: '2026-12-07T08:00:00Z', lastEvaluatedAt: '2026-12-07T08:05:00Z', evidenceRef: 'fixture://evidence/' + n, incidentId: null, sourceKind: 'ALERT_CURRENT', version: 1 });
  const alerts = [alert(1, 1, 'CRITICAL', 'HIGH', 'REDUNDANCY_LOST'), alert(2, 0, 'MAJOR', 'MEDIUM', 'SLA_DEGRADED'), alert(3, 2, 'WARNING', 'LOW', 'MONITORING_DEGRADED')];
  const alertQuality = { coverage: 'UNEVALUATED', reason: 'STORAGE_ONLY_NO_EVALUATION', evaluatedAt: '2026-12-07T08:05:00Z', freshness: 'FRESH', correlationAvailable: false, sourceEventStoreAvailable: false, storeAvailable: true };
  const delay = (ms) => new Promise((r) => setTimeout(r, ms));

  // CONTROLLED FIXTURE provisioning state: onboarding candidates, discovery requests, credential profiles.
  const TR = `/api/v1/tenants/${T}`;
  const now = '2026-12-07T08:00:00Z';
  const SITE = '018f0e0a-0000-7000-8000-0000000000c8';
  const ENTITY_PROV = '018f0e0a-0000-7000-8000-0000000000e8';
  const sites = [{ siteId: SITE, tenantId: T, parentSiteId: null, name: 'Lab rack 4 (fixture)', description: null, timezone: 'UTC', createdAt: now, updatedAt: now }];
  const sensors = [{
    sensorId: 'fixture-sensor-1',
    tenantId: T,
    siteId: SITE,
    role: 'NETWORK',
    status: 'ACTIVE',
    capabilityState: 'NOT_REPORTED',
    roleCapabilities: ['DISCOVERY', 'FLOW', 'GNMI', 'ICMP', 'NETCONF', 'REST', 'SNMP', 'SNMP_TRAP', 'SSH', 'SYSLOG'],
    executionCapabilityVerified: false,
  }];
  // Control-plane Agent inventory only (c732 AgentInventoryRecord). No OS/health fabrication.
  // Opaque ID 'branch/@ node' exercises exact ?agentId= detail (not path-safe).
  const agentRow = (id, name, status = 'ACTIVE') => ({
    agentId: id,
    tenantId: T,
    siteId: SITE,
    controlStatus: status,
    entityId: E[2],
    bindingState: 'BOUND',
    systemName: name,
    firstEnrolledAt: now,
    lastHeartbeatAt: now,
    sensorId: 'fixture-sensor-1',
    assignmentGeneration: 3,
    assignmentStatus: 'ACTIVE',
  });
  const agents = [
    agentRow('fixture-agent-1', 'linux-app-01 (fixture)'),
    agentRow('branch/@ node', 'branch node (fixture)'),
    ...((mode === 'agents-many' || mode === 'agents-shrink')
      ? Array.from({ length: 50 }, (_, i) => agentRow(`fixture-agent-${String(i + 2).padStart(2, '0')}`, `host-${i + 2} (fixture)`))
      : []),
  ];
  // agents-shrink: browser can drop inventory after page-2 so empty later-page recovery is exercised.
  calls.agentsShrinkTo = (keep) => {
    const n = Math.max(0, Number(keep) || 0);
    agents.splice(n);
  };
  const candidates = [
    { candidateId: '018f0e0a-0000-7000-8000-0000000000b1', discoveredName: 'edge-sw-9 (fixture)', lifecycleState: 'PENDING_APPROVAL', identityConflictState: 'NONE', revision: 1 },
    { candidateId: '018f0e0a-0000-7000-8000-0000000000b2', discoveredName: 'branch-fw-2 (fixture)', lifecycleState: 'PENDING_APPROVAL', identityConflictState: 'HOSTNAME_COLLISION', revision: 3 },
    { candidateId: '018f0e0a-0000-7000-8000-0000000000b3', discoveredName: 'old-printer (fixture)', lifecycleState: 'EXCLUDED', identityConflictState: 'NONE', revision: 2 },
    { candidateId: '018f0e0a-0000-7000-8000-0000000000b4', discoveredName: 'core-rtr-awaiting (fixture)', lifecycleState: 'PROVISIONING', identityConflictState: 'NONE', revision: 4, entityId: ENTITY_PROV, proposedSiteId: SITE },
    ...(mode === 'manypages' ? Array.from({ length: 30 }, (_, i) => ({ candidateId: `018f0e0a-0000-7000-8000-0000000001${String(i).padStart(2, '0')}`, discoveredName: `bulk-host-${i} (fixture)`, lifecycleState: 'PENDING_APPROVAL', identityConflictState: 'NONE', revision: 1 })) : []),
  ].map((c) => ({ tenantId: T, sourceType: 'NETWORK_DISCOVERY', sourceRef: null, entityId: null, proposedDisplayName: null, proposedSiteId: null, firstSeenAt: now, lastSeenAt: now, ...c }));
  const discoveryRecord = (o) => ({ tenantId: T, correlationId: 'fixture-corr', idempotencyKey: null, siteId: null, sensorPoolId: null, assignedSensorId: null, requestedMethods: ['ICMP'], credentialProfileRef: null, snmpPort: 161, timeoutMs: 1000, maxRetries: 1, createdBy: null, createdAt: now, startedAt: null, completedAt: null, summary: {}, failureReason: null, ...o });
  const discoveries = [
    discoveryRecord({ requestId: '018f0e0a-0000-7000-8000-0000000000d6', name: 'Pending lab sweep (fixture)', status: 'PENDING', failureReason: 'ERR_NO_ELIGIBLE_SENSOR' }),
    discoveryRecord({ requestId: '018f0e0a-0000-7000-8000-0000000000d7', name: 'Lab sweep (fixture)', status: 'COMPLETED', assignedSensorId: 'fixture-sensor-1', startedAt: now, completedAt: now }),
  ];
  const profiles = [{ profileId: '018f0e0a-0000-7000-8000-0000000000f1', tenantId: T, type: 'SNMP', displayName: 'Core SNMPv3 (fixture)', status: 'ACTIVE', revision: 1, allowedSensorIds: ['fixture-sensor-1'], nonsecretParameters: { version: '3', legacyAcknowledged: false, username: 'fixture-ops', securityLevel: 'AUTH_PRIV', authProtocol: 'SHA256', privacyProtocol: 'AES', contextName: null }, createdBy: null, updatedAt: now }];
  const prov = (calls.provisioning = { decide: [], discovery: [], activate: [], discoveryCancel: [], bulkDecide: [], bulkCancel: [], bulkStatusGets: 0 });
  const BULK_OP = '018f0e0a-0000-7000-8000-0000000000bb';
  let bulkOp = null;
  const headerOf = (init, name) => (init && init.headers ? init.headers[name] ?? null : null);
  const bulkStatusBody = () => ({
    operation_id: bulkOp.operationId,
    version: bulkOp.version,
    state: bulkOp.state,
    correlation_id: bulkOp.correlationId,
    status_url: `${TR}/operations/${bulkOp.operationId}`,
    cancel_requested: bulkOp.cancelRequested,
    total_count: bulkOp.total,
    success_count: bulkOp.success,
    failed_count: bulkOp.failed,
    skipped_count: bulkOp.skipped,
    error_code: bulkOp.errorCode,
    results: bulkOp.results,
  });
  const bulkResponse = (status) => new Response(JSON.stringify(bulkStatusBody()), {
    status,
    headers: { 'content-type': 'application/json', etag: `"${bulkOp.version}"`, 'cache-control': 'no-store' },
  });
  const page = (items, url) => {
    const pg = Number(url.searchParams.get('page'));
    const limit = Number(url.searchParams.get('limit'));
    return json({ items: items.slice((pg - 1) * limit, pg * limit), page: pg, limit, total: items.length, hasMore: pg * limit < items.length });
  };
  const AFTER = { APPROVE: 'PROVISIONING', UNMANAGED: 'UNMANAGED', REJECT: 'REJECTED', EXCLUDE: 'EXCLUDED', REOPEN: 'PENDING_APPROVAL' };
  const provisioningRoute = (url, init) => {
    const p = url.pathname;
    const method = (init && init.method) || 'GET';
    if (p === `${TR}/onboarding/candidates`) {
      const state = url.searchParams.get('state');
      return page(candidates.filter((c) => !state || c.lifecycleState === state), url);
    }
    if (p === `${TR}/onboarding/candidates:bulk-decide` && method === 'POST') {
      const body = JSON.parse(init.body);
      prov.bulkDecide.push({ body, idempotencyKey: headerOf(init, 'Idempotency-Key') });
      if (mode === 'bulk-disabled') return json({ code: 'ASYNC_EXECUTOR_UNAVAILABLE' }, 409);
      const items = Array.isArray(body.items) ? body.items : [];
      const results = [];
      let success = 0;
      let failed = 0;
      items.forEach((item, index) => {
        const c = candidates.find((x) => x.candidateId === item.id);
        if (!c || item.expected_revision !== c.revision) {
          failed += 1;
          results.push({ index, candidate_id: item.id, result: 'CONFLICT', error_code: 'STALE_VERSION', after_revision: null });
          return;
        }
        // bulk-linger / bulk-progress keep QUEUED so poll/cancel can be exercised; do not mutate yet.
        const deferSettle = mode === 'bulk-linger' || mode === 'bulk-progress';
        if (!deferSettle) {
          c.lifecycleState = AFTER[body.decision] || c.lifecycleState;
          c.revision += 1;
        }
        success += 1;
        results.push({
          index,
          candidate_id: c.candidateId,
          result: deferSettle ? 'PENDING' : 'APPLIED',
          error_code: null,
          after_revision: deferSettle ? null : c.revision,
        });
      });
      const deferSettle = mode === 'bulk-linger' || mode === 'bulk-progress';
      bulkOp = {
        operationId: BULK_OP,
        version: 1,
        state: deferSettle
          ? 'QUEUED'
          : (failed > 0 && success > 0 ? 'PARTIAL' : failed > 0 ? 'FAILED' : 'SUCCEEDED'),
        correlationId: 'fixture-bulk-corr',
        cancelRequested: false,
        total: items.length,
        success: deferSettle ? 0 : success,
        failed: deferSettle ? 0 : failed,
        skipped: 0,
        errorCode: null,
        results: deferSettle ? [] : results,
        pendingResults: results,
        decision: body.decision,
      };
      // First answer is async-shaped 202 QUEUED; subsequent GETs see the settled result unless linger/progress.
      const queued = { ...bulkOp, state: 'QUEUED', success: 0, failed: 0, results: [] };
      const previous = bulkOp;
      bulkOp = queued;
      const response = bulkResponse(202);
      bulkOp = deferSettle ? queued : previous;
      return response;
    }
    if ((p === `${TR}/operations/${BULK_OP}` || p === `${TR}/onboarding/bulk-decisions/${BULK_OP}`) && method === 'GET') {
      if (!bulkOp) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
      prov.bulkStatusGets += 1;
      // bulk-progress: identical QUEUED revision twice, then RUNNING, then SUCCEEDED — exercises poll continuation.
      if (mode === 'bulk-progress') {
        if (prov.bulkStatusGets <= 2) {
          bulkOp = { ...bulkOp, state: 'QUEUED', version: 1, success: 0, failed: 0, results: [] };
        } else if (prov.bulkStatusGets === 3) {
          bulkOp = { ...bulkOp, state: 'RUNNING', version: 2, success: 0, failed: 0, results: [] };
        } else {
          const applied = (bulkOp.pendingResults || []).map((row) => (
            row.result === 'PENDING'
              ? { ...row, result: 'APPLIED', after_revision: 2 }
              : row
          ));
          bulkOp = {
            ...bulkOp,
            state: 'SUCCEEDED',
            version: 3,
            success: applied.length,
            failed: 0,
            results: applied,
          };
        }
      }
      return bulkResponse(200);
    }
    const bulkCancel = /\/(?:operations|onboarding\/bulk-decisions)\/([0-9a-f-]+):cancel$/.exec(p);
    if (bulkCancel && method === 'POST') {
      if (!bulkOp || bulkOp.operationId !== bulkCancel[1]) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
      const body = JSON.parse(init.body);
      const ifMatch = headerOf(init, 'If-Match');
      if (ifMatch !== `"${bulkOp.version}"`) return json({ code: 'STALE_VERSION' }, 409);
      prov.bulkCancel.push({ body, idempotencyKey: headerOf(init, 'Idempotency-Key'), ifMatch });
      bulkOp = { ...bulkOp, cancelRequested: true, version: bulkOp.version + 1, state: 'CANCELLED', results: [] };
      return bulkResponse(200);
    }
    const decide = /\/onboarding\/candidates\/([0-9a-f-]+):decide$/.exec(p);
    if (decide && method === 'POST') {
      const body = JSON.parse(init.body);
      prov.decide.push({ body, idempotencyKey: headerOf(init, 'Idempotency-Key'), ifMatch: headerOf(init, 'If-Match') });
      if (mode === 'stale') return json({ code: 'STALE_VERSION', correlationId: 'fixture-stale-corr' }, 409);
      const c = candidates.find((x) => x.candidateId === decide[1]);
      if (!c) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
      if (body.expectedRevision !== c.revision) return json({ code: 'STALE_VERSION' }, 409);
      c.lifecycleState = AFTER[body.decision];
      c.revision += 1;
      return json({ decisionId: '018f0e0a-0000-7000-8000-0000000000e9', candidateId: c.candidateId, decision: body.decision, afterRevision: c.revision, lifecycleState: c.lifecycleState, entityId: null, provisioningStatus: body.decision === 'APPROVE' ? 'PENDING_PREFLIGHT' : 'NOT_REQUESTED' });
    }
    const activate = /\/onboarding\/candidates\/([0-9a-f-]+):activate$/.exec(p);
    if (activate && method === 'POST') {
      const body = JSON.parse(init.body);
      prov.activate.push({ body, idempotencyKey: headerOf(init, 'Idempotency-Key'), ifMatch: headerOf(init, 'If-Match') });
      const c = candidates.find((x) => x.candidateId === activate[1]);
      if (!c) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
      if (body.expectedRevision !== c.revision) return json({ code: 'STALE_VERSION' }, 409);
      // CONTROLLED FIXTURE: mirror Core when ProvisioningAuthority is absent — durable PREFLIGHT, never fake ACTIVE.
      return json({
        requestId: '018f0e0a-0000-7000-8000-0000000000a9',
        candidateId: c.candidateId,
        candidateRevision: c.revision,
        state: 'PREFLIGHT',
        blockers: ['PROVISIONING_AUTHORITY_UNAVAILABLE'],
      });
    }
    if (p === `${TR}/sites`) {
      if (mode === 'sites-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      return page(sites, url);
    }
    const siteMatch = sites.find((s) => p === `${TR}/sites/${s.siteId}`);
    if (siteMatch) {
      if (mode === 'sites-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      return json(siteMatch);
    }
    if (p === `${TR}/sensors`) {
      if (mode === 'sensors-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      return page(sensors, url);
    }
    const sensorMatch = sensors.find((s) => p === `${TR}/sensors/${s.sensorId}`);
    if (sensorMatch) {
      if (mode === 'sensors-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      return json(sensorMatch);
    }
    if (p === `${TR}/agents`) {
      if (mode === 'agents-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      const filterId = url.searchParams.get('agentId');
      if (filterId) {
        const matches = agents.filter((a) => a.agentId === filterId);
        const pg = Number(url.searchParams.get('page')) || 1;
        const limit = Number(url.searchParams.get('limit')) || 50;
        return json({ items: pg === 1 ? matches : [], page: pg, limit, total: matches.length, hasMore: false });
      }
      return page(agents, url);
    }
    // Path-safe detail only; opaque IDs must use ?agentId= on the list route above.
    if (p.startsWith(`${TR}/agents/`) && method === 'GET') {
      if (mode === 'agents-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      const id = decodeURIComponent(p.slice(`${TR}/agents/`.length));
      if (!id || id.includes('/')) return null;
      if (!/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$/.test(id)) {
        return json({ code: 'VALIDATION_FAILED', message: 'Invalid Agent identity' }, 400);
      }
      const agentMatch = agents.find((a) => a.agentId === id);
      if (!agentMatch) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
      return json(agentMatch);
    }
    const candidate = candidates.find((c) => p === `${TR}/onboarding/candidates/${c.candidateId}`);
    if (candidate) return new Response(JSON.stringify(candidate), { status: 200, headers: { 'content-type': 'application/json', etag: `"${candidate.revision}"` } });
    if (p === `${TR}/discovery/requests` && method === 'POST') {
      const body = JSON.parse(init.body);
      prov.discovery.push({ body, idempotencyKey: headerOf(init, 'Idempotency-Key') });
      const record = discoveryRecord({ requestId: '018f0e0a-0000-7000-8000-0000000000d8', name: body.name, status: 'PENDING', requestedMethods: body.requestedMethods, credentialProfileRef: body.credentialProfileRef ?? null, failureReason: 'ERR_NO_ELIGIBLE_SENSOR' });
      discoveries.unshift(record);
      return json(record, 202);
    }
    // BrowserApiPaths cancel is /discovery/{id}/cancel (not under /requests/).
    const cancel = /\/discovery\/([0-9a-f-]+)\/cancel$/.exec(p);
    if (cancel && method === 'POST') {
      const body = init && init.body ? JSON.parse(init.body) : {};
      prov.discoveryCancel.push({ requestId: cancel[1], body });
      const d = discoveries.find((x) => x.requestId === cancel[1]);
      if (!d) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
      if (d.status === 'COMPLETED' || d.status === 'FAILED') {
        return json({ code: 'INVALID_STATE_TRANSITION', message: 'Terminal discovery request cannot be cancelled' }, 409);
      }
      if (!body.reason || typeof body.reason !== 'string' || body.reason.trim().length === 0) {
        return json({ code: 'VALIDATION_FAILED', fieldErrors: { reason: 'required' } }, 400);
      }
      d.status = 'CANCELLED';
      d.completedAt = now;
      d.failureReason = String(body.reason).trim().slice(0, 1000);
      return json(d);
    }
    if (p === `${TR}/discovery/requests`) return page(discoveries, url);
    for (const d of discoveries) {
      const root = `${TR}/discovery/requests/${d.requestId}`;
      if (p === root) return json(d);
      if (p === `${root}/candidates`) {
        return page(d.status !== 'COMPLETED' ? [] : [{ candidateId: candidates[0].candidateId, tenantId: T, requestId: d.requestId, targetAddress: '192.0.2.10', discoveredName: 'edge-sw-9 (fixture)', sysObjectId: null, sysDescr: null, evidencedProtocols: ['ICMP'], attributes: {}, confidence: 'MEDIUM', reviewStatus: 'PENDING_REVIEW', conflictDetected: false, conflictDetails: null, siteId: null, firstSeenAt: now, lastSeenAt: now, createdAt: now, updatedAt: now }], url);
      }
      if (p === `${root}/evidence`) {
        return page(d.status !== 'COMPLETED' ? [] : [{ evidenceId: '018f0e0a-0000-7000-8000-0000000000ea', tenantId: T, requestId: d.requestId, targetId: null, sensorId: 'fixture-sensor-1', protocol: 'ICMP', method: 'ECHO', status: 'SUCCESS', reachabilityKind: 'OBSERVED', technicalCode: null, attributes: {}, durationMs: 4, observedAt: now }], url);
      }
    }
    if (p === `${TR}/credential-profiles` && method === 'POST') {
      const body = JSON.parse(init.body);
      prov.credentialCreates = (prov.credentialCreates || 0) + 1;
      prov.lastCredentialSecretSent = Boolean(body.material && body.material.authSecret && body.material.privacySecret);
      const m = body.material;
      const created = { profileId: '018f0e0a-0000-7000-8000-0000000000f2', tenantId: T, type: 'SNMP', displayName: body.displayName, status: 'ACTIVE', revision: 1, allowedSensorIds: body.allowedSensorIds, nonsecretParameters: { version: m.version, legacyAcknowledged: m.legacyAcknowledged, username: m.username ?? null, securityLevel: m.securityLevel ?? null, authProtocol: m.authProtocol ?? null, privacyProtocol: m.privacyProtocol ?? null, contextName: null }, createdBy: null, updatedAt: now };
      profiles.push(created);
      return new Response(JSON.stringify(created), { status: 201, headers: { 'content-type': 'application/json', etag: '"1"' } });
    }
    if (p === `${TR}/credential-profiles` && method === 'GET') return json(profiles.slice(Number(url.searchParams.get('offset')), Number(url.searchParams.get('offset')) + Number(url.searchParams.get('limit'))));
    return null;
  };

  globalThis.__fixtureTenant = T;
  globalThis.__fixtureHandler = async (path, init) => {
    const url = new URL(path, location.origin);
    const p = url.pathname;
    calls.total += 1;
    calls.byPath[p] = (calls.byPath[p] || 0) + 1;
    if (mode === 'slow') await delay(900);
    if (mode === 'manypages' && p.endsWith('/onboarding/candidates')) await delay(500);
    if (mode === 'slowdecide' && p.endsWith(':decide')) await delay(1200);
    // Feature fixture shims register extra routes: (globalThis.__fixtureExtraRoutes ||= []).push((url, init, ctx) => Response | null).
    for (const route of globalThis.__fixtureExtraRoutes || []) {
      const extra = await route(url, init, { T, E, json, calls, mode, delay, now: '2026-12-07T08:00:00Z' });
      if (extra) return extra;
    }
    const provisioned = provisioningRoute(url, init);
    if (provisioned) return provisioned;
    if (p === '/api/v1/me') {
      if (mode === 'me-deny') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
      if (mode === 'me-reject') return json({ code: 'INTERNAL' }, 500);
      return json({ authenticated: true, subjectId: '018f0e0a-0000-7000-8000-0000000000aa', tenantScopes: [T] });
    }
    if (p === '/api/v1/tenants') return json({ items: [{ tenantId: T, name: 'Fixture tenant', mode: 'SINGLE', status: 'ACTIVE', timezone: 'UTC' }], page: 1, limit: Number(url.searchParams.get('limit')), total: 1, hasMore: false });
    if (p === `/api/v1/tenants/${T}/entities`) {
      const limit = Number(url.searchParams.get('limit'));
      const siteFilter = url.searchParams.get('siteId');
      const all = [0, 1, 2].map(entity).filter((row) => !siteFilter || row.siteId === siteFilter);
      return json({ items: all.slice(0, limit), page: 1, limit, total: all.length, hasMore: limit < all.length });
    }
    for (let i = 0; i < 3; i++) {
      if (p === `/api/v1/tenants/${T}/entities/${E[i]}`) return json(entity(i));
      if (p === `/api/v1/tenants/${T}/entities/${E[i]}/typed-evidence`) {
        const family = url.searchParams.get('family');
        if (family !== 'ICMP') return json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
        // CONTROLLED FIXTURE: empty ICMP history is NO_DATA, never DEVICE_DOWN.
        return json({
          tenantId: T,
          entityId: E[i],
          family: 'ICMP',
          from: url.searchParams.get('from'),
          to: url.searchParams.get('to'),
          limit: Number(url.searchParams.get('limit') || 50),
          state: 'NO_DATA',
          observations: [],
        });
      }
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
