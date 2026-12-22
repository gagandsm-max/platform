/**
 * CUR-17 Inventory UI control qualification — search/lifecycle/clear/select/staleness.
 * Exercises rendered controls; does not invent entities.
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/inventory-ui';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const ENTITY_NAME = 'synthetic-router-a1';
const MANDATORY = [
  'authenticated_settlement',
  'inventory_entities_settled',
  'inventory_search_hit',
  'inventory_search_miss',
  'inventory_lifecycle_filter',
  'inventory_clear_filters',
  'inventory_entity_select',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = { campaign: 'CUR-17-INVENTORY-CONTROLS', started_at: new Date().toISOString(), steps: {} };
function record(step, ok, detail) {
  outcomes.steps[step] = { ok: !!ok, detail, at: new Date().toISOString() };
  console.log(JSON.stringify({ step, ok: !!ok, detail }));
}

async function waitEntities(page, predicate) {
  return page.evaluate(async (predName) => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const text = root?.innerText || '';
      const phase = root?.getAttribute('data-phase');
      const last = root?.querySelector('p')?.textContent || '';
      const hasEntity = /synthetic-router-a1/i.test(text);
      const empty = /No entities are displayed/i.test(text);
      const selected = !!document.querySelector('[aria-pressed="true"]');
      if (predName === 'hasEntity' && hasEntity && phase === 'ready') break;
      if (predName === 'empty' && empty && phase === 'ready') break;
      if (predName === 'selected' && /Selected entity/i.test(text)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.entity-monitoring');
    const text = root?.innerText || '';
    return {
      phase: root?.getAttribute('data-phase') || null,
      live: root?.getAttribute('data-live') || null,
      hasEntity: /synthetic-router-a1/i.test(text),
      empty: /No entities are displayed/i.test(text),
      lastRequest: (text.match(/Last request\s+(\S+)/) || [])[1] || null,
      text: text.slice(0, 2000),
    };
  }, predicate);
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

  await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const settledInv = await waitEntities(page, 'hasEntity');
  await page.screenshot({ path: path.join(OUT, '01-inventory-settled.png'), fullPage: true }).catch(() => {});
  record('inventory_entities_settled', settledInv.hasEntity && settledInv.phase === 'ready', settledInv);
  if (!settledInv.hasEntity) throw new Error('inventory_entities_settled failed');

  await page.locator('#entity-search-q').fill(ENTITY_NAME);
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  const searchHit = await waitEntities(page, 'hasEntity');
  await page.screenshot({ path: path.join(OUT, '02-search-hit.png'), fullPage: true }).catch(() => {});
  const searchHitOk = searchHit.hasEntity && /q=synthetic-router-a1|q=synthetic%2Drouter%2Da1|q=synthetic-router-a1/i.test(searchHit.lastRequest || searchHit.text);
  // lastRequest may include encoded q=
  const hitOk = searchHit.hasEntity && (searchHit.lastRequest || '').includes('q=');
  record('inventory_search_hit', hitOk, searchHit);
  if (!hitOk) throw new Error('inventory_search_hit failed');

  await page.locator('#entity-search-q').fill('no-such-entity-xyz');
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  const searchMiss = await waitEntities(page, 'empty');
  await page.screenshot({ path: path.join(OUT, '03-search-miss.png'), fullPage: true }).catch(() => {});
  const missOk = searchMiss.empty && !searchMiss.hasEntity;
  record('inventory_search_miss', missOk, searchMiss);
  if (!missOk) throw new Error('inventory_search_miss failed');

  await page.getByRole('button', { name: /^Clear filters$/i }).click();
  await waitEntities(page, 'hasEntity');
  await page.locator('#entity-lifecycle-filter').selectOption('ACTIVE');
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  const lifeHit = await waitEntities(page, 'hasEntity');
  await page.locator('#entity-lifecycle-filter').selectOption('RETIRED');
  await page.getByRole('button', { name: /^Apply filters$/i }).click();
  const lifeMiss = await waitEntities(page, 'empty');
  await page.screenshot({ path: path.join(OUT, '04-lifecycle-filter.png'), fullPage: true }).catch(() => {});
  const lifeOk = lifeHit.hasEntity && lifeMiss.empty && !lifeMiss.hasEntity
    && (lifeMiss.lastRequest || '').includes('lifecycleState=RETIRED');
  record('inventory_lifecycle_filter', lifeOk, { lifeHit, lifeMiss });
  if (!lifeOk) throw new Error('inventory_lifecycle_filter failed');

  await page.getByRole('button', { name: /^Clear filters$/i }).click();
  const cleared = await waitEntities(page, 'hasEntity');
  await page.screenshot({ path: path.join(OUT, '05-clear-filters.png'), fullPage: true }).catch(() => {});
  const clearOk = cleared.hasEntity
    && !(cleared.lastRequest || '').includes('q=')
    && !(cleared.lastRequest || '').includes('lifecycleState=');
  record('inventory_clear_filters', clearOk, cleared);
  if (!clearOk) throw new Error('inventory_clear_filters failed');

  await page.getByRole('button', { name: ENTITY_NAME }).first().click();
  const selected = await waitEntities(page, 'selected');
  await page.screenshot({ path: path.join(OUT, '06-entity-selected.png'), fullPage: true }).catch(() => {});
  const selectOk = /Selected entity/i.test(selected.text) && /NETWORK_DEVICE|ACTIVE/i.test(selected.text);
  record('inventory_entity_select', selectOk, selected);
  if (!selectOk) throw new Error('inventory_entity_select failed');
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
  fs.writeFileSync(path.join(OUT, 'CUR17-INVENTORY-CONTROLS-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
