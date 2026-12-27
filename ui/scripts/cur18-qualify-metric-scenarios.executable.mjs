/**
 * CUR-18 metric observation scenario (CONTROLLED_FIXTURE).
 * Run once per SCENARIO env with host-applied ClickHouse fixtures.
 * Scenarios: nonzero | zero | empty | stale | unavailable | auth_denial
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/metric-scenarios';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const SCENARIO = process.env.SCENARIO || 'nonzero';
const TENANT_A = '018f0e11-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e11-0000-7000-8000-0000000000b1';
const ENTITY_ID = '018f0e11-0000-7000-8000-0000000000e1';
const ENTITY_NAME = 'synthetic-router-a1';
const METRIC_ID = 'system.cpu.utilization';

const EXPECTED = {
  nonzero: { value: 42.5, observationState: 'OK', freshness: 'FRESH', screenshot: '01-nonzero.png' },
  zero: { value: 0, observationState: 'OK', freshness: 'FRESH', screenshot: '02-zero.png' },
  empty: { observationState: 'NO_DATA', freshness: 'MISSING', screenshot: '03-empty.png' },
  stale: { value: 7.75, observationState: 'STALE', freshness: 'STALE', screenshot: '04-stale.png' },
  unavailable: {
    phase: 'error',
    http: 503,
    apiCode: 'DATABASE_UNAVAILABLE',
    uiErrorCode: 'SOURCE_UNAVAILABLE',
    screenshot: '05-unavailable.png',
  },
  auth_denial: { http: [403, 404], screenshot: '06-auth-denial.png' },
};

fs.mkdirSync(OUT, { recursive: true });
const outcomesPath = path.join(OUT, 'CUR18-METRIC-SCENARIOS-OUTCOMES.json');
let outcomes = { campaign: 'CUR-18-METRIC-SCENARIOS', evidence_class: 'CONTROLLED_FIXTURE', producer_e2e_claimed: false, steps: {} };
if (fs.existsSync(outcomesPath)) {
  try { outcomes = JSON.parse(fs.readFileSync(outcomesPath, 'utf8')); } catch { /* fresh */ }
  outcomes.steps = outcomes.steps || {};
}
outcomes.started_at = outcomes.started_at || new Date().toISOString();

function record(step, ok, detail) {
  outcomes.steps[step] = { ok: !!ok, detail, at: new Date().toISOString() };
  console.log(JSON.stringify({ step, ok: !!ok, detail }));
}

function iso(msOffset) {
  return new Date(Date.now() + msOffset).toISOString();
}

function notDeviceDown(text) {
  const scrubbed = String(text || '')
    .replace(/not device-down/gi, '')
    .replace(/not device down/gi, '')
    .replace(/not Device Down/gi, '');
  return !/\b(DEVICE_DOWN|HOST_DOWN)\b/.test(scrubbed) && !/\bdevice down\b/i.test(scrubbed);
}

function valueMatches(displayed, expected) {
  if (expected === 0) return displayed === '0' || displayed === '0.0' || displayed === '0.00';
  const n = Number(displayed);
  return Number.isFinite(n) && Math.abs(n - expected) < 1e-9;
}

async function login(page) {
  await page.goto(UI + '/', { waitUntil: 'domcontentloaded', timeout: 60000 });
  const signIn = page.getByRole('button', { name: /sign in/i }).or(page.getByRole('link', { name: /sign in/i }));
  await signIn.first().click();
  await page.waitForURL(/auth\.platform\.test|openid-connect\/auth|login-actions/, { timeout: 60000 });
  await page.locator('#username, input[name="username"]').first().fill(USER);
  await page.locator('#password, input[name="password"]').first().fill(PASS);
  await page.locator('#kc-login, button[type="submit"]').first().click();
  await page.waitForURL((url) => String(url).startsWith(UI) && !String(url).includes('/login/oauth2/code/'), { timeout: 90000 });
  for (let i = 0; i < 30; i += 1) {
    const ok = await page.evaluate(async () => {
      const s = await fetch('/browser/session', { credentials: 'include', headers: { accept: 'application/json' } });
      const m = await fetch('/browser/api/v1/me', { credentials: 'include', headers: { accept: 'application/json' } });
      return s.ok && m.ok;
    });
    if (ok) return true;
    await page.waitForTimeout(250);
  }
  return false;
}

