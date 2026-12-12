// Browser behaviour tests against the production build (dist/) in headless Chrome over CDP.
// Usage: node tests/browser/run-browser-tests.mjs [screenshotDir]
// Requires `vite build` output in ui/dist, google-chrome on PATH and a Node runtime with a global
// WebSocket (Node >= 22). No extra dependencies. The CI UI job (node:20-alpine) does not run this suite.
import { createServer } from 'node:http';
import { spawn } from 'node:child_process';
import { readFileSync, existsSync, mkdirSync, writeFileSync, rmSync, readdirSync } from 'node:fs';
import { join, dirname, extname, normalize } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const here = dirname(fileURLToPath(import.meta.url));
const dist = join(here, '..', '..', 'dist');
const fixtures = join(here, 'fixtures');
const shotDir = process.argv[2] ?? null;
if (shotDir) mkdirSync(shotDir, { recursive: true });
if (typeof WebSocket !== 'function') {
  console.error(`global WebSocket unavailable in Node ${process.version}: run with Node >= 22`);
  process.exit(2);
}
if (!existsSync(join(dist, 'index.html'))) {
  console.error('dist/index.html missing: run the production build first');
  process.exit(2);
}

const TYPES = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html', '.png': 'image/png', '.svg': 'image/svg+xml' };
const indexHtml = readFileSync(join(dist, 'index.html'), 'utf8');

function testPage(url) {
  const shims = (url.searchParams.get('shims') || '').split(',').filter(Boolean);
  const route = url.searchParams.get('route') || '/';
  const theme = url.searchParams.get('theme') || 'dark';
  const tags = [
    `<script>localStorage.setItem('platform.theme', ${JSON.stringify(theme)}); history.replaceState({}, '', ${JSON.stringify(route)} + location.search);</script>`,
    ...shims.map((name) => `<script src="/__fixtures/${encodeURIComponent(name)}.js"></script>`),
  ].join('\n');
  return indexHtml.replace('<script type="module"', `${tags}\n<script type="module"`);
}

const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  if (url.pathname === '/__test__') {
    res.writeHead(200, { 'content-type': 'text/html', 'cache-control': 'no-store' });
    res.end(testPage(url));
    return;
  }
  let file;
  if (url.pathname.startsWith('/__fixtures/')) {
    file = join(fixtures, normalize(url.pathname.slice('/__fixtures/'.length)).replace(/^(\.\.[/\\])+/, ''));
  } else {
    file = join(dist, normalize(url.pathname).replace(/^(\.\.[/\\])+/, ''));
  }
  if (!file.startsWith(fixtures) && !file.startsWith(dist)) {
    res.writeHead(403).end();
    return;
  }
  if (!existsSync(file) || url.pathname === '/' || !extname(file)) {
    res.writeHead(200, { 'content-type': 'text/html', 'cache-control': 'no-store' });
    res.end(indexHtml);
    return;
  }
  res.writeHead(200, { 'content-type': TYPES[extname(file)] ?? 'application/octet-stream', 'cache-control': 'no-store' });
  res.end(readFileSync(file));
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const base = `http://127.0.0.1:${server.address().port}`;

const port = 9400 + Math.floor(Math.random() * 400);
const profile = `/tmp/amrudai-browser-tests-${process.pid}`;
const chrome = spawn('google-chrome', ['--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
  `--remote-debugging-port=${port}`, `--user-data-dir=${profile}`, '--window-size=1440,1000', 'about:blank'], { stdio: 'ignore' });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let targets;
for (let i = 0; i < 75 && !targets; i++) {
  try { targets = await (await fetch(`http://127.0.0.1:${port}/json`)).json(); } catch { await sleep(200); }
}
const ws = new WebSocket(targets.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((r) => ws.addEventListener('open', r));
let seq = 0;
const pending = new Map();
const consoleErrors = [];
ws.addEventListener('message', (ev) => {
  const m = JSON.parse(ev.data);
  if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
  if (m.method === 'Runtime.exceptionThrown') consoleErrors.push(m.params.exceptionDetails.exception?.description ?? m.params.exceptionDetails.text);
  if (m.method === 'Runtime.consoleAPICalled' && m.params.type === 'error') consoleErrors.push(m.params.args.map((a) => a.value ?? a.description).join(' '));
});
const send = (method, params = {}) => new Promise((r) => { const i = ++seq; pending.set(i, r); ws.send(JSON.stringify({ id: i, method, params })); });
const evaluate = async (expression) => {
  const r = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
  if (r.result?.exceptionDetails) throw new Error(`evaluate failed: ${r.result.exceptionDetails.exception?.description ?? expression}`);
  return r.result?.result?.value;
};
await send('Page.enable');
await send('Runtime.enable');
await send('Network.enable');
await send('Network.setCacheDisabled', { cacheDisabled: true });
await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });

async function open(query) {
  consoleErrors.length = 0;
  await send('Page.navigate', { url: `${base}/__test__?${new URLSearchParams(query)}` });
  await waitFor('document.readyState === "complete" && document.querySelector("#root")?.children.length > 0', 'app mounted');
}
async function waitFor(expression, what, timeoutMs = 6000) {
  const end = Date.now() + timeoutMs;
  for (;;) {
    if (await evaluate(`Boolean(${expression})`)) return;
    if (Date.now() > end) throw new Error(`timed out waiting for ${what}: ${expression}`);
    await sleep(80);
  }
}
const text = () => evaluate('document.body.innerText');
const clickText = (selector, contains) => evaluate(`(() => { const el = [...document.querySelectorAll(${JSON.stringify(selector)})].find((e) => e.textContent.includes(${JSON.stringify(contains)})); if (!el) throw new Error('no ' + ${JSON.stringify(selector + ' ' + contains)}); el.click(); return true; })()`);
async function shot(name) {
  if (!shotDir) return;
  await evaluate('window.scrollTo(0, 0)');
  const metrics = (await send('Page.getLayoutMetrics')).result;
  const height = Math.min(4000, Math.ceil(metrics.cssContentSize.height));
  const r = await send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: true, clip: { x: 0, y: 0, width: 1440, height, scale: 1 } });
  writeFileSync(join(shotDir, `${name}.png`), Buffer.from(r.result.data, 'base64'));
}

