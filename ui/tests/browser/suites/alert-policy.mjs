// [alert-policy] UI-059 Policies tab: alert policy authoring, versions, validation and governed lifecycle.
const SHIMS = 'fixture-data,fixture-alert-policy,fixture-session';
const ROUTE = '/false-alert-qualification';
const T = '018f0e0a-0000-7000-8000-0000000000a1';
const P = (n) => '018f0e0a-0000-7000-8000-0000000003' + String(n).padStart(2, '0');

export default (h) => {
  const { assert, open, waitFor, evaluate, text, clickText, fill, pressKey, shot, send, contrastOf } = h;
  const openPolicies = async (mode, theme) => {
    await open({ shims: SHIMS, route: ROUTE, ...(mode ? { mode } : {}), ...(theme ? { theme } : {}) });
    await waitFor('[...document.querySelectorAll("[role=tab]")].some((t) => t.textContent.trim() === "Policies")', 'Policies tab');
    await evaluate('[...document.querySelectorAll("[role=tab]")].find((t) => t.textContent.trim() === "Policies").click()');
  };
  const openList = async (mode, theme) => {
    await openPolicies(mode, theme);
    await waitFor('document.querySelector(".alert-policy__row-link")', 'policy rows');
  };
  const selectPolicy = async (name) => {
    await clickText('.alert-policy__row-link', name);
    await waitFor(`document.getElementById("alert-policy-detail-heading")?.innerText.includes(${JSON.stringify(name)})`, `detail for ${name}`);
    await waitFor('document.querySelector("[aria-label=\\"Policy versions table\\"]")', 'versions table');
  };
  const calls = (k) => evaluate(`globalThis.__alertPolicyCalls.${k}`);
  const click = (selector) => evaluate(`(() => { const el = document.querySelector(${JSON.stringify(selector)}); if (!el) throw new Error('no ${selector}'); el.click(); return true; })()`);
  const detailPath = (n) => `/api/v1/tenants/${T}/alert-policies/${P(n)}`;
  const reads = (path) => evaluate(`globalThis.__fixtureCalls.byPath[${JSON.stringify(path)}] || 0`);

  return [
    ['[alert-policy] Overview Validation Outcomes stay truthful unavailable without inventing metrics', async () => {
      await open({ shims: SHIMS, route: ROUTE });
      await waitFor('document.querySelector("[data-testid=false-alert-metrics-unavailable]")', 'Overview unavailable');
      assert.match(await evaluate('document.querySelector("[data-testid=false-alert-metrics-unavailable]").innerText'), /Overview metrics are not available|Policies tab/);
      assert.doesNotMatch(await evaluate('document.querySelector("[data-testid=false-alert-metrics-unavailable]").innerText'), /\b0%|false positive rate|noise score/i);
      await clickText('[role=tab]', 'Validation');
      await waitFor('document.body.innerText.includes("Validation for false-alert qualification")', 'Validation unavailable');
      await clickText('[role=tab]', 'Outcomes');
      await waitFor('document.body.innerText.includes("Outcomes for false-alert qualification")', 'Outcomes unavailable');
      await clickText('[role=tab]', 'Policies');
      await waitFor('document.querySelector(".alert-policy__row-link, [data-testid=alert-policy-unavailable]")', 'Policies surface');
      await shot('ap00-metrics-tabs-unavailable');
    }],

    ['[alert-policy] a concealed 404 shows the shared unavailable notice, never an empty policy list', async () => {
      await openPolicies('policy404');
      await waitFor('document.querySelector("[data-testid=alert-policy-unavailable] .feature-availability")', 'unavailable notice');
      assert.equal(await evaluate('document.querySelector(".feature-availability").dataset.availability'), 'unavailable');
      const panel = await evaluate('document.querySelector("[data-testid=alert-policy-unavailable]").innerText');
      assert.match(panel, /not be enabled on this Core yet, or your account may not be permitted/);
      assert.doesNotMatch(panel, /No alert policies|New alert policy|\b0 shown/);
      assert.equal(await evaluate('document.querySelectorAll(".alert-policy__row-link, #alert-policy-form-heading").length'), 0);
      assert.equal(await evaluate('document.querySelector(".workspace-header .status-pill").innerText.trim()'), 'Fixture — not live');
      await shot('ap01-policies-unavailable-404');
    }],
    ['[alert-policy] list and detail show the lifecycle stepper, page-local count and immutable versions', async () => {
      await openList();
      const body = await text();
      assert.match(body, /Controlled fixture — not live product telemetry/);
      assert.match(body, /Page 1 · 5 shown/);
      assert.doesNotMatch(body, /of 5|5 total|Total/);
      assert.equal(await evaluate('document.querySelector(".workspace-header .status-pill").innerText.trim()'), 'Fixture — not live');
      await selectPolicy('Branch WAN latency (fixture)');
      assert.equal(await evaluate('document.activeElement?.id'), 'alert-policy-detail-heading');
      assert.equal(await evaluate('document.querySelector(".alert-policy__stepper [aria-current=step]").dataset.state'), 'SHADOW');
      assert.deepEqual(await evaluate('[...document.querySelectorAll(".alert-policy__stepper li")].map((l) => l.dataset.status)'), ['complete', 'complete', 'current', 'upcoming']);
      assert.doesNotMatch(await evaluate('document.querySelector(".alert-policy__stepper").innerText'), /SHADOW|BACKTEST/);
      await clickText('.alert-policy__row-link', 'View');
      await waitFor('document.querySelector("[data-testid=alert-policy-definition]")', 'version definition');
      const definition = await evaluate('document.querySelector("[data-testid=alert-policy-definition]").innerText');
      assert.match(definition, /Holds for 300 s/);
      assert.match(definition, /"wan\.latency_ms" is greater than 150 ms/);
      assert.match(definition, /Whole tenant/);
      assert.ok((await reads(`${detailPath(2)}/versions/1`)) >= 1, 'GET /versions/{n} was used');
      await shot('ap02-policy-detail-shadow-versions');
    }],
    ['[alert-policy] create validates locally, sends the exact definition and lands as a draft', async () => {
      await openList();
      await clickText('button', 'New alert policy');
      await waitFor('document.activeElement?.id === "alert-policy-form-heading"', 'focus on form heading');
      await clickText('button', 'Create draft policy');
      await waitFor('document.activeElement?.id === "alert-policy-name"', 'focus on first invalid field');
      assert.equal(await evaluate('document.activeElement.getAttribute("aria-invalid")'), 'true');
      assert.match(await evaluate('document.getElementById(document.activeElement.getAttribute("aria-describedby")).textContent'), /name of 1 to 160/);
      assert.equal(await evaluate('document.querySelector("label[for=alert-policy-name]").textContent'), 'Policy name (required)');
      assert.equal((await calls('creates')).length, 0);
      await shot('ap03-create-local-validation');
      await fill('#alert-policy-name', 'Edge CPU high');
      await fill('#alert-policy-evidenceClass', 'DEVICE_RESOURCE');
      await fill('#alert-policy-evidenceContractRef', 'contract-cpu-v1');
      await fill('#alert-policy-inputRef', 'cpu.utilization');
      await fill('#alert-policy-threshold', '90');
      await fill('#alert-policy-unit', 'percent');
      await fill('#alert-policy-onTrue', 'CRITICAL');
      await clickText('button', 'Create draft policy');
      await waitFor('document.querySelector("[data-testid=alert-policy-created]")', 'created outcome');
      assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'alert-policy-created');
      const [sent] = await calls('creates');
      assert.deepEqual(sent.body, {
        name: 'Edge CPU high',
        scope: {},
        definition: {
          schema_version: '1.0',
          subject_selector: { scope_kind: 'TENANT', scope_id: null, metric_ref: null, monitor_ref: null, include_descendants: false },
          evidence_class: 'DEVICE_RESOURCE',
          root_condition: { expr_id: 'condition', kind: 'STATIC', input_ref: 'cpu.utilization', fire: { operator: 'GT', threshold: 90, unit: 'percent' } },
          recovery_condition: null,
          severity_mapping: { on_true: 'CRITICAL', on_false: 'CLEAR', on_unknown: 'PRESERVE_ACTIVE' },
          evaluation_cadence: { mode: 'FIXED_INTERVAL', interval_seconds: 60, max_staleness_seconds: 300 },
          evidence_contract_ref: 'contract-cpu-v1',
          metadata: null,
        },
      });
      await waitFor('document.querySelector("section[data-lifecycle=DRAFT]")?.innerText.includes("Edge CPU high")', 'new draft selected');
      await shot('ap04-create-draft-created');
    }],
    ['[alert-policy] server validator field paths attach to the matching fields and focus the first', async () => {
      await openList('policyinvalid');
      await clickText('button', 'New alert policy');
      await waitFor('document.getElementById("alert-policy-name")', 'form');
      await fill('#alert-policy-name', 'Rejected by Core');
      await fill('#alert-policy-evidenceClass', 'DEVICE_RESOURCE');
      await fill('#alert-policy-evidenceContractRef', 'contract-x');
      await fill('#alert-policy-inputRef', 'cpu.utilization');
      await fill('#alert-policy-threshold', '90');
      await clickText('button', 'Create draft policy');
      await waitFor('document.querySelector("[data-testid=alert-policy-form-outcome]")', 'form outcome');
      await waitFor('document.activeElement?.id === "alert-policy-scopeKind"', 'focus on first server-invalid field');
      for (const [field, pattern] of [['scopeKind', /unsupported scope_kind/], ['threshold', /finite threshold is required/], ['evidenceContractRef', /evidence_contract_ref is required/]]) {
        assert.equal(await evaluate(`document.getElementById("alert-policy-${field}").getAttribute("aria-invalid")`), 'true', field);
        assert.match(await evaluate(`document.getElementById("alert-policy-${field}-error").textContent`), pattern, field);
        assert.match(await evaluate(`document.getElementById("alert-policy-${field}").getAttribute("aria-describedby")`), new RegExp(`alert-policy-${field}-error`));
      }
      const notice = await evaluate('document.querySelector("[data-testid=alert-policy-form-outcome]").innerText');
      assert.match(notice, /Nothing was applied/);
      assert.doesNotMatch(notice.split('Technical details')[0], /VALIDATION_FAILED|400/);
      await shot('ap05-create-server-field-errors');
    }],
    ['[alert-policy] backtest needs an evidence reference and advances with If-Match on the issued version', async () => {
      await openList();
      await selectPolicy('Core uplink utilisation (fixture)');
      await clickText('.alert-policy__actions button', 'Record backtest');
      await waitFor('document.activeElement?.id === "alert-policy-confirm-heading"', 'transition panel focus');
      await clickText('[data-testid=alert-policy-transition] button', 'Record backtest');
      await waitFor('document.activeElement?.id === "alert-policy-transition-evidenceRef"', 'focus on evidence field');
      assert.equal((await calls('advances')).length, 0);
      await fill('#alert-policy-transition-evidenceRef', 'backtest://run/42');
      await clickText('[data-testid=alert-policy-transition] button', 'Record backtest');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")', 'outcome');
      const [sent] = await calls('advances');
      assert.equal(sent.ifMatch, '"3"');
      assert.deepEqual(sent.body, { versionNo: 1, toState: 'BACKTEST', evidenceRef: 'backtest://run/42', expectedVersion: 3 });
      await waitFor('document.querySelector(".alert-policy__stepper [aria-current=step]")?.dataset.state === "BACKTEST"', 'stepper moved');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText'), /does not raise customer alerts/);
    }],
    ['[alert-policy] activation shows the evidence checklist and needs a reason and confirmation; Escape returns focus', async () => {
      await openList();
      await selectPolicy('Branch WAN latency (fixture)');
      await clickText('.alert-policy__actions button', 'Activate');
      await waitFor('document.querySelector("[data-testid=alert-policy-evidence-checklist]")', 'checklist');
      assert.deepEqual(await evaluate('[...document.querySelectorAll("[data-testid=alert-policy-evidence-checklist] li")].map((l) => l.dataset.met)'), ['true', 'true']);
      await pressKey('Escape', 27);
      await waitFor('!document.querySelector("[data-testid=alert-policy-transition]")', 'panel closed');
      assert.equal(await evaluate('document.activeElement?.textContent.trim()'), 'Activate');
      await clickText('.alert-policy__actions button', 'Activate');
      await waitFor('document.querySelector("[data-testid=alert-policy-transition]")', 'panel reopened');
      await clickText('[data-testid=alert-policy-transition] button', 'Activate policy');
      await waitFor('document.activeElement?.id === "alert-policy-transition-reason"', 'focus on reason');
      assert.ok(await evaluate('Boolean(document.getElementById("alert-policy-transition-acknowledged-error"))'));
      assert.equal((await calls('advances')).length, 0);
      await shot('ap06-activate-confirmation-required');
      await fill('#alert-policy-transition-reason', 'CAB-1182 approved');
      await click('#alert-policy-transition-acknowledged');
      await clickText('[data-testid=alert-policy-transition] button', 'Activate policy');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")', 'outcome');
      const [sent] = await calls('advances');
      assert.deepEqual(sent.body, { versionNo: 1, toState: 'ACTIVE', evidenceRef: null, expectedVersion: 3 });
      const outcome = await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText');
      assert.match(outcome, /can now raise, update and resolve customer alerts/);
      assert.match(outcome, /CAB-1182 approved/);
      assert.match(outcome, /not stored by this Core version/);
      assert.equal(await evaluate('document.activeElement?.dataset?.testid'), 'alert-policy-outcome');
      await waitFor('document.querySelector(".alert-policy__stepper [aria-current=step]")?.dataset.state === "ACTIVE"', 'stepper active');
      await shot('ap07-activated');
    }],
    ['[alert-policy] activation is blocked when the version lacks evidence, and EVIDENCE_REQUIRED from the Core is explicit', async () => {
      await openList();
      await selectPolicy('Syslog silence (fixture)');
      await clickText('.alert-policy__actions button', 'Activate');
      await waitFor('document.querySelector("[data-testid=alert-policy-gate-issue]")', 'gate issue');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-gate-issue]").innerText'), /no recorded backtest or shadow evidence.*Activation is refused/s);
      await fill('#alert-policy-transition-reason', 'try');
      await click('#alert-policy-transition-acknowledged');
      await clickText('[data-testid=alert-policy-transition] button', 'Activate policy');
      await waitFor('document.activeElement?.dataset?.gateIssue === "true"', 'focus on gate issue');
      assert.equal((await calls('advances')).length, 0);
      await shot('ap08-activation-blocked-missing-evidence');

      await openList('policyevidence');
      await selectPolicy('Branch WAN latency (fixture)');
      await clickText('.alert-policy__actions button', 'Activate');
      await waitFor('document.querySelector("[data-testid=alert-policy-transition]")', 'panel');
      await fill('#alert-policy-transition-reason', 'CAB-1182 approved');
      await click('#alert-policy-transition-acknowledged');
      await clickText('[data-testid=alert-policy-transition] button', 'Activate policy');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")', 'outcome');
      const outcome = await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText');
      assert.match(outcome, /Evidence required/);
      assert.match(outcome, /Nothing was applied/);
      assert.doesNotMatch(outcome, /EVIDENCE_REQUIRED/);
      const technical = await evaluate('document.querySelector("[data-testid=alert-policy-outcome] .technical-details")?.textContent ?? ""');
      assert.match(technical, /EVIDENCE_REQUIRED/);
      assert.equal(await evaluate('document.querySelector(".alert-policy__stepper [aria-current=step]").dataset.state'), 'SHADOW');
      await shot('ap09-evidence-required-from-core');
    }],
    ['[alert-policy] a stale write reloads the policy and says nothing was applied', async () => {
      await openList('policystale');
      await selectPolicy('Core uplink utilisation (fixture)');
      const before = await reads(detailPath(1));
      await clickText('.alert-policy__actions button', 'Retire');
      await waitFor('document.querySelector("[data-testid=alert-policy-transition]")', 'retire panel');
      await fill('#alert-policy-transition-reason', 'Superseded');
      await click('#alert-policy-transition-acknowledged');
      await clickText('[data-testid=alert-policy-transition] button', 'Retire policy');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")', 'stale outcome');
      const outcome = await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText');
      assert.match(outcome, /changed since you opened it\. Nothing was applied\. The latest version has been reloaded/);
      assert.doesNotMatch(outcome.split('Technical details')[0], /STALE_VERSION|409/);
      await waitFor(`(globalThis.__fixtureCalls.byPath[${JSON.stringify(detailPath(1))}] || 0) > ${before}`, 'policy re-read');
      assert.equal(await evaluate('document.querySelector(".alert-policy__stepper [aria-current=step]").dataset.state'), 'DRAFT');
      await shot('ap10-stale-reloaded');
    }],
    ['[alert-policy] next version uses If-Match, validation shows the Core result, and active policies cannot be re-versioned', async () => {
      await openList();
      await selectPolicy('Core uplink utilisation (fixture)');
      await clickText('.alert-policy__row-link', 'View');
      await waitFor('document.querySelector("[data-testid=alert-policy-definition]")', 'definition');
      await clickText('button', 'Validate version 1');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")', 'validate outcome');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText'), /Version 1 passed the Core's policy validation/);
      await clickText('button', 'Create next version from this');
      await waitFor('document.getElementById("alert-policy-threshold")?.value === "85"', 'form pre-filled');
      await fill('#alert-policy-threshold', '80');
      await clickText('button', 'Create new version');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")?.innerText.includes("Version 2 created")', 'version outcome');
      const [sent] = await calls('versions');
      assert.equal(sent.ifMatch, '"3"');
      assert.equal(sent.body.expectedVersion, 3);
      assert.equal(sent.body.definition.root_condition.fire.threshold, 80);
      await waitFor('document.querySelector("tr[data-version-no=\\"2\\"]")', 'version 2 row');

      await openList();
      await selectPolicy('Interface error rate (fixture)');
      await clickText('.alert-policy__row-link', 'View');
      await waitFor('document.querySelector("[data-testid=alert-policy-active-version-blocked]")', 'active block note');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-active-version-blocked]").innerText'), /go live immediately, without backtest or shadow/);
      assert.equal(await evaluate('[...document.querySelectorAll("button")].some((b) => b.textContent.includes("Create next version"))'), false);

      await openList('policyvalidatefail');
      await selectPolicy('Core uplink utilisation (fixture)');
      await clickText('.alert-policy__row-link', 'View');
      await waitFor('document.querySelector("[data-testid=alert-policy-definition]")', 'definition');
      await clickText('button', 'Validate version 1');
      await waitFor('document.querySelector("[data-testid=alert-policy-validation-issues]")', 'validation issues');
      const issues = await evaluate('document.querySelector("[data-testid=alert-policy-validation-issues]").innerText');
      assert.match(issues, /root_condition\.fire\.operator: unsupported comparison operator/);
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText'), /This version is not valid/);
      await shot('ap11-validate-failed');
    }],
    ['[alert-policy] shadow/backtest policies block Create next version while Activate remains reachable', async () => {
      await openList();
      await selectPolicy('Branch WAN latency (fixture)');
      assert.equal(await evaluate('document.querySelector(".alert-policy__stepper [aria-current=step]").dataset.state'), 'SHADOW');
      assert.equal(await evaluate('[...document.querySelectorAll(".alert-policy__actions button")].some((b) => b.textContent.trim() === "Activate")'), true);
      await clickText('.alert-policy__row-link', 'View');
      await waitFor('document.querySelector("[data-testid=alert-policy-definition]")', 'definition');
      await waitFor('document.querySelector("[data-testid=alert-policy-lifecycle-version-blocked]")', 'lifecycle version block');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-lifecycle-version-blocked]").innerText'), /clear backtest and shadow evidence/);
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-lifecycle-version-blocked]").innerText'), /does not offer a path to record that evidence again/);
      assert.equal(await evaluate('[...document.querySelectorAll("button")].some((b) => b.textContent.includes("Create next version"))'), false);
      await clickText('.alert-policy__actions button', 'Activate');
      await waitFor('document.querySelector("[data-testid=alert-policy-evidence-checklist]")', 'activate checklist still available');
      assert.deepEqual(await evaluate('[...document.querySelectorAll("[data-testid=alert-policy-evidence-checklist] li")].map((l) => l.dataset.met)'), ['true', 'true']);
      await shot('ap15-shadow-next-version-blocked');
    }],
    ['[alert-policy] evaluation is offered only for active policies, needs confirmation and reports the server outcome', async () => {
      await openList();
      await selectPolicy('Core uplink utilisation (fixture)');
      assert.equal(await evaluate('[...document.querySelectorAll("button")].some((b) => b.textContent.includes("Run evaluation now"))'), false);
      await selectPolicy('Interface error rate (fixture)');
      await clickText('button', 'Run evaluation now');
      await waitFor('document.querySelector("[data-testid=alert-policy-evaluate-confirm]")', 'confirm');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-evaluate-confirm]").innerText'), /This is not a preview/);
      assert.ok(await evaluate('Boolean(document.querySelector("[data-testid=alert-policy-time-based-caveat]"))'), 'time-based caveat when definition is loaded');
      assert.equal((await calls('evaluates')).length, 0);
      await clickText('button', 'Evaluate and update alerts');
      await waitFor('document.querySelector("[data-testid=alert-policy-outcome]")', 'outcome');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-outcome]").innerText'), /evaluated 3 entities: 1 alerts raised, 0 updated, 0 resolved/);
      assert.deepEqual(await calls('evaluates'), [{ hasBody: false }]);
      await shot('ap12-evaluate-outcome');
    }],
    ['[alert-policy] evaluate time-based caveat still appears when the version list omits definitions', async () => {
      await openList('policydefless');
      await selectPolicy('Interface error rate (fixture)');
      const beforeDetail = await reads(`${detailPath(3)}/versions/1`);
      await clickText('button', 'Run evaluation now');
      await waitFor('document.querySelector("[data-testid=alert-policy-evaluate-confirm]")', 'confirm');
      await waitFor(`(globalThis.__fixtureCalls.byPath[${JSON.stringify(`${detailPath(3)}/versions/1`)}] || 0) > ${beforeDetail}`, 'GET /versions/{current} for evaluate definition');
      assert.ok(await evaluate('Boolean(document.querySelector("[data-testid=alert-policy-time-based-caveat]"))'), 'caveat from version-detail definition');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-policy-time-based-caveat]").innerText'), /does not fire time-based conditions yet/);
      assert.equal((await calls('evaluates')).length, 0);
      await shot('ap16-evaluate-caveat-defless-list');
    }],
    ['[alert-policy] reflows at 320 CSS px and keeps 4.5:1 text contrast in both themes', async () => {
      await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
      try {
        await openList();
        const fits = async (where) => {
          const [scroll, client] = await evaluate('[document.documentElement.scrollWidth, document.documentElement.clientWidth]');
          const culprits = scroll <= client + 1 ? '' : await evaluate(`[...document.querySelectorAll('.alert-policy *')]
            .filter((el) => el.getBoundingClientRect().right > ${client} + 1 && !el.closest('[role=region][tabindex]'))
            .slice(0, 4).map((el) => el.tagName + (el.id ? '#' + el.id : '') + '.' + [...el.classList].join('.') + ' ' + Math.round(el.getBoundingClientRect().right) + 'px').join(', ')`);
          assert.ok(scroll <= client + 1, `${where}: page ${scroll}px wide in a ${client}px viewport ${culprits}`);
        };
        await fits('policy list');
        await selectPolicy('Branch WAN latency (fixture)');
        await fits('policy detail');
        await clickText('.alert-policy__actions button', 'Activate');
        await waitFor('document.querySelector("[data-testid=alert-policy-transition]")', 'panel');
        await fits('activation panel');
        await clickText('button', 'New alert policy');
        await waitFor('document.getElementById("alert-policy-name")', 'form');
        await fits('create form');
        await shot('ap13-320-create-form');
      } finally {
        await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
      }
      for (const theme of ['dark', 'light']) {
        await openList(null, theme);
        await selectPolicy('Branch WAN latency (fixture)');
        for (const selector of ['.alert-policy__row-link', '.alert-policy__stepper li[data-status=current]', '.alert-policy__stepper li[data-status=upcoming]', '.alert-policy .provisioning__hint']) {
          const ratio = await contrastOf(selector);
          assert.ok(ratio >= 4.5, `${theme} ${selector} contrast ${ratio.toFixed(2)}:1`);
        }
        await shot(`ap14-detail-${theme}`);
      }
    }],
  ];
};
