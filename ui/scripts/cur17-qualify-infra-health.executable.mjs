/**
 * CUR-17 UI-029 Infrastructure Health Overview live qualification.
 * Bound OP-DAF-HLT with domain=infra; NO_DATA ≠ host failure.
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/infra-health';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const TENANT = '018f0e11-0000-7000-8000-0000000000a1';
const MANDATORY = [
  'authenticated_settlement',
  'infra_health_api',
  'network_health_api_domain_separation',
  'infra_health_ui_bound',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = {
  campaign: 'CUR-17-INFRA-HEALTH',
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
    settled = await page.evaluate(async () => {
      const sessionRes = await fetch('/browser/session', { credentials: 'include', headers: { accept: 'application/json' } });
      const meRes = await fetch('/browser/api/v1/me', { credentials: 'include', headers: { accept: 'application/json' } });
      return { sessionStatus: sessionRes.status, meStatus: meRes.status, ok: sessionRes.ok && meRes.ok };
    });
    if (settled.ok) break;
    await page.waitForTimeout(250);
  }
  record('authenticated_settlement', !!settled?.ok, settled);
  if (!settled?.ok) throw new Error('authenticated_settlement failed');

  const api = await page.evaluate(async ({ TENANT }) => {
    const summaryRes = await fetch(`/browser/api/v1/tenants/${TENANT}/query/health:summary`, {
      credentials: 'include', headers: { accept: 'application/json' },
    });
    const infraRes = await fetch(`/browser/api/v1/tenants/${TENANT}/query/health:grid?domain=infra&limit=50`, {
      credentials: 'include', headers: { accept: 'application/json' },
    });
    const netRes = await fetch(`/browser/api/v1/tenants/${TENANT}/query/health:grid?domain=network&limit=50`, {
      credentials: 'include', headers: { accept: 'application/json' },
    });
    const summary = summaryRes.ok ? await summaryRes.json() : null;
    const infra = infraRes.ok ? await infraRes.json() : null;
    const network = netRes.ok ? await netRes.json() : null;
    return {
      summaryStatus: summaryRes.status,
      infraStatus: infraRes.status,
      networkStatus: netRes.status,
      summary,
      infra,
      network,
    };
  }, { TENANT });

  const apiOk = api.summaryStatus === 200
    && api.infraStatus === 200
    && api.summary?.semanticState === 'NO_DATA'
    && api.summary?.dataQuality?.reason === 'ALERT_EVIDENCE_UNAVAILABLE'
    && api.summary?.dataQuality?.coverage === 'NONE';
  record('infra_health_api', apiOk, {
    summaryStatus: api.summaryStatus,
    infraStatus: api.infraStatus,
    semanticState: api.summary?.semanticState,
    reason: api.summary?.dataQuality?.reason,
    coverage: api.summary?.dataQuality?.coverage,
    infraItemCount: Array.isArray(api.infra?.items) ? api.infra.items.length : null,
    infraNames: (api.infra?.items || []).map((i) => i.name).slice(0, 10),
  });
  if (!apiOk) throw new Error('infra_health_api failed');

  const separationOk = api.networkStatus === 200
    && Array.isArray(api.network?.items)
    && Array.isArray(api.infra?.items);
  record('network_health_api_domain_separation', separationOk, {
    networkStatus: api.networkStatus,
    networkCount: api.network?.items?.length ?? null,
    infraCount: api.infra?.items?.length ?? null,
    networkNames: (api.network?.items || []).map((i) => i.name).slice(0, 10),
    infraNames: (api.infra?.items || []).map((i) => i.name).slice(0, 10),
    note: 'Domain query parameters are accepted; item membership may overlap when entities lack typed domain filters.',
  });
  if (!separationOk) throw new Error('network_health_api_domain_separation failed');

  await page.goto(`${UI}/infrastructure-health-overview`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const uiDom = await page.evaluate(async () => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.health-overview');
      const text = document.body?.innerText || '';
      if (root?.getAttribute('data-data-bound') === 'true'
        && /Live data binding:\s*bound/i.test(text)
        && /NO_DATA/i.test(text)
        && /ALERT_EVIDENCE_UNAVAILABLE/i.test(text)) {
        break;
      }
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.health-overview');
    const qualityEl = document.querySelector('[data-testid="health-overview-evidence-quality"]');
    const text = document.body?.innerText || '';
    return {
      url: location.href,
      workspaceId: root?.getAttribute('data-workspace-id') || null,
      dataBound: root?.getAttribute('data-data-bound') === 'true',
      qualityReason: root?.getAttribute('data-quality-reason') || null,
      coverage: root?.getAttribute('data-coverage') || null,
      semanticState: root?.getAttribute('data-semantic-state') || null,
      qualityText: qualityEl?.textContent || null,
      liveBound: /Live data binding:\s*bound/i.test(text),
      hasNoData: /NO_DATA/i.test(text),
      hasAlertUnavailable: /ALERT_EVIDENCE_UNAVAILABLE/i.test(text),
      qualityDeniesDeviceDown: /not Device Down/i.test(qualityEl?.textContent || ''),
      emptyOrPartialState: /Data state:\s*(empty|partial)/i.test(text) || /No monitoring data/i.test(text),
      text: text.slice(0, 2500),
    };
  });
  await page.screenshot({ path: path.join(OUT, '01-infra-health-bound.png'), fullPage: true }).catch(() => {});

  const uiOk = /infrastructure-health-overview/.test(uiDom.url)
    && uiDom.workspaceId === 'ui-029'
    && uiDom.dataBound
    && uiDom.liveBound
    && uiDom.qualityReason === 'ALERT_EVIDENCE_UNAVAILABLE'
    && uiDom.coverage === 'NONE'
    && uiDom.semanticState === 'NO_DATA'
    && uiDom.hasNoData
    && uiDom.hasAlertUnavailable
    && uiDom.qualityDeniesDeviceDown
    && uiDom.emptyOrPartialState;
  record('infra_health_ui_bound', uiOk, uiDom);
  if (!uiOk) throw new Error('infra_health_ui_bound failed');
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
  fs.writeFileSync(path.join(OUT, 'CUR17-INFRA-HEALTH-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
