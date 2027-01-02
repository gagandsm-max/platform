#!/usr/bin/env node
// Ephemeral non-root Playwright Firefox WebDriver BiDi runner for Stage 1 SMOKE 6.
// Strict TLS verification via enterprise policy installing ONLY the per-run lab ca.crt.
// Strictly forbids insecure TLS flags or certificate-error bypasses, and never logs secrets.

import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

function findFirefoxBinary() {
  if (process.env.STAGE1_FIREFOX_BIN && fs.existsSync(process.env.STAGE1_FIREFOX_BIN)) {
    return process.env.STAGE1_FIREFOX_BIN;
  }
  const base = '/ms-playwright';
  if (fs.existsSync(base)) {
    for (const entry of fs.readdirSync(base)) {
      if (entry.startsWith('firefox-')) {
        const candidate = path.join(base, entry, 'firefox', 'firefox');
        if (fs.existsSync(candidate)) {
          return candidate;
        }
      }
    }
  }
  throw new Error('Playwright Firefox binary not found under /ms-playwright');
}

function makeRedactor(secrets = []) {
  const needles = [...new Set(secrets.filter((s) => typeof s === 'string' && s.length >= 4))];
  return (text) => {
    let out = String(text ?? '');
    for (const s of needles) {
      out = out.split(s).join('[REDACTED_SECRET]');
    }
    out = out.replace(/(Authorization:\s*(?:Bearer|Basic)\s+)[^\s]+/gi, '$1[REDACTED]');
    out = out.replace(/eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g, '[REDACTED_JWT]');
    out = out.replace(/([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}/g, '[REDACTED_MAC]');
    out = out.replace(/\b10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\b/g, '[REDACTED_IP]');
    out = out.replace(/\b172\.(?:1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3}\b/g, '[REDACTED_IP]');
    out = out.replace(/\b192\.168\.[0-9]{1,3}\.[0-9]{1,3}\b/g, '[REDACTED_IP]');
    out = out.replace(/\/home\/[A-Za-z0-9._-]+/g, '/home/[REDACTED_USER]');
    return out;
  };
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function startFirefoxBiDi({ caPath, tmpRoot, port, redact }) {
  const policyPath = path.join(tmpRoot, 'policies.json');
  const profileDir = path.join(tmpRoot, 'fx-profile');
  const fxLogPath = path.join(tmpRoot, 'fx.log');
  fs.mkdirSync(profileDir, { recursive: true, mode: 0o700 });
  // Only trust the explicit lab CA PEM file — never disable certificate verification.
  fs.writeFileSync(
    policyPath,
    JSON.stringify({ policies: { Certificates: { Install: [caPath] } } }) + '\n',
    { mode: 0o600 },
  );

  const fxBin = findFirefoxBinary();
  const logFd = fs.openSync(fxLogPath, 'w', 0o600);
  const child = spawn(
    fxBin,
    [
      '--headless',
      '--no-remote',
      '--profile',
      profileDir,
      `--remote-debugging-port=${port}`,
      'about:blank',
    ],
    {
      env: {
        ...process.env,
        PLAYWRIGHT_FIREFOX_POLICIES_JSON: policyPath,
      },
      stdio: ['ignore', logFd, logFd],
    },
  );
  fs.closeSync(logFd);

  let wsBase = null;
  for (let i = 0; i < 60; i += 1) {
    if (child.exitCode !== null) {
      const tail = redact(fs.existsSync(fxLogPath) ? fs.readFileSync(fxLogPath, 'utf8') : '');
      throw new Error(`Firefox exited early (${child.exitCode}): ${tail.slice(0, 400)}`);
    }
    const log = fs.existsSync(fxLogPath) ? fs.readFileSync(fxLogPath, 'utf8') : '';
    const match = log.match(/WebDriver BiDi listening on (ws:\/\/[^\s]+)/);
    if (match) {
      wsBase = match[1];
      break;
    }
    await sleep(250);
  }
  if (!wsBase) {
    child.kill('SIGKILL');
    throw new Error('Timed out waiting for Firefox WebDriver BiDi socket');
  }

  const ws = new WebSocket(`${wsBase}/session`);
  await new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error('WebSocket connect timeout')), 10000);
    ws.onopen = () => {
      clearTimeout(t);
      resolve();
    };
    ws.onerror = (err) => {
      clearTimeout(t);
      reject(new Error(`WebSocket error: ${err?.message || 'failed'}`));
    };
  });

  let nextId = 1;
  const pending = new Map();
  const eventListeners = [];
  ws.addEventListener('message', (event) => {
    const msg = JSON.parse(event.data);
    if (typeof msg.id === 'number') {
      const entry = pending.get(msg.id);
      if (entry) {
        pending.delete(msg.id);
        if (msg.error) {
          entry.reject(new Error(`${msg.error}: ${msg.message || 'BiDi error'}`));
        } else {
          entry.resolve(msg.result);
        }
      }
      return;
    }
    if (msg.method) {
      for (const fn of eventListeners) {
        fn(msg);
      }
    }
  });

  const call = (method, params = {}) =>
    new Promise((resolve, reject) => {
      const id = nextId++;
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(new Error(`BiDi call timeout: ${method}`));
      }, 20000);
      pending.set(id, {
        resolve: (val) => {
          clearTimeout(timer);
          resolve(val);
        },
        reject: (err) => {
          clearTimeout(timer);
          reject(err);
        },
      });
      ws.send(JSON.stringify({ id, method, params }));
    });

  await call('session.new', { capabilities: {} });
  await call('session.subscribe', {
    events: ['log.entryAdded', 'network.responseCompleted'],
  });
  const tree = await call('browsingContext.getTree');
  const context = tree.contexts[0].context;
  await call('browsingContext.setViewport', {
    context,
    viewport: { width: 1440, height: 900 },
  });

  const close = async () => {
    try {
      await call('session.end', {});
    } catch {
      // Ignore shutdown errors.
    }
    try {
      ws.close();
    } catch {
      // Ignore.
    }
    if (child.exitCode === null) {
      child.kill('SIGTERM');
      await sleep(300);
      if (child.exitCode === null) {
        child.kill('SIGKILL');
      }
    }
  };

  return {
    context,
    call,
    onEvent: (fn) => eventListeners.push(fn),
    close,
  };
}

