// [health-tabs] UI-009/029 Overview is OP-DAF-HLT estate; specialty tabs stay truthful unavailable.
const SHIMS = 'fixture-data,fixture-session';

export default (h) => {
  const { assert, open, waitFor, evaluate, clickText, shot } = h;

  return [
    ['[health-tabs] Network specialty tabs stay unavailable without re-labelling the estate grid', async () => {
      await open({ shims: SHIMS, route: '/network-health-overview' });
      await waitFor('document.querySelector("[data-ui-code=UI-009], .health-overview")', 'network overview');
      assert.equal(await evaluate('document.querySelector("[data-testid=health-specialized-tab-unavailable]") !== null'), false);
      assert.equal(await evaluate('document.querySelector("[data-testid=health-overview-site-scope]") !== null'), true);
      await clickText('[role=tab]', 'Devices');
      await waitFor('document.querySelector("[data-testid=health-specialized-tab-unavailable]")', 'Devices unavailable');
      const devices = await evaluate('document.querySelector("[data-testid=health-specialized-tab-unavailable]").innerText');
      assert.match(devices, /Devices view is not available/);
      assert.match(devices, /Overview tab only|OP-DAF-HLT|estate summary/);
      assert.doesNotMatch(devices, /\b0 devices\b|healthy estate|Device Down/i);
      assert.equal(await evaluate('document.querySelector(".health-overview__table") !== null'), false);
      assert.equal(await evaluate('document.querySelector("[data-testid=health-overview-site-scope]") !== null'), false);
      await clickText('[role=tab]', 'Interfaces');
      await waitFor('document.body.innerText.includes("Interfaces view is not available")', 'Interfaces unavailable');
      await clickText('[role=tab]', 'Overview');
      await waitFor('document.querySelector(".health-overview")', 'Overview restored');
      assert.equal(await evaluate('document.querySelector("[data-testid=health-specialized-tab-unavailable]") !== null'), false);
      assert.equal(await evaluate('document.querySelector("[data-testid=health-overview-site-scope]") !== null'), true);
      await shot('ht01-network-specialty-unavailable');
    }],

    ['[health-tabs] Infrastructure specialty tabs stay unavailable without inventing host-class grids', async () => {
      await open({ shims: SHIMS, route: '/infrastructure-health-overview' });
      await waitFor('document.querySelector("[data-ui-code=UI-029], .health-overview")', 'infra overview');
      await clickText('[role=tab]', 'Servers');
      await waitFor('document.querySelector("[data-testid=health-specialized-tab-unavailable]")', 'Servers unavailable');
      const servers = await evaluate('document.querySelector("[data-testid=health-specialized-tab-unavailable]").innerText');
      assert.match(servers, /Servers view is not available/);
      assert.match(servers, /Overview tab only|estate summary/);
      assert.doesNotMatch(servers, /\b0 servers\b|HOST_DOWN|healthy fleet/i);
      await clickText('[role=tab]', 'Kubernetes');
      await waitFor('document.body.innerText.includes("Kubernetes view is not available")', 'Kubernetes unavailable');
      await shot('ht02-infra-specialty-unavailable');
    }],

    ['[health-tabs] incident and maintenance registry badges report INTEGRATED binding capability', async () => {
      await open({ shims: SHIMS, route: '/incident-console' });
      await waitFor('document.querySelector(".workspace-header__badges [data-capability]")', 'incident capability');
      assert.equal(
        await evaluate('document.querySelector(".workspace-header__badges [data-capability]")?.dataset?.capability'),
        'INTEGRATED',
      );
      await open({ shims: SHIMS, route: '/maintenance-suppression' });
      await waitFor('document.querySelector(".workspace-header__badges [data-capability]")', 'maintenance capability');
      assert.equal(
        await evaluate('document.querySelector(".workspace-header__badges [data-capability]")?.dataset?.capability'),
        'INTEGRATED',
      );
      await shot('ht03-registry-capability-integrated');
    }],
  ];
};
