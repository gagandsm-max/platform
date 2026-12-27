/**
 * CUR-15 populated controlled-fixture oracle — fixture-backed, not alert-production E2E.
 * Expects STORAGE_ONLY_NO_EVALUATION + membership revision c1-v1-u* after fixture insert.
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/populated';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const TENANT = '018f0e11-0000-7000-8000-0000000000a1';
const SUBJECT = '018f0e11-0000-7000-8000-0000000000aa';
const ALERT = '018f0e11-0000-7000-8000-0000000000c9';
const MANDATORY = [
  'authenticated_settlement',
  'alert_list_populated_storage_only',
  'alert_console_populated_storage_only',
  'version_bump_still_storage_only',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = {
  campaign: 'CUR-15-ORACLE-POPULATED-FIXTURE',
  master_dispatch: '7382145042',
  scope: 'CONTROLLED_FIXTURE_NOT_ALERT_PRODUCTION_E2E',
  started_at: new Date().toISOString(),
  deployment: { ui: UI, tenant: TENANT },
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
    settled = await page.evaluate(async ({ SUBJECT, TENANT }) => {
      const sessionRes = await fetch('/browser/session', { credentials: 'include', headers: { accept: 'application/json' } });
      const meRes = await fetch('/browser/api/v1/me', { credentials: 'include', headers: { accept: 'application/json' } });
      const session = await sessionRes.json().catch(() => null);
      const me = await meRes.json().catch(() => null);
      const ok = sessionRes.status === 200 && meRes.status === 200
        && session?.authenticated === true && session?.subjectId === SUBJECT
        && me?.authenticated === true && me?.subjectId === SUBJECT
        && Array.isArray(me?.tenantScopes) && me.tenantScopes.includes(TENANT);
      return { ok, sessionStatus: sessionRes.status, meStatus: meRes.status };
    }, { SUBJECT, TENANT });
    if (settled.ok) break;
    await page.waitForTimeout(250);
  }
  record('authenticated_settlement', settled?.ok === true, settled);
  if (!settled?.ok) throw new Error('mandatory authenticated_settlement failed');

  const list = await page.evaluate(async ({ TENANT }) => {
    const res = await fetch(`/browser/api/v1/tenants/${TENANT}/alerts?limit=50`, {
      credentials: 'include',
      headers: { accept: 'application/json' },
    });
    const text = await res.text();
    let body = null;
    try { body = JSON.parse(text); } catch {}
    return { status: res.status, etag: res.headers.get('etag'), body, raw: text.slice(0, 4000) };
  }, { TENANT });
  const dq = list.body?.dataQuality || {};
  const rev = list.body?.collectionRevision || '';
  const items = list.body?.items || [];
  const listOk = list.status === 200
    && items.some((a) => a.alertId === ALERT || a.alert_id === ALERT || a.id === ALERT || a.alertKey === 'fixture/synthetic-router-a1/cpu')
    && dq.coverage === 'UNEVALUATED'
    && dq.freshness === 'UNEVALUATED'
    && dq.reason === 'STORAGE_ONLY_NO_EVALUATION'
    && dq.storeAvailable === true
    && /^c1-v1-u\d+$/.test(rev)
    && (list.etag === `W/"${rev}"` || list.etag === `"${rev}"`);
  record('alert_list_populated_storage_only', listOk, {
    ...list,
    required: { reason: 'STORAGE_ONLY_NO_EVALUATION', coverage: 'UNEVALUATED', revisionPrefix: 'c1-v1-u' },
  });
  if (!listOk) throw new Error('mandatory alert_list_populated_storage_only failed');

  const alertNav = await page.goto(`${UI}/alert-console`, { waitUntil: 'domcontentloaded', timeout: 60000 })
    .then((r) => ({ ok: true, status: r?.status() }))
    .catch((err) => ({ ok: false, error: String(err?.message || err) }));
  if (!alertNav.ok) throw new Error('alert-console navigation failed');
  await page.waitForSelector('.alert-console[data-store="available"]', { timeout: 30000 }).catch(() => {});
  const consoleDom = await page.evaluate(async () => {
    const root = document.querySelector('.alert-console');
    for (let i = 0; i < 40; i += 1) {
      const text = root?.innerText || '';
      if (/STORAGE_ONLY_NO_EVALUATION/i.test(text) && /fixture\/synthetic-router-a1\/cpu/i.test(text)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const qualityEl = document.querySelector('[data-testid="alert-console-evidence-quality"]');
    return {
      store: root?.getAttribute('data-store') || null,
      freshness: root?.getAttribute('data-freshness') || null,
      coverage: root?.getAttribute('data-coverage') || null,
      qualityReason: root?.getAttribute('data-quality-reason') || null,
      collectionRevision: root?.getAttribute('data-collection-revision') || null,
      qualityText: qualityEl?.textContent || null,
      text: (root?.innerText || '').slice(0, 2500),
    };
  });
  // Screenshot only after authenticated alert console data settled with visible quality.
  await page.screenshot({ path: path.join(OUT, '01-alert-console-populated.png'), fullPage: true }).catch(() => {});
  const consoleOk = consoleDom.store === 'available'
    && consoleDom.freshness === 'UNEVALUATED'
    && consoleDom.coverage === 'UNEVALUATED'
    && consoleDom.qualityReason === 'STORAGE_ONLY_NO_EVALUATION'
    && /^c1-v1-u\d+$/.test(consoleDom.collectionRevision || '')
    && /STORAGE_ONLY_NO_EVALUATION/i.test(consoleDom.qualityText || '')
    && /STORAGE_ONLY_NO_EVALUATION/i.test(consoleDom.text)
    && /fixture\/synthetic-router-a1\/cpu/i.test(consoleDom.text)
    && /DEGRADED/i.test(consoleDom.text)
    && /MAJOR/i.test(consoleDom.text)
    && !/EMPTY_STORAGE_NO_EVALUATION/i.test(consoleDom.text)
    && !/Authoritative empty result from available alert_current/i.test(consoleDom.text)
    && !/FULL customer monitoring coverage|coverage\s*[:=]\s*FULL/i.test(consoleDom.text);
  record('alert_console_populated_storage_only', consoleOk, consoleDom);
  if (!consoleOk) throw new Error('mandatory alert_console_populated_storage_only failed');

  // Meaningful content change: bump version 1 -> 3 via API-visible revision (SQL applied outside; verify via readback after host signals).
  const bumpMarker = path.join(OUT, 'VERSION_BUMP_REQUESTED.json');
  fs.writeFileSync(bumpMarker, JSON.stringify({ request: 'UPDATE version=3 for fixture alert', alertId: ALERT, at: new Date().toISOString() }));
  let bump = null;
  for (let i = 0; i < 80; i += 1) {
    bump = await page.evaluate(async ({ TENANT }) => {
      const res = await fetch(`/browser/api/v1/tenants/${TENANT}/alerts?limit=50`, {
        credentials: 'include',
        headers: { accept: 'application/json' },
      });
      const body = await res.json().catch(() => null);
      return {
        status: res.status,
        etag: res.headers.get('etag'),
        revision: body?.collectionRevision,
        reason: body?.dataQuality?.reason,
        coverage: body?.dataQuality?.coverage,
        freshness: body?.dataQuality?.freshness,
      };
    }, { TENANT });
    if (bump?.revision && /^c1-v3-u\d+$/.test(bump.revision)) break;
    await page.waitForTimeout(250);
  }
  const bumpApiOk = bump?.status === 200
    && bump.reason === 'STORAGE_ONLY_NO_EVALUATION'
    && bump.coverage === 'UNEVALUATED'
    && bump.freshness === 'UNEVALUATED'
    && /^c1-v3-u\d+$/.test(bump.revision || '');
  if (!bumpApiOk) {
    record('version_bump_still_storage_only', false, bump);
    throw new Error('mandatory version_bump_still_storage_only failed (API)');
  }
  // Reload console and require UI to reflect the bumped collection revision.
  await page.goto(`${UI}/alert-console`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  await page.waitForSelector('.alert-console[data-store="available"]', { timeout: 30000 }).catch(() => {});
  const afterBumpDom = await page.evaluate(async (expectedRevPrefix) => {
    const root = document.querySelector('.alert-console');
    for (let i = 0; i < 40; i += 1) {
      const rev = root?.getAttribute('data-collection-revision') || '';
      const text = root?.innerText || '';
      if (rev.startsWith(expectedRevPrefix) && /STORAGE_ONLY_NO_EVALUATION/i.test(text)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    return {
      collectionRevision: root?.getAttribute('data-collection-revision') || null,
      qualityReason: root?.getAttribute('data-quality-reason') || null,
      text: (root?.innerText || '').slice(0, 2000),
    };
  }, 'c1-v3-u');
  await page.screenshot({ path: path.join(OUT, '02-alert-console-after-revision-bump.png'), fullPage: true }).catch(() => {});
  const bumpOk = bumpApiOk
    && /^c1-v3-u\d+$/.test(afterBumpDom.collectionRevision || '')
    && afterBumpDom.qualityReason === 'STORAGE_ONLY_NO_EVALUATION'
    && /STORAGE_ONLY_NO_EVALUATION/i.test(afterBumpDom.text)
    && new RegExp(afterBumpDom.collectionRevision.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).test(afterBumpDom.text);
  record('version_bump_still_storage_only', bumpOk, { api: bump, ui: afterBumpDom });
  if (!bumpOk) throw new Error('mandatory version_bump_still_storage_only failed (UI reflection)');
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
  fs.writeFileSync(path.join(OUT, 'CUR15-POPULATED-FIXTURE-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
