// CONTROLLED FIXTURE for operational-intelligence status/run (AG 1c33f20d).
// Modes via ctx.mode: oi404 (status 404), oilease (lease held → run 409).
(function () {
  let status = null;
  const log = (globalThis.__oiCalls = { statusGets: 0, runs: [] });

  const idle = (T, now) => ({
    tenantId: T,
    lastStatus: 'IDLE',
    lastRunAt: '',
    lastTelemetryAt: '',
    lastErrorCode: '',
    policiesEvaluated: 0,
    alertsTouched: 0,
    incidentsTouched: 0,
    rcaEvaluated: 0,
    reportsExecuted: 0,
    leaseActive: false,
    pendingTelemetryTriggers: 0,
  });

  (globalThis.__fixtureExtraRoutes ||= []).push(async (url, initReq, ctx) => {
    const p = url.pathname;
    const root = `/api/v1/tenants/${ctx.T}`;
    if (!p.startsWith(`${root}/operational-intelligence`)) return null;
    if (!status) status = idle(ctx.T, ctx.now);
    if (ctx.mode === 'oi404') {
      return new Response(JSON.stringify({ code: 'RESOURCE_NOT_FOUND', message: 'RESOURCE_NOT_FOUND', correlationId: 'fixture-corr', timestamp: ctx.now }), {
        status: 404,
        headers: { 'content-type': 'application/json' },
      });
    }
    const method = (initReq?.method || 'GET').toUpperCase();
    if (p === `${root}/operational-intelligence/status` && method === 'GET') {
      log.statusGets += 1;
      if (ctx.mode === 'oilease') status = { ...status, leaseActive: true, lastStatus: 'RUNNING' };
      return new Response(JSON.stringify(status), { status: 200, headers: { 'content-type': 'application/json' } });
    }
    if (p.startsWith(`${root}/operational-intelligence:run`) && method === 'POST') {
      const bypass = url.searchParams.get('bypassCadence') !== 'false';
      log.runs.push({ bypass, path: p });
      if (ctx.mode === 'oilease' || status.leaseActive) {
        return new Response(JSON.stringify({ code: 'STALE_VERSION', message: 'Operational intelligence evaluation lease is currently held', correlationId: 'fixture-corr', timestamp: ctx.now }), {
          status: 409,
          headers: { 'content-type': 'application/json' },
        });
      }
      const cycleStatus = ctx.mode === 'oipartial' ? 'PARTIAL' : 'SUCCEEDED';
      const result = {
        tenantId: ctx.T,
        status: cycleStatus,
        policiesEvaluated: 2,
        alertsTouched: 1,
        incidentsTouched: 1,
        rcaEvaluated: 1,
        reportsExecuted: 0,
        completedAt: ctx.now,
      };
      status = {
        ...status,
        lastStatus: cycleStatus,
        lastRunAt: ctx.now,
        lastErrorCode: '',
        policiesEvaluated: result.policiesEvaluated,
        alertsTouched: result.alertsTouched,
        incidentsTouched: result.incidentsTouched,
        rcaEvaluated: result.rcaEvaluated,
        reportsExecuted: result.reportsExecuted,
        leaseActive: false,
      };
      return new Response(JSON.stringify(result), { status: 200, headers: { 'content-type': 'application/json' } });
    }
    return new Response(JSON.stringify({ code: 'RESOURCE_NOT_FOUND', message: 'RESOURCE_NOT_FOUND', correlationId: 'fixture-corr', timestamp: ctx.now }), {
      status: 404,
      headers: { 'content-type': 'application/json' },
    });
  });
})();
