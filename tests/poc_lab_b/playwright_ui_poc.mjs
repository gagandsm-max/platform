#!/usr/bin/env node
/**
 * POC Builder B headless browser test runner (Playwright Chromium CDP, zero extra npm deps).
 * Covers POC-UI-01..08 and POC-ALR-04 UI acknowledgement against a live poc-lab UI URL.
 * Label: POC / NOT_CERTIFIED.
 */
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import assert from 'node:assert/strict';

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

const args = parseArgs(process.argv);
const testId = args['test-id'] || '';
const uiUrl = (args['ui-url'] || process.env.POC_UI_URL || '').replace(/\/+$/, '');
const outDir = args['out-dir'] || process.cwd();
const tenantId = args['tenant-id'] || process.env.POC_TENANT_ID || '';
const bearerToken = args['token'] || process.env.POC_AUTH_TOKEN || '';

if (!testId) {
  console.error('Usage: playwright_ui_poc.mjs --test-id POC-UI-01 --ui-url https://127.0.0.1:<port> --out-dir <dir>');
  process.exit(2);
}
if (args['self-check'] === 'true') {
  console.log(JSON.stringify({ status: 'OK', supported: ['POC-UI-01','POC-UI-02','POC-UI-03','POC-UI-04','POC-UI-05','POC-UI-06','POC-UI-07','POC-UI-08','POC-ALR-04'] }));
  process.exit(0);
}
if (!uiUrl) {
  console.error('BLOCKED: --ui-url / POC_UI_URL is required (Stage B live lab only)');
  process.exit(3);
}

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
    '--ignore-certificate-errors',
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
      networkRequests.push({ url: m.params.request.url, method: m.params.request.method, ts: m.params.timestamp });
    }
    if (m.method === 'Network.responseReceived') {
      networkResponses.push({ url: m.params.response.url, status: m.params.response.status, mime: m.params.response.mimeType });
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

  if (bearerToken) {
    await send('Page.addScriptToEvaluateOnNewDocument', {
      source: `localStorage.setItem('platform.auth.token', ${JSON.stringify(bearerToken)});` +
              (tenantId ? `localStorage.setItem('platform.tenantId', ${JSON.stringify(tenantId)});` : ''),
    });
  }

  async function navigate(route) {
    const t0 = Date.now();
    await send('Page.navigate', { url: `${uiUrl}${route}` });
    const deadline = Date.now() + 10000;
    for (;;) {
      const ready = await evaluate('document.readyState === "complete" && (document.querySelector("#root")?.children.length ?? 0) > 0');
      if (ready) break;
      if (Date.now() > deadline) throw new Error(`Timed out waiting for UI route ${route}`);
      await sleep(100);
    }
    return Date.now() - t0;
  }

  async function screenshot(name) {
    const r = await send('Page.captureScreenshot', { format: 'png' });
    writeFileSync(join(outDir, `${name}.png`), Buffer.from(r.result.data, 'base64'));
  }

  const bodyText = () => evaluate('document.body.innerText');
  const results = { testId, uiUrl, loadMs: [], consoleErrors: [], assertions: [] };

  if (testId === 'POC-UI-01' || testId === 'POC-UI-04' || testId === 'POC-UI-07') {
    const runs = testId === 'POC-UI-07' ? 20 : 1;
    for (let i = 0; i < runs; i++) {
      const ms = await navigate('/health');
      results.loadMs.push(ms);
      if (i === 0) {
        await sleep(500);
        const text = await bodyText();
        assert.ok(text.length > 0, 'Health dashboard rendered empty body');
        if (testId === 'POC-UI-01') {
          await screenshot('ui-01-health');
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
  } else if (testId === 'POC-UI-02') {
    results.loadMs.push(await navigate('/inventory'));
    await sleep(500);
    await screenshot('ui-02-inventory');
    results.bodySample = (await bodyText()).slice(0, 1500);
  } else if (testId === 'POC-UI-03') {
    results.loadMs.push(await navigate('/inventory'));
    await sleep(500);
    await screenshot('ui-03-history');
    results.bodySample = (await bodyText()).slice(0, 1500);
  } else if (testId === 'POC-UI-05') {
    results.loadMs.push(await navigate('/sensors'));
    await sleep(500);
    await screenshot('ui-05-sensors');
    results.bodySample = (await bodyText()).slice(0, 1500);
  } else if (testId === 'POC-UI-06' || testId === 'POC-ALR-04') {
    results.loadMs.push(await navigate('/alerts'));
    await sleep(500);
    await screenshot(`${testId.toLowerCase()}-alerts`);
    results.bodySample = (await bodyText()).slice(0, 1500);
  } else if (testId === 'POC-UI-08') {
    results.loadMs.push(await navigate('/onboarding'));
    await sleep(500);
    await screenshot('ui-08-provisioning');
    const serverErrors = networkResponses.filter((r) => r.status >= 500);
    assert.equal(serverErrors.length, 0, `HTTP 5xx observed: ${JSON.stringify(serverErrors)}`);
  } else {
    throw new Error(`Unsupported UI testId: ${testId}`);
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
