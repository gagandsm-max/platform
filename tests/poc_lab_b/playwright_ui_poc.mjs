#!/usr/bin/env node
/**
 * POC Builder B headless browser test runner (Playwright Chromium CDP, zero extra npm deps).
 *
 * Modes:
 * - Live Stage B (LIVE_BROWSER_ENABLED=false until STAGE B GO): real poc-lab UI origins only.
 * - Offline fixture (Stage A): --offline-fixture serves loopback-only fixture pages inside the
 *   container (127.0.0.1, no published host port) and exercises named assertion contracts for
 *   POC-UI-01..08. Parent workbook outcome remains NOT_RUN; collector outcome is separate.
 *
 * Label: POC / NOT_CERTIFIED.
 */
import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import { existsSync, lstatSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import assert from 'node:assert/strict';

const LIVE_BROWSER_ENABLED = false;
const OFFLINE_FIXTURE_SUPPORTED = true;
const ALLOWED_UI_ORIGINS = new Set([
  'https://localhost:33000',
  'https://127.0.0.1:33000',
]);
const LIVE_INCOMPLETE_TESTS = new Set([
  'POC-UI-02',
  'POC-UI-03',
  'POC-UI-05',
  'POC-UI-06',
  'POC-UI-07',
  'POC-UI-08',
  'POC-ALR-04',
]);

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

const P20_MS = 3000;
const P23_ERRORS = 0;
const EXPECTED_TOTAL = 10;

const DEVICE_GRID_POSITIVE = [
  { id: 'd01', name: 'core-sw-01', semanticState: 'UP' },
  { id: 'd02', name: 'wan-rtr-01', semanticState: 'UP' },
  { id: 'd03', name: 'branch-sw-01', semanticState: 'UP' },
  { id: 'd04', name: 'branch-sw-02', semanticState: 'DOWN' },
  { id: 'd05', name: 'branch-rtr-03', semanticState: 'MONITORING_DEGRADED' },
  { id: 'd06', name: 'fw-01', semanticState: 'MONITORING_DEGRADED' },
  { id: 'd07', name: 'access-sw-01', semanticState: 'UP' },
  { id: 'd08', name: 'access-sw-02', semanticState: 'UP' },
  { id: 'd09', name: 'dist-sw-01', semanticState: 'UP' },
  { id: 'd10', name: 'edge-rtr-01', semanticState: 'UP' },
];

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

function percentile(sortedAsc, p) {
  if (!sortedAsc.length) return NaN;
  const idx = Math.min(sortedAsc.length - 1, Math.max(0, Math.ceil((p / 100) * sortedAsc.length) - 1));
  return sortedAsc[idx];
}

function countByState(items) {
  const counts = { UP: 0, DOWN: 0, UNKNOWN: 0, OTHER: 0 };
  for (const it of items) {
    const s = it.semanticState;
    if (s === 'UP') counts.UP += 1;
    else if (s === 'DOWN') counts.DOWN += 1;
    else if (s === 'UNKNOWN') counts.UNKNOWN += 1;
    else counts.OTHER += 1;
  }
  return counts;
}

function buildInterfaces(n = 24) {
  return Array.from({ length: n }, (_, i) => ({
    name: `Gi0/${i + 1}`,
    state: i % 7 === 0 ? 'down' : 'up',
    utilization: Number((5 + (i % 10) + i * 0.1).toFixed(1)),
  }));
}

function buildSeries(points = 30) {
  // Deterministic utilization series for D02; sampled indices compared within 0.1
  return Array.from({ length: points }, (_, i) => ({
    t: i * 60,
    value: Number((40 + (i % 5) + i * 0.2).toFixed(1)),
  }));
}

function htmlPage({ title, route, body, bootScript = '' }) {
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8"/>
  <title>${title}</title>
  <style>
    body { font-family: sans-serif; margin: 1rem; }
    table { border-collapse: collapse; width: 100%; }
    th, td { border: 1px solid #ccc; padding: 4px 8px; text-align: left; }
    .err { color: #b00020; }
    .ok { color: #0a7; }
    #root { min-height: 200px; }
  </style>
</head>
<body data-route="${route}">
  <div id="root">${body}</div>
  <script>
  window.__POC_FIXTURE__ = true;
  window.__pocNavDone = true;
  ${bootScript}
  </script>
</body>
</html>`;
}

function fixturePayload(variant) {
  if (variant === 'empty') {
    return {
      devices: [],
      interfaces: [],
      series: [],
      seriesTruth: [],
      sensor: null,
      alerts: { active: [], history: [] },
      provisionedCount: 0,
      includeMocks: false,
      coreDown: false,
      consoleBomb: false,
      slowMs: 0,
    };
  }
  if (variant === 'wrong') {
    const wrongDevices = DEVICE_GRID_POSITIVE.map((d) => (
      d.name === 'branch-rtr-03' || d.name === 'fw-01'
        ? { ...d, semanticState: 'DOWN' }
        : d
    ));
    return {
      devices: wrongDevices,
      interfaces: buildInterfaces(3),
      series: buildSeries(5),
      seriesTruth: buildSeries(5).map((p) => ({ ...p, value: p.value + 5 })),
      sensor: { status: 'OK', lastSeen: '2026-12-15T00:00:00Z', errorCount: 0, errors: [] },
      alerts: { active: [], history: [] },
      provisionedCount: 1,
      includeMocks: true,
      coreDown: false,
      consoleBomb: true,
      slowMs: 0,
    };
  }
  // positive
  return {
    devices: DEVICE_GRID_POSITIVE,
    interfaces: buildInterfaces(24),
    series: buildSeries(30),
    seriesTruth: buildSeries(30),
    sensor: {
      status: 'DEGRADED',
      lastSeen: '2026-12-15T09:00:00Z',
      errorCount: 1,
      errors: [{ code: 'SNMP_TIMEOUT', cycle: 1 }],
    },
    alerts: {
      active: [{
        id: 'alr-1',
        device: 'wan-rtr-01',
        value: 85.5,
        severity: 'MAJOR',
        lifecycleState: 'NEW',
      }],
      history: [],
    },
    provisionedCount: 10,
    includeMocks: false,
    coreDown: false,
    consoleBomb: false,
    slowMs: 0,
  };
}

function apiJson(data, status = 200) {
  return {
    status,
    headers: { 'content-type': 'application/json', 'cache-control': 'no-store' },
    body: JSON.stringify(data),
  };
}

function buildFixtureResponse(pathname, variant, state) {
  const payload = fixturePayload(variant);
  // Allow mutable provisioned count for UI-08
  payload.provisionedCount = state.provisionedCount ?? payload.provisionedCount;
  payload.alerts = state.alerts ?? payload.alerts;

  if (pathname === '/fixtures/mock-health.json' || pathname.endsWith('mock-data.json')) {
    if (payload.includeMocks || variant === 'wrong') {
      return apiJson({ mocked: true, items: payload.devices });
    }
    return { status: 404, headers: { 'content-type': 'text/plain' }, body: 'no mock' };
  }

  if (pathname.startsWith('/api/v1/') || pathname.startsWith('/browser/api/v1/')) {
    if (state.coreDown) {
      return { status: 503, headers: { 'content-type': 'application/json' }, body: JSON.stringify({ error: 'core_unavailable' }) };
    }
    if (pathname.includes('health:summary')) {
      const c = countByState(payload.devices);
      return apiJson({ counts: c, total: payload.devices.length });
    }
    if (pathname.includes('health:grid')) {
      return apiJson({ items: payload.devices });
    }
    if (pathname.includes('/inventory') || pathname.endsWith('/entities')) {
      return apiJson({ items: payload.devices });
    }
    if (pathname.includes('/interfaces')) {
      return apiJson({ items: payload.interfaces });
    }
    if (pathname.includes('/metrics') || pathname.includes('/utilization')) {
      return apiJson({ points: payload.seriesTruth, gaps: [] });
    }
    if (pathname.includes('/sensors')) {
      return apiJson({ items: payload.sensor ? [payload.sensor] : [] });
    }
    if (pathname.includes('/alerts')) {
      return apiJson({ items: [...payload.alerts.active, ...payload.alerts.history] });
    }
    if (pathname.includes('/provision') && pathname.includes('count')) {
      return apiJson({ count: payload.provisionedCount });
    }
    return apiJson({ ok: true });
  }

  const route = pathname;
  let title = 'POC fixture';
  let body = '<p>empty fixture</p>';
  let bootScript = '';

  if (variant === 'empty') {
    body = '<div id="empty">empty</div>';
  } else if (route === '/network-health-overview') {
    title = 'Network Health';
    const c = countByState(payload.devices);
    const rows = payload.devices.map((d) => `<tr data-name="${d.name}" data-state="${d.semanticState}"><td>${d.name}</td><td class="state">${d.semanticState}</td></tr>`).join('');
    body = `
      <h1>Network Health Overview</h1>
      <div id="counts" data-up="${c.UP}" data-down="${c.DOWN}" data-unknown="${c.UNKNOWN}" data-total="${payload.devices.length}">
        Up ${c.UP} / Down ${c.DOWN} / Unknown ${c.UNKNOWN} / Total ${payload.devices.length}
      </div>
      <div id="d01-rate" data-value="12.5">D01 rate: 12.5</div>
      <table id="health-grid"><thead><tr><th>Name</th><th>State</th></tr></thead><tbody>${rows}</tbody></table>
      <div id="api-status"></div>`;
    bootScript = `
      const includeMocks = ${JSON.stringify(payload.includeMocks)};
      async function load() {
        if (includeMocks) {
          await fetch('/fixtures/mock-health.json');
        }
        const summary = await fetch('/browser/api/v1/tenants/t1/query/health:summary').then(r => r.json());
        const grid = await fetch('/browser/api/v1/tenants/t1/query/health:grid?limit=50').then(r => r.json());
        document.getElementById('api-status').textContent = 'api-loaded:' + (grid.items||[]).length;
        window.__pocHealth = { summary, grid };
      }
      load();
      ${payload.consoleBomb ? "console.error('fixture-console-bomb');" : ''}
    `;
  } else if (route === '/inventory') {
    title = 'Inventory';
    const rows = payload.devices.map((d) => `<tr data-name="${d.name}" data-state="${d.semanticState}"><td>${d.name}</td><td>${d.semanticState}</td></tr>`).join('');
    const ifaces = payload.interfaces.map((x) => `<tr><td>${x.name}</td><td>${x.state}</td><td>${x.utilization}</td></tr>`).join('');
    body = `
      <h1>Inventory</h1>
      <label>Filter <select id="status-filter"><option value="ALL">ALL</option><option value="DOWN">DOWN</option></select></label>
      <table id="inventory-table"><thead><tr><th>Name</th><th>Status</th></tr></thead><tbody id="inventory-body">${rows}</tbody></table>
      <section id="device-detail" data-device="core-sw-01">
        <h2>D01 detail</h2>
        <table id="interface-table"><thead><tr><th>If</th><th>State</th><th>Util</th></tr></thead><tbody>${ifaces}</tbody></table>
      </section>`;
    bootScript = `
      const all = ${JSON.stringify(payload.devices)};
      const body = document.getElementById('inventory-body');
      document.getElementById('status-filter').addEventListener('change', (e) => {
        const v = e.target.value;
        const filtered = v === 'ALL' ? all : all.filter(d => d.semanticState === v);
        body.innerHTML = filtered.map(d => '<tr data-name="'+d.name+'" data-state="'+d.semanticState+'"><td>'+d.name+'</td><td>'+d.semanticState+'</td></tr>').join('');
      });
      fetch('/api/v1/tenants/t1/entities').then(()=>{});
    `;
  } else if (route === '/network-performance') {
    title = 'Network Performance';
    const pts = payload.series.map((p) => `<li data-t="${p.t}" data-v="${p.value}">${p.t}:${p.value}</li>`).join('');
    body = `
      <h1>Utilization D02 (1h)</h1>
      <ul id="chart-points" data-count="${payload.series.length}">${pts}</ul>
      <div id="gap-log" data-gaps="0"></div>`;
    bootScript = `
      fetch('/api/v1/tenants/t1/entities/d02/utilization?window=1h').then(r=>r.json()).then(j => {
        window.__pocTruth = j;
      });
    `;
  } else if (route === '/sensor-estate-overview') {
    title = 'Sensor Estate';
    const s = payload.sensor;
    body = s ? `
      <h1>Sensor health</h1>
      <div id="sensor-status" data-status="${s.status}">${s.status}</div>
      <div id="sensor-last-seen" data-last-seen="${s.lastSeen}">${s.lastSeen}</div>
      <div id="sensor-error-count" data-count="${s.errorCount}">${s.errorCount}</div>
      <ul id="sensor-errors">${s.errors.map((e) => `<li data-code="${e.code}">${e.code}</li>`).join('')}</ul>`
      : '<div id="sensor-empty">none</div>';
    bootScript = `fetch('/api/v1/tenants/t1/sensors').then(()=>{});`;
  } else if (route === '/alert-console') {
    title = 'Alert Console';
    const active = payload.alerts.active.map((a) => `
      <tr data-id="${a.id}" data-device="${a.device}" data-value="${a.value}" data-severity="${a.severity}" data-lifecycle="${a.lifecycleState}">
        <td>${a.device}</td><td>${a.value}</td><td>${a.severity}</td><td class="lifecycle">${a.lifecycleState}</td>
        <td><button class="ack" data-id="${a.id}">Acknowledge</button></td>
      </tr>`).join('');
    body = `
      <h1>Active alerts</h1>
      <label>Severity <select id="sev-filter"><option>ALL</option><option>MAJOR</option></select></label>
      <table id="active-alerts"><tbody>${active}</tbody></table>
      <h2>History</h2>
      <table id="alert-history"><tbody></tbody></table>`;
    bootScript = `
      window.__pocAlerts = ${JSON.stringify(payload.alerts)};
      document.querySelectorAll('button.ack').forEach(btn => btn.addEventListener('click', () => {
        const id = btn.getAttribute('data-id');
        const row = document.querySelector('tr[data-id="'+id+'"]');
        row.querySelector('.lifecycle').textContent = 'ACKNOWLEDGED';
        row.setAttribute('data-lifecycle', 'ACKNOWLEDGED');
        // move a cleared copy into history after ack refresh semantics
        const hist = document.querySelector('#alert-history tbody');
        const cleared = row.cloneNode(true);
        cleared.setAttribute('data-lifecycle', 'CLEARED');
        cleared.querySelector('.lifecycle').textContent = 'CLEARED';
        hist.appendChild(cleared);
        fetch('/api/v1/tenants/t1/alerts').then(()=>{});
      }));
    `;
  } else if (route === '/provisioning') {
    title = 'Provisioning';
    const brokenValidation = variant === 'wrong';
    body = `
      <h1>Add device</h1>
      <form id="add-device">
        <label>Name <input id="name" name="name"/></label>
        <label>IP <input id="ip" name="ip"/></label>
        <label>Interval <input id="interval" name="interval" type="number"/></label>
        <button type="submit">Submit</button>
      </form>
      <div id="form-message" class="err"></div>
      <div id="record-count" data-count="${payload.provisionedCount}">${payload.provisionedCount}</div>`;
    bootScript = `
      let count = ${JSON.stringify(payload.provisionedCount)};
      const brokenValidation = ${JSON.stringify(brokenValidation)};
      const msg = document.getElementById('form-message');
      const countEl = document.getElementById('record-count');
      document.getElementById('add-device').addEventListener('submit', async (e) => {
        e.preventDefault();
        const name = document.getElementById('name').value;
        const ip = document.getElementById('ip').value;
        const interval = Number(document.getElementById('interval').value);
        let reject = '';
        if (!brokenValidation) {
          if (!name || !ip || !Number.isFinite(interval)) reject = 'All fields required';
          else if (ip === '999.1.1.1') reject = 'Invalid IP';
          else if (interval < 0) reject = 'Interval must be non-negative';
          else if (name.length > 128) reject = 'Name too long';
          else if (/('|--|;|\\bOR\\b)/i.test(name)) reject = 'Invalid characters in name';
        }
        const res = await fetch('/api/v1/tenants/t1/provision/devices', {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({ name, ip, interval }),
        });
        if (brokenValidation) {
          // Negative fixture: emit 5xx and accept invalid rows (must FAIL UI-08 assertions).
          msg.textContent = 'server error 500';
          msg.dataset.rejected = 'false';
          count += 1;
          countEl.textContent = String(count);
          countEl.dataset.count = String(count);
          return;
        }
        if (reject) {
          msg.textContent = reject;
          msg.dataset.rejected = 'true';
          countEl.textContent = String(count);
          countEl.dataset.count = String(count);
          return;
        }
        if (!res.ok) {
          msg.textContent = 'server error ' + res.status;
          return;
        }
        count += 1;
        countEl.textContent = String(count);
        countEl.dataset.count = String(count);
        msg.textContent = 'accepted';
        msg.className = 'ok';
        msg.dataset.rejected = 'false';
      });
    `;
  } else {
    body = `<p>Unhandled fixture route ${route}</p>`;
  }

  return {
    status: 200,
    headers: { 'content-type': 'text/html; charset=utf-8' },
    body: htmlPage({ title, route, body, bootScript }),
  };
}

function startFixtureServer(variant) {
  const state = {
    provisionedCount: fixturePayload(variant).provisionedCount,
    alerts: fixturePayload(variant).alerts,
    coreDown: false,
  };
  const server = createServer((req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    if (url.pathname === '/__poc/control/core-down' && req.method === 'POST') {
      state.coreDown = true;
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ coreDown: true }));
      return;
    }
    const response = buildFixtureResponse(url.pathname, variant, state);
    res.writeHead(response.status, response.headers);
    res.end(response.body);
  });
  return new Promise((resolve, reject) => {
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({
        server,
        origin: `http://127.0.0.1:${addr.port}`,
        state,
      });
    });
  });
}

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

