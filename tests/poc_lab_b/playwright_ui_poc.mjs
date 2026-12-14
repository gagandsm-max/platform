#!/usr/bin/env node
/**
 * POC Builder B headless browser test runner (Playwright Chromium CDP, zero extra npm deps).
 * Uses real C385 UI routes (/network-health-overview, /inventory, /network-device-detail,
 * /network-performance, /sensor-estate-overview, /alert-console, /provisioning) and
 * private cookie file (never CLI argv cookie). Query strings are redacted from trace output.
 * Covers POC-UI-01..08 and POC-ALR-04 against a live poc-lab UI URL (Stage B only).
 * Label: POC / NOT_CERTIFIED.
 */
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import assert from 'node:assert/strict';

const ROUTE_BY_TEST = {
  'POC-UI-01': '/network-health-overview',
  'POC-UI-02': '/inventory',
  'POC-UI-03': '/network-performance',
  'POC-UI-04': '/network-health-overview',
  'POC-UI-05': '/sensor-estate-overview',
  'POC-UI-06': '/alert-console',
  'POC-UI-07': '/network-health-overview',
  'POC-UI-08': '/provisioning',
  'POC-ALR-04': '/alert-console',
};

function parseArgs(argv) {
  const out = {};
  for (let i = 2; i < argv.length; i++) {
    if (argv[i].startsWith('--')) {
      const k = argv[i].slice(2);
      const v = argv[i + 1] && !argv[i + 1].startsWith('--') ? argv[++i] : 'true';
      out[k] = v;
    }
  }
  return out;
}

function redactUrl(rawUrl) {
  try {
    const u = new URL(rawUrl);
    return `${u.origin}${u.pathname}`;
  } catch {
    return String(rawUrl).split('?')[0].split('#')[0];
  }
}

function readPrivateCookieFile(cookieFilePath) {
  if (!cookieFilePath) return '';
  const st = statSync(cookieFilePath);
  if (!st.isFile() || (st.mode & 0o077) !== 0) {
    throw new Error('BLOCKED: cookie-file must be a private (0600) regular file');
  }
  return readFileSync(cookieFilePath, 'utf-8').trim();
}

const args = parseArgs(process.argv);
const testId = args['test-id'] || '';
const uiUrl = (args['ui-url'] || '').replace(/\/+$/, '');
const outDir = args['out-dir'] || process.cwd();
const tenantId = args['tenant-id'] || '';
const cookieFile = args['cookie-file'] || '';
const expectedTotal = Number(args['expected-total'] || '10');
const acknowledgeAlertId = args['acknowledge-alert-id'] || '';

if (!testId) {
  console.error('Usage: playwright_ui_poc.mjs --test-id POC-UI-01 --ui-url https://localhost:<port> --out-dir <dir>');
  process.exit(2);
}
if (args['self-check'] === 'true') {
  console.log(JSON.stringify({ status: 'OK', routes: ROUTE_BY_TEST, supported: Object.keys(ROUTE_BY_TEST) }));
  process.exit(0);
}
if (args['cookie']) {
  console.error('BLOCKED: --cookie CLI argv forbidden; use private --cookie-file');
  process.exit(2);
}
if (!uiUrl || !uiUrl.startsWith('https://localhost:')) {
  console.error('BLOCKED: --ui-url must target admitted https://localhost:<port> (Stage B live lab only)');
  process.exit(3);
}

const sessionCookie = readPrivateCookieFile(cookieFile);
mkdirSync(outDir, { recursive: true });

function findChrome() {
  const candidates = [
    process.env.CHROME_BIN,
    '/ms-playwright/chromium-1187/chrome-linux/chrome',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
    '/usr/bin/chromium-browser',
  ].filter(Boolean);
  for (const c of candidates) {
    if (existsSync(c)) return c;
  }
  throw new Error('BLOCKED: no headless Chromium binary found');
}

