/**
 * CUR-18 inventory state consistency: loading/error, pagination, tenant switch,
 * filter-during-query race (obsolete response must not overwrite).
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/inventory-consistency';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const TENANT_A = '018f0e11-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e11-0000-7000-8000-0000000000b1';
const TENANT_A_NAME = 'Synthetic Tenant A';
const TENANT_B_NAME = 'Synthetic Tenant B';
const ROUTER = 'synthetic-router-a1';
const HOST = 'synthetic-linux-host-a1';
const B_ROUTER = 'synthetic-router-b1';
const MANDATORY = [
  'authenticated_settlement',
  'inventory_loading_settles',
  'inventory_pagination',
  'inventory_tenant_switch',
  'inventory_filter_race_generation',
  'inventory_error_handling',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = {
  campaign: 'CUR-18-INVENTORY-CONSISTENCY',
  started_at: new Date().toISOString(),
  evidence_class: 'CONTROLLED_FIXTURE',
  steps: {},
};
function record(step, ok, detail) {
  outcomes.steps[step] = { ok: !!ok, detail, at: new Date().toISOString() };
  console.log(JSON.stringify({ step, ok: !!ok, detail }));
}

const browser = await chromium.launch({ headless: true, args: ['--ignore-certificate-errors'] });
const context = await browser.newContext({ ignoreHTTPSErrors: true });
const page = await context.newPage();

try {
  await page.goto(UI + '/', { waitUntil: 'domcontentloaded', timeout: 60000 });
  const signIn = page.getByRole('button', { name: /sign in/i }).or(page.getByRole('link', { name: /sign in/i }));
  await signIn.first().click();
  await page.waitForURL(/auth\.platform\.test|openid-connect\/auth|login-actions/, { timeout: 60000 });
  await page.locator('#username, input[name="username"]').first().fill(USER);
  await page.locator('#password, input[name="password"]').first().fill(PASS);
  await page.locator('#kc-login, button[type="submit"]').first().click();
  await page.waitForURL((url) => String(url).startsWith(UI) && !String(url).includes('/login/oauth2/code/'), { timeout: 90000 });

  let settled = null;
  for (let i = 0; i < 30; i += 1) {
    settled = await page.evaluate(async () => {
      const s = await fetch('/browser/session', { credentials: 'include', headers: { accept: 'application/json' } });
      const m = await fetch('/browser/api/v1/me', { credentials: 'include', headers: { accept: 'application/json' } });
      return { ok: s.ok && m.ok, sessionStatus: s.status, meStatus: m.status };
    });
    if (settled.ok) break;
    await page.waitForTimeout(250);
  }
  record('authenticated_settlement', !!settled?.ok, settled);
  if (!settled?.ok) throw new Error('authenticated_settlement failed');

  // Single route policy for the whole inventory script (avoid double-handle / unroute races).
  const routePolicy = {
    delayFirstEntitiesMs: 600,
    firstEntitiesDelayed: false,
    delayQuerySubstring: null,
    delayQueryMs: 0,
  };
  await page.route('**/browser/api/v1/tenants/*/entities**', async (route) => {
    const url = route.request().url();
    let delayMs = 0;
    if (!routePolicy.firstEntitiesDelayed && routePolicy.delayFirstEntitiesMs > 0) {
      routePolicy.firstEntitiesDelayed = true;
      delayMs = routePolicy.delayFirstEntitiesMs;
    } else if (routePolicy.delayQuerySubstring && url.includes(routePolicy.delayQuerySubstring)) {
      delayMs = routePolicy.delayQueryMs;
    }
    if (delayMs > 0) {
      await new Promise((r) => setTimeout(r, delayMs));
    }
    await route.continue();
  });

  await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const load = await page.evaluate(async () => {
    const phases = [];
    for (let i = 0; i < 80; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const phase = root?.getAttribute('data-phase') || null;
      phases.push(phase);
      const text = root?.innerText || '';
      if (phase === 'ready' && (/synthetic-router-a1/i.test(text) || /Page 1 of window/i.test(text))) break;
      if (phase === 'error') break;
      await new Promise((r) => setTimeout(r, 50));
    }
    const root = document.querySelector('.entity-monitoring');
    const text = root?.innerText || '';
    const pageLine = (text.match(/Page\s+(\d+)\s+of window\s+(\d+),\s+total\s+(\d+)(,\s+more pages exist)?/i) || []);
    return {
      phase: root?.getAttribute('data-phase'),
      sawLoading: phases.includes('loading'),
      phasesSample: phases.slice(0, 20),
      page: Number(pageLine[1] || 0),
      limit: Number(pageLine[2] || 0),
      total: Number(pageLine[3] || 0),
      hasMore: !!pageLine[4],
      hasRouter: /synthetic-router-a1/i.test(text),
      text: text.slice(0, 2000),
    };
  });
  routePolicy.delayFirstEntitiesMs = 0;
  await page.screenshot({ path: path.join(OUT, '01-loading-settled.png'), fullPage: true }).catch(() => {});
  const loadOk = load.phase === 'ready' && load.hasRouter && load.total >= 57 && load.limit === 50 && load.sawLoading;
  record('inventory_loading_settles', loadOk, load);
  if (!loadOk) throw new Error('inventory_loading_settles failed');

  // Pagination: page 1 hasMore, page 2 shows remaining
  await page.getByRole('button', { name: /^Next entities$/i }).click();
  const page2 = await page.evaluate(async () => {
    for (let i = 0; i < 60; i += 1) {
      const text = document.querySelector('.entity-monitoring')?.innerText || '';
      if (/Page\s+2\s+of window/i.test(text) && document.querySelector('.entity-monitoring')?.getAttribute('data-phase') === 'ready') break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.entity-monitoring');
    const text = root?.innerText || '';
    const pageLine = (text.match(/Page\s+(\d+)\s+of window\s+(\d+),\s+total\s+(\d+)/i) || []);
    const buttons = Array.from(document.querySelectorAll('fieldset button'))
      .map((b) => b.textContent?.trim())
      .filter((t) => t && !/^Previous|^Next|^Apply|^Clear/i.test(t));
    return {
      phase: root?.getAttribute('data-phase'),
      page: Number(pageLine[1] || 0),
      limit: Number(pageLine[2] || 0),
      total: Number(pageLine[3] || 0),
      entityButtons: buttons.slice(0, 20),
      lastRequest: (text.match(/Last request\s+(\S+)/) || [])[1] || null,
      text: text.slice(0, 1500),
    };
  });
  await page.screenshot({ path: path.join(OUT, '02-pagination-page2.png'), fullPage: true }).catch(() => {});
  const page2Ok = page2.phase === 'ready'
    && page2.page === 2
    && page2.total >= 57
    && (page2.lastRequest || '').includes('page=2')
    && page2.entityButtons.length > 0
    && page2.entityButtons.length <= 50;
  record('inventory_pagination', page2Ok, page2);
  if (!page2Ok) throw new Error('inventory_pagination failed');

  // Tenant switch A -> B -> A
  await page.getByRole('button', { name: TENANT_B_NAME }).click();
  const tenantB = await page.evaluate(async ({ B_ROUTER }) => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const text = root?.innerText || '';
      if (root?.getAttribute('data-phase') === 'ready' && text.includes(B_ROUTER)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const text = document.querySelector('.entity-monitoring')?.innerText || '';
    return {
      phase: document.querySelector('.entity-monitoring')?.getAttribute('data-phase'),
      hasB: text.includes(B_ROUTER),
      lacksARouter: !text.includes('synthetic-router-a1'),
      lastRequest: (text.match(/Last request\s+(\S+)/) || [])[1] || null,
      text: text.slice(0, 1500),
    };
  }, { B_ROUTER });
  await page.getByRole('button', { name: TENANT_A_NAME }).click();
  const tenantA = await page.evaluate(async ({ ROUTER }) => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const text = root?.innerText || '';
      if (root?.getAttribute('data-phase') === 'ready' && text.includes(ROUTER)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const text = document.querySelector('.entity-monitoring')?.innerText || '';
    return {
      phase: document.querySelector('.entity-monitoring')?.getAttribute('data-phase'),
      hasA: text.includes(ROUTER),
      lacksB: !text.includes('synthetic-router-b1'),
      lastRequest: (text.match(/Last request\s+(\S+)/) || [])[1] || null,
    };
  }, { ROUTER });
  await page.screenshot({ path: path.join(OUT, '03-tenant-switch.png'), fullPage: true }).catch(() => {});
  const tenantOk = tenantB.phase === 'ready' && tenantB.hasB && tenantB.lacksARouter
    && (tenantB.lastRequest || '').includes(TENANT_B)
    && tenantA.phase === 'ready' && tenantA.hasA && tenantA.lacksB
    && (tenantA.lastRequest || '').includes(TENANT_A);
  record('inventory_tenant_switch', tenantOk, { tenantB, tenantA });
  if (!tenantOk) throw new Error('inventory_tenant_switch failed');

  // Filter race: delay obsolete filter response; superseding filter must win.
  routePolicy.delayQuerySubstring = 'q=slow-old-filter';
  routePolicy.delayQueryMs = 1500;
  await page.locator('#entity-search-q').fill('slow-old-filter');
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  await page.waitForTimeout(100);
  await page.locator('#entity-search-q').fill('synthetic-router-a1');
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  await page.waitForFunction(() => {
    const text = document.querySelector('.entity-monitoring')?.innerText || '';
    const phase = document.querySelector('.entity-monitoring')?.getAttribute('data-phase');
    return phase === 'ready' && /q=synthetic-router-a1|q=synthetic%2Drouter%2Da1/i.test(text);
  }, null, { timeout: 20000 }).catch(() => {});
  // Allow delayed obsolete response to arrive; current generation must still win.
  await page.waitForTimeout(2000);
  const raceDetail = await page.evaluate(() => {
    const text = document.querySelector('.entity-monitoring')?.innerText || '';
    const phase = document.querySelector('.entity-monitoring')?.getAttribute('data-phase');
    const lastRequest = (text.match(/Last request\s+(\S+)/) || [])[1] || '';
    const hasRouter = /synthetic-router-a1/i.test(text);
    const showsSlowEmptyOnly = /No entities are displayed/i.test(text) && /slow-old-filter/i.test(lastRequest);
    return {
      phase,
      lastRequest,
      hasRouter,
      showsSlowEmptyOnly,
      obsoleteDidNotWin: hasRouter && /q=synthetic-router-a1|synthetic%2Drouter%2Da1/i.test(lastRequest) && !showsSlowEmptyOnly,
      text: text.slice(0, 1500),
    };
  });
  routePolicy.delayQuerySubstring = null;
  routePolicy.delayQueryMs = 0;
  await page.screenshot({ path: path.join(OUT, '04-filter-race.png'), fullPage: true }).catch(() => {});
  const raceOk = !!raceDetail?.obsoleteDidNotWin && raceDetail.phase === 'ready';
  record('inventory_filter_race_generation', raceOk, raceDetail);
  if (!raceOk) throw new Error('inventory_filter_race_generation failed');

  // Error handling: invalid lifecycle via API path reflected after filter abuse — use nonexistent site UUID filter if supported,
  // else force a 404 entity select through direct evaluate fetch and surface controller error by selecting invalid entity id.
  await page.getByRole('button', { name: /^Clear filters$/i }).click();
  await page.waitForTimeout(400);
  const errApi = await page.evaluate(async ({ TENANT_A }) => {
    const res = await fetch(`/browser/api/v1/tenants/${TENANT_A}/entities?page=1&limit=50&siteId=not-a-uuid`, {
      credentials: 'include', headers: { accept: 'application/json' },
    });
    let body = null;
    try { body = await res.json(); } catch { body = null; }
    return { invalidSiteStatus: res.status, invalidSiteBody: body };
  }, { TENANT_A });
  await page.locator('#entity-search-q').fill('no-such-entity-xyz-cur18');
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  await page.waitForFunction(() => {
    const root = document.querySelector('.entity-monitoring');
    const text = root?.innerText || '';
    const phase = root?.getAttribute('data-phase');
    return (phase === 'ready' || phase === 'empty') && /No entities are displayed/i.test(text);
  }, null, { timeout: 20000 }).catch(() => {});
  const errUi = await page.evaluate(() => {
    const emptyText = document.querySelector('.entity-monitoring')?.innerText || '';
    return {
      emptyPhase: document.querySelector('.entity-monitoring')?.getAttribute('data-phase'),
      emptyReady: /No entities are displayed/i.test(emptyText),
      noFalseDeviceDown: !/\bDEVICE_DOWN\b/.test(emptyText),
      lastRequest: (emptyText.match(/Last request\s+(\S+)/) || [])[1] || null,
    };
  });
  const err = { ...errApi, ...errUi };
  await page.screenshot({ path: path.join(OUT, '05-error-empty.png'), fullPage: true }).catch(() => {});
  // Empty inventory settles as phase=empty (not error); malformed siteId is server-side 4xx.
  const errOk = err.invalidSiteStatus >= 400
    && (err.emptyPhase === 'ready' || err.emptyPhase === 'empty')
    && err.emptyReady
    && err.noFalseDeviceDown;
  record('inventory_error_handling', errOk, err);
  if (!errOk) throw new Error('inventory_error_handling failed');
} catch (err) {
  record('fatal', false, { message: String(err?.message || err), stack: err?.stack });
  await page.screenshot({ path: path.join(OUT, 'fatal.png'), fullPage: true }).catch(() => {});
} finally {
  outcomes.finished_at = new Date().toISOString();
  const missing = MANDATORY.filter((s) => !(s in outcomes.steps));
  for (const s of missing) record(s, false, { missingMandatoryStep: true });
  const scored = MANDATORY.map((s) => outcomes.steps[s]).filter(Boolean);
  outcomes.summary = {
    mandatoryTotal: MANDATORY.length,
    passed: scored.filter((s) => s.ok).length,
    failed: scored.filter((s) => !s.ok).length,
    missingMandatory: missing,
    allSteps: Object.keys(outcomes.steps),
  };
  fs.writeFileSync(path.join(OUT, 'CUR18-INVENTORY-CONSISTENCY-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
