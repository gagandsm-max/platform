// [agent-estate] ui-077 Overview against Agent inventory fixture routes in fixture-data.js.
const SHIMS = 'fixture-data,fixture-session';

export default ({ assert, open, waitFor, evaluate, clickText, shot }) => [
  ['[agent-estate] Overview lists authorized Agents and loads inventory detail without claiming host health', async () => {
    await open({ shims: SHIMS, route: '/agent-estate' });
    await waitFor('document.querySelector("[data-testid=agent-estate-overview]")', 'agent estate');
    await waitFor('document.querySelector("[data-testid=agent-estate-table]")', 'agent table');
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-overview]").innerText'), /control-plane|control inventory|heartbeat/i);
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=agent-estate-overview]").innerText'), /\bCPU\b|buffer depth|polls\/sec/i);
    await clickText('[data-testid="agent-estate-pick-fixture-agent-1"]', 'fixture-agent-1');
    await waitFor('document.querySelector("[data-testid=agent-estate-detail]")', 'agent detail');
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-detail]").innerText'), /control inventory|Not claim|does not claim/i);
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=agent-estate-detail]").innerText'), /\bDOWN\b/);
    await shot('ae01-overview-detail');
  }],
  ['[agent-estate] opaque Agent identity loads via exact query filter without rejecting the list', async () => {
    await open({ shims: SHIMS, route: '/agent-estate' });
    await waitFor('document.querySelector("[data-agent-pick=\\"branch/@ node\\"]")', 'opaque row');
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-table]").innerText'), /branch\/@ node/);
    await evaluate('document.querySelector("[data-agent-pick=\\"branch/@ node\\"]").click()');
    await waitFor('document.querySelector("[data-testid=agent-estate-detail]")?.innerText.includes("branch/@ node")', 'opaque detail');
    const detail = await evaluate('document.querySelector("[data-testid=agent-estate-detail]").innerText');
    assert.match(detail, /branch\/@ node/);
    assert.doesNotMatch(detail, /\bDOWN\b/);
    assert.match(detail, /does not claim OS, version, buffer, CPU or live host health/);
    await shot('ae01b-opaque-detail');
  }],
  ['[agent-estate] pagination reaches Agents beyond the first page', async () => {
    await open({ shims: SHIMS, route: '/agent-estate', mode: 'agents-many' });
    await waitFor('document.querySelector("[data-testid=agent-estate-pagination]")', 'pagination');
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-total]").innerText'), /of 52/);
    await clickText('[data-testid=agent-estate-pagination] button', 'Next');
    await waitFor('document.querySelector("[data-testid=agent-estate-total]")?.innerText.includes("page 2")', 'page 2');
    await waitFor('document.querySelector("[data-agent-pick=\\"fixture-agent-51\\"]")', 'page-2 row');
    await evaluate('document.querySelector("[data-agent-pick=\\"fixture-agent-51\\"]").click()');
    await waitFor('document.querySelector("[data-testid=agent-estate-detail]")?.innerText.includes("fixture-agent-51")', 'page-2 detail');
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-detail]").innerText'), /fixture-agent-51/);
    await shot('ae01c-page-2');
  }],
  ['[agent-estate] empty later page keeps Previous after inventory shrink (FE402-R1)', async () => {
    await open({ shims: SHIMS, route: '/agent-estate', mode: 'agents-shrink' });
    await waitFor('document.querySelector("[data-testid=agent-estate-pagination]")', 'pagination');
    await clickText('[data-testid=agent-estate-pagination] button', 'Next');
    await waitFor('document.querySelector("[data-testid=agent-estate-total]")?.innerText.includes("page 2")', 'page 2');
    await waitFor('document.querySelector("[data-agent-pick=\\"fixture-agent-51\\"]")', 'page-2 row');
    await evaluate('globalThis.__fixtureCalls.agentsShrinkTo(40)');
    await evaluate('Array.from(document.querySelectorAll("[data-testid=agent-estate-overview] button")).find((b) => b.textContent.trim() === "Refresh")?.click()');
    await waitFor('document.body.innerText.includes("No Agents on this page")', 'empty later page copy');
    assert.equal(await evaluate('document.querySelector("[data-testid=agent-estate-table]")'), null);
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-overview]").innerText'), /No Agents on this page/);
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=agent-estate-overview]").innerText'), /No Agents in this tenant/);
    await waitFor('document.querySelector("[data-testid=agent-estate-pagination]")', 'pagination retained');
    await clickText('[data-testid=agent-estate-pagination] button', 'Previous');
    await waitFor('document.querySelector("[data-testid=agent-estate-table]")', 'page 1 table after Previous');
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-total]").innerText'), /page 1/);
    await shot('ae01d-empty-later-page');
  }],
  ['[agent-estate] Versions tab stays truthful unavailable', async () => {
    await open({ shims: SHIMS, route: '/agent-estate' });
    await waitFor('document.querySelector("[role=tab]")', 'tabs');
    await clickText('[role=tab]', 'Versions');
    await waitFor('document.body.innerText.includes("not available yet")', 'versions unavailable');
    await shot('ae02-versions-unavailable');
  }],
  ['[agent-estate] authorization denial is shown without inventing inventory rows', async () => {
    await open({ shims: SHIMS, route: '/agent-estate', mode: 'agents-deny' });
    await waitFor('document.querySelector("[data-testid=agent-estate-overview]")', 'agent estate');
    await waitFor('document.querySelector(".page-state--forbidden, .page-state--permission-restricted, .page-state--source-unavailable")', 'denied state');
    assert.equal(await evaluate('document.querySelector("[data-testid=agent-estate-table]")'), null);
    assert.match(await evaluate('document.querySelector("[data-testid=agent-estate-overview]").innerText'), /not allow|not permitted|Permission|access|restricted|available|forbidden/i);
    await shot('ae03-auth-deny');
  }],
  ['[agent-estate] /me permission denial ends loading without inventing inventory', async () => {
    await open({ shims: SHIMS, route: '/agent-estate', mode: 'me-deny' });
    await waitFor('document.querySelector("[data-testid=agent-estate-overview]")', 'agent estate');
    await waitFor('document.querySelector(".page-state--forbidden, .page-state--permission-restricted")', 'me deny state');
    assert.equal(await evaluate('document.querySelector("[aria-busy=true]")'), null);
    assert.equal(await evaluate('document.querySelector("[data-testid=agent-estate-table]")'), null);
    await shot('ae04-me-deny');
  }],
];
