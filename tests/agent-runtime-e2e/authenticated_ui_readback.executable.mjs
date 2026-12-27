/**
 * Identity-enabled Agent E2E: authenticated API + settled UI for a real Agent observation.
 * Requires PLATFORM_E2E_IDENTITY=1 stack with Keycloak + browser session.
 */
import { chromium } from 'playwright';
import fs from 'fs';
import path from 'path';

const OUT = process.env.EVIDENCE_DIR || '/evidence/browser/authenticated-readback';
const UI = process.env.UI_BASE || `https://127.0.0.1:${process.env.PLATFORM_UI_HOST_PORT || '23010'}`;
const USER = process.env.SYNTHETIC_USER || 'synthetic-operator';
const PASS = process.env.SYNTHETIC_PASS || 'synthetic-operator-password-change-in-prod';
const DENIED_USER = process.env.DENIED_USER || 'synthetic-denied';
const DENIED_PASS = process.env.DENIED_PASS || 'synthetic-denied-password-change-in-prod';
const TENANT = process.env.AGENT_E2E_TENANT || '018f0e0a-0000-7000-8000-000000000001';
const ENTITY = process.env.AGENT_E2E_ENTITY || '018f0e0a-0000-7000-8000-00000000ae01';
const ENTITY_NAME = process.env.AGENT_E2E_ENTITY_NAME || 'agent-e2e-01';
const METRIC = process.env.AGENT_E2E_METRIC || 'system.cpu.utilization';
const UNIT = process.env.AGENT_E2E_UNIT || '%';
const PEER_TENANT = process.env.PEER_TENANT || '018f0e0a-0000-7000-8000-000000000002';
const PEER_ENTITY = process.env.PEER_ENTITY || '018f0e0a-0000-7000-8000-00000000be01';
const EXPECTED_PATH = process.env.EXPECTED_OBSERVATION_JSON;
const FROM = process.env.OBSERVATION_FROM;
const TO = process.env.OBSERVATION_TO;

fs.mkdirSync(OUT, { recursive: true });

function record(step, ok, detail) {
  const line = { step, ok: !!ok, detail, at: new Date().toISOString() };
  fs.appendFileSync(path.join(OUT, 'AUTHENTICATED-READBACK-STEPS.jsonl'), JSON.stringify(line) + '\n');
  console.log(JSON.stringify(line));
  return !!ok;
}

function displayMatches(displayed, expected) {
  const n = Number(displayed);
  if (!Number.isFinite(n) || !Number.isFinite(expected)) return false;
  const abs = Math.abs(n - expected);
  const rel = abs / Math.max(Math.abs(expected), 1e-12);
  return abs < 1e-9 || rel < 1e-6 || Math.abs(n - Number(expected.toPrecision(12))) < 1e-6;
}

async function keycloakLogin(page, username, password) {
  await page.goto(UI + '/', { waitUntil: 'domcontentloaded', timeout: 60000 });
  const signIn = page.getByRole('button', { name: /sign in/i }).or(page.getByRole('link', { name: /sign in/i }));
  await signIn.first().click();
  await page.waitForURL(/auth\.platform\.test|openid-connect\/auth|login-actions/, { timeout: 60000 });
  await page.locator('#username, input[name="username"]').first().fill(username);
  await page.locator('#password, input[name="password"]').first().fill(password);
  await page.locator('#kc-login, button[type="submit"]').first().click();
  await page.waitForURL((url) => String(url).startsWith(UI) && !String(url).includes('/login/oauth2/code/'), { timeout: 90000 });
}

async function settleSession(page) {
  let settled = false;
  for (let i = 0; i < 40; i += 1) {
    settled = await page.evaluate(async () => {
      const s = await fetch('/browser/session', { credentials: 'include', headers: { accept: 'application/json' } });
      const m = await fetch('/browser/api/v1/me', { credentials: 'include', headers: { accept: 'application/json' } });
      return s.ok && m.ok;
    });
    if (settled) break;
    await page.waitForTimeout(250);
  }
  return settled;
}

async function fetchObservations(page, tenantId, entityId) {
  return page.evaluate(async ({ tenantId, entityId, METRIC, FROM, TO }) => {
    const qs = new URLSearchParams({
      metricId: METRIC,
      valueKind: 'NUMERIC',
      from: FROM,
      to: TO,
      limit: '50',
    });
    const res = await fetch(
      `/browser/api/v1/tenants/${tenantId}/entities/${entityId}/metric-observations?${qs}`,
      { credentials: 'include', headers: { accept: 'application/json' } },
    );
    let body = null;
    try { body = await res.json(); } catch { body = null; }
    return { status: res.status, body };
  }, { tenantId, entityId, METRIC, FROM, TO });
}