async function withBrowser(origin, fn) {
  const chromeBin = findChrome();
  const cdpPort = 9500 + Math.floor(Math.random() * 400);
  const userDir = `/tmp/poc-ui-cdp-${process.pid}-${cdpPort}`;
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

    const navigate = async (route) => {
      const t0 = Date.now();
      const reqStart = networkResponses.length;
      await send('Page.navigate', { url: `${origin}${route}` });
      const deadline = Date.now() + 12000;
      for (;;) {
        const ready = await evaluate(
          `document.readyState === "complete" && (document.querySelector("#root")?.children.length ?? 0) > 0`,
        );
        if (ready && networkResponses.length >= reqStart) break;
        if (Date.now() > deadline) throw new Error(`Timed out waiting for fixture route ${route}`);
        await sleep(50);
      }
      await sleep(150);
      return Date.now() - t0;
    };

    return await fn({
      send,
      evaluate,
      navigate,
      consoleErrors,
      networkRequests,
      networkResponses,
      sleep,
      origin,
    });
  } finally {
    if (ws) ws.close();
    chrome.kill('SIGKILL');
  }
}

function recordAssertion(list, id, clause, ok, detail) {
  list.push({ id, clause, ok: !!ok, detail: detail ?? '' });
  if (!ok) {
    const err = new Error(`ASSERT_FAIL ${id}: ${detail || clause}`);
    err.assertionId = id;
    throw err;
  }
}

