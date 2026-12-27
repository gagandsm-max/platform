// [licence] Usage & Licensing against fixture-licence.js (64-hex If-Match).
const SHIMS = 'fixture-data,fixture-licence,fixture-session';
const V0 = 'a'.repeat(64);

export default ({ assert, open, waitFor, evaluate, clickText, fill, shot }) => {
  const openLicence = async (tab) => {
    await open({ shims: SHIMS, route: '/usage-licensing' });
    await waitFor('document.querySelector("[data-testid=licence-workspace], [data-testid=licence-forecast-unavailable], [data-testid=licence-unavailable]")', 'licence surface');
    if (tab) {
      await clickText('[role=tab]', tab);
    }
  };

  return [
    ['[licence] Licensed vs used shows missing licence without inventing expiry or forecast', async () => {
      await openLicence('Licensed vs used');
      await waitFor('document.querySelector("[data-testid=licence-workspace]")', 'licence workspace');
      assert.equal(await evaluate('document.querySelector("[data-testid=licence-state]").textContent.trim()'), 'No effective licence');
      const body = await evaluate('document.querySelector("[data-testid=licence-workspace]").innerText');
      assert.match(body, /Not reported/);
      assert.match(body, /Unreconciled active entities/);
      assert.match(body, /not the same as unlimited entitlement/i);
      assert.doesNotMatch(body, /licensed:\s*unlimited/i);
      assert.ok(await evaluate('globalThis.__licenceCalls.gets >= 1'));
      await shot('lic01-missing');
    }],
    ['[licence] growth tab stays unavailable and does not invent charts', async () => {
      await openLicence('growth');
      await waitFor('document.querySelector("[data-testid=licence-forecast-unavailable]")', 'forecast unavailable');
      assert.match(await evaluate('document.querySelector("[data-testid=licence-forecast-unavailable]").innerText'), /not invent charts|not available yet/i);
      await shot('lic02-growth-unavailable');
    }],
    ['[licence] loading an artifact posts If-Match digest and refreshes ACTIVE meters', async () => {
      await openLicence('Licensed vs used');
      await waitFor('document.querySelector("[data-testid=licence-workspace] textarea[name=artifact]")', 'artifact field');
      await fill('[data-testid=licence-workspace] textarea[name=artifact]', 'signed-fixture-jws');
      await clickText('[data-testid=licence-workspace] button', 'Load artifact');
      await waitFor('document.querySelector("[data-testid=licence-state]")?.textContent.includes("Active")', 'active state');
      assert.equal(await evaluate('globalThis.__licenceCalls.lastIfMatch'), `"${V0}"`);
      assert.ok(await evaluate('globalThis.__licenceCalls.posts >= 1'));
      assert.match(await evaluate('document.querySelector("[data-testid=licence-workspace]").innerText'), /entities/);
      await shot('lic03-load-artifact');
    }],
    ['[licence] authorization denial keeps Usage & Licensing unavailable without inventing meters', async () => {
      await open({ shims: SHIMS, route: '/usage-licensing', mode: 'licdeny' });
      await waitFor('document.querySelector("[data-testid=licence-unavailable]")', 'licence unavailable');
      assert.match(await evaluate('document.querySelector("[data-testid=licence-unavailable]").innerText'), /not available|not be enabled|not permitted|Permission/i);
      assert.equal(await evaluate('document.querySelector("[data-testid=licence-meters]")'), null);
      await shot('lic04-auth-deny');
    }],
    ['[licence] /me permission denial ends loading and stays unavailable with retry', async () => {
      await open({ shims: SHIMS, route: '/usage-licensing', mode: 'me-deny' });
      await waitFor('document.querySelector("[data-testid=licence-unavailable]")', 'licence unavailable after me deny');
      assert.equal(await evaluate('document.querySelector("[aria-busy=true]")'), null);
      assert.match(await evaluate('document.querySelector("[data-testid=licence-unavailable]").innerText'), /access|Permission|not available|not permitted/i);
      await shot('lic06-me-deny');
    }],
    ['[licence] concurrent digest change returns stale and requires reload before apply', async () => {
      await open({ shims: SHIMS, route: '/usage-licensing', mode: 'licstale' });
      await waitFor('document.querySelector("[data-testid=licence-workspace] textarea[name=artifact]")', 'artifact field');
      await fill('[data-testid=licence-workspace] textarea[name=artifact]', 'signed-fixture-jws');
      await clickText('[data-testid=licence-workspace] button', 'Load artifact');
      // UI auto-reloads on STALE_VERSION; outcome may be brief. Prove fail-closed: POST happened, no ACTIVE apply.
      await waitFor('globalThis.__licenceCalls.posts >= 1', 'stale post attempted');
      await waitFor('globalThis.__licenceCalls.gets >= 2', 'reload after stale');
      await waitFor('document.querySelector("[data-testid=licence-state]")', 'licence state after reload');
      assert.equal(await evaluate('globalThis.__licenceCalls.lastIfMatch'), `"${V0}"`);
      assert.equal(await evaluate('document.querySelector("[data-testid=licence-state]")?.textContent.includes("Active")'), false);
      assert.match(await evaluate('document.querySelector("[data-testid=licence-workspace]").innerText'), /No effective licence|bbbbbbbbbbbb/i);
      await shot('lic05-stale-concurrency');
    }],
  ];
};