async function openEntity(page) {
  await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  await page.waitForSelector('.entity-monitoring', { timeout: 30000 });
  await page.evaluate(async ({ ENTITY_NAME }) => {
    for (let i = 0; i < 80; i += 1) {
      const text = document.querySelector('.entity-monitoring')?.innerText || '';
      if (text.includes(ENTITY_NAME)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    if (!(document.querySelector('.entity-monitoring')?.innerText || '').includes(ENTITY_NAME)) {
      const input = document.querySelector('#entity-search-q');
      const apply = Array.from(document.querySelectorAll('button')).find((b) => /^Apply filters$/i.test(b.textContent || ''));
      const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')?.set;
      setter?.call(input, ENTITY_NAME);
      input?.dispatchEvent(new Event('input', { bubbles: true }));
      apply?.click();
      await new Promise((r) => setTimeout(r, 800));
    }
  }, { ENTITY_NAME });
  await page.getByRole('button', { name: ENTITY_NAME }).first().click();
  await page.waitForFunction(
    () => /Selected entity/i.test(document.querySelector('.entity-monitoring')?.innerText || ''),
    null,
    { timeout: 15000 },
  ).catch(() => {});
}

async function runUiQuery(page, fromIso, toIso) {
  await page.locator('#entity-metric-from').fill(fromIso);
  await page.locator('#entity-metric-to').fill(toIso);
  await page.locator('#entity-metric-limit').fill('50');
  await page.getByRole('button', { name: /^Run observation query$/i }).click();
  return page.evaluate(async () => {
    for (let i = 0; i < 80; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const text = root?.innerText || '';
      const phase = root?.getAttribute('data-phase');
      if (phase === 'error' || /Observation state/i.test(text) || /No observations in this window/i.test(text)) {
        if (phase !== 'loading') break;
      }
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.entity-monitoring');
    const text = root?.innerText || '';
    const rows = Array.from(root?.querySelectorAll('table tbody tr') || []).map((tr) => {
      const cells = Array.from(tr.querySelectorAll('td')).map((td) => td.textContent?.trim() || '');
      return { timestamp: cells[0], value: cells[1], source: cells[2], sequence: cells[3], protocol: cells[4] };
    });
    const stateMatch = text.match(/Observation state\s+([A-Z_]+)/i);
    const freshnessMatch = text.match(/freshness\s+([A-Z_]+)/i);
    return {
      phase: root?.getAttribute('data-phase') || null,
      observationState: stateMatch?.[1] || null,
      freshness: freshnessMatch?.[1] || null,
      hasEmptyMessage: /No observations in this window/i.test(text),
      emptyNotZero: /Missing observations are not zero measurements/i.test(text),
      errorText: (root?.querySelector('[role="alert"]')?.textContent) || null,
      errorCode: root?.querySelector('[data-error-code]')?.getAttribute('data-error-code') || null,
      lastRequest: (text.match(/Last request\s+(\S+)/) || [])[1] || null,
      rows,
      text: text.slice(0, 3000),
    };
  });
}

async function apiQuery(page, { tenantId, entityId, fromIso, toIso }) {
  return page.evaluate(async ({ tenantId, entityId, fromIso, toIso, METRIC_ID }) => {
    const qs = new URLSearchParams({
      metricId: METRIC_ID,
      valueKind: 'NUMERIC',
      from: fromIso,
      to: toIso,
      limit: '50',
    });
    const res = await fetch(
      `/browser/api/v1/tenants/${tenantId}/entities/${entityId}/metric-observations?${qs}`,
      { credentials: 'include', headers: { accept: 'application/json' } },
    );
    let body = null;
    try { body = await res.json(); } catch { body = null; }
    return { status: res.status, body };
  }, { tenantId, entityId, fromIso, toIso, METRIC_ID });
}

const browser = await chromium.launch({ headless: true, args: ['--ignore-certificate-errors'] });
const context = await browser.newContext({ ignoreHTTPSErrors: true });
const page = await context.newPage();
const stepName = `scenario_${SCENARIO}`;
const exp = EXPECTED[SCENARIO];

try {
  if (!exp) throw new Error(`Unknown SCENARIO=${SCENARIO}`);
  const loggedIn = await login(page);
  if (!outcomes.steps.authenticated_settlement?.ok) {
    record('authenticated_settlement', loggedIn, { loggedIn, via: SCENARIO });
  }
  if (!loggedIn) throw new Error('authenticated_settlement failed');

  if (SCENARIO === 'auth_denial') {
    await openEntity(page);
    const from = iso(-120_000);
    const to = iso(5_000);
    const api = await apiQuery(page, { tenantId: TENANT_B, entityId: ENTITY_ID, fromIso: from, toIso: to });
    await page.screenshot({ path: path.join(OUT, exp.screenshot), fullPage: true }).catch(() => {});
    const denied = exp.http.includes(api.status)
      || ['ENTITY_NOT_FOUND', 'TENANT_ACCESS_DENIED', 'FORBIDDEN', 'NOT_FOUND', 'AUTHORIZATION_DENIED'].includes(api.body?.code);
    const ok = denied && api.status !== 200;
    record(stepName, ok, { expected: exp, api, note: 'Authorization denial must not present as measured success' });
    if (!ok) throw new Error(`${stepName} failed`);
  } else if (SCENARIO === 'unavailable') {
    await openEntity(page);
    const from = iso(-120_000);
    const to = iso(5_000);
    const api = await apiQuery(page, { tenantId: TENANT_A, entityId: ENTITY_ID, fromIso: from, toIso: to });
    const ui = await runUiQuery(page, from, to);
    await page.screenshot({ path: path.join(OUT, exp.screenshot), fullPage: true }).catch(() => {});
    // Exact contract: browser gateway must surface 503 DATABASE_UNAVAILABLE — not empty 403/FORBIDDEN.
    const apiOk = api.status === 503 && api.body?.code === 'DATABASE_UNAVAILABLE';
    const uiOk = ui.phase === 'error'
      && ui.errorCode === 'SOURCE_UNAVAILABLE'
      && /temporarily unavailable/i.test(ui.errorText || '')
      && ui.errorCode !== 'FORBIDDEN'
      && !ui.hasEmptyMessage
      && ui.rows.length === 0
      && notDeviceDown(ui.text);
    const ok = apiOk && uiOk;
    record(stepName, ok, {
      expected: exp,
      api,
      ui,
      note: 'Unavailable must not satisfy measured, empty-window, or authorization-denial success',
    });
    if (!ok) throw new Error(`${stepName} failed`);
  } else if (SCENARIO === 'empty') {
    await openEntity(page);
    const from = '2020-01-01T00:00:00.000Z';
    const to = '2020-01-01T01:00:00.000Z';
    const api = await apiQuery(page, { tenantId: TENANT_A, entityId: ENTITY_ID, fromIso: from, toIso: to });
    const ui = await runUiQuery(page, from, to);
    await page.screenshot({ path: path.join(OUT, exp.screenshot), fullPage: true }).catch(() => {});
    const apiOk = api.status === 200
      && api.body?.observationState === 'NO_DATA'
      && api.body?.freshness === 'MISSING'
      && Array.isArray(api.body?.observations)
      && api.body.observations.length === 0;
    const uiOk = (ui.hasEmptyMessage || ui.observationState === 'NO_DATA')
      && ui.emptyNotZero
      && ui.rows.length === 0
      && ui.phase !== 'error'
      && notDeviceDown(ui.text);
    const ok = apiOk && uiOk;
    record(stepName, ok, { expected: exp, api, ui, note: 'Error must not satisfy empty-window success' });
    if (!ok) throw new Error(`${stepName} failed`);
  } else {
    await openEntity(page);
    const from = iso(-900_000);
    const to = iso(5_000);
    const api = await apiQuery(page, { tenantId: TENANT_A, entityId: ENTITY_ID, fromIso: from, toIso: to });
    const ui = await runUiQuery(page, from, to);
    await page.screenshot({ path: path.join(OUT, exp.screenshot), fullPage: true }).catch(() => {});
    const apiOk = api.status === 200
      && api.body?.observationState === exp.observationState
      && api.body?.freshness === exp.freshness
      && api.body.observations?.some((r) => Number(r.value) === exp.value);
    const uiOk = ui.observationState === exp.observationState
      && ui.freshness === exp.freshness
      && ui.rows.some((r) => valueMatches(r.value, exp.value))
      && ui.phase !== 'error'
      && notDeviceDown(ui.text);
    const ok = apiOk && uiOk;
    record(stepName, ok, { expected: exp, api, ui });
    if (!ok) throw new Error(`${stepName} failed`);
  }
} catch (err) {
  record(stepName, false, { message: String(err?.message || err), stack: err?.stack });
  record('fatal', false, { scenario: SCENARIO, message: String(err?.message || err) });
  await page.screenshot({ path: path.join(OUT, `fatal-${SCENARIO}.png`), fullPage: true }).catch(() => {});
} finally {
  const MANDATORY = [
    'authenticated_settlement',
    'scenario_nonzero',
    'scenario_zero',
    'scenario_empty',
    'scenario_stale',
    'scenario_unavailable',
    'scenario_auth_denial',
  ];
  outcomes.finished_at = new Date().toISOString();
  outcomes.last_scenario = SCENARIO;
  const scored = MANDATORY.map((s) => outcomes.steps[s]).filter(Boolean);
  const pending = MANDATORY.filter((s) => !(s in outcomes.steps));
  outcomes.summary = {
    mandatoryTotal: MANDATORY.length,
    recorded: scored.length,
    passed: scored.filter((s) => s.ok).length,
    failed: scored.filter((s) => !s.ok).length,
    pending,
    allSteps: Object.keys(outcomes.steps),
  };
  fs.writeFileSync(outcomesPath, JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary, scenario: SCENARIO }));
  await browser.close();
  const thisOk = outcomes.steps[stepName]?.ok;
  process.exit(thisOk ? 0 : 1);
}
