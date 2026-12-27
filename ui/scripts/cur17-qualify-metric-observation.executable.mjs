/**
 * CUR-17 metric observation UI qualification — operator-initiated query.
 * Distinguishes empty observation from measured values; does not claim producer E2E.
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/metric-obs';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const ENTITY_NAME = 'synthetic-router-a1';
const MANDATORY = [
  'authenticated_settlement',
  'inventory_ready',
  'metric_query_executed',
  'metric_empty_or_measured_semantics',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = { campaign: 'CUR-17-METRIC-OBSERVATION', started_at: new Date().toISOString(), steps: {} };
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
      return { ok: s.ok && m.ok };
    });
    if (settled.ok) break;
    await page.waitForTimeout(250);
  }
  record('authenticated_settlement', !!settled?.ok, settled);
  if (!settled?.ok) throw new Error('authenticated_settlement failed');

  await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  await page.waitForSelector('.entity-monitoring', { timeout: 30000 });
  const ready = await page.evaluate(async () => {
    for (let i = 0; i < 60; i += 1) {
      const text = document.querySelector('.entity-monitoring')?.innerText || '';
      if (/synthetic-router-a1/i.test(text)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    return /synthetic-router-a1/i.test(document.querySelector('.entity-monitoring')?.innerText || '');
  });
  record('inventory_ready', ready, { ready });
  if (!ready) throw new Error('inventory_ready failed');

  await page.getByRole('button', { name: ENTITY_NAME }).first().click();
  await page.waitForFunction(() => /Selected entity/i.test(document.querySelector('.entity-monitoring')?.innerText || ''), null, { timeout: 15000 }).catch(() => {});

  // Use a recent ISO window; empty observations are acceptable and must not become zeros.
  const now = new Date();
  const from = new Date(now.getTime() - 60 * 60 * 1000).toISOString();
  const to = now.toISOString();
  await page.locator('#entity-metric-from').fill(from);
  await page.locator('#entity-metric-to').fill(to);
  await page.locator('#entity-metric-limit').fill('50');
  await page.getByRole('button', { name: /^Run observation query$/i }).click();

  const metricDom = await page.evaluate(async () => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const text = root?.innerText || '';
      const phase = root?.getAttribute('data-phase');
      if (/Last request\s+\/api\/v1\/tenants\/.+\/metric-observations/i.test(text)
        || /No observations in this window/i.test(text)
        || /Observation state/i.test(text)
        || phase === 'error'
        || phase === 'empty'
        || phase === 'ready') {
        // Prefer waiting until request path reflects observations or empty/error messaging appears.
        if (/metric-observations/i.test(text) || /No observations in this window/i.test(text) || phase === 'error') {
          break;
        }
      }
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.entity-monitoring');
    const text = root?.innerText || '';
    const rows = Array.from(root?.querySelectorAll('table tbody tr') || []).map((tr) => tr.innerText);
    return {
      phase: root?.getAttribute('data-phase') || null,
      freshness: root?.getAttribute('data-freshness') || null,
      lastRequest: (text.match(/Last request\s+(\S+)/) || [])[1] || null,
      hasEmptyMessage: /No observations in this window/i.test(text),
      emptyNotZero: /Missing observations are not zero measurements/i.test(text),
      // "are not device-down" is correct empty semantics; only affirmative DOWN claims fail.
      notDeviceDown: !/\b(DEVICE_DOWN|HOST_DOWN)\b/.test(text)
        && !/\bdevice down\b/i.test(text.replace(/not device-down/gi, '').replace(/not device down/gi, '')),
      hasObservationState: /Observation state/i.test(text),
      observationRows: rows.slice(0, 20),
      errorText: (root?.querySelector('[role="alert"]')?.textContent) || null,
      text: text.slice(0, 2500),
    };
  });
  await page.screenshot({ path: path.join(OUT, '01-metric-query-result.png'), fullPage: true }).catch(() => {});

  const executed = /metric-observations/i.test(metricDom.lastRequest || '')
    || metricDom.hasEmptyMessage
    || metricDom.hasObservationState
    || !!metricDom.errorText;
  record('metric_query_executed', executed, metricDom);
  if (!executed) throw new Error('metric_query_executed failed');

  // Semantics: empty observation must not present fabricated zeros as measurements;
  // authorization errors must not look empty-success; measured rows if present are table rows.
  const semanticsOk = metricDom.notDeviceDown
    && (
      (metricDom.hasEmptyMessage && metricDom.emptyNotZero)
      || (metricDom.observationRows.length > 0 && metricDom.hasObservationState)
      || (metricDom.phase === 'error' && !!metricDom.errorText && !/empty inventory/i.test(metricDom.errorText || ''))
    );
  record('metric_empty_or_measured_semantics', semanticsOk, {
    mode: metricDom.hasEmptyMessage
      ? 'EMPTY_OBSERVATION'
      : (metricDom.observationRows.length > 0 ? 'MEASURED_OR_TABULAR' : (metricDom.phase === 'error' ? 'ERROR' : 'UNKNOWN')),
    ...metricDom,
    producerE2EClaimed: false,
  });
  if (!semanticsOk) throw new Error('metric_empty_or_measured_semantics failed');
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
  fs.writeFileSync(path.join(OUT, 'CUR17-METRIC-OBSERVATION-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
