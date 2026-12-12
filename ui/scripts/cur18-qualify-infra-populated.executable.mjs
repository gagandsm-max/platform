/**
 * CUR-18 UI-029 populated Infrastructure Health qualification.
 * Exact network vs infra membership with CONTROLLED_FIXTURE entities.
 * Missing alert evidence remains NO_DATA — never Device Down.
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/infra-populated';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const TENANT = '018f0e11-0000-7000-8000-0000000000a1';
const NETWORK_NAME = 'synthetic-router-a1';
const INFRA_NAME = 'synthetic-linux-host-a1';
const NETWORK_ID = '018f0e11-0000-7000-8000-0000000000e1';
const INFRA_ID = '018f0e11-0000-7000-8000-0000000000e2';
const MANDATORY = [
  'authenticated_settlement',
  'network_grid_exact_membership',
  'infra_grid_exact_membership',
  'infra_ui_renders_host',
  'network_ui_renders_device',
  'missing_evidence_not_device_failure',
  'entity_selection_navigation',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = {
  campaign: 'CUR-18-INFRA-POPULATED',
  started_at: new Date().toISOString(),
  evidence_class: 'CONTROLLED_FIXTURE',
  producer_e2e_claimed: false,
  deployment: { ui: UI, tenant: TENANT },
  steps: {},
};
function record(step, ok, detail) {
  outcomes.steps[step] = { ok: !!ok, detail, at: new Date().toISOString() };
  console.log(JSON.stringify({ step, ok: !!ok, detail }));
}

function namesOf(items) {
  return (items || []).map((i) => i.name).sort();
}
function idsOf(items) {
  return (items || []).map((i) => i.entityId || i.id).sort();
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
    return {
      summaryStatus: summaryRes.status,
      infraStatus: infraRes.status,
      networkStatus: netRes.status,
      summary: summaryRes.ok ? await summaryRes.json() : null,
      infra: infraRes.ok ? await infraRes.json() : null,
      network: netRes.ok ? await netRes.json() : null,
    };
  }, { TENANT });

  const netNames = namesOf(api.network?.items);
  const infraNames = namesOf(api.infra?.items);
  const netOk = api.networkStatus === 200
    && netNames.length === 1
    && netNames[0] === NETWORK_NAME
    && (api.network.items[0].semanticState === 'NO_DATA' || api.network.items[0].status === 'NO_DATA'
      || api.network.items.every((i) => (i.semanticState || i.status) === 'NO_DATA'));
  record('network_grid_exact_membership', netOk, {
    networkStatus: api.networkStatus,
    expected: [NETWORK_NAME],
    observedNames: netNames,
    observedIds: idsOf(api.network?.items),
    items: api.network?.items,
  });
  if (!netOk) throw new Error('network_grid_exact_membership failed');

  const infraOk = api.infraStatus === 200
    && infraNames.length === 1
    && infraNames[0] === INFRA_NAME
    && api.infra.items.every((i) => (i.semanticState || i.status || 'NO_DATA') === 'NO_DATA');
  record('infra_grid_exact_membership', infraOk, {
    infraStatus: api.infraStatus,
    expected: [INFRA_NAME],
    observedNames: infraNames,
    observedIds: idsOf(api.infra?.items),
    items: api.infra?.items,
    note: 'Domain separation proven by exact populated membership, not empty infra alone.',
  });
  if (!infraOk) throw new Error('infra_grid_exact_membership failed');

  await page.goto(`${UI}/infrastructure-health-overview`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const infraUi = await page.evaluate(async ({ INFRA_NAME }) => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.health-overview');
      const text = document.body?.innerText || '';
      if (root?.getAttribute('data-data-bound') === 'true' && text.includes(INFRA_NAME)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.health-overview');
    const qualityEl = document.querySelector('[data-testid="health-overview-evidence-quality"]');
    const text = document.body?.innerText || '';
    const rowLabels = Array.from(document.querySelectorAll('.health-overview__primary'))
      .map((el) => el.textContent?.trim())
      .filter(Boolean);
    return {
      url: location.href,
      workspaceId: root?.getAttribute('data-workspace-id') || null,
      dataBound: root?.getAttribute('data-data-bound') === 'true',
      qualityReason: root?.getAttribute('data-quality-reason') || null,
      coverage: root?.getAttribute('data-coverage') || null,
      semanticState: root?.getAttribute('data-semantic-state') || null,
      qualityText: qualityEl?.textContent || null,
      hasHost: text.includes(INFRA_NAME),
      rowLabels,
      qualityDeniesDeviceDown: /not Device Down/i.test(qualityEl?.textContent || ''),
      text: text.slice(0, 2500),
    };
  }, { INFRA_NAME });
  await page.screenshot({ path: path.join(OUT, '01-infra-populated.png'), fullPage: true }).catch(() => {});

  const infraUiOk = /infrastructure-health-overview/.test(infraUi.url)
    && infraUi.workspaceId === 'ui-029'
    && infraUi.dataBound
    && infraUi.hasHost
    && infraUi.rowLabels.includes(INFRA_NAME)
    && infraUi.qualityReason === 'ALERT_EVIDENCE_UNAVAILABLE'
    && infraUi.semanticState === 'NO_DATA'
    && infraUi.qualityDeniesDeviceDown;
  record('infra_ui_renders_host', infraUiOk, infraUi);
  if (!infraUiOk) throw new Error('infra_ui_renders_host failed');

  await page.goto(`${UI}/network-health-overview`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const netUi = await page.evaluate(async ({ NETWORK_NAME }) => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.health-overview');
      const text = document.body?.innerText || '';
      if (root?.getAttribute('data-data-bound') === 'true' && text.includes(NETWORK_NAME)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.health-overview');
    const text = document.body?.innerText || '';
    const rowLabels = Array.from(document.querySelectorAll('.health-overview__primary'))
      .map((el) => el.textContent?.trim())
      .filter(Boolean);
    return {
      url: location.href,
      workspaceId: root?.getAttribute('data-workspace-id') || null,
      dataBound: root?.getAttribute('data-data-bound') === 'true',
      semanticState: root?.getAttribute('data-semantic-state') || null,
      hasDevice: text.includes(NETWORK_NAME),
      lacksInfraHost: !text.includes('synthetic-linux-host-a1'),
      rowLabels,
      text: text.slice(0, 2000),
    };
  }, { NETWORK_NAME });
  await page.screenshot({ path: path.join(OUT, '02-network-populated.png'), fullPage: true }).catch(() => {});

  const netUiOk = /network-health-overview/.test(netUi.url)
    && netUi.dataBound
    && netUi.hasDevice
    && netUi.rowLabels.includes(NETWORK_NAME)
    && netUi.lacksInfraHost
    && netUi.semanticState === 'NO_DATA';
  record('network_ui_renders_device', netUiOk, netUi);
  if (!netUiOk) throw new Error('network_ui_renders_device failed');

  const notFailure = api.summaryStatus === 200
    && api.summary?.semanticState === 'NO_DATA'
    && api.summary?.dataQuality?.reason === 'ALERT_EVIDENCE_UNAVAILABLE'
    && infraUi.qualityDeniesDeviceDown
    && !/\bDEVICE_DOWN\b/.test(infraUi.text)
    && !/\bHOST_DOWN\b/.test(infraUi.text);
  record('missing_evidence_not_device_failure', notFailure, {
    summarySemantic: api.summary?.semanticState,
    reason: api.summary?.dataQuality?.reason,
    infraItemStates: (api.infra?.items || []).map((i) => i.semanticState || i.status),
    networkItemStates: (api.network?.items || []).map((i) => i.semanticState || i.status),
  });
  if (!notFailure) throw new Error('missing_evidence_not_device_failure failed');

  await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const nav = await page.evaluate(async ({ NETWORK_NAME, INFRA_NAME, NETWORK_ID, INFRA_ID }) => {
    for (let i = 0; i < 80; i += 1) {
      const text = document.querySelector('.entity-monitoring')?.innerText || '';
      if (text.includes(NETWORK_NAME) || text.includes(INFRA_NAME)) break;
      await new Promise((r) => setTimeout(r, 250));
    }
    const clickByName = async (name) => {
      const btn = Array.from(document.querySelectorAll('button')).find((b) => b.textContent?.trim() === name);
      if (btn) btn.click();
      await new Promise((r) => setTimeout(r, 400));
      const text = document.querySelector('.entity-monitoring')?.innerText || '';
      return {
        selected: /Selected entity/i.test(text),
        textSlice: text.slice(0, 1200),
        hasName: text.includes(name),
      };
    };
    const host = await clickByName(INFRA_NAME);
    // host may be on page 2; search if needed
    let hostResult = host;
    if (!host.hasName && !host.selected) {
      const input = document.querySelector('#entity-search-q');
      const apply = Array.from(document.querySelectorAll('button')).find((b) => /^Apply filters$/i.test(b.textContent || ''));
      if (input && apply) {
        input.value = INFRA_NAME;
        input.dispatchEvent(new Event('input', { bubbles: true }));
        apply.click();
        await new Promise((r) => setTimeout(r, 800));
        hostResult = await clickByName(INFRA_NAME);
      }
    }
    const clear = Array.from(document.querySelectorAll('button')).find((b) => /^Clear filters$/i.test(b.textContent || ''));
    if (clear) clear.click();
    await new Promise((r) => setTimeout(r, 600));
    const router = await clickByName(NETWORK_NAME);
    return {
      hostResult,
      router,
      networkIdExpected: NETWORK_ID,
      infraIdExpected: INFRA_ID,
    };
  }, { NETWORK_NAME, INFRA_NAME, NETWORK_ID, INFRA_ID });
  await page.screenshot({ path: path.join(OUT, '03-inventory-selection.png'), fullPage: true }).catch(() => {});

  const navOk = !!nav.hostResult?.selected && !!nav.router?.selected
    && /LINUX_HOST|synthetic-linux-host-a1/i.test(nav.hostResult.textSlice)
    && /NETWORK_DEVICE|synthetic-router-a1/i.test(nav.router.textSlice);
  record('entity_selection_navigation', navOk, nav);
  if (!navOk) throw new Error('entity_selection_navigation failed');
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
  fs.writeFileSync(path.join(OUT, 'CUR18-INFRA-POPULATED-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