const fill = (selector, value) => evaluate(`(() => {
  const el = document.querySelector(${JSON.stringify(selector)});
  if (!el) throw new Error('no ' + ${JSON.stringify(selector)});
  const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : el.tagName === 'SELECT' ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
  Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, ${JSON.stringify(value)});
  el.dispatchEvent(new Event(el.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
  return true;
})()`);
const pressKey = async (key, keyCode) => {
  await send('Input.dispatchKeyEvent', { type: 'keyDown', key, code: key, windowsVirtualKeyCode: keyCode });
  await send('Input.dispatchKeyEvent', { type: 'keyUp', key, code: key, windowsVirtualKeyCode: keyCode });
};
const contrastOf = (selector) => evaluate(`(() => {
  const parse = (c) => { const n = (c.match(/[\\d.]+/g) || []).map(Number); return c.startsWith('color(srgb') ? [n[0] * 255, n[1] * 255, n[2] * 255, n[3] ?? 1] : n; };
  const lum = ([r, g, b]) => [r, g, b].map((v) => { v /= 255; return v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4; })
    .reduce((a, v, i) => a + v * [0.2126, 0.7152, 0.0722][i], 0);
  const over = (top, under) => { const a = top[3] ?? 1; return [0, 1, 2].map((i) => top[i] * a + under[i] * (1 - a)); };
  const el = document.querySelector(${JSON.stringify(selector)});
  if (!el) throw new Error('no ' + ${JSON.stringify(selector)});
  for (let n = el; n; n = n.parentElement) for (const c of [n === el ? getComputedStyle(n).color : 'rgb(0,0,0)', getComputedStyle(n).backgroundColor]) if (!/^(rgba?\\(|color\\(srgb )/.test(c)) throw new Error('unparsed colour ' + c + ' on ' + n.className);
  let bg = [255, 255, 255];
  const chain = [];
  for (let n = el; n; n = n.parentElement) chain.unshift(parse(getComputedStyle(n).backgroundColor));
  for (const c of chain) if ((c[3] ?? 1) > 0) bg = over(c, bg);
  const fg = over(parse(getComputedStyle(el).color), bg);
  const [l1, l2] = [lum(fg), lum(bg)].sort((a, b) => b - a);
  return (l1 + 0.05) / (l2 + 0.05);
})()`);
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const AWAITING_PREFLIGHT = 'Approved. Monitoring setup is waiting for pre-activation checks; this device is not yet actively monitored.';

const FIXTURE = { shims: 'fixture-data,fixture-session' };
const BFF = (bff, extra = {}) => ({ shims: 'fixture-data,bff-stub', bff, ...extra });

