// CONTROLLED FIXTURE for reporting browser tests only. Not live product data.
// Shapes mirror ReportDtos (ag-oi/02bc1bd5): definitions page = PageResult, obligations/runs = bare arrays.
// Modes: reports404 (every report route 404), expired (artifact 410), badsum (X-Content-SHA256 mismatch),
// stale (PATCH/transition 409 STALE_VERSION), queued (run QUEUED -> RUNNING -> SUCCEEDED), stuck (run stays RUNNING).
(function () {
  const D1 = '018f0e0a-0000-7000-8000-0000000000d1';
  const D2 = '018f0e0a-0000-7000-8000-0000000000d2';
  const O1 = '018f0e0a-0000-7000-8000-0000000000f1';
  const R1 = '018f0e0a-0000-7000-8000-000000000101';
  const NEW_RUN = '018f0e0a-0000-7000-8000-000000000199';
  const NEW_DEF = '018f0e0a-0000-7000-8000-0000000000d9';
  const NEW_OB = '018f0e0a-0000-7000-8000-0000000000f9';
  const PDF = new TextEncoder().encode('%PDF-1.4\n% AmrudAi fixture report (fixture)\n%%EOF\n');
  const CSV = new TextEncoder().encode('section,item,scope,value,status,quality_or_coverage,detail\r\nAVAILABILITY,Evaluated Entity Availability,fixture,UNEVALUATED,UNEVALUATED,measured=0/3,(fixture)\r\n');
  const hex = async (bytes) => [...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))].map((b) => b.toString(16).padStart(2, '0')).join('');
  const log = (globalThis.__reportingCalls = { patch: [], post: [], transitions: [], cancels: [], artifact: 0, runGets: 0 });
  let state = null;

  const init = (T, now) => {
    const def = (id, name, type, format, version) => ({
      reportDefId: id, tenantId: T, name, type, scope: {}, periodSpec: {}, format, brandingRef: null,
      currentVersionNo: version, version, createdAt: now, updatedAt: now,
    });
    state = {
      defs: [def(D1, 'Weekly availability (fixture)', 'AVAILABILITY', 'PDF', 2), def(D2, 'Response times (fixture)', 'RESPONSE_RESOLUTION', 'CSV', 1)],
      obligations: [{
        obligationId: O1, tenantId: T, reportDefId: D1, rrule: 'FREQ=WEEKLY;BYDAY=MO;BYHOUR=7', timezone: 'UTC',
        recipients: [], delivery: 'ARTIFACT_ONLY', state: 'ACTIVE', ownerPrincipal: 'fixture-operator', version: 1, createdAt: now, updatedAt: now,
      }],
      runs: [{
        runId: R1, tenantId: T, reportDefId: D1, definitionVersionNo: 2, obligationId: null, plannedAt: null, requestedBy: 'fixture-operator',
        state: 'PARTIAL', failureCode: 'PARTIAL_EVIDENCE_COVERAGE', version: 1, createdAt: now, updatedAt: now,
        quality: {
          reportType: 'AVAILABILITY', periodFrom: '2026-11-30T08:00:00Z', periodTo: now, evaluatedAt: now,
          healthCoverage: 'NONE', healthQualityReason: 'ALERT_EVIDENCE_UNAVAILABLE', healthFreshness: 'MISSING',
          availabilityMeasuredEntities: 0, availabilityUnevaluatedEntities: 3,
        },
      }],
      artifacts: {},
      pollCount: 0,
    };
    state.artifacts[R1] = { format: 'PDF', bytes: PDF };
  };

  const etag = (v) => ({ etag: `"${v}"` });
  const reply = (ctx, body, status, headers = {}) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } });
  const err = (ctx, status, code) => reply(ctx, { code, message: code, correlationId: 'fixture-corr', timestamp: ctx.now }, status);
  const artifactSummary = async (runId) => {
    const a = state.artifacts[runId];
    if (!a) return null;
    return { artifactId: '018f0e0a-0000-7000-8000-0000000001a' + runId.slice(-1), format: a.format, sha256: await hex(a.bytes), sizeBytes: a.bytes.byteLength, state: 'AVAILABLE', expiresAt: '2026-12-14T08:00:00Z' };
  };
  const withArtifact = async (run) => ({ ...run, artifact: await artifactSummary(run.runId) });

  (globalThis.__fixtureExtraRoutes ||= []).push(async (url, initReq, ctx) => {
    const p = url.pathname;
    const root = `/api/v1/tenants/${ctx.T}`;
    if (!p.startsWith(`${root}/report-`)) return null;
    if (!state) init(ctx.T, ctx.now);
    if (ctx.mode === 'reports404') return err(ctx, 404, 'RESOURCE_NOT_FOUND');
    const method = (initReq?.method || 'GET').toUpperCase();
    const body = initReq?.body ? JSON.parse(initReq.body) : null;
    const ifMatch = initReq?.headers?.['If-Match'] ?? null;
    const rest = p.slice(root.length);

    if (rest === '/report-definitions' && method === 'GET') {
      const limit = Number(url.searchParams.get('limit'));
      const page = Number(url.searchParams.get('page'));
      return reply(ctx, { items: state.defs, page, limit, total: state.defs.length, hasMore: false }, 200);
    }
    if (rest === '/report-definitions' && method === 'POST') {
      log.post.push({ path: rest, body });
      if (!['PDF', 'CSV'].includes(body.format)) return err(ctx, 400, 'UNSUPPORTED_FORMAT');
      const def = { reportDefId: NEW_DEF, tenantId: ctx.T, name: body.name, type: body.type, scope: body.scope || {}, periodSpec: {}, format: body.format, brandingRef: null, currentVersionNo: 1, version: 1, createdAt: ctx.now, updatedAt: ctx.now };
      state.defs.push(def);
      return reply(ctx, def, 201, etag(1));
    }
    const defMatch = /^\/report-definitions\/([0-9a-f-]{36})$/.exec(rest);
    if (defMatch && method === 'PATCH') {
      log.patch.push({ path: rest, ifMatch, body });
      const def = state.defs.find((d) => d.reportDefId === defMatch[1]);
      if (!def) return err(ctx, 404, 'REPORT_NOT_FOUND');
      if (ctx.mode === 'stale' || ifMatch !== `"${def.version}"`) {
        def.version += 1;
        def.name = def.name.replace(' (fixture)', ' (changed elsewhere, fixture)');
        return err(ctx, 409, 'STALE_VERSION');
      }
      Object.assign(def, body.name ? { name: body.name } : {}, body.format ? { format: body.format } : {}, body.scope ? { scope: body.scope } : {});
      def.version += 1;
      def.currentVersionNo += 1;
      return reply(ctx, def, 200, etag(def.version));
    }

    if (rest === '/report-obligations' && method === 'GET') return reply(ctx, state.obligations, 200);
    if (rest === '/report-obligations' && method === 'POST') {
      log.post.push({ path: rest, body });
      const ob = { obligationId: NEW_OB, tenantId: ctx.T, reportDefId: body.reportDefId, rrule: body.rrule, timezone: body.timezone, recipients: body.recipients, delivery: body.delivery, state: 'ACTIVE', ownerPrincipal: 'fixture-operator', version: 1, createdAt: ctx.now, updatedAt: ctx.now };
      state.obligations.push(ob);
      return reply(ctx, ob, 201, etag(1));
    }
    const obMatch = /^\/report-obligations\/([0-9a-f-]{36})(?::(pause|resume|cancel))?$/.exec(rest);
    if (obMatch) {
      const ob = state.obligations.find((o) => o.obligationId === obMatch[1]);
      if (!ob) return err(ctx, 404, 'OBLIGATION_NOT_FOUND');
      if (method === 'POST' && obMatch[2]) log.transitions.push({ action: obMatch[2], ifMatch });
      if (method === 'PATCH') log.patch.push({ path: rest, ifMatch, body });
      if (ctx.mode === 'stale' || ifMatch !== `"${ob.version}"`) {
        ob.version += 1;
        return err(ctx, 409, 'STALE_VERSION');
      }
      if (method === 'POST' && obMatch[2]) {
        if (ob.state === 'CANCELLED') return err(ctx, 409, 'INVALID_TRANSITION');
        ob.state = { pause: 'PAUSED', resume: 'ACTIVE', cancel: 'CANCELLED' }[obMatch[2]];
      } else if (method === 'PATCH') {
        if (body.rrule) ob.rrule = body.rrule;
        if (body.timezone) ob.timezone = body.timezone;
      }
      ob.version += 1;
      return reply(ctx, ob, 200, etag(ob.version));
    }

    if (rest === '/report-runs' && method === 'GET') return reply(ctx, state.runs, 200);
    if (rest === '/report-runs' && method === 'POST') {
      log.post.push({ path: rest, body });
      const def = state.defs.find((d) => d.reportDefId === body.definitionId);
      if (!def) return err(ctx, 404, 'REPORT_NOT_FOUND');
      const pending = ctx.mode === 'queued' || ctx.mode === 'stuck';
      const run = {
        runId: NEW_RUN, tenantId: ctx.T, reportDefId: def.reportDefId, definitionVersionNo: def.currentVersionNo, obligationId: null, plannedAt: null,
        requestedBy: 'fixture-operator', state: pending ? 'QUEUED' : 'SUCCEEDED', failureCode: null, version: 1, createdAt: ctx.now, updatedAt: ctx.now,
        quality: {
          reportType: def.type, periodFrom: body.from ?? '2026-11-30T08:00:00Z', periodTo: body.to ?? ctx.now, evaluatedAt: ctx.now,
          mttaSampleCount: 0, alertMttrSampleCount: 2, incidentMttrSampleCount: 0, responseMethodology: 'OBSERVED_TIMESTAMP_DELTAS_ONLY',
        },
      };
      state.runs.unshift(run);
      if (!pending) state.artifacts[NEW_RUN] = { format: def.format, bytes: def.format === 'CSV' ? CSV : PDF };
      return reply(ctx, await withArtifact(run), 202, etag(1));
    }
    const revokeMatch = /^\/report-runs\/([0-9a-f-]{36})\/artifact:revoke$/.exec(rest);
    if (revokeMatch && method === 'POST') {
      log.post.push({ path: rest });
      const run = state.runs.find((r) => r.runId === revokeMatch[1]);
      if (!run) return err(ctx, 404, 'REPORT_NOT_FOUND');
      const a = state.artifacts[run.runId];
      if (!a) return err(ctx, 404, 'REPORT_NOT_FOUND');
      delete state.artifacts[run.runId];
      run.version += 1;
      return reply(ctx, { revoked: true, runId: run.runId }, 200, etag(run.version));
    }
    const runMatch = /^\/report-runs\/([0-9a-f-]{36})(:cancel|\/artifact)?$/.exec(rest);
    if (runMatch) {
      const run = state.runs.find((r) => r.runId === runMatch[1]);
      if (!run) return err(ctx, 404, 'REPORT_NOT_FOUND');
      if (runMatch[2] === '/artifact') {
        log.artifact += 1;
        if (ctx.mode === 'expired') return err(ctx, 410, 'ARTIFACT_EXPIRED');
        const a = state.artifacts[run.runId];
        if (!a) return err(ctx, 410, 'ARTIFACT_EXPIRED');
        const sum = ctx.mode === 'badsum' ? '0'.repeat(64) : await hex(a.bytes);
        const csv = a.format === 'CSV';
        return new Response(a.bytes, {
          status: 200,
          headers: {
            'content-type': csv ? 'text/csv; charset=utf-8' : 'application/pdf',
            'cache-control': 'no-store',
            'content-disposition': `attachment; filename="amrudai-report-${run.runId}.${csv ? 'csv' : 'pdf'}"`,
            'x-content-sha256': sum,
          },
        });
      }
      if (runMatch[2] === ':cancel') {
        log.cancels.push({ ifMatch, body });
        if (ifMatch !== `"${run.version}"`) return err(ctx, 409, 'STALE_VERSION');
        if (!['QUEUED', 'RUNNING'].includes(run.state)) return err(ctx, 409, 'INVALID_TRANSITION');
        run.state = 'CANCELLED';
        run.failureCode = 'CANCELLED_BY_OPERATOR';
        run.version += 1;
        return reply(ctx, run, 202, etag(run.version));
      }
      log.runGets += 1;
      if (run.runId === NEW_RUN && ctx.mode === 'queued') {
        state.pollCount += 1;
        if (state.pollCount === 1) run.state = 'RUNNING';
        if (state.pollCount >= 2 && run.state !== 'CANCELLED') {
          run.state = 'SUCCEEDED';
          state.artifacts[NEW_RUN] = { format: 'PDF', bytes: PDF };
        }
        run.version += 1;
      }
      if (run.runId === NEW_RUN && ctx.mode === 'stuck' && run.state === 'QUEUED') {
        run.state = 'RUNNING';
        run.version += 1;
      }
      return reply(ctx, await withArtifact(run), 200, etag(run.version));
    }
    return err(ctx, 404, 'RESOURCE_NOT_FOUND');
  });
})();
