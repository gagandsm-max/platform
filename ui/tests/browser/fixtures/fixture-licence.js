// CONTROLLED FIXTURE for Usage & Licensing browser tests. Not live entitlement data.
// Mirrors LicenceView / 64-hex If-Match contract used by licence-client.ts.
// Modes: default | licdeny (GET 403) | licstale (first POST STALE_VERSION after concurrent bump).
(function () {
  const mode = new URLSearchParams(location.search).get('mode') || 'fixture';
  const V0 = 'a'.repeat(64);
  const V1 = 'b'.repeat(64);
  const V2 = 'c'.repeat(64);
  const view = (overrides = {}) => ({
    tenantId: null,
    state: 'LICENCE_MISSING',
    version: V0,
    expiryAt: null,
    graceUntil: null,
    withinActivationValidity: false,
    withinPollingValidity: false,
    meters: [],
    unreconciledEntities: 2,
    authorityCode: 'LICENCE_MISSING',
    ...overrides,
  });
  let current = null;
  let staleArmed = mode === 'licstale';
  const calls = (globalThis.__licenceCalls = { gets: 0, posts: 0, lastIfMatch: null });

  (globalThis.__fixtureExtraRoutes ||= []).push((url, init, ctx) => {
    const T = ctx.T;
    const p = url.pathname;
    const method = (init && init.method) || 'GET';
    if (p !== `/api/v1/tenants/${T}/licence` && p !== `/api/v1/tenants/${T}/licence:reconcile`) return null;
    if (mode === 'licdeny') {
      return ctx.json({ code: 'SCOPE_NOT_AUTHORIZED' }, 403);
    }
    if (current == null) current = view({ tenantId: T });
    if (p.endsWith(':reconcile')) {
      return ctx.json({ code: 'UNSUPPORTED_OPERATION' }, 409);
    }
    if (method === 'GET') {
      calls.gets += 1;
      return new Response(JSON.stringify(current), {
        status: 200,
        headers: { 'content-type': 'application/json', etag: `"${current.version}"`, 'cache-control': 'no-store' },
      });
    }
    if (method === 'POST') {
      calls.posts += 1;
      const ifMatch = init.headers && init.headers['If-Match'];
      calls.lastIfMatch = ifMatch;
      if (staleArmed) {
        // Concurrent writer advanced the digest after the UI's GET.
        staleArmed = false;
        current = { ...current, version: V1 };
        return ctx.json({ code: 'STALE_VERSION' }, 409);
      }
      if (ifMatch !== `"${current.version}"`) {
        return ctx.json({ code: 'STALE_VERSION' }, 409);
      }
      const body = JSON.parse(init.body || '{}');
      if (!body.artifact || String(body.artifact).trim().length === 0) {
        return ctx.json({ code: 'VALIDATION_FAILED' }, 400);
      }
      const nextVersion = current.version === V0 ? V1 : V2;
      current = view({
        tenantId: T,
        state: 'ACTIVE',
        version: nextVersion,
        expiryAt: '2027-01-01T00:00:00Z',
        graceUntil: '2027-01-16T00:00:00Z',
        withinActivationValidity: true,
        withinPollingValidity: true,
        meters: [{ meterKey: 'entities', unit: 'count', licensed: 100, unlimited: false, used: 12 }],
        unreconciledEntities: 0,
        authorityCode: null,
      });
      return new Response(JSON.stringify(current), {
        status: 200,
        headers: { 'content-type': 'application/json', etag: `"${nextVersion}"`, 'cache-control': 'no-store' },
      });
    }
    return null;
  });
})();
