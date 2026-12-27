// TEST DOUBLE for the browser BFF (/browser/*) so real session, expiry and sign-out code paths run.
// The app treats these responses as a live server; never use captures from this mode as product evidence.
(function () {
  const params = new URLSearchParams(location.search);
  const bff = params.get('bff') || 'ok';
  const expireAfter = Number(params.get('expireAfter') || '0');
  const realFetch = globalThis.fetch.bind(globalThis);
  const log = (globalThis.__bffLog = { logout: [], apiCalls: 0 });
  document.cookie = 'XSRF-TOKEN=browser-test-csrf; path=/';
  const json = (b, s = 200) => new Response(JSON.stringify(b), { status: s, headers: { 'content-type': 'application/json' } });
  globalThis.fetch = async (input, init = {}) => {
    const url = new URL(typeof input === 'string' ? input : input.url, location.origin);
    const p = url.pathname;
    if (p === '/browser/session') return json({ authenticated: true, subjectId: '018f0e0a-0000-7000-8000-0000000000aa' });
    if (p === '/browser/logout') {
      log.logout.push({ method: init.method, csrf: (init.headers || {})['X-XSRF-TOKEN'] || null });
      return bff === 'logoutfail' ? json({ code: 'INTERNAL' }, 500) : new Response(null, { status: 204 });
    }
    if (p.startsWith('/browser/api/')) {
      log.apiCalls += 1;
      if (bff === 'expire' && log.apiCalls > expireAfter) return json({ code: 'AUTH_REQUIRED' }, 401);
      return globalThis.__fixtureHandler(p.slice('/browser'.length) + url.search, init);
    }
    return realFetch(input, init);
  };
})();