const chromeBin = findChrome();
const cdpPort = 9500 + Math.floor(Math.random() * 400);
const userDir = `/tmp/poc-ui-cdp-${process.pid}`;
const chrome = spawn(
  chromeBin,
  [
    '--headless=new',
    '--disable-gpu',
    '--no-sandbox',
    '--no-first-run',
    '--no-default-browser-check',
    `--remote-debugging-port=${cdpPort}`,
    `--user-data-dir=${userDir}`,
    '--window-size=1440,1000',
    'about:blank',
  ],
  { stdio: 'ignore' },
);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let ws;
try {
  let targets;
  for (let i = 0; i < 75 && !targets; i++) {
    try {
      targets = await (await fetch(`http://127.0.0.1:${cdpPort}/json`)).json();
    } catch {
      await sleep(200);
    }
  }
  if (!targets) throw new Error('Timed out waiting for headless Chromium CDP');
  const pageTarget = targets.find((t) => t.type === 'page');
  ws = new WebSocket(pageTarget.webSocketDebuggerUrl);
  await new Promise((r) => ws.addEventListener('open', r));

  let seq = 0;
  const pending = new Map();
  const consoleErrors = [];
  const networkRequests = [];
  const networkResponses = [];

  ws.addEventListener('message', (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) {
      pending.get(m.id)(m);
      pending.delete(m.id);
    }
    if (m.method === 'Runtime.exceptionThrown') {
      consoleErrors.push(m.params.exceptionDetails.exception?.description ?? m.params.exceptionDetails.text);
    }
    if (m.method === 'Runtime.consoleAPICalled' && m.params.type === 'error') {
      consoleErrors.push(m.params.args.map((a) => a.value ?? a.description).join(' '));
    }
    if (m.method === 'Network.requestWillBeSent') {
      networkRequests.push({ url: redactUrl(m.params.request.url), method: m.params.request.method, ts: m.params.timestamp });
    }
    if (m.method === 'Network.responseReceived') {
      networkResponses.push({ url: redactUrl(m.params.response.url), status: m.params.response.status, mime: m.params.response.mimeType });
    }
  });

  const send = (method, params = {}) =>
    new Promise((r) => {
      const id = ++seq;
      pending.set(id, r);
      ws.send(JSON.stringify({ id, method, params }));
    });

  const evaluate = async (expression) => {
    const r = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
    if (r.result?.exceptionDetails) {
      throw new Error(`evaluate failed: ${r.result.exceptionDetails.exception?.description ?? expression}`);
    }
    return r.result?.result?.value;
  };

  await send('Page.enable');
  await send('Runtime.enable');
  await send('Network.enable');
  await send('Network.setCacheDisabled', { cacheDisabled: true });
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });

  if (sessionCookie) {
    const parsed = new URL(uiUrl);
    for (const pair of sessionCookie.split(';')) {
      const idx = pair.indexOf('=');
      if (idx > 0) {
        const name = pair.slice(0, idx).trim();
        const value = pair.slice(idx + 1).trim();
        await send('Network.setCookie', { name, value, domain: parsed.hostname, path: '/', secure: parsed.protocol === 'https:', httpOnly: true });
      }
    }
  }

  async function navigate(route) {
    const t0 = Date.now();
    await evaluate('window.__pocNavDone = false');
    const reqStart = networkResponses.length;
    await send('Page.navigate', { url: `${uiUrl}${route}` });
    const deadline = Date.now() + 12000;
    for (;;) {
      const ready = await evaluate(
        `window.location.pathname === ${JSON.stringify(route)} && document.readyState === "complete" && (document.querySelector("#root")?.children.length ?? 0) > 0 && !/loading/i.test(document.querySelector('[aria-busy="true"]')?.textContent || '')`,
      );
      if (ready && networkResponses.length > reqStart) break;
      if (Date.now() > deadline) throw new Error(`Timed out waiting for UI route ${route}`);
      await sleep(100);
    }
    return Date.now() - t0;
  }

  async function browserFetchJson(path, init = { method: 'GET' }) {
    const expr = `fetch(${JSON.stringify(path)}, { method: ${JSON.stringify(init.method || 'GET')}, credentials: 'include', headers: ${JSON.stringify(init.headers || { accept: 'application/json' })}, body: ${init.body ? JSON.stringify(init.body) : 'undefined'} }).then(async r => ({ status: r.status, text: await r.text() }))`;
    const res = await evaluate(expr);
    let json = null;
    try { json = res.text ? JSON.parse(res.text) : null; } catch { json = null; }
    return { status: res.status, json, raw: res.text };
  }

  async function screenshot(name) {
    const r = await send('Page.captureScreenshot', { format: 'png' });
    writeFileSync(join(outDir, `${name}.png`), Buffer.from(r.result.data, 'base64'));
  }

  const bodyText = () => evaluate('document.body.innerText');
  const route = ROUTE_BY_TEST[testId];
  if (!route) throw new Error(`Unsupported UI testId: ${testId}`);

  const results = { testId, uiUrl, route, loadMs: [], consoleErrors: [], assertions: [] };

  if (testId === 'POC-UI-01' || testId === 'POC-UI-04' || testId === 'POC-UI-07') {
    const runs = testId === 'POC-UI-07' ? 20 : 1;
    for (let i = 0; i < runs; i++) {
      results.loadMs.push(await navigate(route));
      if (i === 0) {
        await sleep(600);
        const text = await bodyText();
        assert.ok(text.length > 0, 'Health dashboard rendered empty body');
        if (testId === 'POC-UI-01') {
          await screenshot('ui-01-health');
          if (!tenantId) throw new Error('BLOCKED: POC-UI-01 requires --tenant-id');
          const summary = await browserFetchJson(`/browser/api/v1/tenants/${tenantId}/query/health:summary`);
          const grid = await browserFetchJson(`/browser/api/v1/tenants/${tenantId}/query/health:grid?limit=50`);
          assert.equal(summary.status, 200, `BFF health:summary HTTP ${summary.status}`);
          assert.equal(grid.status, 200, `BFF health:grid HTTP ${grid.status}`);
          const items = grid.json?.items ?? [];
          assert.equal(items.length, expectedTotal, `Expected ${expectedTotal} entities in health:grid, got ${items.length}`);
          const byName = Object.fromEntries(items.map((x) => [x.name, x.semanticState]));
          assert.notEqual(byName['branch-rtr-03'], 'DOWN', 'D05 must never appear as DOWN');
          assert.notEqual(byName['fw-01'], 'DOWN', 'D06 must never appear as DOWN');
          results.healthGrid = byName;
          results.bodySample = text.slice(0, 1500);
        }
        if (testId === 'POC-UI-04') {
          const staticMocks = networkRequests.filter((r) => /\/fixtures\/|mock.*\.json$/i.test(r.url));
          assert.equal(staticMocks.length, 0, `Static mock fixtures requested: ${JSON.stringify(staticMocks)}`);
          const apiCalls = networkResponses.filter((r) => r.url.includes('/api/v1/'));
          assert.ok(apiCalls.length > 0, 'Expected live Core /api/v1/ requests');
          assert.ok(apiCalls.every((r) => r.status === 200), `Non-200 API response: ${JSON.stringify(apiCalls)}`);
          await screenshot('ui-04-live');
        }
      }
    }
    if (testId === 'POC-UI-07') {
      const sorted = [...results.loadMs].sort((a, b) => a - b);
      const p95 = sorted[Math.min(sorted.length - 1, Math.ceil(sorted.length * 0.95) - 1)];
      results.p95Ms = p95;
      assert.ok(p95 <= 3000, `UI page load p95 ${p95}ms exceeds P-20 (3000ms)`);
      await screenshot('ui-07-final');
    }
  } else if (testId === 'POC-UI-02' || testId === 'POC-UI-03' || testId === 'POC-UI-05' || testId === 'POC-UI-06') {
    throw new Error(`BLOCKED: ${testId} requires full DOM/ClickHouse/UI-action assertions before execution (B449-05)`);
  } else if (testId === 'POC-ALR-04') {
    if (!tenantId || !acknowledgeAlertId) {
      throw new Error('BLOCKED: POC-ALR-04 requires --tenant-id and --acknowledge-alert-id');
    }
    results.loadMs.push(await navigate(route));
    await sleep(600);
    const ackBtn = await evaluate(`(() => {
      const btn = [...document.querySelectorAll('button')].find(b => /acknowledge/i.test(b.textContent || ''));
      if (btn) { btn.click(); return 'clicked-ui-button'; }
      return 'none';
    })()`);
    if (ackBtn === 'none') {
      throw new Error('BLOCKED: UI Acknowledge button not present; refusing BFF API bypass');
    }
    await sleep(500);
    await screenshot('poc-alr-04-alerts');
    results.bodySample = (await bodyText()).slice(0, 1500);
  } else if (testId === 'POC-UI-08') {
    if (!tenantId) throw new Error('BLOCKED: POC-UI-08 requires --tenant-id');
    results.loadMs.push(await navigate(route));
    await sleep(600);
    const beforeList = await browserFetchJson(`/browser/api/v1/tenants/${tenantId}/entities?limit=50`);
    assert.equal(beforeList.status, 200, `Authorized positive GET entities must succeed, got ${beforeList.status}`);
    const invalidPayloads = [
      { name: '', mgmtIp: '10.0.0.1' },
      { name: 'bad-ip-device', mgmtIp: '999.1.1.1' },
      { name: 'neg-interval', mgmtIp: '10.0.0.2', pollIntervalSeconds: -5 },
      { name: 'a'.repeat(300), mgmtIp: '10.0.0.3' },
      { name: "' OR 1=1 --", mgmtIp: '10.0.0.4' },
    ];
    results.validationStatuses = [];
    for (const payload of invalidPayloads) {
      const r = await browserFetchJson(`/browser/api/v1/tenants/${tenantId}/entities`, {
        method: 'POST',
        headers: { accept: 'application/json', 'content-type': 'application/json' },
        body: JSON.stringify(payload),
      });
      assert.ok(r.status === 400 || r.status === 422, `Expected 400/422 validation rejection (not 401/403 auth failure), got ${r.status}`);
      results.validationStatuses.push(r.status);
    }
    const afterList = await browserFetchJson(`/browser/api/v1/tenants/${tenantId}/entities?limit=50`);
    assert.equal(afterList.status, 200);
    assert.equal((afterList.json?.items ?? []).length, (beforeList.json?.items ?? []).length, 'Invalid payloads mutated entity list');
    await screenshot('ui-08-provisioning');
    const serverErrors = networkResponses.filter((r) => r.status >= 500);
    assert.equal(serverErrors.length, 0, `HTTP 5xx observed: ${JSON.stringify(serverErrors)}`);
  }

  results.consoleErrors = [...consoleErrors];
  assert.equal(consoleErrors.length, 0, `Uncaught JS / console errors (P-23=0): ${JSON.stringify(consoleErrors)}`);
  writeFileSync(join(outDir, 'network_trace.json'), JSON.stringify({ requests: networkRequests, responses: networkResponses }, null, 2));
  writeFileSync(join(outDir, 'ui_result.json'), JSON.stringify(results, null, 2));
  console.log(JSON.stringify(results, null, 2));
} finally {
  if (ws) ws.close();
  chrome.kill('SIGKILL');
}