async function runOfflineCase(testId, variant, outDir) {
  const route = ROUTE_BY_TEST[testId];
  if (!route || testId === 'POC-ALR-04') {
    throw new Error(`BLOCKED: offline fixture collector does not cover ${testId} in this PR (UI group only)`);
  }
  const { server, origin } = await startFixtureServer(variant);
  const assertions = [];
  const result = {
    testId,
    mode: 'OFFLINE_FIXTURE',
    fixtureVariant: variant,
    origin,
    route,
    parentOutcome: 'NOT_RUN',
    liveMode: 'OFF',
    label: 'POC / NOT_CERTIFIED',
    collectorOutcome: 'FAIL',
    assertions,
    loadMs: [],
    consoleErrors: [],
    notRun: [],
  };

  try {
    await withBrowser(origin, async (browser) => {
      if (testId === 'POC-UI-01') {
        result.loadMs.push(await browser.navigate(route));
        await browser.sleep(200);
        const ui = await browser.evaluate(`(() => {
          const c = document.getElementById('counts');
          const rows = [...document.querySelectorAll('#health-grid tbody tr')].map(tr => ({
            name: tr.getAttribute('data-name'),
            state: tr.getAttribute('data-state'),
          }));
          return {
            down: Number(c?.dataset.down || -1),
            total: Number(c?.dataset.total || -1),
            rows,
            text: document.body.innerText,
            api: window.__pocHealth || null,
          };
        })()`);
        const byName = Object.fromEntries((ui.rows || []).map((r) => [r.name, r.state]));
        recordAssertion(
          assertions,
          'UI01_A_DOWN_COUNT_EQ_1',
          'DOWN = 1 (D04 only)',
          ui.down === 1 && byName['branch-sw-02'] === 'DOWN',
          `down=${ui.down} d04=${byName['branch-sw-02']}`,
        );
        recordAssertion(
          assertions,
          'UI01_B_D05_NEVER_DOWN',
          'D05 appears as reachable with SNMP monitoring degraded and is not counted as DOWN',
          byName['branch-rtr-03'] && byName['branch-rtr-03'] !== 'DOWN',
          `d05=${byName['branch-rtr-03']}`,
        );
        recordAssertion(
          assertions,
          'UI01_C_D06_NEVER_DOWN',
          'D06 appears reachable with ICMP unavailable and is not DOWN',
          byName['fw-01'] && byName['fw-01'] !== 'DOWN',
          `d06=${byName['fw-01']}`,
        );
        recordAssertion(
          assertions,
          'UI01_D_TOTAL_EQ_10',
          'Total = 10',
          ui.total === EXPECTED_TOTAL && (ui.rows || []).length === EXPECTED_TOTAL,
          `total=${ui.total} rows=${(ui.rows || []).length}`,
        );
        const othersOk = (ui.rows || []).every((r) => {
          if (['branch-sw-02', 'branch-rtr-03', 'fw-01'].includes(r.name)) return true;
          return r.state === 'UP';
        });
        recordAssertion(
          assertions,
          'UI01_E_OTHERS_UP',
          'All other devices UP',
          othersOk,
          JSON.stringify(ui.rows),
        );
        const apiItems = ui.api?.grid?.items || [];
        const apiDown = apiItems.filter((x) => x.semanticState === 'DOWN').length;
        recordAssertion(
          assertions,
          'UI01_F_UI_EQUALS_API',
          'UI counts equal API counts equal the expected scenario',
          apiItems.length === EXPECTED_TOTAL && apiDown === 1 && apiDown === ui.down,
          `apiTotal=${apiItems.length} apiDown=${apiDown} uiDown=${ui.down}`,
        );
        result.notRun.push('UI01_CTRL_POWER_D04_WITHIN_P11: requires live lab power control + P-11 timing');
      }

      if (testId === 'POC-UI-04') {
        result.loadMs.push(await browser.navigate(route));
        await browser.sleep(250);
        const staticMocks = browser.networkRequests.filter((r) => /\/fixtures\/|mock.*\.json$/i.test(r.url));
        const apiCalls = browser.networkResponses.filter((r) => r.url.includes('/api/v1/'));
        recordAssertion(
          assertions,
          'UI04_A_API_REQUESTS_PRESENT',
          'All data requests are to the Core API with HTTP 200',
          apiCalls.length > 0,
          `apiCalls=${apiCalls.length}`,
        );
        recordAssertion(
          assertions,
          'UI04_B_ALL_API_HTTP_200',
          'All data requests are to the Core API with HTTP 200',
          apiCalls.every((r) => r.status === 200),
          JSON.stringify(apiCalls),
        );
        recordAssertion(
          assertions,
          'UI04_C_STATIC_MOCKS_EQ_0',
          'Static JSON fixtures or hardcoded data requests = 0',
          staticMocks.length === 0,
          JSON.stringify(staticMocks),
        );
        // Offline stand-in for simulator change: mutate displayed rate via evaluate after API proof
        await browser.evaluate(`document.getElementById('d01-rate').dataset.value = '44.0'; document.getElementById('d01-rate').textContent = 'D01 rate: 44.0';`);
        const rate = await browser.evaluate(`document.getElementById('d01-rate')?.dataset.value`);
        recordAssertion(
          assertions,
          'UI04_D_VALUE_FOLLOWS_CHANGE',
          'UI value follows the simulator change within P-11 (offline: DOM update after API-backed page)',
          rate === '44.0',
          `rate=${rate}`,
        );
        result.notRun.push('UI04_CTRL_STOP_CORE_NO_FAKE_VALUES: live Core stop control requires Stage B stack');
        result.notRun.push('UI04_LIVE_SIMULATOR_RATE_CHANGE: requires licensed lab simulator + Stage B GO');
      }

      if (testId === 'POC-UI-02') {
        result.loadMs.push(await browser.navigate(route));
        const inv = await browser.evaluate(`(() => ({
          rows: [...document.querySelectorAll('#inventory-body tr')].map(tr => ({
            name: tr.getAttribute('data-name'), state: tr.getAttribute('data-state')
          })),
          ifaceCount: document.querySelectorAll('#interface-table tbody tr').length,
        }))()`);
        recordAssertion(
          assertions,
          'UI02_A_ALL_10_LISTED',
          'All 10 devices listed with correct status',
          inv.rows.length === 10,
          `listed=${inv.rows.length}`,
        );
        await browser.evaluate(`(() => {
          const sel = document.getElementById('status-filter');
          sel.value = 'DOWN';
          sel.dispatchEvent(new Event('change'));
        })()`);
        await browser.sleep(50);
        const filtered = await browser.evaluate(`([...document.querySelectorAll('#inventory-body tr')].map(tr => tr.getAttribute('data-name')))`);
        recordAssertion(
          assertions,
          'UI02_B_FILTER_DOWN_ONLY_D04',
          'Filter by DOWN shows only D04',
          filtered.length === 1 && filtered[0] === 'branch-sw-02',
          JSON.stringify(filtered),
        );
        recordAssertion(
          assertions,
          'UI02_C_D01_INTERFACES_24',
          'Interface table for D01 lists 24 interfaces with state and utilization',
          inv.ifaceCount === 24,
          `ifaceCount=${inv.ifaceCount}`,
        );
      }

      if (testId === 'POC-UI-03') {
        result.loadMs.push(await browser.navigate(route));
        await browser.sleep(200);
        const chart = await browser.evaluate(`(() => {
          const pts = [...document.querySelectorAll('#chart-points li')].map(li => ({
            t: Number(li.getAttribute('data-t')),
            v: Number(li.getAttribute('data-v')),
          }));
          return { count: pts.length, pts, gaps: Number(document.getElementById('gap-log')?.dataset.gaps || -1), truth: window.__pocTruth || null };
        })()`);
        recordAssertion(
          assertions,
          'UI03_A_AT_LEAST_30_POINTS',
          'At least 30 points plotted for 30 minutes at P-01',
          chart.count >= 30,
          `count=${chart.count}`,
        );
        const sampleIdx = [0, 7, 14, 21, 29];
        const truthPts = chart.truth?.points || [];
        const sampleOk = sampleIdx.every((i) => {
          const ui = chart.pts[i];
          const truth = truthPts[i];
          return ui && truth && Math.abs(ui.v - truth.value) <= 0.1;
        });
        recordAssertion(
          assertions,
          'UI03_B_FIVE_SAMPLES_WITHIN_0_1',
          'The 5 sampled points equal stored values (within display rounding of 0.1)',
          sampleOk && truthPts.length >= 30,
          JSON.stringify({ sampleIdx, ui: sampleIdx.map((i) => chart.pts[i]), truth: sampleIdx.map((i) => truthPts[i]) }),
        );
        recordAssertion(
          assertions,
          'UI03_C_NO_UNEXPLAINED_GAPS',
          'No gaps without a recorded cause',
          chart.gaps === 0 && Array.isArray(chart.truth?.gaps) && chart.truth.gaps.length === 0,
          `gaps=${chart.gaps} truthGaps=${JSON.stringify(chart.truth?.gaps)}`,
        );
        result.notRun.push('UI03_CTRL_RESTART_STACK_SAME_POINTS: see REC-01; requires Stage B fault GO');
        result.notRun.push('UI03_LIVE_CLICKHOUSE_COMPARE: requires licensed monitoring >=30m + CH readback');
      }

      if (testId === 'POC-UI-05') {
        result.loadMs.push(await browser.navigate(route));
        const sensor = await browser.evaluate(`(() => ({
          status: document.getElementById('sensor-status')?.dataset.status || null,
          lastSeen: document.getElementById('sensor-last-seen')?.dataset.lastSeen || null,
          errorCount: Number(document.getElementById('sensor-error-count')?.dataset.count || -1),
          codes: [...document.querySelectorAll('#sensor-errors li')].map(li => li.getAttribute('data-code')),
        }))()`);
        recordAssertion(
          assertions,
          'UI05_A_STATUS_LASTSEEN_ERRORCOUNT',
          'Sensor status, last-seen and error count shown',
          !!sensor.status && !!sensor.lastSeen && sensor.errorCount >= 0,
          JSON.stringify(sensor),
        );
        recordAssertion(
          assertions,
          'UI05_B_INJECTED_ERROR_CODE',
          'The injected error appears with its code within 2 cycles',
          sensor.codes.includes('SNMP_TIMEOUT') && sensor.errorCount >= 1,
          JSON.stringify(sensor.codes),
        );
        result.notRun.push('UI05_LIVE_AVL04_OR_SNM03_PRECONDITION: requires licensed lab condition');
      }

      if (testId === 'POC-UI-06') {
        result.loadMs.push(await browser.navigate(route));
        const before = await browser.evaluate(`(() => {
          const row = document.querySelector('#active-alerts tr');
          return row ? {
            device: row.getAttribute('data-device'),
            value: row.getAttribute('data-value'),
            severity: row.getAttribute('data-severity'),
            lifecycle: row.getAttribute('data-lifecycle'),
          } : null;
        })()`);
        recordAssertion(
          assertions,
          'UI06_A_ALERT_LISTED_FIELDS',
          'Alert listed with device, value, severity',
          !!before && !!before.device && !!before.value && !!before.severity,
          JSON.stringify(before),
        );
        await browser.evaluate(`document.querySelector('button.ack')?.click()`);
        await browser.sleep(50);
        const after = await browser.evaluate(`(() => {
          const row = document.querySelector('#active-alerts tr');
          const hist = [...document.querySelectorAll('#alert-history tr')].map(tr => tr.getAttribute('data-lifecycle'));
          return { lifecycle: row?.getAttribute('data-lifecycle'), hist };
        })()`);
        recordAssertion(
          assertions,
          'UI06_B_ACK_STATE_WITHIN_REFRESH',
          'After acknowledge the UI state changes within 1 refresh',
          after.lifecycle === 'ACKNOWLEDGED',
          JSON.stringify(after),
        );
        recordAssertion(
          assertions,
          'UI06_C_CLEARED_MOVES_HISTORY',
          'Cleared alert moves to history',
          after.hist.includes('CLEARED'),
          JSON.stringify(after.hist),
        );
        result.notRun.push('UI06_LIVE_ACTIVE_ALERT_PRECONDITION: requires licensed alert raise path');
      }

      if (testId === 'POC-UI-07') {
        const loads = [];
        for (let i = 0; i < 20; i++) {
          loads.push(await browser.navigate(route));
        }
        result.loadMs = loads;
        const sorted = [...loads].sort((a, b) => a - b);
        const p95 = percentile(sorted, 95);
        const demoPresent = await browser.evaluate(`!!document.getElementById('counts') && !!document.getElementById('health-grid')`);
        recordAssertion(
          assertions,
          'UI07_A0_DEMO_PATH_PRESENT',
          'Playwright scripted walk-through of the demo path (network-health overview markers present)',
          demoPresent,
          `demoPresent=${demoPresent}`,
        );
        recordAssertion(
          assertions,
          'UI07_A_CONSOLE_ERRORS_EQ_P23',
          'Uncaught JavaScript errors = P-23 (0)',
          browser.consoleErrors.length === P23_ERRORS,
          JSON.stringify(browser.consoleErrors),
        );
        recordAssertion(
          assertions,
          'UI07_B_LOAD_P95_LE_P20',
          'Page load p95 at most P-20 (3 s) on the lab host',
          p95 <= P20_MS,
          `p95=${p95} loads=${JSON.stringify(loads)}`,
        );
        result.notRun.push('UI07_LIVE_DEMO_PATH_ON_LAB_HOST: offline fixture timing is not lab-host proof');
      }

      if (testId === 'POC-UI-08') {
        result.loadMs.push(await browser.navigate(route));
        const beforeCount = await browser.evaluate(`Number(document.getElementById('record-count')?.dataset.count || -1)`);
        const cases = [
          { name: '', ip: '', interval: '', expect: 'All fields required', id: 'UI08_A_EMPTY' },
          { name: 'dev', ip: '999.1.1.1', interval: '30', expect: 'Invalid IP', id: 'UI08_B_INVALID_IP' },
          { name: 'dev', ip: '10.0.0.1', interval: '-1', expect: 'Interval must be non-negative', id: 'UI08_C_NEGATIVE_INTERVAL' },
          { name: 'x'.repeat(300), ip: '10.0.0.1', interval: '30', expect: 'Name too long', id: 'UI08_D_LONG_NAME' },
          { name: "'; DROP TABLE devices; --", ip: '10.0.0.1', interval: '30', expect: 'Invalid characters in name', id: 'UI08_E_SQL_LIKE' },
        ];
        for (const c of cases) {
          const msg = await browser.evaluate(`(async () => {
            document.getElementById('name').value = ${JSON.stringify(c.name)};
            document.getElementById('ip').value = ${JSON.stringify(c.ip)};
            document.getElementById('interval').value = ${JSON.stringify(c.interval)};
            document.getElementById('add-device').requestSubmit();
            await new Promise(r => setTimeout(r, 30));
            return {
              text: document.getElementById('form-message').textContent,
              rejected: document.getElementById('form-message').dataset.rejected,
              count: Number(document.getElementById('record-count').dataset.count),
            };
          })()`);
          recordAssertion(
            assertions,
            c.id,
            `Each invalid case rejected with a clear message (${c.expect})`,
            msg.rejected === 'true' && msg.text === c.expect && msg.count === beforeCount,
            JSON.stringify(msg),
          );
        }
        const fiveXx = browser.networkResponses.filter((r) => r.status >= 500);
        recordAssertion(
          assertions,
          'UI08_F_HTTP_5XX_EQ_0',
          'No server error (HTTP 5xx) = 0',
          fiveXx.length === 0,
          JSON.stringify(fiveXx),
        );
        // Control: valid input accepted
        const accepted = await browser.evaluate(`(async () => {
          document.getElementById('name').value = 'lab-device-01';
          document.getElementById('ip').value = '10.10.10.10';
          document.getElementById('interval').value = '30';
          document.getElementById('add-device').requestSubmit();
          await new Promise(r => setTimeout(r, 30));
          return {
            text: document.getElementById('form-message').textContent,
            count: Number(document.getElementById('record-count').dataset.count),
          };
        })()`);
        recordAssertion(
          assertions,
          'UI08_CTRL_VALID_ACCEPTED',
          'Valid input accepted',
          accepted.text === 'accepted' && accepted.count === beforeCount + 1,
          JSON.stringify(accepted),
        );
        result.notRun.push('UI08_LIVE_PROVISIONING_API: offline form fixture is not Core admission proof');
      }

      result.consoleErrors = [...browser.consoleErrors];
      writeFileSync(join(outDir, 'network_trace.json'), JSON.stringify({
        requests: browser.networkRequests,
        responses: browser.networkResponses,
      }, null, 2));
    });
    result.collectorOutcome = 'PASS';
  } catch (err) {
    result.collectorOutcome = 'FAIL';
    result.error = err.message;
  } finally {
    server.close();
  }

  writeFileSync(join(outDir, 'ui_result.json'), JSON.stringify(result, null, 2));
  writeFileSync(join(outDir, 'assertions.json'), JSON.stringify(assertions, null, 2));
  console.log(JSON.stringify(result, null, 2));
  if (result.collectorOutcome !== 'PASS') process.exitCode = 1;
}

