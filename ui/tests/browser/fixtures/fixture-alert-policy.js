// CONTROLLED FIXTURE for alert policy browser tests only. Not live product data.
// Shapes follow AlertPolicyDtos at ag-oi/02bc1bd5 and lifecycle rules of AlertPolicyService.advanceLifecycle.
// Modes: policy404 (routes absent -> concealed 404), policystale (writes -> 409 STALE_VERSION),
// policyinvalid (create/version -> 400 VALIDATION_FAILED fieldErrors), policyevidence (advance -> 400 EVIDENCE_REQUIRED),
// policyvalidatefail (validate -> 400 VALIDATION_FAILED fieldErrors),
// policydefless (GET /versions list omits definition bodies; GET /versions/{n} still returns them).
(function () {
  const P = (n) => '018f0e0a-0000-7000-8000-0000000003' + String(n).padStart(2, '0');
  const policies = [];
  const versions = {};
  const log = (globalThis.__alertPolicyCalls = { creates: [], versions: [], advances: [], validates: [], evaluates: [] });
  let seeded = false;
  const def = (inputRef, extra = {}) => ({
    schema_version: '1.0',
    subject_selector: { scope_kind: 'TENANT', scope_id: null, metric_ref: inputRef, monitor_ref: null, include_descendants: false },
    evidence_class: 'INTERFACE_PERFORMANCE',
    root_condition: { expr_id: 'condition', kind: 'STATIC', input_ref: inputRef, fire: { operator: 'GT', threshold: 85, unit: 'percent' } },
    recovery_condition: null,
    severity_mapping: { on_true: 'MAJOR', on_false: 'CLEAR', on_unknown: 'PRESERVE_ACTIVE' },
    evaluation_cadence: { mode: 'FIXED_INTERVAL', interval_seconds: 60, max_staleness_seconds: 300 },
    evidence_contract_ref: 'contract-interface-utilisation-v1',
    metadata: null,
    ...extra,
  });
  const seed = (T, now) => {
    if (seeded) return;
    seeded = true;
    const add = (n, name, state, vers) => {
      const id = P(n);
      policies.push({ policyId: id, tenantId: T, name, evidenceClass: vers[vers.length - 1].definition.evidence_class, scope: {}, lifecycleState: state, currentVersionNo: vers.length, version: vers.length + 2, createdAt: now, updatedAt: now });
      versions[id] = vers.map((v, i) => ({ policyId: id, versionNo: i + 1, evidenceContractRef: v.definition.evidence_contract_ref, backtestRef: null, shadowRef: null, activatedAt: null, activatedBy: null, createdAt: now, ...v }));
    };
    add(1, 'Core uplink utilisation (fixture)', 'DRAFT', [{ definition: def('if.utilisation'), stateAtCreation: 'DRAFT' }]);
    add(2, 'Branch WAN latency (fixture)', 'SHADOW', [{ definition: def('wan.latency_ms', { root_condition: { expr_id: 'hold', kind: 'DURATION', duration_seconds: 300, unknown_behavior: 'PAUSE', unknown_grace_seconds: 60, child: { expr_id: 'condition', kind: 'STATIC', input_ref: 'wan.latency_ms', fire: { operator: 'GT', threshold: 150, unit: 'ms' } } } }), stateAtCreation: 'DRAFT', backtestRef: 'backtest://run/2026-11-30 (fixture)', shadowRef: 'shadow://run/2026-12-05 (fixture)' }]);
    add(3, 'Interface error rate (fixture)', 'ACTIVE', [
      { definition: def('if.errors', { root_condition: { expr_id: 'hold', kind: 'DURATION', duration_seconds: 120, unknown_behavior: 'PAUSE', unknown_grace_seconds: 30, child: { expr_id: 'condition', kind: 'STATIC', input_ref: 'if.errors', fire: { operator: 'GT', threshold: 85, unit: 'percent' } } } }), stateAtCreation: 'DRAFT', backtestRef: 'backtest://run/a (fixture)', shadowRef: 'shadow://run/a (fixture)', activatedAt: '2026-12-01T09:00:00Z', activatedBy: 'fixture-admin' },
    ]);
    add(4, 'Syslog silence (fixture)', 'SHADOW', [
      { definition: def('syslog.rate'), stateAtCreation: 'DRAFT', backtestRef: 'backtest://run/b (fixture)', shadowRef: 'shadow://run/b (fixture)' },
      { definition: def('syslog.rate', { root_condition: { expr_id: 'condition', kind: 'MISSING', input_ref: 'syslog.rate', expected_cadence_seconds: 60, freshness_deadline_seconds: 600 } }), stateAtCreation: 'SHADOW' },
    ]);
    add(5, 'Legacy CPU rule (fixture)', 'RETIRED', [{ definition: def('cpu.utilisation'), stateAtCreation: 'DRAFT' }]);
  };
  const header = (init, name) => (init && init.headers ? init.headers[name] ?? null : null);
  const withEtag = (body, status, json) => {
    const r = json(body, status);
    r.headers.set('etag', `"${body.version}"`);
    return r;
  };
  const required = (d) => {
    const e = {};
    if (!d || typeof d !== 'object') return { definition: 'REQUIRED' };
    if (d.schema_version !== '1.0') e.schema_version = "schema_version must be '1.0'";
    if (!d.evidence_class) e.evidence_class = 'evidence_class is required';
    if (!d.evidence_contract_ref) e.evidence_contract_ref = 'evidence_contract_ref is required';
    if (!d.root_condition) e.root_condition = 'root_condition is required';
    return e;
  };

  (globalThis.__fixtureExtraRoutes ||= []).push((url, init, ctx) => {
    const { T, json, mode, now } = ctx;
    const root = `/api/v1/tenants/${T}/alert-policies`;
    const p = url.pathname;
    if (mode === 'policy404' || !p.startsWith(root)) return null;
    seed(T, now);
    const method = (init && init.method) || 'GET';
    const body = init && init.body ? JSON.parse(init.body) : null;

    if (p === root && method === 'GET') {
      const lifecycle = url.searchParams.get('lifecycle');
      const limit = Number(url.searchParams.get('limit'));
      const page = Number(url.searchParams.get('page'));
      const all = policies.filter((x) => !lifecycle || x.lifecycleState === lifecycle);
      const items = all.slice((page - 1) * limit, page * limit);
      // AlertPolicyController reports total = items.size() (page-local), hasMore = items.size() == limit.
      return json({ items, page, limit, total: items.length, hasMore: items.length === limit });
    }
    if (p === root && method === 'POST') {
      log.creates.push({ body, ifMatch: header(init, 'If-Match') });
      if (mode === 'policyinvalid') {
        return json({ code: 'VALIDATION_FAILED', message: 'Alert policy definition is invalid', correlationId: 'fixture-corr-invalid', fieldErrors: { 'subject_selector.scope_kind': 'unsupported scope_kind', 'root_condition.fire.threshold': 'finite threshold is required', evidence_contract_ref: 'evidence_contract_ref is required' } }, 400);
      }
      const errors = required(body.definition);
      if (Object.keys(errors).length) return json({ code: 'VALIDATION_FAILED', correlationId: 'fixture-corr', fieldErrors: errors }, 400);
      const id = P(10 + policies.length);
      const created = { policyId: id, tenantId: T, name: body.name.trim(), evidenceClass: body.definition.evidence_class, scope: body.scope || {}, lifecycleState: 'DRAFT', currentVersionNo: 1, version: 1, createdAt: now, updatedAt: now };
      policies.unshift(created);
      versions[id] = [{ policyId: id, versionNo: 1, definition: body.definition, evidenceContractRef: body.definition.evidence_contract_ref, stateAtCreation: 'DRAFT', backtestRef: null, shadowRef: null, activatedAt: null, activatedBy: null, createdAt: now }];
      return withEtag(created, 201, json);
    }
    const m = /^\/api\/v1\/tenants\/[^/]+\/alert-policies\/([0-9a-f-]{36})(.*)$/.exec(p);
    if (!m) return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
    const policy = policies.find((x) => x.policyId === m[1]);
    if (!policy) return json({ code: 'POLICY_NOT_FOUND', correlationId: 'fixture-corr' }, 404);
    const rest = m[2];
    const vers = versions[policy.policyId];
    const expected = (b) => {
      const im = header(init, 'If-Match');
      return im ? Number(im.replace(/"/g, '')) : b.expectedVersion;
    };
    if (rest === '' && method === 'GET') return withEtag(policy, 200, json);
    if (rest === '/versions' && method === 'GET') {
      const list = [...vers].reverse();
      if (mode === 'policydefless') return json(list.map((v) => ({ ...v, definition: null })));
      return json(list);
    }
    const vm = /^\/versions\/([0-9]+)(:validate)?$/.exec(rest);
    if (vm) {
      const v = vers.find((x) => x.versionNo === Number(vm[1]));
      if (!v) return json({ code: 'VERSION_NOT_FOUND' }, 404);
      if (!vm[2] && method === 'GET') return json(v);
      if (vm[2] && method === 'POST') {
        log.validates.push({ versionNo: v.versionNo });
        if (mode === 'policyvalidatefail') return json({ code: 'VALIDATION_FAILED', correlationId: 'fixture-corr-validate', fieldErrors: { 'root_condition.fire.operator': 'unsupported comparison operator', 'evaluation_cadence.max_staleness_seconds': 'max_staleness_seconds must be > 0' } }, 400);
        return json({ ok: true, policyId: policy.policyId, versionNo: v.versionNo });
      }
    }
    if (rest === '/versions' && method === 'POST') {
      log.versions.push({ body, ifMatch: header(init, 'If-Match') });
      if (mode === 'policystale' || expected(body) !== policy.version) return json({ code: 'STALE_VERSION', correlationId: 'fixture-corr-stale' }, 409);
      if (mode === 'policyinvalid') return json({ code: 'VALIDATION_FAILED', correlationId: 'fixture-corr', fieldErrors: { 'root_condition.input_ref': 'input_ref is required' } }, 400);
      const v = { policyId: policy.policyId, versionNo: vers.length + 1, definition: body.definition, evidenceContractRef: body.definition.evidence_contract_ref, stateAtCreation: policy.lifecycleState, backtestRef: null, shadowRef: null, activatedAt: null, activatedBy: null, createdAt: now };
      vers.push(v);
      Object.assign(policy, { currentVersionNo: v.versionNo, version: policy.version + 1 });
      return json(v, 201);
    }
    if (rest === ':advance' && method === 'POST') {
      log.advances.push({ body, ifMatch: header(init, 'If-Match') });
      if (mode === 'policystale' || expected(body) !== policy.version) return json({ code: 'STALE_VERSION', correlationId: 'fixture-corr-stale' }, 409);
      if (mode === 'policyevidence') return json({ code: 'EVIDENCE_REQUIRED', message: 'Both backtest_ref and shadow_ref are required before ACTIVE activation', correlationId: 'fixture-corr-evidence' }, 400);
      const v = vers.find((x) => x.versionNo === body.versionNo);
      if (!v) return json({ code: 'VERSION_NOT_FOUND' }, 404);
      const cur = policy.lifecycleState;
      const ev = body.evidenceRef && body.evidenceRef.trim();
      const to = body.toState;
      if (to === 'BACKTEST') {
        if (cur !== 'DRAFT' && cur !== 'BACKTEST') return json({ code: 'INVALID_TRANSITION' }, 409);
        if (!ev) return json({ code: 'EVIDENCE_REQUIRED' }, 400);
        v.backtestRef = ev;
      } else if (to === 'SHADOW') {
        if (cur !== 'BACKTEST' && cur !== 'SHADOW') return json({ code: 'INVALID_TRANSITION' }, 409);
        if (!v.backtestRef || !ev) return json({ code: 'EVIDENCE_REQUIRED' }, 400);
        v.shadowRef = ev;
      } else if (to === 'ACTIVE') {
        if ((cur !== 'SHADOW' && cur !== 'ACTIVE') || !v.backtestRef || !v.shadowRef) return json({ code: 'EVIDENCE_REQUIRED' }, 400);
        v.activatedAt = '2026-12-07T08:30:00Z';
        v.activatedBy = 'fixture-admin';
      } else if (to === 'RETIRED') {
        if (cur === 'RETIRED') return withEtag(policy, 200, json);
      } else return json({ code: 'VALIDATION_FAILED' }, 400);
      Object.assign(policy, { lifecycleState: to, currentVersionNo: body.versionNo, version: policy.version + 1, updatedAt: '2026-12-07T08:30:00Z' });
      return withEtag(policy, 200, json);
    }
    if (rest === ':evaluate' && method === 'POST') {
      log.evaluates.push({ hasBody: Boolean(init && init.body) });
      if (policy.lifecycleState !== 'ACTIVE') return json({ code: 'INVALID_TRANSITION' }, 409);
      return json({ policyId: policy.policyId, versionNo: policy.currentVersionNo, evaluatedEntities: 3, alertsCreated: 1, alertsUpdated: 0, alertsResolved: 0, alertIds: ['018f0e0a-0000-7000-8000-0000000004a1'] });
    }
    return json({ code: 'RESOURCE_NOT_FOUND' }, 404);
  });
})();