const tests = [
  ['fixture sessions are always labelled and never shown as live', async () => {
    await open({ ...FIXTURE, route: '/alert-console' });
    await waitFor('document.querySelector(".alert-console__row-link")', 'alert rows');
    const body = await text();
    assert.match(body, /Fixture — not live/);
    assert.match(body, /Controlled fixture — not live product telemetry/);
    assert.doesNotMatch(await evaluate('document.querySelector(".workspace-header")?.innerText ?? ""'), /\bLive\b/);
  }],
  ['alert detail moves focus to its heading and restores it to the row on close', async () => {
    await open({ ...FIXTURE, route: '/alert-console' });
    await waitFor('document.querySelector(".alert-console__row-link")', 'alert rows');
    await clickText('.alert-console__row-link', 'fixture-alert-2');
    await waitFor('document.activeElement?.id === "alert-detail-heading"', 'focus on detail heading');
    await waitFor('document.body.innerText.includes("fixture-policy-2")', 'detail loaded');
    await clickText('button', 'Close');
    await waitFor('document.activeElement?.dataset?.alertId === "018f0e0a-0000-7000-8000-0000000000c2"', 'focus restored to originating row');
    assert.equal(await evaluate('document.getElementById("alert-detail-heading")'), null);
  }],
  ['alert selection clears when the alert list reloads', async () => {
    await open({ ...FIXTURE, route: '/alert-console' });
    await waitFor('document.querySelector(".alert-console__row-link")', 'alert rows');
    await clickText('.alert-console__row-link', 'fixture-alert-1');
    await waitFor('document.getElementById("alert-detail-heading")', 'detail open');
    const before = await evaluate('globalThis.__fixtureCalls.byPath[`/api/v1/tenants/${globalThis.__fixtureTenant}/alerts`]');
    await evaluate(`(() => { const s = document.getElementById('alert-severity-filter'); Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(s, 'CRITICAL'); s.dispatchEvent(new Event('change', { bubbles: true })); return true; })()`);
    await clickText('button', 'Apply filters');
    await waitFor(`globalThis.__fixtureCalls.byPath[\`/api/v1/tenants/\${globalThis.__fixtureTenant}/alerts\`] > ${before}`, 'alert list re-read');
    await waitFor('document.querySelector(".alert-console__row-link")', 'rows back');
    await waitFor('!document.getElementById("alert-detail-heading")', 'detail cleared');
  }],
  ['raw quality codes are not the primary text and remain in technical details', async () => {
    await open({ ...FIXTURE, route: '/alert-console' });
    await waitFor('document.querySelector("[data-testid=alert-console-customer-quality]")', 'customer quality line');
    const primary = await evaluate('document.querySelector("[data-testid=alert-console-customer-quality]").innerText');
    assert.match(primary, /Alert evaluation: Not yet evaluated\. Data: Up to date\./);
    assert.doesNotMatch(primary, /UNEVALUATED|STORAGE_ONLY/);
    assert.equal(await evaluate('document.querySelector(".alert-console details.technical-details").open'), false);
    assert.match(await evaluate('document.querySelector("[data-testid=alert-console-evidence-quality]").textContent'), /STORAGE_ONLY_NO_EVALUATION/);
    assert.doesNotMatch(await text(), /coverage UNEVALUATED/);
  }],
  ['home retry re-reads a failed source and transitions to ready', async () => {
    await open({ ...FIXTURE, route: '/', mode: 'flaky' });
    const card = 'document.querySelector("section[aria-labelledby=home-alerts-title]")';
    await waitFor(`${card}?.dataset.sourceState === "unavailable"`, 'alerts card unavailable after failed read');
    assert.doesNotMatch(await evaluate(`${card}.innerText`), /\b0\b|No open alerts/);
    await shot('b01-home-alert-source-failed');
    await clickText('button', 'Refresh');
    await waitFor(`${card}?.dataset.sourceState === "ready"`, 'alerts card ready after retry');
    assert.match(await evaluate(`${card}.innerText`), /3\s*stored/);
  }],
  ['loading is announced as busy and resolves', async () => {
    await open({ ...FIXTURE, route: '/', mode: 'slow' });
    await waitFor('document.querySelector("[aria-busy=true]")', 'busy loading state', 3000);
    await waitFor('!document.querySelector("[aria-busy=true]") && document.querySelector(".home-overview__cards")', 'loaded', 9000);
  }],
  ['an unconnected workspace is source-unavailable, never an empty estate', async () => {
    await open({ ...FIXTURE, route: '/executive-cio-overview' });
    await waitFor('document.querySelector(".workspace-host .page-state, .page-state")', 'page state');
    const kinds = await evaluate('[...document.querySelectorAll(".page-state")].map((e) => e.className)');
    assert.ok(kinds.every((k) => !/page-state--empty\b/.test(k)), kinds.join(' | '));
    assert.ok(kinds.some((k) => /page-state--source-unavailable/.test(k)), kinds.join(' | '));
    assert.doesNotMatch(await text(), /reports empty|No items/);
    await shot('b03-unbound-workspace-source-unavailable');
  }],
  ['without a session no workspace presents an empty estate', async () => {
    for (const route of ['/alert-console', '/network-health-overview', '/inventory', '/executive-cio-overview', '/provisioning']) {
      await open({ shims: '', route });
      await waitFor('document.querySelector(".page-state, [data-presentation-state]")', `state for ${route}`);
      const states = await evaluate('[...document.querySelectorAll(".page-state, [data-presentation-state]")].map((e) => e.className + " " + (e.dataset.presentationState || ""))');
      assert.ok(states.every((k) => !/page-state--empty\b|\bempty$/.test(k)), `${route}: ${states.join(' | ')}`);
      assert.doesNotMatch(await text(), /reports empty|Nothing in scope|No items/, route);
    }
  }],
  ['health with no evidence is shown as no data, not empty or down', async () => {
    await open({ ...FIXTURE, route: '/network-health-overview' });
    await waitFor('document.querySelector("[data-presentation-state]")?.dataset.presentationState === "no-data"', 'no-data presentation');
    const body = await text();
    assert.match(body, /No data reported/);
    assert.doesNotMatch(body, /Nothing in scope/);
    await shot('b02-network-health-no-data');
  }],
  ['an expired session clears data and tells the user to sign in again', async () => {
    await open({ ...BFF('expire', { expireAfter: '1' }), route: '/alert-console' });
    await waitFor('document.body.innerText.includes("Your session has expired")', 'session expired notice');
    await waitFor('[...document.querySelectorAll("button")].some((b) => b.textContent.trim() === "Sign in")', 'sign-in control');
    assert.equal(await evaluate('document.querySelectorAll(".alert-console__row-link").length'), 0);
  }],
  ['sign-out posts with the CSRF token and leaves only after the server confirms', async () => {
    await open({ ...BFF('ok'), route: '/' });
    await waitFor('[...document.querySelectorAll("button")].some((b) => b.textContent.trim() === "Sign out")', 'sign-out control');
    await clickText('button', 'Sign out');
    await waitFor('location.search === "" && location.pathname === "/"', 'navigated home after confirmed sign-out');
  }],
  ['a failed sign-out keeps the session controls and explains the risk', async () => {
    await open({ ...BFF('logoutfail'), route: '/' });
    await waitFor('[...document.querySelectorAll("button")].some((b) => b.textContent.trim() === "Sign out")', 'sign-out control');
    await clickText('button', 'Sign out');
    await waitFor('document.body.innerText.includes("Sign-out could not be confirmed")', 'failure notice');
    const log = await evaluate('globalThis.__bffLog.logout');
    assert.deepEqual(log, [{ method: 'POST', csrf: 'browser-test-csrf' }]);
    assert.ok(await evaluate('[...document.querySelectorAll("button")].some((b) => b.textContent.trim() === "Sign out")'));
  }],
  ['provisioning review: approve requires a reason and reports awaiting preflight, never active', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
    assert.match(await text(), /Controlled fixture — not live product telemetry/);
    assert.equal(await evaluate('document.querySelector(".workspace-header .status-pill").innerText.trim()'), 'Fixture — not live');
    await clickText('.provisioning__row-link', 'edge-sw-9');
    await waitFor('document.querySelector("input[name=provisioning-decision]")', 'decision choices');
    assert.deepEqual(await evaluate('[...document.querySelectorAll("input[name=provisioning-decision]")].map((i) => i.value)'), ['APPROVE', 'UNMANAGED', 'REJECT', 'EXCLUDE']);
    await evaluate('document.querySelector("input[name=provisioning-decision][value=APPROVE]").click()');
    await clickText('button', 'Record decision');
    await waitFor('document.getElementById("provisioning-decision-reason-error")', 'reason required error');
    assert.equal(await evaluate('document.activeElement?.id'), 'provisioning-decision-reason');
    assert.equal(await evaluate('globalThis.__fixtureCalls.provisioning.decide.length'), 0);
    await shot('p01-review-reason-required');
    await fill('#provisioning-decision-reason', 'Known access switch in lab rack 4');
    await clickText('button', 'Record decision');
    await waitFor('document.querySelector("[data-testid=provisioning-decision-result]")', 'decision result');
    assert.equal(await evaluate('document.querySelector("[data-testid=provisioning-decision-result] p").innerText.trim()'), AWAITING_PREFLIGHT);
    assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'provisioning-decision-result');
    const [sent] = await evaluate('globalThis.__fixtureCalls.provisioning.decide');
    assert.equal(sent.ifMatch, '"1"');
    assert.match(sent.idempotencyKey, UUID);
    assert.deepEqual(sent.body, { decision: 'APPROVE', expectedRevision: 1, reason: 'Known access switch in lab rack 4' });
    await waitFor('document.querySelector(".provisioning__facts dd[data-lifecycle]")?.dataset.lifecycle === "PROVISIONING"', 'server state re-read');
    const column = await evaluate('document.querySelector("section[aria-labelledby=provisioning-candidate-heading]").innerText');
    assert.doesNotMatch(column, /\bActive\b/);
    assert.match(column, /not yet actively monitored/);
    assert.equal(await evaluate('document.querySelector("[data-testid=provisioning-activation]")'), null);
    await shot('p02-review-approved-awaiting-preflight');
  }],
  ['provisioning review: bulk decide selects candidates, posts bulk-decide, and settles without inventing ACTIVE', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-select-all]")', 'bulk select-all');
    await evaluate('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']").click()');
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-panel]")', 'bulk panel');
    assert.match(await evaluate('document.querySelector("[data-testid=provisioning-bulk-selection-count]").innerText'), /1 selected/);
    await evaluate('document.querySelector("input[name=provisioning-bulk-decision][value=UNMANAGED]").click()');
    await fill('#provisioning-bulk-reason', 'Bulk leave unmanaged for lab fixture');
    await clickText('[data-testid=provisioning-bulk-panel] button', 'Apply to selected');
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-status]")', 'bulk status');
    await waitFor(
      'document.querySelector("[data-testid=provisioning-bulk-status]")?.innerText.toLowerCase().includes("bulk operation succeeded")',
      'bulk settled to succeeded',
    );
    const statusText = await evaluate('document.querySelector("[data-testid=provisioning-bulk-status]").innerText');
    assert.match(statusText, /Bulk operation succeeded/i);
    assert.doesNotMatch(statusText, /\bACTIVE\b/);
    const [sent] = await evaluate('globalThis.__fixtureCalls.provisioning.bulkDecide');
    assert.equal(sent.body.decision, 'UNMANAGED');
    assert.equal(sent.body.items.length, 1);
    assert.equal(sent.body.items[0].id, '018f0e0a-0000-7000-8000-0000000000b1');
    assert.equal(sent.body.items[0].expected_revision, 1);
    assert.ok(await evaluate('globalThis.__fixtureCalls.provisioning.bulkStatusGets >= 1'));
    await shot('p01b-bulk-decide-unmanaged');
  }],
  ['provisioning review: bulk decide fail-closes when async executor is unavailable', async () => {
    await open({ ...FIXTURE, route: '/provisioning', mode: 'bulk-disabled' });
    await waitFor('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']")', 'bulk select');
    await evaluate('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']").click()');
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-panel]")', 'bulk panel');
    await evaluate('document.querySelector("input[name=provisioning-bulk-decision][value=UNMANAGED]").click()');
    await fill('#provisioning-bulk-reason', 'Executor-off fail-closed fixture');
    await clickText('[data-testid=provisioning-bulk-panel] button', 'Apply to selected');
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-failure]")', 'bulk failure');
    assert.match(await evaluate('document.querySelector("[data-testid=provisioning-bulk-failure]").innerText'), /conflict|Nothing was|not accepted|Reload/i);
    assert.equal(await evaluate('document.querySelector("[data-testid=provisioning-bulk-status]")'), null);
    assert.ok(await evaluate('globalThis.__fixtureCalls.provisioning.bulkDecide.length >= 1'));
    await shot('p01c-bulk-executor-unavailable');
  }],
  ['provisioning review: bulk cancel while QUEUED posts quoted If-Match and does not invent ACTIVE', async () => {
    await open({ ...FIXTURE, route: '/provisioning', mode: 'bulk-linger' });
    await waitFor('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']")', 'bulk select');
    await evaluate('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']").click()');
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-panel]")', 'bulk panel');
    await evaluate('document.querySelector("input[name=provisioning-bulk-decision][value=UNMANAGED]").click()');
    await fill('#provisioning-bulk-reason', 'Cancel remaining while queued fixture');
    await clickText('[data-testid=provisioning-bulk-panel] button', 'Apply to selected');
    await waitFor(
      'document.querySelector("[data-testid=provisioning-bulk-status]")?.innerText.toLowerCase().includes("queued")',
      'bulk queued',
    );
    await clickText('[data-testid=provisioning-bulk-status] button', 'Cancel remaining');
    await waitFor(
      'document.querySelector("[data-testid=provisioning-bulk-status]")?.innerText.toLowerCase().includes("cancelled")',
      'bulk cancelled',
    );
    const [cancel] = await evaluate('globalThis.__fixtureCalls.provisioning.bulkCancel');
    assert.equal(cancel.ifMatch, '"1"');
    assert.ok(cancel.idempotencyKey);
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=provisioning-bulk-status]").innerText'), /\bACTIVE\b/);
    await shot('p01d-bulk-cancel-queued');
  }],
  ['provisioning review: bulk poll continues through unchanged QUEUED revisions until SUCCEEDED', async () => {
    await open({ ...FIXTURE, route: '/provisioning', mode: 'bulk-progress' });
    await waitFor('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']")', 'bulk select');
    await evaluate('document.querySelector("[data-testid=\'provisioning-bulk-select-018f0e0a-0000-7000-8000-0000000000b1\']").click()');
    await waitFor('document.querySelector("[data-testid=provisioning-bulk-panel]")', 'bulk panel');
    await evaluate('document.querySelector("input[name=provisioning-bulk-decision][value=UNMANAGED]").click()');
    await fill('#provisioning-bulk-reason', 'Unchanged revision poll continuation fixture');
    await clickText('[data-testid=provisioning-bulk-panel] button', 'Apply to selected');
    await waitFor(
      'document.querySelector("[data-testid=provisioning-bulk-status]")?.innerText.toLowerCase().includes("bulk operation succeeded")',
      'bulk settled after repeated queued polls',
      12000,
    );
    assert.ok(await evaluate('globalThis.__fixtureCalls.provisioning.bulkStatusGets >= 4'));
    assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=provisioning-bulk-status]").innerText'), /\bACTIVE\b/);
    await shot('p01e-bulk-poll-unchanged-revision');
  }],
  ['provisioning activate: PROVISIONING candidate surfaces site name and durable PREFLIGHT blockers, never ACTIVE', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector("#provisioning-queue-state")', 'state filter');
    await evaluate('(() => { const s = document.querySelector("#provisioning-queue-state"); s.value = "PROVISIONING"; s.dispatchEvent(new Event("change", { bubbles: true })); return s.value; })()');
    await waitFor('document.body.innerText.includes("core-rtr-awaiting")', 'provisioning candidate row');
    await clickText('.provisioning__row-link', 'core-rtr-awaiting');
    await waitFor('document.querySelector("[data-testid=provisioning-activation]")', 'activation panel');
    await waitFor('document.querySelector("[data-testid=provisioning-proposed-site]")?.innerText.includes("Lab rack 4")', 'site name resolved');
    assert.match(await evaluate('document.querySelector("[data-testid=provisioning-decision-note]").innerText'), /Request activation below/);
    await waitFor('document.querySelector("[data-testid=provisioning-activate-sensor-pick-fixture-sensor-1]")', 'sensor pick');
    await evaluate('document.querySelector("[data-testid=provisioning-activate-sensor-pick-fixture-sensor-1]").click()');
    await fill('#provisioning-activate-profile-id', '018f0e0a-0000-7000-8000-0000000000f9');
    await fill('#provisioning-activate-profile-version', '1');
    await fill('#provisioning-activate-reason', 'Enable monitoring for lab core router');
    await clickText('#provisioning-activate-submit', 'Request activation');
    await waitFor('document.querySelector("[data-testid=provisioning-activate-result]")', 'activate result');
    const resultText = await evaluate('document.querySelector("[data-testid=provisioning-activate-result]").innerText');
    assert.match(resultText, /PREFLIGHT/);
    assert.doesNotMatch(resultText, /now actively monitored/);
    assert.match(await evaluate('document.querySelector("[data-testid=provisioning-activate-blockers]").innerText'), /Provisioning authority is not available/);
    const [sent] = await evaluate('globalThis.__fixtureCalls.provisioning.activate');
    assert.equal(sent.ifMatch, '"4"');
    assert.match(sent.idempotencyKey, UUID);
    assert.equal(sent.body.selection.sensorId, 'fixture-sensor-1');
    assert.equal(sent.body.selection.profileVersion, 1);
    await shot('p02b-activate-preflight-blockers');
  }],
  ['provisioning review: a decision outcome never attaches to a different selected candidate', async () => {
    await open({ ...FIXTURE, route: '/provisioning', mode: 'slowdecide' });
    await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
    await clickText('.provisioning__row-link', 'edge-sw-9');
    await waitFor('document.querySelector("input[name=provisioning-decision]")', 'decision choices');
    await evaluate('document.querySelector("input[name=provisioning-decision][value=APPROVE]").click()');
    await fill('#provisioning-decision-reason', 'Known access switch in lab rack 4');
    await clickText('button', 'Record decision');
    await clickText('.provisioning__row-link', 'branch-fw-2');
    await waitFor('document.querySelector("#provisioning-candidate-heading")?.innerText.includes("branch-fw-2")', 'second candidate selected');
    await sleep(1600);
    assert.equal(await evaluate('globalThis.__fixtureCalls.provisioning.decide.length'), 1);
    assert.match(await evaluate('document.querySelector("#provisioning-candidate-heading").innerText'), /branch-fw-2/);
    assert.equal(await evaluate('document.querySelector("[data-testid=provisioning-decision-result]")'), null);
  }],
  ['provisioning review: identity conflict blocks approval with an explanation', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
    await clickText('.provisioning__row-link', 'branch-fw-2');
    await waitFor('document.querySelector("input[name=provisioning-decision]")', 'decision choices');
    assert.deepEqual(await evaluate('[...document.querySelectorAll("input[name=provisioning-decision]")].map((i) => i.value)'), ['UNMANAGED', 'REJECT', 'EXCLUDE']);
    assert.match(await evaluate('document.querySelector("[data-testid=provisioning-decision-note]").innerText'), /identity conflict is reconciled/);
  }],
  ['provisioning review: a stale revision shows reload guidance and reload re-reads the candidate', async () => {
    await open({ ...FIXTURE, route: '/provisioning', mode: 'stale' });
    await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
    await clickText('.provisioning__row-link', 'edge-sw-9');
    await waitFor('document.querySelector("input[name=provisioning-decision]")', 'decision choices');
    await evaluate('document.querySelector("input[name=provisioning-decision][value=REJECT]").click()');
    await fill('#provisioning-decision-reason', 'Not ours');
    await clickText('button', 'Record decision');
    await waitFor('document.querySelector("[data-testid=provisioning-decision-failure]")', 'stale failure');
    const notice = await evaluate('document.querySelector("[data-testid=provisioning-decision-failure]").innerText');
    assert.match(notice, /This candidate changed since you opened it\. Reload to see the latest before deciding\./);
    assert.doesNotMatch(notice.split('Technical details')[0], /STALE_VERSION|409/);
    assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'provisioning-decision-failure');
    await shot('p03-review-stale-reload');
    const detailPath = '/api/v1/tenants/018f0e0a-0000-7000-8000-0000000000a1/onboarding/candidates/018f0e0a-0000-7000-8000-0000000000b1';
    const before = await evaluate(`globalThis.__fixtureCalls.byPath[${JSON.stringify(detailPath)}]`);
    await clickText('button', 'Reload candidate');
    await waitFor(`globalThis.__fixtureCalls.byPath[${JSON.stringify(detailPath)}] > ${before}`, 'candidate re-read');
    await waitFor('!document.querySelector("[data-testid=provisioning-decision-failure]")', 'failure cleared');
  }],
  ['provisioning discovery: deferred placement is accepted and waiting for a Sensor, not running', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector("[role=tab]")', 'tabs');
    await clickText('[role=tab]', 'Discovery');
    await waitFor('document.body.innerText.includes("Lab sweep (fixture)")', 'discovery list');
    await clickText('button', 'New discovery');
    await waitFor('document.activeElement?.id === "provisioning-discovery-form-heading"', 'focus on form heading');
    await waitFor('!document.body.innerText.includes("Loading credential profiles")', 'profiles loaded');
    await evaluate('document.querySelector(".provisioning__advanced")?.setAttribute("open", "")');
    await waitFor('document.querySelector("[data-testid=provisioning-discovery-site-pick-018f0e0a-0000-7000-8000-0000000000c8]")', 'site inventory pick');
    await evaluate('document.querySelector("[data-testid=provisioning-discovery-site-pick-018f0e0a-0000-7000-8000-0000000000c8]").click()');
    await waitFor('document.querySelector("#provisioning-discovery-siteId")?.value === "018f0e0a-0000-7000-8000-0000000000c8"', 'site id filled');
    await fill('#provisioning-discovery-name', 'Branch 12 sweep');
    await fill('#provisioning-discovery-targets', '192.0.2.0/29\n192.0.2.20');
    await clickText('button', 'Start discovery');
    await waitFor('document.querySelector("[data-testid=provisioning-discovery-outcome]")', 'submit outcome');
    const outcome = await evaluate('document.querySelector("[data-testid=provisioning-discovery-outcome] p").innerText');
    assert.match(outcome, /^Accepted, waiting for an eligible Sensor/);
    assert.doesNotMatch(outcome, /running|completed/i);
    assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'provisioning-discovery-outcome');
    const [sent] = await evaluate('globalThis.__fixtureCalls.provisioning.discovery');
    assert.match(sent.idempotencyKey, UUID);
    assert.deepEqual(sent.body, {
      name: 'Branch 12 sweep',
      targets: ['192.0.2.0/29', '192.0.2.20'],
      requestedMethods: ['ICMP'],
      siteId: '018f0e0a-0000-7000-8000-0000000000c8',
    });
    await waitFor('document.querySelector("[data-testid=provisioning-discovery-status]")?.innerText === "Accepted, waiting for an eligible Sensor"', 'request detail status');
    assert.doesNotMatch(await evaluate('document.querySelector("tr[data-status=PENDING]").innerText'), /Running|Completed/);
    await shot('p04-discovery-waiting-for-sensor');
  }],
  ['provisioning discovery: cancel posts /discovery/{id}/cancel and shows CANCELLED', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector("[role=tab]")', 'tabs');
    await clickText('[role=tab]', 'Discovery');
    await waitFor('document.body.innerText.includes("Pending lab sweep (fixture)")', 'pending discovery list');
    await clickText('button.provisioning__row-link', 'Pending lab sweep (fixture)');
    await waitFor('document.querySelector("[data-testid=provisioning-discovery-cancel]")', 'cancel panel');
    await fill('#provisioning-discovery-cancel-reason', 'Operator stopped pending scan');
    await clickText('[data-testid=provisioning-discovery-cancel-submit]', 'Cancel discovery');
    await waitFor('document.querySelector("[data-testid=provisioning-discovery-outcome]")', 'cancel outcome');
    const outcome = await evaluate('document.querySelector("[data-testid=provisioning-discovery-outcome] p").innerText');
    assert.match(outcome, /was cancelled/);
    await waitFor('document.querySelector("[data-testid=provisioning-discovery-status]")?.innerText === "Cancelled"', 'cancelled status');
    const [cancelCall] = await evaluate('globalThis.__fixtureCalls.provisioning.discoveryCancel');
    assert.equal(cancelCall.requestId, '018f0e0a-0000-7000-8000-0000000000d6');
    assert.deepEqual(cancelCall.body, { reason: 'Operator stopped pending scan' });
    assert.equal(await evaluate('!!document.querySelector("[data-testid=provisioning-discovery-cancel]")'), false);
    await shot('p04b-discovery-cancelled');
  }],
  ['inventory: ICMP typed evidence NO_DATA is never device down', async () => {
    await open({ ...FIXTURE, route: '/inventory' });
    await waitFor('document.body.innerText.includes("Fixture tenant")', 'tenant list');
    await clickText('button', 'Fixture tenant');
    await waitFor('document.body.innerText.includes("edge-sw-1 (fixture)")', 'entity list');
    await clickText('button', 'edge-sw-1 (fixture)');
    await waitFor('document.querySelector("[data-testid=icmp-typed-evidence-state]")', 'typed evidence state');
    const copy = await evaluate('document.querySelector("[data-testid=icmp-typed-evidence-state]").innerText');
    assert.match(copy, /No ICMP typed evidence/);
    assert.match(copy, /not device down/i);
    assert.doesNotMatch(copy, /DEVICE_DOWN/);
    assert.equal(await evaluate('document.querySelector("[data-testid=icmp-typed-evidence]").getAttribute("data-state")'), 'ok');
    assert.equal(await evaluate('document.querySelector("[data-testid=icmp-typed-evidence-state]").getAttribute("data-evidence-state")'), 'NO_DATA');
    await shot('inv01-icmp-typed-evidence-no-data');
  }],
  ['provisioning credential profile create sends secrets once and never shows them again', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector("[role=tab]")', 'tabs');
    await clickText('[role=tab]', 'Credential profiles');
    await waitFor('document.body.innerText.includes("Core SNMPv3 (fixture)")', 'profile list');
    await clickText('button', 'New credential profile');
    await waitFor('document.activeElement?.id === "provisioning-credential-form-heading"', 'focus on form heading');
    await fill('#provisioning-credential-name', 'Branch SNMPv3');
    await waitFor('document.querySelector("[data-testid=provisioning-credential-sensor-pick-fixture-sensor-1]")', 'sensor inventory pick');
    await evaluate('document.querySelector("[data-testid=provisioning-credential-sensor-pick-fixture-sensor-1]").click()');
    await waitFor('document.querySelector("#provisioning-credential-sensors")?.value.includes("fixture-sensor-1")', 'sensor id filled from inventory');
    await fill('#provisioning-credential-username', 'branch-ops');
    await fill('#provisioning-credential-auth-secret', 'fixture-auth-pass');
    await fill('#provisioning-credential-privacy-secret', 'fixture-priv-pass');
    await shot('p06-credential-create-form');
    await clickText('button', 'Create profile');
    await waitFor('document.querySelector("[data-testid=provisioning-credential-outcome]")', 'create outcome');
    assert.match(await evaluate('document.querySelector("[data-testid=provisioning-credential-outcome] p").innerText'), /cannot be shown again/);
    assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'provisioning-credential-outcome');
    assert.equal(await evaluate('globalThis.__fixtureCalls.provisioning.lastCredentialSecretSent'), true);
    assert.equal(await evaluate('[...document.querySelectorAll("input")].some((i) => /fixture-(auth|priv)-pass/.test(i.value))'), false);
    assert.doesNotMatch(await evaluate('document.documentElement.outerHTML'), /fixture-(auth|priv)-pass/);
    await waitFor('document.body.innerText.includes("Branch SNMPv3")', 'list refreshed');
    await shot('p07-credential-created');
  }],
  ['provisioning recurring monitoring shows execution as blocked, never empty or active, and tabs follow the keyboard', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector("[role=tab][aria-selected=true]")', 'tabs');
    await evaluate('document.getElementById("provisioning-tab-review").focus()');
    await pressKey('ArrowLeft', 37);
    await waitFor('document.activeElement?.id === "provisioning-tab-recurring"', 'keyboard moved to last tab');
    assert.equal(await evaluate('document.getElementById("provisioning-tab-recurring").getAttribute("aria-selected")'), 'true');
    await waitFor('document.querySelector("[data-testid=provisioning-recurring] .feature-availability--blocked")', 'execution boundary');
    assert.equal(await evaluate('document.querySelectorAll("#provisioning-panel-recurring .page-state--empty").length'), 0);
    const panel = await evaluate('document.getElementById("provisioning-panel-recurring").innerText');
    assert.doesNotMatch(panel, /\bActive\b|(?<!not actively )\bmonitored\b/);
    const codeOutsideLabel = await evaluate(`(() => {
      const root = document.getElementById("provisioning-panel-recurring").cloneNode(true);
      root.querySelectorAll(".feature-availability__code, details").forEach((n) => n.remove());
      return root.textContent.includes("SENSOR_POLL_EXECUTION_ADMISSION_UNAVAILABLE");
    })()`);
    assert.equal(codeOutsideLabel, false, 'raw boundary code appears only in its labelled code line');
    assert.equal(await evaluate('Boolean(document.getElementById("recurring-sensor-id"))'), true);
    assert.equal(await evaluate('document.querySelectorAll("#provisioning-panel-recurring [data-testid=recurring-table], #provisioning-panel-recurring [data-testid=recurring-sync]").length'), 0);
    await shot('p05-recurring-blocked-before-sensor');
  }],
  ['status pills and primary buttons meet 4.5:1 text contrast in both themes', async () => {
    for (const theme of ['dark', 'light']) {
      await open({ ...FIXTURE, route: '/provisioning', theme });
      await waitFor('document.querySelector(".workspace-header .status-pill")', 'status pill');
      const pill = await contrastOf('.workspace-header .status-pill');
      assert.ok(pill >= 4.5, `${theme} pill contrast ${pill.toFixed(2)}:1`);
      await clickText('[role=tab]', 'Credential profiles');
      await waitFor('[...document.querySelectorAll(".button--primary")].some((b) => b.textContent.includes("New credential profile"))', 'primary button');
      const primary = await contrastOf('.button--primary');
      assert.ok(primary >= 4.5, `${theme} primary button contrast ${primary.toFixed(2)}:1`);
    }
  }],
  ['provisioning reflows at 320 CSS px without horizontal page scroll', async () => {
    await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
    try {
      await open({ ...FIXTURE, route: '/provisioning' });
      await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
      const fits = async (where) => {
        const [scroll, client] = await evaluate('[document.documentElement.scrollWidth, document.documentElement.clientWidth]');
        assert.ok(scroll <= client + 1, `${where}: page ${scroll}px wide in a ${client}px viewport`);
      };
      await fits('review queue');
      assert.equal(await evaluate('document.querySelector(".provisioning__table-scroll")?.getAttribute("role")'), 'region');
      await clickText('[role=tab]', 'Discovery');
      await waitFor('document.querySelector(".provisioning__row-link")', 'discovery rows');
      await fits('discovery list');
      await clickText('button', 'New discovery');
      await waitFor('document.getElementById("provisioning-discovery-name")', 'discovery form');
      await fits('discovery form');
      await clickText('[role=tab]', 'Credential profiles');
      await waitFor('document.querySelector(".provisioning__table-scroll")', 'credential table');
      await fits('credential list');
      await clickText('button', 'New credential profile');
      await waitFor('document.getElementById("provisioning-credential-name")', 'credential form');
      await fits('credential form');
    } finally {
      await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
    }
  }],
  ['pager announces only the loaded page, and only after user paging', async () => {
    await open({ ...FIXTURE, route: '/provisioning', mode: 'manypages' });
    await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
    const status = 'document.querySelector(".provisioning__tabpanel .sr-only[role=status]")';
    await evaluate(`(() => { window.__pageAnnouncements = []; const s = ${status}; new MutationObserver(() => window.__pageAnnouncements.push(s.textContent)).observe(s, { childList: true, characterData: true, subtree: true }); return true; })()`);
    assert.equal(await evaluate(`${status}.textContent`), '');
    await clickText('[aria-label="Candidate pages"] button', 'Next');
    await waitFor(`${status}.textContent === "Page 2 shown"`, 'page 2 announcement', 4000);
    assert.deepEqual((await evaluate('window.__pageAnnouncements')).filter(Boolean), ['Page 2 shown']);
    await evaluate('window.__pageAnnouncements.length = 0');
    const listPath = '`/api/v1/tenants/${globalThis.__fixtureTenant}/onboarding/candidates`';
    const reads = await evaluate(`globalThis.__fixtureCalls.byPath[${listPath}]`);
    await clickText('.provisioning__tabpanel button', 'Refresh');
    await waitFor(`globalThis.__fixtureCalls.byPath[${listPath}] > ${reads}`, 'candidate list re-read');
    await sleep(900);
    assert.deepEqual(await evaluate('window.__pageAnnouncements'), [], 'refresh must not re-announce the page');
    await fill('#provisioning-queue-state', '');
    await waitFor('document.querySelector("[aria-label=\\"Candidate pages\\"]")?.textContent.includes("Page 1")', 'filter reload', 4000);
    assert.deepEqual((await evaluate('window.__pageAnnouncements')).filter(Boolean), []);
  }],
  ['selected review row is visibly marked, not only exposed as aria-current', async () => {
    for (const theme of ['dark', 'light']) {
      await open({ ...FIXTURE, route: '/provisioning', theme });
      await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
      await clickText('.provisioning__row-link', 'edge-sw-9');
      await waitFor('document.querySelector(".provisioning__row-link[aria-current=true]")', 'selected row');
      assert.match(await evaluate('getComputedStyle(document.querySelector(".provisioning__row-link[aria-current=true]")).textDecorationLine'), /underline/);
      assert.doesNotMatch(await evaluate('getComputedStyle(document.querySelector(".provisioning__row-link:not([aria-current=true])")).textDecorationLine'), /underline/);
    }
  }],
  ['field names exclude hints, counters and errors; credential errors are linked and focused', async () => {
    await open({ ...FIXTURE, route: '/provisioning' });
    await waitFor('document.querySelector(".provisioning__row-link")', 'candidate rows');
    await clickText('.provisioning__row-link', 'edge-sw-9');
    await waitFor('document.querySelector("label[for=provisioning-decision-reason]")', 'reason label');
    assert.doesNotMatch(await evaluate('document.querySelector("label[for=provisioning-decision-reason]").textContent'), /characters/);
    await clickText('[role=tab]', 'Credential profiles');
    await clickText('button', 'New credential profile');
    await waitFor('document.getElementById("provisioning-credential-name")', 'credential form');
    assert.equal(await evaluate('document.getElementById("provisioning-credential-name").getAttribute("aria-required")'), 'true');
    await clickText('button', 'Create profile');
    await waitFor('document.activeElement?.id === "provisioning-credential-name"', 'focus on first invalid field');
    assert.equal(await evaluate('document.activeElement.getAttribute("aria-invalid")'), 'true');
    const described = await evaluate('document.getElementById(document.activeElement.getAttribute("aria-describedby")).textContent');
    assert.match(described, /name/i);
    assert.equal(await evaluate('document.querySelector("label[for=provisioning-credential-name]").textContent'), 'Name (required)');
    assert.equal(await evaluate('document.querySelector("[role=alert].provisioning__outcome")'), null);
  }],
  ['header uses the contrast-correct AmrudAi mark in each theme', async () => {
    for (const [theme, src] of [['dark', '/brand/amrud_mark_on_dark.png'], ['light', '/brand/amrud_mark_on_light.png']]) {
      await open({ ...FIXTURE, route: '/', theme });
      await waitFor('document.querySelector(".brand-logo")?.complete', 'logo loaded');
      const visible = await evaluate(`[...document.querySelectorAll('.brand-logo')].filter((i) => getComputedStyle(i).display !== 'none').map((i) => ({ src: i.getAttribute('src'), w: i.naturalWidth, h: i.naturalHeight, rw: i.getBoundingClientRect().width, rh: i.getBoundingClientRect().height }))`);
      assert.equal(visible.length, 1, theme);
      assert.equal(visible[0].src, src);
      assert.ok(visible[0].w > 0, 'image decoded');
      assert.ok(Math.abs(visible[0].rw / visible[0].rh - visible[0].w / visible[0].h) < 0.05, 'aspect ratio preserved');
      await shot(`b03-header-${theme}`);
    }
  }],
];

