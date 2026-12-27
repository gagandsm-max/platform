// [cx-honesty] Device detail / Platform Operations / estate tab badge honesty (no invented APIs).
const SHIMS = 'fixture-data,fixture-session';

export default (h) => {
  const { assert, open, waitFor, evaluate, clickText, shot } = h;

  return [
    ['[cx-honesty] Network Device Detail stays unavailable instead of mounting inventory browse', async () => {
      await open({ shims: SHIMS, route: '/network-device-detail' });
      await waitFor('document.querySelector("[data-testid=device-detail-unavailable]")', 'device detail unavailable');
      const body = await evaluate('document.querySelector("[data-testid=device-detail-unavailable]").innerText');
      assert.match(body, /not available on Network Device Detail|Inventory/);
      assert.doesNotMatch(body, /\b0 devices\b|CPU 0%/i);
      assert.equal(await evaluate('document.querySelector(".entity-monitoring, [data-testid=inventory-category-panel]") !== null'), false);
      await clickText('[role=tab]', 'Interfaces');
      await waitFor('document.body.innerText.includes("Interfaces is not available")', 'Interfaces tab unavailable');
      await shot('cx-honesty-01-device-detail');
    }],

    ['[cx-honesty] Platform Operations landing is partially available when Sensor/Agent estates are INTEGRATED', async () => {
      await open({ shims: SHIMS, route: '/platform-operations' });
      await waitFor('document.querySelector("[data-testid=operations-category-partial]")', 'partial notice');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Partially available/);
      assert.doesNotMatch(badge, /^Not available in this release$/);
      const notice = await evaluate('document.querySelector("[data-testid=operations-category-partial]").innerText');
      assert.match(notice, /Sensor Estate|Agent Estate/);
      assert.doesNotMatch(notice, /\b0% CPU\b/i);
      await shot('cx-honesty-02-platform-operations-partial');
    }],

    ['[cx-honesty] Dashboards landing is partially available when Business Service Health is INTEGRATED', async () => {
      await open({ shims: SHIMS, route: '/dashboards' });
      await waitFor('document.querySelector("[data-testid=dashboards-category-partial]")', 'dashboards partial');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Partially available/);
      const notice = await evaluate('document.querySelector("[data-testid=dashboards-category-partial]").innerText');
      assert.match(notice, /Business Service Health/);
      assert.doesNotMatch(notice, /\b0% availability\b|MTTR 0/i);
      await shot('cx-honesty-02b-dashboards-partial');
    }],

    ['[cx-honesty] Alerts & Incidents landing is partially available for bound consoles', async () => {
      await open({ shims: SHIMS, route: '/alerts' });
      await waitFor('document.querySelector("[data-testid=alerts-category-partial]")', 'alerts partial');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Partially available/);
      const notice = await evaluate('document.querySelector("[data-testid=alerts-category-partial]").innerText');
      assert.match(notice, /Alert Console|Incident Console/);
      assert.doesNotMatch(notice, /\b0 alerts\b|MTTR 0/i);
      await shot('cx-honesty-02c-alerts-partial');
    }],

    ['[cx-honesty] RCA & Investigations landing is partially available when RCA workspace is INTEGRATED', async () => {
      await open({ shims: SHIMS, route: '/rca' });
      await waitFor('document.querySelector("[data-testid=rca-category-partial]")', 'rca partial');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Partially available/);
      const notice = await evaluate('document.querySelector("[data-testid=rca-category-partial]").innerText');
      assert.match(notice, /RCA \/ Investigation Workspace|Investigation Workspace/);
      assert.doesNotMatch(notice, /\b0 RCA\b|root cause confirmed/i);
      await shot('cx-honesty-02e-rca-partial');
    }],

    ['[cx-honesty] Administration is partially available when Usage & Licensing is INTEGRATED', async () => {
      await open({ shims: SHIMS, route: '/administration' });
      await waitFor('document.querySelector("[data-testid=administration-category-partial]")', 'admin partial');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Partially available/);
      const notice = await evaluate('document.querySelector("[data-testid=administration-category-partial]").innerText');
      assert.match(notice, /Usage & Licensing/);
      assert.match(notice, /Access Governance|CLI Session History/);
      assert.doesNotMatch(notice, /\b0 users\b|licence 0%/i);
      await shot('cx-honesty-02d-administration-partial');
    }],

    ['[cx-honesty] False-alert Overview badge is Partially available when Policies can bind', async () => {
      await open({ shims: SHIMS, route: '/false-alert-qualification' });
      await waitFor('document.querySelector("[data-testid=false-alert-metrics-unavailable]")', 'metrics unavailable');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Partially available/);
      assert.doesNotMatch(badge, /^Not available in this release$/);
      await shot('cx-honesty-06-false-alert-partial-badge');
    }],

    ['[cx-honesty] Inventory site filter stays honest when site catalogue is denied', async () => {
      await open({ shims: SHIMS, route: '/inventory', mode: 'sites-deny' });
      await waitFor('document.querySelector("[data-testid=inventory-category-panel] .entity-monitoring")', 'inventory bound');
      await waitFor('document.querySelector("[data-testid=entity-site-filter-unavailable]")', 'sites unavailable notice');
      const notice = await evaluate('document.querySelector("[data-testid=entity-site-filter-unavailable]").innerText');
      assert.match(notice, /Site catalogue could not be loaded|not offered/);
      assert.doesNotMatch(notice, /\b0 sites\b/i);
      const disabled = await evaluate('document.querySelector("[data-testid=entity-site-filter]")?.disabled === true');
      assert.equal(disabled, true);
      const optionCount = await evaluate('document.querySelectorAll("[data-testid=entity-site-filter] option").length');
      assert.equal(optionCount, 1);
      await shot('cx-honesty-05-inventory-sites-deny');
    }],

    ['[cx-honesty] Bound inventory hides related workspaces without claiming Normal data-state', async () => {
      await open({ shims: SHIMS, route: '/inventory' });
      await waitFor('document.querySelector("[data-testid=inventory-category-panel] .entity-monitoring")', 'inventory bound');
      assert.equal(
        await evaluate('document.querySelector("[aria-label=\\"Related registered workspaces\\"]") !== null'),
        false,
      );
      // FE3F-R1: session chrome is data-session-bound; data-data-state stays foundation (not Normal from session alone).
      const regionState = await evaluate('document.querySelector("[data-testid=inventory-category-panel]")?.getAttribute("data-data-state")');
      assert.equal(regionState, 'source-unavailable');
      assert.equal(await evaluate('document.querySelector("[data-inventory-bound=true][data-session-bound=true]") !== null'), true);
      await shot('cx-honesty-05b-inventory-bound-chrome');
    }],

    ['[cx-honesty] Agent Estate specialty tabs do not keep a Live/Fixture liveSurface claim', async () => {
      await open({ shims: SHIMS, route: '/agent-estate' });
      await waitFor('document.querySelector("[data-workspace-id=ui-077]")', 'agent estate');
      await clickText('[role=tab]', 'Health');
      await waitFor('document.body.innerText.includes("Health is not available yet")', 'Health unavailable');
      const badge = await evaluate('document.querySelector(".workspace-header__badges .status-pill")?.textContent?.trim()');
      assert.match(badge, /Not available in this release|pending/i);
      assert.doesNotMatch(badge, /^Available$|^Live$/);
      await shot('cx-honesty-03-agent-specialty-badge');
    }],
  ];
};