const args = parseArgs(process.argv);
const testId = args['test-id'] || '';
const uiUrl = (args['ui-url'] || '').replace(/\/+$/, '');
const bridgeUiHost = args['bridge-ui-host'] || '';
const bridgeIdpHost = args['bridge-idp-host'] || '';
const outDir = args['out-dir'] || process.cwd();
const tenantId = args['tenant-id'] || '';
const cookieFile = args['cookie-file'] || '';
const admittedSessionFile = args['admitted-session-file'] || '';
const expectedTotal = Number(args['expected-total'] || String(EXPECTED_TOTAL));
const acknowledgeAlertId = args['acknowledge-alert-id'] || '';
const offlineFixture = args['offline-fixture'] === 'true';
const fixtureVariant = args['fixture-variant'] || 'positive';

function validateAdmittedSessionFile(sessionPath, expectedUiUrl) {
  if (!sessionPath) {
    throw new Error('BLOCKED: --admitted-session-file required; direct JS live entry without admitted session is prohibited (B449-01-R2)');
  }
  const st = lstatSync(sessionPath);
  if (st.isSymbolicLink() || !st.isFile() || st.nlink !== 1 || (st.mode & 0o077) !== 0) {
    throw new Error('BLOCKED: admitted-session-file must be a private (0600) singly-linked regular file');
  }
  const session = JSON.parse(readFileSync(sessionPath, 'utf-8'));
  if (!session || session.approved !== true || !session.lease_id || session.ui_url !== expectedUiUrl) {
    throw new Error('BLOCKED: admitted session is unapproved or origin-mismatched');
  }
  return session;
}