function unwrapRemoteValue(rv) {
  if (!rv || typeof rv !== 'object') return rv;
  if (rv.type === 'undefined' || rv.type === 'null') return null;
  if (rv.type === 'boolean' || rv.type === 'number' || rv.type === 'string') return rv.value;
  if (rv.type === 'array' && Array.isArray(rv.value)) return rv.value.map(unwrapRemoteValue);
  if (rv.type === 'object' && Array.isArray(rv.value)) {
    const obj = {};
    for (const [k, v] of rv.value) {
      obj[String(k)] = unwrapRemoteValue(v);
    }
    return obj;
  }
  return rv.value ?? null;
}

async function main() {
  const stdinRaw = fs.readFileSync(0, 'utf8');
  const cfg = JSON.parse(stdinRaw);
  const secrets = [cfg.password, ...(Array.isArray(cfg.forbiddenTokens) ? cfg.forbiddenTokens : [])];
  const redact = makeRedactor(secrets);

  if (!cfg.caPath || !fs.existsSync(cfg.caPath)) {
    throw new Error('Missing strict CA certificate file');
  }
  const caPem = fs.readFileSync(cfg.caPath, 'utf8');
  if (!caPem.includes('-----BEGIN CERTIFICATE-----')) {
    throw new Error('Invalid CA PEM file');
  }
  if (!cfg.outDir || !fs.existsSync(cfg.outDir)) {
    throw new Error('Screenshot output directory does not exist');
  }

  if (process.env.HOME) {
    fs.mkdirSync(process.env.HOME, { recursive: true, mode: 0o700 });
  }
  const tmpRoot = fs.mkdtempSync('/tmp/stage1-browser-');
  const port = Number(cfg.bidiPort || 9222);
  const timeoutMs = Number(cfg.timeoutMs || 15000);
  const uiUrl = String(cfg.uiUrl || 'https://ui:443').replace(/\/+$/, '');
  const shotPrefix = String(cfg.shotPrefix || 'smoke-browser');
  const deviceName = String(cfg.deviceName || 'poc-sim-d01');

  const emitResult = (step, pass, detail, screenshot) => {
    const payload = {
      step,
      status: pass ? 'PASS' : 'FAIL',
      detail: redact(detail),
      screenshot: screenshot || null,
    };
    process.stdout.write(`STEP_RESULT\t${JSON.stringify(payload)}\n`);
  };

  let session;
  let hasFailures = false;
  let stepJsErrors = [];
  let stepHttpFailures = [];

  const resetTracking = () => {
    stepJsErrors = [];
    stepHttpFailures = [];
  };

  try {
    session = await startFirefoxBiDi({ caPath: cfg.caPath, tmpRoot, port, redact });
    session.onEvent((msg) => {
      if (msg.method === 'log.entryAdded') {
        const entry = msg.params || {};
        if (entry.level === 'error') {
          stepJsErrors.push(redact(entry.text || entry.type || 'console error'));
        }
      } else if (msg.method === 'network.responseCompleted') {
        const resp = msg.params?.response || {};
        const status = Number(resp.status || 0);
        if (status >= 400) {
          let pathOnly = String(resp.url || '');
          try {
            pathOnly = new URL(pathOnly).pathname;
          } catch {
            // Keep raw path-like text redacted below.
          }
          if (status === 404 && pathOnly === '/favicon.ico') {
            return;
          }
          stepHttpFailures.push(`${status} ${redact(pathOnly)}`);
        }
      }
    });

    const evalFn = async (fnSource, args = []) => {
      const res = await session.call('script.callFunction', {
        functionDeclaration: fnSource,
        target: { context: session.context },
        arguments: args.map((v) => ({
          type: v === null ? 'null' : typeof v,
          ...(v === null ? {} : { value: v }),
        })),
        awaitPromise: true,
        resultOwnership: 'none',
      });
      if (res.type === 'exception') {
        const msg = res.exceptionDetails?.text || 'Script evaluation exception';
        throw new Error(redact(msg));
      }
      return unwrapRemoteValue(res.result);
    };

    const waitSettled = async (extraCheckFn = null) => {
      const deadline = Date.now() + timeoutMs;
      while (Date.now() < deadline) {
        const baseOk = await evalFn(
          `() => {
            if (document.readyState !== 'complete') return false;
            const statusEls = [...document.querySelectorAll('[role="status"]')];
            return !statusEls.some((el) => /reading|loading/i.test(el.textContent || ''));
          }`,
        );
        if (baseOk) {
          if (!extraCheckFn || (await extraCheckFn())) {
            return true;
          }
        }
        await sleep(250);
      }
      return false;
    };

    const capture = async (suffix) => {
      const fileName = `${shotPrefix}-${suffix}.png`;
      const fullPath = path.join(cfg.outDir, fileName);
      const res = await session.call('browsingContext.captureScreenshot', {
        context: session.context,
      });
      fs.writeFileSync(fullPath, Buffer.from(res.data, 'base64'), { mode: 0o600 });
      return fileName;
    };

    const findSecretLeak = async () => {
      const bodyText = await evalFn('() => document.body ? document.body.innerText : ""');
      for (const secret of secrets) {
        if (typeof secret === 'string' && secret.length >= 4 && String(bodyText || '').includes(secret)) {
          return true;
        }
      }
      return false;
    };

    const navigate = async (targetUrl) => {
      await session.call('browsingContext.navigate', {
        context: session.context,
        url: targetUrl,
        wait: 'complete',
      });
    };

    // 1. Login screen (screenshot captured strictly BEFORE typing password)
    resetTracking();
    let loginShot = null;
    try {
      await navigate(`${uiUrl}/`);
      await waitSettled(() => evalFn('() => Boolean(document.body && document.body.innerText.trim().length > 0)'));

      const loginProbe = await evalFn(`() => {
        const passInput = document.querySelector('input[type="password"]');
        if (passInput) {
          return { mode: 'password-form', passwordFilled: passInput.value.length > 0 };
        }
        const candidates = [...document.querySelectorAll('button, a')];
        for (const el of candidates) {
          const text = (el.textContent || '').trim();
          const aria = (el.getAttribute('aria-label') || '').trim();
          if (/sign\\s*in|log\\s*in|account/i.test(text + ' ' + aria)) {
            return {
              mode: el.hasAttribute('disabled') || el.getAttribute('aria-disabled') === 'true' ? 'disabled-trigger' : 'enabled-trigger',
              label: text || aria,
              title: el.getAttribute('title') || '',
            };
          }
        }
        return { mode: 'no-login-control' };
      }`);

      if (loginProbe.mode === 'enabled-trigger') {
        await evalFn(`() => {
          const candidates = [...document.querySelectorAll('button, a')];
          const target = candidates.find((el) => /sign\\s*in|log\\s*in|account/i.test((el.textContent || '') + ' ' + (el.getAttribute('aria-label') || '')));
          if (target) target.click();
        }`);
        await waitSettled(() => evalFn('() => Boolean(document.querySelector(\'input[type="password"]\'))'));
      }

      // Capture login screenshot strictly BEFORE password is entered.
      const passwordAlreadyPresent = await evalFn(
        `() => { const p = document.querySelector('input[type="password"]'); return p ? p.value.length > 0 : false; }`,
      );
      if (passwordAlreadyPresent) {
        throw new Error('Password field was unexpectedly non-empty before capture');
      }
      loginShot = await capture('login');

      const formState = await evalFn(`() => {
        const p = document.querySelector('input[type="password"]');
        if (p) return { hasForm: true };
        const btn = [...document.querySelectorAll('button, a')].find((el) => /sign\\s*in|log\\s*in|account/i.test((el.textContent || '') + ' ' + (el.getAttribute('aria-label') || '')));
        return {
          hasForm: false,
          disabled: Boolean(btn && (btn.hasAttribute('disabled') || btn.getAttribute('aria-disabled') === 'true')),
          title: btn ? (btn.getAttribute('title') || '') : '',
          label: btn ? (btn.textContent || '').trim() : '',
        };
      }`);

      if (!formState.hasForm) {
        hasFailures = true;
        const reason = formState.disabled
          ? `UI login trigger "${formState.label}" is disabled (${formState.title || 'not wired'})`
          : 'No enabled operator sign-in form or OIDC redirect is wired in UI';
        emitResult('step9a_browser_login', false, reason, loginShot);
      } else {
        const submitted = await evalFn(`(username, password) => {
          const userEl = document.querySelector('input[name="username"], input[name="user"], #username, input[type="email"], input[type="text"]');
          const passEl = document.querySelector('input[type="password"]');
          if (!userEl || !passEl) return { ok: false, reason: 'missing username/password inputs' };
          const setVal = (el, val) => {
            const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
            setter.call(el, val);
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
          };
          setVal(userEl, username);
          setVal(passEl, password);
          const submit = document.querySelector('#kc-login, button[type="submit"], input[type="submit"]');
          if (submit) {
            submit.click();
          } else if (passEl.form) {
            passEl.form.submit();
          } else {
            return { ok: false, reason: 'missing submit button' };
          }
          return { ok: true };
        }`, [String(cfg.username || 'poc-lab-operator'), String(cfg.password || '')]);

        if (!submitted?.ok) {
          hasFailures = true;
          emitResult('step9a_browser_login', false, submitted?.reason || 'login submit failed', loginShot);
        } else {
          const expectedOrigin = new URL(uiUrl).origin;
          const returned = await waitSettled(async () => {
            const st = await evalFn(`() => ({ origin: window.location.origin, hasPass: Boolean(document.querySelector('input[type="password"]')) })`);
            return Boolean(st && st.origin === expectedOrigin && !st.hasPass);
          });
          const leaked = await findSecretLeak();
          if (leaked) {
            hasFailures = true;
            emitResult('step9a_browser_login', false, 'Secret token/password detected in DOM after login', loginShot);
          } else if (!returned || stepHttpFailures.length > 0 || stepJsErrors.length > 0) {
            hasFailures = true;
            emitResult(
              'step9a_browser_login',
              false,
              `Login did not complete cleanly (returned=${returned}, http=[${stepHttpFailures.join(';')}], js=[${stepJsErrors.join(';')}])`,
              loginShot,
            );
          } else {
            emitResult('step9a_browser_login', true, 'Operator OIDC login completed under strict ca.crt trust', loginShot);
          }
        }
      }
    } catch (err) {
      hasFailures = true;
      emitResult('step9a_browser_login', false, err?.message || 'Login step error', loginShot);
    }

    // 2. Device List (ui-009)
    resetTracking();
    let deviceShot = null;
    try {
      await navigate(`${uiUrl}/network-health-overview`);
      await waitSettled(() => evalFn('() => Boolean(document.querySelector(\'[role="tab"], main\'))'));
      await evalFn(`() => {
        const tab = [...document.querySelectorAll('[role="tab"], button')].find((el) => (el.textContent || '').trim() === 'Devices');
        if (tab) tab.click();
      }`);
      await waitSettled();
      deviceShot = await capture('device-list');
      const leak = await findSecretLeak();
      const dom = await evalFn(`(expectedDevice) => {
        const alerts = [...document.querySelectorAll('[role="alert"]')].map((e) => (e.textContent || '').trim()).filter(Boolean);
        const text = document.body ? document.body.innerText : '';
        const rows = document.querySelectorAll('table tbody tr, [data-testid="device-row"]').length;
        return { alerts, hasDevice: text.includes(expectedDevice), rows };
      }`, [deviceName]);
      if (leak) {
        hasFailures = true;
        emitResult('step9b_browser_device_list', false, 'Secret leaked in Device List DOM', deviceShot);
      } else if (dom.alerts.length > 0 || stepHttpFailures.length > 0 || stepJsErrors.length > 0 || (!dom.hasDevice && dom.rows === 0)) {
        hasFailures = true;
        emitResult(
          'step9b_browser_device_list',
          false,
          `Device List ui-009 alerts=[${dom.alerts.join(';')}] rows=${dom.rows} hasDevice=${dom.hasDevice} http=[${stepHttpFailures.join(';')}]`,
          deviceShot,
        );
      } else {
        emitResult('step9b_browser_device_list', true, `Device List ui-009 rendered rows=${dom.rows} device=${deviceName}`, deviceShot);
      }
    } catch (err) {
      hasFailures = true;
      emitResult('step9b_browser_device_list', false, err?.message || 'Device list check failed', deviceShot);
    }

    // 3. Interface Chart (ui-010)
    resetTracking();
    let chartShot = null;
    try {
      await navigate(`${uiUrl}/network-device-detail`);
      await waitSettled(() => evalFn('() => Boolean(document.querySelector(\'[role="tab"], main\'))'));
      await evalFn(`() => {
        const tab = [...document.querySelectorAll('[role="tab"], button')].find((el) => (el.textContent || '').trim() === 'Interfaces');
        if (tab) tab.click();
      }`);
      await waitSettled();
      await evalFn(`(expectedDevice) => {
        for (const sel of document.querySelectorAll('select')) {
          const opt = [...sel.options].find((o) => (o.textContent || '').includes(expectedDevice));
          if (opt) {
            sel.value = opt.value;
            sel.dispatchEvent(new Event('change', { bubbles: true }));
            return true;
          }
        }
        return false;
      }`, [deviceName]);
      await waitSettled();
      chartShot = await capture('interface-chart');
      const leak = await findSecretLeak();
      const chart = await evalFn(`() => {
        const alerts = [...document.querySelectorAll('[role="alert"]')].map((e) => (e.textContent || '').trim()).filter(Boolean);
        const text = document.body ? document.body.innerText : '';
        const svgShapes = document.querySelectorAll('svg polyline, svg circle, svg path').length;
        return { alerts, svgShapes, stateOk: /state\\s+OK/i.test(text) };
      }`);
      if (leak) {
        hasFailures = true;
        emitResult('step9c_browser_interface_chart', false, 'Secret leaked in Interface Chart DOM', chartShot);
      } else if (chart.alerts.length > 0 || stepHttpFailures.length > 0 || stepJsErrors.length > 0 || chart.svgShapes === 0) {
        hasFailures = true;
        emitResult(
          'step9c_browser_interface_chart',
          false,
          `Interface Chart ui-010 alerts=[${chart.alerts.join(';')}] svgShapes=${chart.svgShapes} stateOk=${chart.stateOk} http=[${stepHttpFailures.join(';')}]`,
          chartShot,
        );
      } else {
        emitResult('step9c_browser_interface_chart', true, `Interface Chart ui-010 rendered svgShapes=${chart.svgShapes}`, chartShot);
      }
    } catch (err) {
      hasFailures = true;
      emitResult('step9c_browser_interface_chart', false, err?.message || 'Interface chart check failed', chartShot);
    }

    // 4. Alert List (ui-055)
    resetTracking();
    let alertShot = null;
    try {
      await navigate(`${uiUrl}/alert-console`);
      await waitSettled(() => evalFn('() => Boolean(document.body && document.body.innerText.trim().length > 0)'));
      alertShot = await capture('alert-list');
      const leak = await findSecretLeak();
      const alertDom = await evalFn(`() => {
        const alerts = [...document.querySelectorAll('[role="alert"]')].map((e) => (e.textContent || '').trim()).filter(Boolean);
        const text = document.body ? document.body.innerText : '';
        const rows = document.querySelectorAll('table tbody tr').length;
        const hasConsole = /alert\\s+console/i.test(text);
        const pending = Boolean(document.querySelector('[data-capability="PENDING_BACKEND"]')) && rows === 0 && /no live data-state provider/i.test(text);
        return { alerts, rows, hasConsole, pending };
      }`);
      if (leak) {
        hasFailures = true;
        emitResult('step9d_browser_alert_list', false, 'Secret leaked in Alert List DOM', alertShot);
      } else if (alertDom.alerts.length > 0 || stepHttpFailures.length > 0 || stepJsErrors.length > 0 || !alertDom.hasConsole || alertDom.pending) {
        hasFailures = true;
        emitResult(
          'step9d_browser_alert_list',
          false,
          `Alert List ui-055 alerts=[${alertDom.alerts.join(';')}] rows=${alertDom.rows} http=[${stepHttpFailures.join(';')}]`,
          alertShot,
        );
      } else {
        emitResult('step9d_browser_alert_list', true, `Alert List ui-055 rendered cleanly (rows=${alertDom.rows})`, alertShot);
      }
    } catch (err) {
      hasFailures = true;
      emitResult('step9d_browser_alert_list', false, err?.message || 'Alert list check failed', alertShot);
    }

    // 5. Config Backup History (ui-062 / ui-063)
    resetTracking();
    let ncmShot = null;
    try {
      await navigate(`${uiUrl}/device-configuration`);
      await waitSettled(() => evalFn('() => Boolean(document.body && document.body.innerText.trim().length > 0)'));
      await evalFn(`() => {
        const tab = [...document.querySelectorAll('[role="tab"], button')].find((el) => /^(Versions|History)$/i.test((el.textContent || '').trim()));
        if (tab) tab.click();
      }`);
      await waitSettled();
      ncmShot = await capture('ncm-history');
      const leak = await findSecretLeak();
      const ncmDom = await evalFn(`() => {
        const alerts = [...document.querySelectorAll('[role="alert"]')].map((e) => (e.textContent || '').trim()).filter(Boolean);
        const text = document.body ? document.body.innerText : '';
        const pendingEl = document.querySelector('[data-capability="PENDING_BACKEND"]');
        const isPendingPlaceholder = Boolean(pendingEl) || /no live data-state provider bound/i.test(text);
        const hasHistory = /CURRENT|<redacted:|version/i.test(text) && !isPendingPlaceholder;
        return { alerts, isPendingPlaceholder, hasHistory };
      }`);
      if (leak) {
        hasFailures = true;
        emitResult('step9e_browser_ncm_history', false, 'Unredacted secret found in NCM DOM', ncmShot);
      } else if (ncmDom.isPendingPlaceholder || ncmDom.alerts.length > 0 || stepHttpFailures.length > 0 || stepJsErrors.length > 0 || !ncmDom.hasHistory) {
        hasFailures = true;
        emitResult(
          'step9e_browser_ncm_history',
          false,
          `NCM ui-062/ui-063 pending=${ncmDom.isPendingPlaceholder} alerts=[${ncmDom.alerts.join(';')}] http=[${stepHttpFailures.join(';')}]`,
          ncmShot,
        );
      } else {
        emitResult('step9e_browser_ncm_history', true, 'NCM ui-062/ui-063 Config Backup History rendered without secret leaks', ncmShot);
      }
    } catch (err) {
      hasFailures = true;
      emitResult('step9e_browser_ncm_history', false, err?.message || 'NCM history check failed', ncmShot);
    }

    process.exitCode = hasFailures ? 1 : 0;
  } finally {
    if (session) {
      await session.close();
    }
    try {
      fs.rmSync(tmpRoot, { recursive: true, force: true });
    } catch {
      // Ignore tmp cleanup error inside ephemeral container.
    }
  }
}

main().catch((err) => {
  process.stderr.write(`BROWSER_HARNESS_FATAL: ${String(err?.message || err).replace(/\/home\/[A-Za-z0-9._-]+/g, '/home/[REDACTED_USER]')}\n`);
  process.exit(2);
});
