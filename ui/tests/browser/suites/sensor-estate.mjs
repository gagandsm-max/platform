// [sensor-estate] ui-073 Overview against Sensor inventory fixture routes in fixture-data.js.
const SHIMS = 'fixture-data,fixture-session';

export default ({ assert, open, waitFor, evaluate, clickText, shot }) => [
  ['[sensor-estate] Overview lists authorized Sensors and loads inventory detail without claiming live health', async () => {
    await open({ shims: SHIMS, route: '/sensor-estate-overview' });
    await waitFor('document.querySelector("[data-testid=sensor-estate-overview]")', 'sensor estate');
    await waitFor('document.querySelector("[data-testid=sensor-estate-table]")', 'sensor table');
    assert.match(await evaluate('document.querySelector("[data-testid=sensor-estate-overview]").innerText'), /inventory only|Not reported/i);
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=sensor-estate-overview]").innerText'), /polls\/sec|queue depth/i);
    await clickText('[data-testid=sensor-estate-pick-fixture-sensor-1]', 'fixture-sensor-1');
    await waitFor('document.querySelector("[data-testid=sensor-estate-detail]")', 'sensor detail');
    assert.match(await evaluate('document.querySelector("[data-testid=sensor-estate-detail]").innerText'), /Not verified|inventory/);
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=sensor-estate-detail]").innerText'), /\bDOWN\b/);
    await shot('se01-overview-detail');
  }],
  ['[sensor-estate] Pools tab stays truthful unavailable', async () => {
    await open({ shims: SHIMS, route: '/sensor-estate-overview' });
    await waitFor('document.querySelector("[role=tab]")', 'tabs');
    await clickText('[role=tab]', 'Pools');
    await waitFor('document.body.innerText.includes("not available yet")', 'pools unavailable');
    await shot('se02-pools-unavailable');
  }],
  ['[sensor-estate] authorization denial is shown without inventing inventory rows', async () => {
    await open({ shims: SHIMS, route: '/sensor-estate-overview', mode: 'sensors-deny' });
    await waitFor('document.querySelector("[data-testid=sensor-estate-overview]")', 'sensor estate');
    await waitFor('document.querySelector(".page-state--forbidden, .page-state--permission-restricted, .page-state--source-unavailable")', 'denied state');
    assert.equal(await evaluate('document.querySelector("[data-testid=sensor-estate-table]")'), null);
    assert.match(await evaluate('document.querySelector("[data-testid=sensor-estate-overview]").innerText'), /not allow|not permitted|Permission|access|restricted|available|forbidden/i);
    await shot('se03-auth-deny');
  }],
  ['[sensor-estate] /me permission denial ends loading without inventing inventory', async () => {
    await open({ shims: SHIMS, route: '/sensor-estate-overview', mode: 'me-deny' });
    await waitFor('document.querySelector("[data-testid=sensor-estate-overview]")', 'sensor estate');
    await waitFor('document.querySelector(".page-state--forbidden, .page-state--permission-restricted")', 'me deny state');
    assert.equal(await evaluate('document.querySelector("[aria-busy=true]")'), null);
    assert.equal(await evaluate('document.querySelector("[data-testid=sensor-estate-table]")'), null);
    await shot('se04-me-deny');
  }],
];