// Feature suites: tests/browser/suites/*.mjs default-export (helpers) => [[name, run], ...].
const suitesDir = join(here, 'suites');
const helpers = { assert, open, waitFor, evaluate, text, clickText, fill, pressKey, shot, send, sleep, contrastOf, consoleErrors, FIXTURE, BFF, UUID };
if (existsSync(suitesDir)) {
  for (const file of readdirSync(suitesDir).filter((f) => f.endsWith('.mjs')).sort()) {
    tests.push(...(await import(pathToFileURL(join(suitesDir, file)).href)).default(helpers));
  }
}

// BROWSER_TEST_FILTER=<regex> runs a subset (lane development only; gates run the full suite).
const only = process.env.BROWSER_TEST_FILTER ? new RegExp(process.env.BROWSER_TEST_FILTER) : null;
const results = [];
for (const [name, run] of tests) {
  if (only && !only.test(name)) continue;
  const started = Date.now();
  try {
    await run();
    const errors = consoleErrors.filter((e) => !/Failed to load resource/.test(e));
    if (errors.length) throw new Error(`console errors: ${errors.join(' || ')}`);
    results.push({ name, ok: true, ms: Date.now() - started });
    console.log(`ok - ${name}`);
  } catch (error) {
    results.push({ name, ok: false, ms: Date.now() - started, error: String(error?.message ?? error) });
    console.log(`not ok - ${name}\n  # ${String(error?.message ?? error).split('\n')[0]}`);
  }
}
ws.close();
chrome.kill();
server.close();
await sleep(300);
try { rmSync(profile, { recursive: true, force: true }); } catch { /* Chrome may still hold profile files */ }
const failed = results.filter((r) => !r.ok).length;
console.log(`# tests ${results.length}\n# pass ${results.length - failed}\n# fail ${failed}`);
if (shotDir) writeFileSync(join(shotDir, 'browser-results.json'), JSON.stringify(results, null, 2));
process.exit(failed ? 1 : 0);