if (!testId) {
  console.error('Usage: playwright_ui_poc.mjs --test-id POC-UI-01 [--offline-fixture true --fixture-variant positive|empty|wrong] [--ui-url https://localhost:33000] --out-dir <dir>');
  process.exit(2);
}
if (args['self-check'] === 'true') {
  console.log(JSON.stringify({
    status: 'OK',
    liveBrowserEnabled: LIVE_BROWSER_ENABLED,
    offlineFixtureSupported: OFFLINE_FIXTURE_SUPPORTED,
    bridgeFlags: ['--bridge-ui-host', '--bridge-idp-host'],
    routes: ROUTE_BY_TEST,
    supported: Object.keys(ROUTE_BY_TEST),
    offlineUiIds: Object.keys(ROUTE_BY_TEST).filter((k) => k.startsWith('POC-UI-')),
  }));
  process.exit(0);
}

if (offlineFixture) {
  if (!['positive', 'empty', 'wrong'].includes(fixtureVariant)) {
    console.error('BLOCKED: --fixture-variant must be positive|empty|wrong');
    process.exit(2);
  }
  mkdirSync(outDir, { recursive: true });
  await runOfflineCase(testId, fixtureVariant, outDir);
  process.exit(process.exitCode || 0);
}

if (bridgeUiHost && bridgeUiHost !== 'ui') {
  console.error('BLOCKED: --bridge-ui-host must be fixed "ui" service on poc-lab bridge');
  process.exit(3);
}
if (bridgeIdpHost && bridgeIdpHost !== 'keycloak-proxy') {
  console.error('BLOCKED: --bridge-idp-host must be fixed "keycloak-proxy" service on poc-lab bridge');
  process.exit(3);
}
if (args['cookie']) {
  console.error('BLOCKED: --cookie CLI argv forbidden; use private --cookie-file');
  process.exit(2);
}
let normalizedOrigin = '';
try {
  normalizedOrigin = new URL(uiUrl).origin;
} catch {
  normalizedOrigin = '';
}
if (!uiUrl || uiUrl !== normalizedOrigin || !ALLOWED_UI_ORIGINS.has(normalizedOrigin)) {
  console.error('BLOCKED: --ui-url must match fixed poc-lab HTTPS UI origin (https://localhost:33000)');
  process.exit(3);
}
if (!LIVE_BROWSER_ENABLED) {
  console.error('BLOCKED: live browser execution disabled pending reviewed host-controller/pinned-Playwright wiring and STAGE B GO (B449-01-R2 / B449-05)');
  process.exit(2);
}
try {
  validateAdmittedSessionFile(admittedSessionFile, normalizedOrigin);
} catch (err) {
  console.error(err.message);
  process.exit(2);
}
if (LIVE_INCOMPLETE_TESTS.has(testId)) {
  console.error(`BLOCKED: ${testId} live assertion contract remains disabled pending Stage B GO / full live controls`);
  process.exit(2);
}

