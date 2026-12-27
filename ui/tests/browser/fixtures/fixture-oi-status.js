// CONTROLLED FIXTURE for operational-intelligence status/run/value-summary (AG 1c33f20d + OI value).
// Modes via ctx.mode: oi404 (all OI 404), oilease (lease held → run 409),
// oivalueempty / oivalueone / oivaluefull for cohort rendering beside means.
(function () {
  let status = null;
  const log = (globalThis.__oiCalls = { statusGets: 0, valueGets: 0, runs: [] });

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

  const dist = (sampleCount, eligiblePopulationCount, meanSeconds) => ({
    sampleCount,
    eligiblePopulationCount,
    meanSeconds: sampleCount === 0 ? null : meanSeconds,
    p50Seconds: sampleCount === 0 ? null : meanSeconds,
    p75Seconds: sampleCount === 0 ? null : meanSeconds,
    p90Seconds: sampleCount === 0 ? null : meanSeconds,
  });

  const valueSummary = (T, mode) => {
    let alertMtta = dist(3, 10, 120);
    let state = 'PARTIAL';
    let truncated = true;
    let truncationReasons = ['cohort_incomplete'];
    if (mode === 'oivalueempty') {
      alertMtta = dist(0, 10, null);
    } else if (mode === 'oivalueone') {
      alertMtta = dist(1, 10, 90);
    } else if (mode === 'oivaluefull') {
      alertMtta = dist(5, 5, 60);
      state = 'COMPLETE';
      truncated = false;
      truncationReasons = [];
    }
    const shared = alertMtta;
    return {
      tenantId: T,
      state,
      truncated,
      truncationReasons,
      methodology: 'fixture-cohort-v1',
      value: {
        rawSignalOccurrences: 40,
        qualifiedAlertCount: 8,
        correlatedIncidentCount: 2,
        expectedStateAlertCount: 1,
        signalToAlertCompression: '5:1',
        alertToIncidentCompression: '4:1',
        alertMtta: shared,
        alertMttr: shared,
        incidentMtta: shared,
        incidentMttr: shared,
        timeToRootCandidate: shared,
        reopenedIncidentCount: 0,
        reopenRate: '0',
        rcaConcludedCount: 1,
        rcaInconclusiveCount: 1,
        rcaFeedbackAcceptedCount: 0,
        rcaFeedbackRejectedCount: 0,
        rcaFeedbackPartialCount: 0,
      },
    };
  };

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
    if (p === `${root}/operational-intelligence/value-summary` && method === 'GET') {
      log.valueGets += 1;
      return new Response(JSON.stringify(valueSummary(ctx.T, ctx.mode)), {
        status: 200,
        headers: { 'content-type': 'application/json', 'cache-control': 'no-store' },
      });
    }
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