const expected = JSON.parse(fs.readFileSync(EXPECTED_PATH, 'utf8'));
const expectedValue = Number(expected.value);
const expectedTs = expected.ts_iso || expected.timestamp;
const expectedSeq = expected.sequence_id;

const browser = await chromium.launch({ headless: true, args: ['--ignore-certificate-errors'] });
const context = await browser.newContext({ ignoreHTTPSErrors: true });
const page = await context.newPage();
let fatal = null;

try {
  await keycloakLogin(page, USER, PASS);
  const settled = await settleSession(page);
  if (!record('authenticated_settlement', settled, { settled })) throw new Error('auth settlement failed');

  const api = await fetchObservations(page, TENANT, ENTITY);
  fs.writeFileSync(path.join(OUT, 'authenticated-api-response.json'), JSON.stringify(api, null, 2));
  const match = api.body?.observations?.find((r) =>
    r.sequenceId === expectedSeq
    || displayMatches(String(r.value), expectedValue)
    || Number(r.value) === expectedValue) || null;
  const apiHit = api.status === 200
    && Array.isArray(api.body?.observations)
    && match != null
    && (match.sequenceId === expectedSeq || displayMatches(String(match.value), expectedValue));
  const apiUnit = match && Object.prototype.hasOwnProperty.call(match, 'unit') ? match.unit : undefined;
  const apiUnitOk = apiUnit == null || apiUnit === UNIT;
  const apiOk = apiHit
    && apiUnitOk
    && api.body?.tenantId === TENANT
    && api.body?.entityId === ENTITY
    && api.body?.metricId === METRIC
    && api.body?.observationState !== 'DEVICE_DOWN';
  if (!record('authenticated_api_observation', apiOk, {
    expectedValue, expectedTs, expectedSeq, unit: UNIT, apiUnit, apiUnitOk, apiStatus: api.status,
    observationState: api.body?.observationState,
    freshness: api.body?.freshness,
    returned: api.body?.returned,
    match,
  })) throw new Error('authenticated API observation mismatch');

  // CUR21-TEST-001: genuine peer-tenant resource denial (existing entity, no grants).
  const peerDenied = await fetchObservations(page, PEER_TENANT, PEER_ENTITY);
  fs.writeFileSync(path.join(OUT, 'authorization-peer-tenant-denial.json'), JSON.stringify(peerDenied, null, 2));
  const peerOk = peerDenied.status === 404
    && (peerDenied.body?.code === 'RESOURCE_NOT_FOUND' || peerDenied.body?.code === 'TENANT_SCOPE_DENIED'
      || peerDenied.body?.code === 'ENTITY_NOT_FOUND' || peerDenied.status === 404);
  if (!record('authorization_peer_tenant_denial', peerOk, peerDenied)) {
    throw new Error('peer-tenant denial failed');
  }

  // Legitimate access already proven above; record explicitly.
  record('authorization_legitimate_access', api.status === 200, { status: api.status, tenantId: TENANT, entityId: ENTITY });

  // Settled UI workflow on inventory metric observation.
  await page.goto(`${UI}/inventory`, { waitUntil: 'domcontentloaded', timeout: 60000 });
  await page.waitForSelector('.entity-monitoring', { timeout: 30000 });
  await page.evaluate(async ({ ENTITY_NAME, TENANT }) => {
    const buttons = Array.from(document.querySelectorAll('button'));
    const tenantBtn = buttons.find((b) => (b.textContent || '').includes(TENANT)
      || (b.textContent || '').includes('Default Enterprise'));
    tenantBtn?.click();
    await new Promise((r) => setTimeout(r, 500));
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
  }, { ENTITY_NAME, TENANT });
  await page.getByRole('button', { name: ENTITY_NAME }).first().click();
  await page.waitForFunction(
    () => /Selected entity/i.test(document.querySelector('.entity-monitoring')?.innerText || ''),
    null,
    { timeout: 15000 },
  ).catch(() => {});

  // Prefer percent-labeled selector when present (CUR21-DEF-005 presentation).
  const metricSelect = page.locator('#entity-metric-selector');
  await metricSelect.selectOption({ label: /CPU utilization \(%\)/i }).catch(async () => {
    await metricSelect.selectOption(METRIC).catch(() => {});
  });

  await page.locator('#entity-metric-from').fill(FROM);
  await page.locator('#entity-metric-to').fill(TO);
  await page.locator('#entity-metric-limit').fill('50');
  await page.getByRole('button', { name: /^Run observation query$/i }).click();

  const ui = await page.evaluate(async () => {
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
    // AUD-CUR-017 DEF-016-003: scrape the metric control, not the preceding lifecycle <select>.
    const metricEl = root?.querySelector('#entity-metric-selector');
    const metricLabel = metricEl?.selectedOptions?.[0]?.textContent || null;
    const metricSelectedValue = metricEl?.value || null;
    return {
      phase: root?.getAttribute('data-phase') || null,
      observationState: stateMatch?.[1] || null,
      freshness: freshnessMatch?.[1] || null,
      hasEmptyMessage: /No observations in this window/i.test(text),
      errorText: (root?.querySelector('[role="alert"]')?.textContent) || null,
      errorCode: root?.querySelector('[data-error-code]')?.getAttribute('data-error-code') || null,
      metricLabel,
      metricSelectedValue,
      rows,
      text: text.slice(0, 4000),
    };
  });

  await page.screenshot({ path: path.join(OUT, 'authenticated-ui-settled.png'), fullPage: true }).catch(() => {});
  fs.writeFileSync(path.join(OUT, 'authenticated-ui-state.json'), JSON.stringify(ui, null, 2));

  const matchingRow = ui.rows.find((r) =>
    (expectedSeq && r.sequence === expectedSeq)
    || displayMatches(r.value, expectedValue)) || null;
  const uiHit = matchingRow != null;
  const notDeviceDown = !/\b(DEVICE_DOWN|HOST_DOWN)\b/.test(ui.text.replace(/not device-down/gi, ''));
  // Required metric-control assertions (no permissive page-text fallback for identity).
  const metricIdentityOk = ui.metricSelectedValue === METRIC
    && /CPU utilization\s*\(%\)/i.test(ui.metricLabel || '');
  const observationMatchOk = uiHit
    && matchingRow != null
    && (matchingRow.sequence === expectedSeq || displayMatches(matchingRow.value, expectedValue));
  const uiOk = observationMatchOk
    && metricIdentityOk
    && ui.phase !== 'error'
    && ui.observationState !== 'DEVICE_DOWN'
    && notDeviceDown
    && !ui.hasEmptyMessage;
  if (!record('authenticated_ui_metric_control', metricIdentityOk, {
    metricSelectedValue: ui.metricSelectedValue, metricLabel: ui.metricLabel, expectedMetric: METRIC, unit: UNIT,
  })) throw new Error('metric control identity mismatch');
  if (!record('authenticated_ui_observation', uiOk, {
    expectedValue, expectedSeq, unit: UNIT, metricIdentityOk, uiHit, phase: ui.phase,
    observationState: ui.observationState, freshness: ui.freshness, matchingRow,
    metricLabel: ui.metricLabel, metricSelectedValue: ui.metricSelectedValue,
  })) throw new Error('authenticated UI observation mismatch');

  // CUR21-TEST-001: missing entity.read (synthetic-denied) independent of peer-tenant mismatch.
  await context.clearCookies();
  const deniedPage = await context.newPage();
  await keycloakLogin(deniedPage, DENIED_USER, DENIED_PASS);
  const deniedSettled = await settleSession(deniedPage);
  record('denied_user_settlement', deniedSettled, { user: DENIED_USER });
  const missingPerm = await fetchObservations(deniedPage, TENANT, ENTITY);
  fs.writeFileSync(path.join(OUT, 'authorization-missing-entity-read.json'), JSON.stringify(missingPerm, null, 2));
  const missingOk = missingPerm.status === 404 || missingPerm.status === 403 || missingPerm.status === 401;
  if (!record('authorization_missing_entity_read', missingOk, missingPerm)) {
    throw new Error('missing entity.read denial failed');
  }
  await deniedPage.close();

  const summary = {
    ok: true,
    tenantId: TENANT,
    entityId: ENTITY,
    metricId: METRIC,
    unit: UNIT,
    expectedValue,
    expectedTs,
    expectedSeq,
    api: { status: 200, observationState: api.body?.observationState, freshness: api.body?.freshness },
    ui: { phase: ui.phase, observationState: ui.observationState, freshness: ui.freshness, metricSelectedValue: ui.metricSelectedValue, metricLabel: ui.metricLabel },
    authorization: {
      peerTenantDenial: { status: peerDenied.status, code: peerDenied.body?.code },
      missingEntityRead: { status: missingPerm.status, code: missingPerm.body?.code },
    },
    contractGap: expected.contract_gap_unit_in_observation_api || null,
  };
  fs.writeFileSync(path.join(OUT, 'AUTHENTICATED-READBACK-SUMMARY.json'), JSON.stringify(summary, null, 2));
  console.log(JSON.stringify({ summary }));
} catch (err) {
  fatal = String(err?.message || err);
  record('fatal', false, { message: fatal, stack: err?.stack });
  await page.screenshot({ path: path.join(OUT, 'fatal-authenticated-readback.png'), fullPage: true }).catch(() => {});
} finally {
  await browser.close();
  process.exit(fatal ? 1 : 0);
}