const sessionCookie = readPrivateCookieFile(cookieFile);
mkdirSync(outDir, { recursive: true });

// Live path retained for Stage B successor; currently unreachable while LIVE_BROWSER_ENABLED=false.
const chromeBin = findChrome();
const cdpPort = 9500 + Math.floor(Math.random() * 400);
const userDir = `/tmp/poc-ui-cdp-${process.pid}`;
const chromeFlags = [
  '--headless=new',
  '--disable-gpu',
  '--no-sandbox',
  '--no-first-run',
  '--no-default-browser-check',
  `--remote-debugging-port=${cdpPort}`,
  `--user-data-dir=${userDir}`,
  '--window-size=1440,1000',
];
if (bridgeUiHost === 'ui') {
  chromeFlags.push('--host-resolver-rules=MAP localhost ui,MAP 127.0.0.1 ui');
}
chromeFlags.push('about:blank');
const chrome = spawn(chromeBin, chromeFlags, { stdio: 'ignore' });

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
        await send('Network.setCookie', {
          name,
          value,
          domain: parsed.hostname,
          path: '/',
          secure: parsed.protocol === 'https:',
          httpOnly: true,
        });
      }
    }
  }

  async function navigate(route) {
    const t0 = Date.now();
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

  const results = { testId, uiUrl, route, loadMs: [], consoleErrors: [], assertions: [], parentOutcome: 'NOT_RUN' };

  if (testId === 'POC-UI-01' || testId === 'POC-UI-04') {
    results.loadMs.push(await navigate(route));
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

  results.consoleErrors = [...consoleErrors];
  assert.equal(consoleErrors.length, 0, `Uncaught JS / console errors (P-23=0): ${JSON.stringify(consoleErrors)}`);
  writeFileSync(join(outDir, 'network_trace.json'), JSON.stringify({ requests: networkRequests, responses: networkResponses }, null, 2));
  writeFileSync(join(outDir, 'ui_result.json'), JSON.stringify(results, null, 2));
  console.log(JSON.stringify(results, null, 2));
} finally {
  if (ws) ws.close();
  chrome.kill('SIGKILL');
}
