// CONTROLLED FIXTURE for [alerts-ops] browser tests only. Not live product telemetry.
// Shapes follow ag-oi/02bc1bd5 AlertController / MaintenanceWindowController / SuppressionRuleController DTOs.
// Modes (URL ?mode=): fixture (default) | ops404 (every operational route 404s; list/detail stay on fixture-data)
//   | opsdeny (close concealed 404, assign 403, maintenance create 404, suppression read 404)
//   | opsstale (first acknowledge is 409 STALE_VERSION after a concurrent assignment)
//   | opsnoop (acknowledge returns the unchanged alert) | opsclosed (alert is closed elsewhere just before resolve; Core checks version first, so 409 STALE_VERSION)
(function () {
  const ops = (globalThis.__opsCalls = []);
  let state = null;
  const iso = (ms) => new Date(ms).toISOString();

  function seed(T, E) {
    const now = Date.now();
    const alert = (n, i, sev, conf, sem) => ({
      alertId: '018f0e0a-0000-7000-8000-0000000000c' + n, alertKey: 'fixture-alert-' + n, entityId: E[i],
      policyId: '018f0e0a-0000-7000-8000-0000000007' + n + '0', policyVersionNo: 1, semanticState: sem,
      severity: sev, confidence: conf, lifecycleState: 'NEW', assigneeRef: null, overlayFlags: [], occurrenceCount: 1,
      firstFiredAt: '2026-12-07T08:00:00Z', lastEvaluatedAt: '2026-12-07T08:05:00Z', evidenceRef: 'fixture://evidence/' + n,
      incidentId: null, sourceKind: 'ALERT_CURRENT', version: 1,
    });
    const alerts = [
      alert(1, 1, 'CRITICAL', 'HIGH', 'REDUNDANCY_LOST'),
      alert(2, 0, 'MAJOR', 'MEDIUM', 'SLA_DEGRADED'),
      alert(3, 2, 'WARNING', 'LOW', 'MONITORING_DEGRADED'),
      { ...alert(4, 1, 'MINOR', 'MEDIUM', 'EXPECTED_STATE'), overlayFlags: ['SUPPRESSED_DEPENDENCY'] },
      { ...alert(5, 0, 'INFO', 'LOW', 'EXPECTED_STATE'), overlayFlags: ['SUPPRESSED_MAINTENANCE'] },
      { ...alert(6, 2, 'MAJOR', 'HIGH', 'SLA_DEGRADED'), lifecycleState: 'ASSIGNED', assigneeRef: 'noc-a (fixture)' },
    ];
    const events = {};
    let eventSeq = 0;
    const eventId = () => '018f0e0a-0000-7000-8000-0000000e' + String(++eventSeq).padStart(4, '0');
    for (const a of alerts) {
      events[a.alertId] = [{ eventId: eventId(), seq: 1, fromState: 'NEW', toState: 'NEW', actorType: 'SYSTEM', actorId: 'policy-evaluation (fixture)', reason: 'Raised by alert policy evaluation (fixture)', detail: {}, occurredAt: '2026-12-07T08:00:00Z' }];
    }
    const win = (id, scope, start, end, effect, st, reason, ticket) => ({ windowId: '018f0e0a-0000-7000-8000-00000000090' + id, tenantId: T, scope, timezone: 'UTC', startsAt: iso(start), endsAt: iso(end), effect, state: st, reason, ticketRef: ticket, version: 1 });
    const windows = [
      win(1, { scopeKind: 'TENANT' }, now - 3_600_000, now + 3_600_000, 'SUPPRESS_NOTIFICATIONS', 'ACTIVE', 'Core switch upgrade (fixture)', 'CHG-1001'),
      win(2, { scopeKind: 'ENTITY', scopeId: E[0] }, now + 86_400_000, now + 90_000_000, 'EXPECTED_STATE', 'SCHEDULED', 'Firmware window (fixture)', null),
      win(3, { scopeKind: 'SITE', scopeId: '018f0e0a-0000-7000-8000-000000000051' }, now - 90_000_000, now - 86_400_000, 'SUPPRESS_ALERTING', 'ENDED', 'Power work (fixture)', 'CHG-0990'),
    ];
    const rule = (id, name, type, enabled) => ({ ruleId: '018f0e0a-0000-7000-8000-00000000080' + id, tenantId: T, name, type, scope: {}, definition: {}, enabled, version: 1, createdAt: '2026-12-01T08:00:00Z', updatedAt: '2026-12-01T08:00:00Z' });
    const rules = [rule(1, 'Suppress downstream of failed uplinks (fixture)', 'DEPENDENCY', true), rule(2, 'Flapping interfaces (fixture)', 'FLAP', false)];
    return { alerts, events, eventId, windows, rules, rev: 1, staleDone: false, created: 0 };
  }

  const ifMatchOf = (init) => (init && init.headers ? init.headers['If-Match'] ?? null : null);
  const versionOf = (header) => (header ? Number(header.replace(/^W\//, '').replace(/"/g, '')) : null);

  (globalThis.__fixtureExtraRoutes ||= []).push(async (url, init, ctx) => {
    const { T, E, json, mode, delay } = ctx;
    const TR = `/api/v1/tenants/${T}`;
    const p = url.pathname;
    const method = ((init && init.method) || 'GET').toUpperCase();
    if (!p.startsWith(TR + '/alerts') && !p.startsWith(TR + '/maintenance-windows') && !p.startsWith(TR + '/suppression-rules')) return null;
    if (!state) state = seed(T, E);
    const body = init && init.body ? JSON.parse(init.body) : null;
    ops.push({ method, path: p + url.search, ifMatch: ifMatchOf(init), body });
    const withTag = (b, status, tag) => new Response(JSON.stringify(b), { status, headers: { 'content-type': 'application/json', etag: tag } });
    const notFound = () => json({ code: 'RESOURCE_NOT_FOUND', message: 'Resource not found', correlationId: 'fixture-corr-404', timestamp: ctx.now }, 404);
    const err = (code, status) => json({ code, message: code, correlationId: 'fixture-corr-' + status, timestamp: ctx.now }, status);
    const isListOrDetail = method === 'GET' && (p === TR + '/alerts' || /^.*\/alerts\/[0-9a-f-]{36}$/.test(p));
    if (mode === 'ops404') return isListOrDetail ? null : notFound();
    // FEA497-R1: delay list GETs so Clear/Apply can race a stale All model under a pinned tab.
    if (mode === 'alertdelay' && p === TR + '/alerts' && method === 'GET') await delay(800);

    if (p === TR + '/alerts' && method === 'GET') {
      const lifecycle = url.searchParams.get('lifecycleState') || url.searchParams.get('state');
      const severity = url.searchParams.get('severity');
      const overlay = url.searchParams.get('overlay');
      const items = state.alerts.filter((a) => (
        (!lifecycle || a.lifecycleState === lifecycle)
        && (!severity || a.severity === severity)
        && (!overlay || (a.overlayFlags || []).includes(overlay))
      ));
      const page = { items, nextCursor: null, limit: 50, truncated: false, collectionRevision: 'fixture-rev-' + state.rev, dataQuality: { coverage: 'UNEVALUATED', reason: 'STORAGE_ONLY_NO_EVALUATION', evaluatedAt: '2026-12-07T08:05:00Z', freshness: 'FRESH', correlationAvailable: false, sourceEventStoreAvailable: false, storeAvailable: true } };
      return withTag(page, 200, `W/"fixture-rev-${state.rev}"`);
    }
    if (p === TR + '/alerts:bulk-action' && method === 'POST') {
      if (body.action !== 'ACKNOWLEDGE') return err('VALIDATION_FAILED', 400);
      const results = body.items.map((item) => {
        const a = state.alerts.find((x) => x.alertId === item.alertId);
        if (!a) return { alertId: item.alertId, result: 'FAILED', errorCode: 'ALERT_NOT_FOUND', version: null };
        if (a.alertKey === 'fixture-alert-3') return { alertId: a.alertId, result: 'FAILED', errorCode: 'STALE_VERSION', version: null };
        if (a.version !== item.expectedVersion) return { alertId: a.alertId, result: 'FAILED', errorCode: 'STALE_VERSION', version: null };
        if (a.lifecycleState === 'NEW' || a.lifecycleState === 'ASSIGNED') { a.lifecycleState = 'ACKNOWLEDGED'; a.version += 1; state.rev += 1; }
        return { alertId: a.alertId, result: 'APPLIED', errorCode: null, version: a.version };
      });
      return json(results, 202);
    }
    const m = /\/alerts\/([0-9a-f-]{36})(\/events|\/mute|:(acknowledge|assign|note|resolve|close|mute))?$/.exec(p);
    if (m) {
      const a = state.alerts.find((x) => x.alertId === m[1]);
      if (!a) return err('ALERT_NOT_FOUND', 404);
      const tail = m[2] || '';
      if (!tail && method === 'GET') return withTag(a, 200, `"${a.version}"`);
      if (tail === '/events' && method === 'GET') return json(state.events[a.alertId]);
      const record = (from, reason) => {
        state.events[a.alertId].push({ eventId: state.eventId(), seq: state.events[a.alertId].length + 1, fromState: from, toState: a.lifecycleState, actorType: 'USER', actorId: 'fixture-operator', reason, detail: {}, occurredAt: new Date().toISOString() });
      };
      if (tail === '/mute' && method === 'DELETE') {
        const from = a.lifecycleState;
        a.overlayFlags = a.overlayFlags.filter((f) => f !== 'MUTED');
        a.version += 1;
        record(from, url.searchParams.get('reason') || 'Unmuted');
        return withTag(a, 200, `"${a.version}"`);
      }
      const action = m[3];
      if (!action || method !== 'POST') return notFound();
      if (mode === 'opsdeny' && action === 'close') return notFound();
      if (mode === 'opsdeny' && action === 'assign') return err('SCOPE_NOT_AUTHORIZED', 403);
      if (mode === 'opsstale' && action === 'acknowledge' && !state.staleDone) {
        state.staleDone = true;
        a.lifecycleState = 'ASSIGNED'; a.assigneeRef = 'other-operator (fixture)'; a.version += 1;
        record('NEW', 'Assigned to other-operator (fixture)');
      }
      if (mode === 'opsclosed' && action === 'resolve' && a.lifecycleState !== 'CLOSED') {
        const from = a.lifecycleState; a.lifecycleState = 'CLOSED'; a.version += 1; record(from, 'Closed elsewhere (fixture)');
      }
      const expected = versionOf(ifMatchOf(init)) ?? 1;
      if (a.version !== expected) return err('STALE_VERSION', 409);
      if (a.lifecycleState === 'CLOSED') return err('ALERT_CLOSED', 409);
      const from = a.lifecycleState;
      switch (action) {
        case 'acknowledge':
          if (mode === 'opsnoop' || ['ACKNOWLEDGED', 'INVESTIGATING', 'MONITORING_RECOVERY', 'RESOLVED'].includes(a.lifecycleState)) return withTag(a, 200, `"${a.version}"`);
          a.lifecycleState = 'ACKNOWLEDGED'; a.version += 1; record(from, body && body.note ? body.note : 'Acknowledged by operator');
          break;
        case 'assign':
          if (!body.assigneeRef || !body.assigneeRef.trim()) return err('VALIDATION_FAILED', 400);
          a.assigneeRef = body.assigneeRef.trim(); if (a.lifecycleState === 'NEW') a.lifecycleState = 'ASSIGNED'; a.version += 1;
          record(from, body.reason || 'Assigned to ' + a.assigneeRef);
          break;
        case 'note':
          a.version += 1; record(from, body.note);
          break;
        case 'resolve':
        case 'close':
          if (!body.reason || !body.reason.trim()) return err('VALIDATION_FAILED', 400);
          if (a.lifecycleState === (action === 'resolve' ? 'RESOLVED' : 'CLOSED')) return withTag(a, 200, `"${a.version}"`);
          a.lifecycleState = action === 'resolve' ? 'RESOLVED' : 'CLOSED'; a.version += 1; record(from, body.reason);
          break;
        case 'mute':
          if (!body.until || Date.parse(body.until) <= Date.now() || !body.reason) return err('VALIDATION_FAILED', 400);
          if (!a.overlayFlags.includes('MUTED')) a.overlayFlags = [...a.overlayFlags, 'MUTED'];
          a.version += 1; record(from, 'Muted until ' + body.until + ': ' + body.reason);
          break;
      }
      state.rev += 1;
      return withTag(a, 200, `"${a.version}"`);
    }

    if (p === TR + '/maintenance-windows' && method === 'GET') {
      const st = url.searchParams.get('state');
      return json(state.windows.filter((w) => !st || w.state === st));
    }
    if (p === TR + '/maintenance-windows' && method === 'POST') {
      if (mode === 'opsdeny') return notFound();
      if (!body.reason || Date.parse(body.endsAt) <= Date.parse(body.startsAt)) return err('VALIDATION_FAILED', 400);
      const now = Date.now();
      const st = now >= Date.parse(body.startsAt) && now < Date.parse(body.endsAt) ? 'ACTIVE' : now >= Date.parse(body.endsAt) ? 'ENDED' : 'SCHEDULED';
      const w = { windowId: '018f0e0a-0000-7000-8000-00000000091' + (state.created++), tenantId: T, scope: body.scope, timezone: body.timezone || 'UTC', startsAt: new Date(body.startsAt).toISOString(), endsAt: new Date(body.endsAt).toISOString(), effect: body.effect, state: st, reason: body.reason, ticketRef: body.ticketRef ?? null, version: 1 };
      state.windows.unshift(w);
      return withTag(w, 201, '"1"');
    }
    if (p === TR + '/maintenance-windows:preview' && method === 'POST') {
      const kind = body && body.scope ? body.scope.scopeKind : 'TENANT';
      const scopeId = body && body.scope ? body.scope.scopeId : null;
      return json({
        affectedCount: kind === 'TENANT'
          ? 3
          : kind === 'ENTITY' && E.includes(scopeId)
            ? 1
            : kind === 'SITE' && scopeId === '018f0e0a-0000-7000-8000-0000000000c8'
              ? 1
              : 0,
      });
    }
    const mw = /\/maintenance-windows\/([0-9a-f-]{36}):(cancel|end-early)$/.exec(p);
    if (mw && method === 'POST') {
      const w = state.windows.find((x) => x.windowId === mw[1]);
      if (!w) return err('MAINTENANCE_WINDOW_NOT_FOUND', 404);
      if (w.version !== (versionOf(ifMatchOf(init)) ?? 1)) return err('STALE_VERSION', 409);
      w.state = mw[2] === 'cancel' ? 'CANCELLED' : 'ENDED'; w.version += 1;
      return json(w);
    }

    if (p === TR + '/suppression-rules' && method === 'GET') {
      if (mode === 'opsdeny') return notFound();
      return json(state.rules);
    }
    if (p === TR + '/suppression-rules' && method === 'POST') {
      const r = { ruleId: '018f0e0a-0000-7000-8000-00000000081' + (state.created++), tenantId: T, name: body.name, type: body.type, scope: body.scope, definition: body.definition, enabled: body.enabled !== false, version: 1, createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() };
      state.rules.unshift(r);
      return withTag(r, 201, '"1"');
    }
    const sr = /\/suppression-rules\/([0-9a-f-]{36}):(enable|disable)$/.exec(p);
    if (sr && method === 'POST') {
      const r = state.rules.find((x) => x.ruleId === sr[1]);
      if (!r) return err('SUPPRESSION_RULE_NOT_FOUND', 404);
      if (r.version !== (versionOf(ifMatchOf(init)) ?? r.version)) return err('STALE_VERSION', 409);
      r.enabled = sr[2] === 'enable'; r.version += 1; r.updatedAt = new Date().toISOString();
      return withTag(r, 200, `"${r.version}"`);
    }
    return notFound();
  });
})();
