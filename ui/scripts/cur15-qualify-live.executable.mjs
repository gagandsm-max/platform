/**
 * CUR-15 executable browser oracle — Master 7382145042 corrections.
 * - Wait for settled authenticated session/me before API oracles
 * - Exact available+UNEVALUATED empty-state (not available|unavailable)
 * - Registered inventory/health route content checks
 * - Mandatory PKCE; health-grid NO_DATA semantics; no silent nav failures
 * - Missing/failed steps remain visible in outcomes
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser';
const UI = process.env.UI_BASE || 'https://127.0.0.1:23010';
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const TENANT = '018f0e11-0000-7000-8000-0000000000a1';
const TENANT_B = '018f0e11-0000-7000-8000-0000000000b1';
const ENTITY = '018f0e11-0000-7000-8000-0000000000e1';
const SUBJECT = '018f0e11-0000-7000-8000-0000000000aa';
const MANDATORY = [
  'anonymous_ui',
  'idp_login_page',
  'post_login_ui',
  'browser_session',
  'api_me',
  'health_readback',
  'inventory_filters',
  'alert_list_empty_unevaluated',
  'alert_cross_tenant_denied',
  'alert_console_functional',
  'inventory_route_functional',
  'health_route_functional',
];

fs.mkdirSync(OUT, { recursive: true });
const outcomes = {
  campaign: 'CUR-15-ORACLE-EXECUTION',
  master_dispatch: '7382145042',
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
  await page.screenshot({ path: path.join(OUT, '01-anonymous.png'), fullPage: true });
  const signIn = page.getByRole('button', { name: /sign in/i }).or(page.getByRole('link', { name: /sign in/i }));
  const signInVisible = (await signIn.count()) > 0 && await signIn.first().isVisible();
  record('anonymous_ui', signInVisible, { url: page.url(), signInVisible });
  if (!signInVisible) throw new Error('mandatory anonymous_ui failed: Sign in not visible');

  await signIn.first().click();
  await page.waitForURL(/auth\.platform\.test|openid-connect\/auth|login-actions/, { timeout: 60000 });
  const idpUrl = page.url();
  const pkce = idpUrl.includes('code_challenge_method=S256') && idpUrl.includes('code_challenge=');
  record('idp_login_page', pkce, { url: idpUrl, pkce });
  if (!pkce) throw new Error('mandatory idp_login_page failed: PKCE S256 missing');

  await page.locator('#username, input[name="username"]').first().fill(USER);
  await page.locator('#password, input[name="password"]').first().fill(PASS);
  await page.locator('#kc-login, button[type="submit"]').first().click();
  await page.waitForURL((url) => String(url).startsWith(UI) && !String(url).includes('/login/oauth2/code/'), { timeout: 90000 });
  await page.screenshot({ path: path.join(OUT, '02-post-login.png'), fullPage: true });
  record('post_login_ui', page.url().startsWith(UI), { url: page.url() });

  // Settled authenticated data — poll until session and /me agree.
  let settled = null;
  for (let i = 0; i < 30; i += 1) {
    settled = await page.evaluate(async ({ SUBJECT, TENANT }) => {
      const sessionRes = await fetch('/browser/session', { credentials: 'include', headers: { accept: 'application/json' } });
      const meRes = await fetch('/browser/api/v1/me', { credentials: 'include', headers: { accept: 'application/json' } });
      const sessionText = await sessionRes.text();
      const meText = await meRes.text();
      let session = null; let me = null;
      try { session = JSON.parse(sessionText); } catch {}
      try { me = JSON.parse(meText); } catch {}
      const ok = sessionRes.status === 200 && meRes.status === 200
        && session?.authenticated === true && session?.subjectId === SUBJECT
        && me?.authenticated === true && me?.subjectId === SUBJECT
        && Array.isArray(me?.tenantScopes) && me.tenantScopes.includes(TENANT);
      return { ok, session: { status: sessionRes.status, body: session }, me: { status: meRes.status, body: me } };
    }, { SUBJECT, TENANT });
    if (settled.ok) break;
    await page.waitForTimeout(250);
  }
  record('browser_session', settled?.ok === true, settled?.session || { error: 'unsettle' });
  record('api_me', settled?.ok === true, settled?.me || { error: 'unsettle' });
  if (!settled?.ok) throw new Error('mandatory authenticated settlement failed');

  const health = await page.evaluate(async ({ TENANT }) => {
    async function get(p) {
      const r = await fetch(p, { credentials: 'include', headers: { accept: 'application/json' } });
      const text = await r.text();
      let body = null; try { body = JSON.parse(text); } catch {}
      return { path: p, status: r.status, body, raw: text.slice(0, 800) };
    }
    return {
      summary: await get(`/browser/api/v1/tenants/${TENANT}/query/health:summary`),
      grid: await get(`/browser/api/v1/tenants/${TENANT}/query/health:grid?limit=50`),
    };
  }, { TENANT });
  const hq = health.summary.body?.dataQuality || {};
  const gridItem = (health.grid.body?.items || [])[0];
  const healthOk = health.summary.status === 200
    && health.grid.status === 200
    && health.summary.body?.semanticState === 'NO_DATA'
    && hq.coverage === 'NONE'
    && hq.reason === 'ALERT_EVIDENCE_UNAVAILABLE'
    && hq.freshness === 'MISSING'
    && gridItem
    && gridItem.id === ENTITY
    && gridItem.semanticState === 'NO_DATA'
    && gridItem.freshness === 'MISSING'
    && gridItem.openAlerts === null
    && gridItem.openIncidents === null;
  record('health_readback', healthOk, health);
  if (!healthOk) throw new Error('mandatory health_readback failed');

  const inventory = await page.evaluate(async ({ TENANT, ENTITY }) => {
    async function get(p) {
      const r = await fetch(p, { credentials: 'include', headers: { accept: 'application/json' } });
      const text = await r.text();
      let body = null; try { body = JSON.parse(text); } catch {}
      return { status: r.status, body, raw: text.slice(0, 800) };
    }
    return {
      all: await get(`/browser/api/v1/tenants/${TENANT}/entities?page=1&limit=50`),
      byQ: await get(`/browser/api/v1/tenants/${TENANT}/entities?page=1&limit=50&q=synthetic-router-a1`),
      byQMiss: await get(`/browser/api/v1/tenants/${TENANT}/entities?page=1&limit=50&q=no-such-entity-zzz`),
      byLifecycle: await get(`/browser/api/v1/tenants/${TENANT}/entities?page=1&limit=50&lifecycleState=ACTIVE`),
      byLifecycleMiss: await get(`/browser/api/v1/tenants/${TENANT}/entities?page=1&limit=50&lifecycleState=RETIRED`),
      detail: await get(`/browser/api/v1/tenants/${TENANT}/entities/${ENTITY}`),
    };
  }, { TENANT, ENTITY });
  const qItems = inventory.byQ.body?.items || [];
  const qMiss = inventory.byQMiss.body?.items || [];
  const lifeItems = inventory.byLifecycle.body?.items || [];
  const lifeMiss = inventory.byLifecycleMiss.body?.items || [];
  const invOk = inventory.all.status === 200
    && inventory.detail.status === 200
    && inventory.detail.body?.displayName === 'synthetic-router-a1'
    && inventory.byQ.status === 200 && qItems.some((e) => e.entityId === ENTITY)
    && inventory.byQMiss.status === 200 && qMiss.length === 0
    && inventory.byLifecycle.status === 200 && lifeItems.some((e) => e.entityId === ENTITY)
    && inventory.byLifecycleMiss.status === 200 && lifeMiss.length === 0;
  record('inventory_filters', invOk, inventory);
  if (!invOk) throw new Error('mandatory inventory_filters failed');

  const alerts = await page.evaluate(async ({ TENANT }) => {
    const r = await fetch(`/browser/api/v1/tenants/${TENANT}/alerts?limit=50`, {
      credentials: 'include', headers: { accept: 'application/json' },
    });
    const text = await r.text();
    let body = null; try { body = JSON.parse(text); } catch {}
    return { status: r.status, etag: r.headers.get('etag'), body, raw: text.slice(0, 1200) };
  }, { TENANT });
  const q = alerts.body?.dataQuality || {};
  const alertOk = alerts.status === 200
    && Array.isArray(alerts.body?.items) && alerts.body.items.length === 0
    && q.storeAvailable === true
    && q.coverage === 'UNEVALUATED'
    && q.freshness === 'UNEVALUATED'
    && q.reason === 'EMPTY_STORAGE_NO_EVALUATION'
    && typeof alerts.body?.collectionRevision === 'string'
    && alerts.body.collectionRevision.startsWith('c0-')
    && typeof alerts.etag === 'string'
    && alerts.etag.includes(alerts.body.collectionRevision);
  record('alert_list_empty_unevaluated', alertOk, {
    ...alerts,
    scope: 'EMPTY_STATE_ONLY',
    requiredStoreState: 'available',
    requiredQuality: 'UNEVALUATED/EMPTY_STORAGE_NO_EVALUATION',
  });
  if (!alertOk) throw new Error('mandatory alert_list_empty_unevaluated failed');

  const deny = await page.evaluate(async ({ TENANT_B }) => {
    const r = await fetch(`/browser/api/v1/tenants/${TENANT_B}/alerts?limit=1`, {
      credentials: 'include', headers: { accept: 'application/json' },
    });
    return { status: r.status, text: (await r.text()).slice(0, 400) };
  }, { TENANT_B });
  record('alert_cross_tenant_denied', deny.status === 403 || deny.status === 404, deny);

  const alertNav = await page.goto(`${UI}/alert-console`, { waitUntil: 'domcontentloaded', timeout: 60000 })
    .then((r) => ({ ok: true, status: r?.status(), url: page.url() }))
    .catch((err) => ({ ok: false, error: String(err?.message || err) }));
  if (!alertNav.ok) {
    record('alert_console_functional', false, { navigationFailed: true, ...alertNav });
    throw new Error('mandatory alert-console navigation failed');
  }
  const settledAvailable = await page.waitForSelector('.alert-console[data-store="available"]', { timeout: 30000 })
    .then(() => true)
    .catch(() => false);
  // Exact expected available+UNEVALUATED empty-state only (never pass on unavailable).
  const consoleDom = await page.evaluate(async () => {
    const root = document.querySelector('.alert-console');
    const heading = document.querySelector('#alert-console-heading');
    for (let i = 0; i < 40; i += 1) {
      const store = root?.getAttribute('data-store');
      const text = root?.innerText || '';
      if (store === 'available' && /EMPTY_STORAGE_NO_EVALUATION/i.test(text) && /UNEVALUATED/i.test(text)) {
        break;
      }
      await new Promise((r) => setTimeout(r, 250));
    }
    const qualityEl = document.querySelector('[data-testid="alert-console-evidence-quality"]');
    return {
      hasRoot: !!root,
      heading: heading?.textContent || null,
      store: root?.getAttribute('data-store') || null,
      freshness: root?.getAttribute('data-freshness') || null,
      coverage: root?.getAttribute('data-coverage') || null,
      qualityReason: root?.getAttribute('data-quality-reason') || null,
      qualityText: qualityEl?.textContent || null,
      text: (root?.innerText || '').slice(0, 2000),
    };
  });
  await page.screenshot({ path: path.join(OUT, '03-alert-console.png'), fullPage: true }).catch(() => {});
  const consoleOk = settledAvailable
    && consoleDom.hasRoot
    && /alert queue/i.test(consoleDom.heading || '')
    && consoleDom.store === 'available'
    && consoleDom.qualityReason === 'EMPTY_STORAGE_NO_EVALUATION'
    && consoleDom.coverage === 'UNEVALUATED'
    && consoleDom.freshness === 'UNEVALUATED'
    && /EMPTY_STORAGE_NO_EVALUATION/i.test(consoleDom.qualityText || '')
    && /EMPTY_STORAGE_NO_EVALUATION|Authoritative empty result from available alert_current/i.test(consoleDom.text)
    && /UNEVALUATED/i.test(consoleDom.text)
    && !/Empty is authoritative when the store is unavailable/i.test(consoleDom.text)
    && !/FULL customer monitoring coverage|coverage\s*[:=]\s*FULL/i.test(consoleDom.text);
  record('alert_console_functional', consoleOk, {
    settledAvailable,
    requiredStoreState: 'available',
    ...consoleDom,
  });
  if (!consoleOk) throw new Error('mandatory alert_console_functional failed');

  const invNav = await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 })
    .then((r) => ({ ok: true, status: r?.status(), url: page.url() }))
    .catch((err) => ({ ok: false, error: String(err?.message || err) }));
  if (!invNav.ok) {
    record('inventory_route_functional', false, { navigationFailed: true, ...invNav });
    throw new Error('mandatory inventory navigation failed');
  }
  // Registered primary-nav Inventory path (/inventory) binds EntityMonitoringWorkflow to entity API.
  const invDom = await page.evaluate(async () => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.entity-monitoring');
      const text = document.body?.innerText || '';
      if (root && /synthetic-router-a1/i.test(text) && /Network device inventory/i.test(text)) {
        break;
      }
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.entity-monitoring');
    const text = document.body?.innerText || '';
    const notFound = /Workspace not found/i.test(text);
    return {
      url: location.href,
      notFound,
      hasInventoryLabel: /Inventory/i.test(text),
      hasEntityWorkflow: Boolean(root),
      phase: root?.getAttribute('data-phase') || null,
      live: root?.getAttribute('data-live') || null,
      hasSyntheticOnCategoryPage: /synthetic-router-a1/i.test(text),
      capabilityIntegrated: /Capability integrated/i.test(text),
      inventoryBound: document.querySelector('[data-inventory-bound="true"]') != null,
      text: text.slice(0, 2000),
      contractNote: 'Inventory category mounts existing EntityMonitoringWorkflow against DAF-INV entity list API.',
    };
  });
  await page.screenshot({ path: path.join(OUT, '04-entity-inventory.png'), fullPage: true }).catch(() => {});
  const invStrict = !invDom.notFound
    && invDom.url.includes('/inventory')
    && invDom.hasInventoryLabel
    && invDom.hasEntityWorkflow
    && invDom.hasSyntheticOnCategoryPage
    && invDom.capabilityIntegrated
    && invDom.inventoryBound
    && !/Workspace not found/i.test(invDom.text);
  record('inventory_route_functional', invStrict, invDom);
  if (!invStrict) throw new Error('mandatory inventory_route_functional failed');

  const healthNav = await page.goto(`${UI}/network-health-overview`, { waitUntil: 'domcontentloaded', timeout: 60000 })
    .then((r) => ({ ok: true, status: r?.status(), url: page.url() }))
    .catch((err) => ({ ok: false, error: String(err?.message || err) }));
  if (!healthNav.ok) {
    record('health_route_functional', false, { navigationFailed: true, ...healthNav });
    throw new Error('mandatory network-health-overview navigation failed');
  }
  const healthDom = await page.evaluate(async () => {
    for (let i = 0; i < 60; i += 1) {
      const root = document.querySelector('.health-overview');
      const bound = root?.getAttribute('data-data-bound') === 'true';
      const text = document.body?.innerText || '';
      if (bound
        && /Live data binding:\s*bound/i.test(text)
        && /NO_DATA/i.test(text)
        && /ALERT_EVIDENCE_UNAVAILABLE/i.test(text)
        && /synthetic-router-a1/i.test(text)) {
        break;
      }
      await new Promise((r) => setTimeout(r, 250));
    }
    const root = document.querySelector('.health-overview');
    const qualityEl = document.querySelector('[data-testid="health-overview-evidence-quality"]');
    const text = document.body?.innerText || '';
    return {
      url: location.href,
      notFound: /Workspace not found/i.test(text),
      hasHealthTitle: /Network Health Overview/i.test(text),
      capabilityIntegrated: /Capability integrated/i.test(text),
      dataBound: root?.getAttribute('data-data-bound') === 'true',
      liveBindingBound: /Live data binding:\s*bound/i.test(text),
      qualityReason: root?.getAttribute('data-quality-reason') || null,
      coverage: root?.getAttribute('data-coverage') || null,
      semanticState: root?.getAttribute('data-semantic-state') || null,
      qualityText: qualityEl?.textContent || null,
      hasNoData: /NO_DATA/i.test(text),
      hasAlertEvidenceUnavailable: /ALERT_EVIDENCE_UNAVAILABLE/i.test(text),
      hasSynthetic: /synthetic-router-a1/i.test(text),
      distinguishesNoDataFromDown: /No Data.*not Device Down|not Device Down/i.test(text)
        || /NO_DATA/i.test(text) && !/Device Down|DEVICE_DOWN/i.test(text),
      dataStateMatch: (text.match(/Data state:\s*([a-z-]+)/i) || [])[1] || null,
      text: text.slice(0, 2200),
      contractNote: 'Bound OP-DAF-HLT summary/grid must present NO_DATA / ALERT_EVIDENCE_UNAVAILABLE without Device Down collapse.',
    };
  });
  await page.screenshot({ path: path.join(OUT, '05-network-health.png'), fullPage: true }).catch(() => {});
  const healthRouteOk = !healthDom.notFound
    && /network-health-overview/.test(healthDom.url)
    && healthDom.hasHealthTitle
    && healthDom.capabilityIntegrated
    && healthDom.dataBound
    && healthDom.liveBindingBound
    && healthDom.qualityReason === 'ALERT_EVIDENCE_UNAVAILABLE'
    && healthDom.coverage === 'NONE'
    && healthDom.semanticState === 'NO_DATA'
    && healthDom.hasNoData
    && healthDom.hasAlertEvidenceUnavailable
    && healthDom.hasSynthetic
    && healthDom.distinguishesNoDataFromDown;
  record('health_route_functional', healthRouteOk, healthDom);
  if (!healthRouteOk) throw new Error('mandatory health_route_functional failed');

} catch (err) {
  record('fatal', false, { message: String(err?.message || err), stack: err?.stack });
  await page.screenshot({ path: path.join(OUT, 'fatal.png'), fullPage: true }).catch(() => {});
} finally {
  outcomes.finished_at = new Date().toISOString();
  const missing = MANDATORY.filter((s) => !(s in outcomes.steps));
  for (const s of missing) {
    record(s, false, { missingMandatoryStep: true });
  }
  const scored = MANDATORY.map((s) => outcomes.steps[s]).filter(Boolean);
  outcomes.summary = {
    mandatoryTotal: MANDATORY.length,
    passed: scored.filter((s) => s.ok).length,
    failed: scored.filter((s) => !s.ok).length,
    missingMandatory: missing,
    allSteps: Object.keys(outcomes.steps),
  };
  fs.writeFileSync(path.join(OUT, 'CUR15-EXECUTABLE-LIVE-OUTCOMES.json'), JSON.stringify(outcomes, null, 2));
  console.log(JSON.stringify({ summary: outcomes.summary }));
  await browser.close();
  process.exit(outcomes.summary.failed > 0 || outcomes.steps.fatal?.ok === false ? 1 : 0);
}
