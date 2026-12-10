// [alerts-ops] Alert lifecycle actions, bulk acknowledge, maintenance windows and suppression rules.
// Runs against CONTROLLED FIXTURE data shaped like ag-oi/02bc1bd5 DTOs; not product evidence.
export default (h) => {
  const { assert, open, waitFor, evaluate, clickText, fill, pressKey, shot, send, contrastOf } = h;

  const SHIMS = 'fixture-data,fixture-alerts-ops,fixture-session';
  const A1 = '018f0e0a-0000-7000-8000-0000000000c1';
  const A3 = '018f0e0a-0000-7000-8000-0000000000c3';
  const opsCalls = (pattern) => evaluate(`globalThis.__opsCalls.filter((c) => new RegExp(${JSON.stringify(pattern)}).test(c.method + ' ' + c.path))`);
  const active = () => evaluate('(() => { const e = document.activeElement; return { id: e?.id ?? null, testid: e?.dataset?.testid ?? null, text: (e?.textContent ?? "").trim() }; })()');
  const outcomeText = () => evaluate('document.querySelector("[data-testid=alert-ops-outcome]")?.innerText ?? ""');

  async function openAlert(key, extra = {}) {
    await open({ shims: SHIMS, route: '/alert-console', ...extra });
    await waitFor('document.querySelector(".alert-console__row-link")', 'alert rows');
    await clickText('.alert-console__row-link', key);
    await waitFor('document.getElementById("alert-detail-heading")', 'detail open');
  }
  const waitHistory = () => waitFor('document.querySelector(".alert-ops__events li")', 'lifecycle history');
  const waitOutcome = () => waitFor('document.activeElement?.dataset?.testid === "alert-ops-outcome"', 'focus on action outcome');

  return [
    ['[alerts-ops] workspace tabs map to Core list filters without inventing rows', async () => {
      await open({ shims: SHIMS, route: '/alert-console' });
      await waitFor('document.querySelector(".alert-console__row-link")', 'alert rows');
      assert.ok(await evaluate('document.querySelectorAll(".alert-console__row-link").length >= 3'), 'All tab lists alerts');
      await clickText('[role=tab]', 'Unacknowledged');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "NEW"', 'NEW lifecycle from tab');
      await waitFor('document.body.innerText.includes("fixture-alert-1")', 'unacknowledged rows');
      assert.doesNotMatch(await evaluate('document.querySelector(".alert-console").innerText'), /fixture-alert-6/);
      await clickText('[role=tab]', 'Assigned');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "ASSIGNED"', 'ASSIGNED lifecycle from tab');
      await waitFor('document.body.innerText.includes("fixture-alert-6")', 'assigned row');
      await clickText('[role=tab]', 'Suppressed');
      await waitFor('document.querySelector("[data-testid=alert-console-tab-overlay]")', 'overlay hint');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-console-tab-overlay]").innerText'), /SUPPRESSED_DEPENDENCY/);
      await waitFor('document.body.innerText.includes("fixture-alert-4")', 'dependency-suppressed row');
      await clickText('[role=tab]', 'Maintenance');
      await waitFor('document.body.innerText.includes("SUPPRESSED_MAINTENANCE")', 'maintenance overlay hint');
      await waitFor('document.body.innerText.includes("fixture-alert-5")', 'maintenance-suppressed row');
      await shot('alerts-ops-00-tab-filters');
    }],

    ['[alerts-ops] Clear severity on Assigned/Unacknowledged keeps tab-pinned lifecycle (FE53-R1)', async () => {
      await open({ shims: SHIMS, route: '/alert-console' });
      await waitFor('document.querySelector(".alert-console__row-link")', 'alert rows');
      await clickText('[role=tab]', 'Assigned');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "ASSIGNED"', 'ASSIGNED pinned');
      assert.equal(await evaluate('document.querySelector("#alert-lifecycle-filter")?.disabled === true'), true);
      await fill('#alert-severity-filter', 'CRITICAL');
      await clickText('button', 'Apply filters');
      await waitFor('document.querySelector("#alert-severity-filter")?.value === "CRITICAL"', 'severity applied');
      await clickText('[data-testid=alert-console-clear-severity]', 'Clear severity');
      await waitFor('document.querySelector("#alert-severity-filter")?.value === ""', 'severity cleared');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "ASSIGNED"', 'ASSIGNED retained after clear');
      await waitFor('document.querySelector("[data-testid=alert-console-tab-lifecycle]")', 'lifecycle tab hint');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-console-tab-lifecycle]").innerText'), /ASSIGNED/);
      await waitFor('document.body.innerText.includes("fixture-alert-6")', 'assigned row still present');
      assert.doesNotMatch(await evaluate('document.querySelector(".alert-console").innerText'), /fixture-alert-1/);
      await clickText('[role=tab]', 'Unacknowledged');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "NEW"', 'NEW pinned');
      await clickText('[data-testid=alert-console-clear-severity]', 'Clear severity');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "NEW"', 'NEW retained after clear');
      await waitFor('document.body.innerText.includes("fixture-alert-1")', 'unacknowledged rows remain');
      assert.doesNotMatch(await evaluate('document.querySelector(".alert-console").innerText'), /fixture-alert-6/);
      await shot('alerts-ops-00b-clear-severity-keeps-tab-state');
    }],

    ['[alerts-ops] Clear severity during delayed Assigned fetch keeps tab pin (FEA497-R1)', async () => {
      await open({ shims: SHIMS, route: '/alert-console', mode: 'alertdelay' });
      await waitFor('document.querySelector(".alert-console__row-link")', 'initial All rows');
      await clickText('[role=tab]', 'Assigned');
      // Do not wait for the delayed ASSIGNED model — race Clear against the stale All filters.
      await clickText('[data-testid=alert-console-clear-severity]', 'Clear severity');
      await waitFor('document.querySelector("#alert-lifecycle-filter")?.value === "ASSIGNED"', 'ASSIGNED pin after race');
      // Stale All model also contains alert-6 — require a single ASSIGNED row after the delayed fetch settles.
      await waitFor(
        'document.querySelectorAll(".alert-console__row-link").length === 1 && document.body.innerText.includes("fixture-alert-6") && !document.body.innerText.includes("fixture-alert-1")',
        'only assigned row after delayed fetch',
      );
      const lastList = await evaluate(`(() => {
        const calls = globalThis.__opsCalls || [];
        const lists = calls.filter((c) => c.method === 'GET' && /\\/alerts(\\?|$)/.test(c.path));
        return lists.length ? lists[lists.length - 1].path : '';
      })()`);
      assert.match(lastList, /[?&]state=ASSIGNED/);
      await shot('alerts-ops-00c-clear-severity-delayed-tab-race');
    }],

    ['[alerts-ops] Assigned tab transition does not keep All rows actionable (FEA4-R1)', async () => {
      await open({ shims: SHIMS, route: '/alert-console', mode: 'alertdelay' });
      await waitFor('document.querySelector(".alert-console__row-link")', 'initial All rows');
      assert.ok(await evaluate('document.body.innerText.includes("fixture-alert-1")'));
      await clickText('[role=tab]', 'Assigned');
      await waitFor(
        'document.querySelector("[data-list-pending=true]") && document.querySelector("[data-testid=alert-console-list-pending]")',
        'list pending after tab switch',
      );
      assert.equal(await evaluate('document.querySelectorAll(".alert-console__row-link").length'), 0);
      assert.doesNotMatch(await evaluate('document.querySelector(".alert-console").innerText'), /fixture-alert-1/);
      assert.equal(await evaluate('document.querySelector(".alert-console__bulk") !== null'), false);
      await waitFor(
        'document.querySelector("[data-list-pending=false]") && document.querySelectorAll(".alert-console__row-link").length === 1',
        'assigned row after settle',
      );
      assert.match(await evaluate('document.body.innerText'), /fixture-alert-6/);
      await shot('alerts-ops-00d-tab-transition-no-stale-rows');
    }],

    ['[alerts-ops] lifecycle history renders and acknowledge shows the server state sent with If-Match', async () => {
      await openAlert('fixture-alert-1');
      await waitHistory();
      assert.match(await evaluate('document.querySelector(".alert-ops__events").innerText'), /Raised by alert policy evaluation \(fixture\)/);
      await clickText('.alert-ops button', 'Acknowledge');
      await waitOutcome();
      const [call] = await opsCalls(':acknowledge$');
      assert.equal(call.method, 'POST');
      assert.equal(call.ifMatch, '"1"');
      assert.equal(call.body.expectedVersion, 1);
      const outcome = await outcomeText();
      assert.match(outcome, /^Acknowledged/);
      assert.match(outcome, /reports this alert as Acknowledged \(version 2\)/);
      await waitFor('document.querySelectorAll(".alert-ops__events li").length === 2', 'history reloaded');
      assert.match(await evaluate('document.querySelector(".alert-ops__events li:last-child").innerText'), /New → Acknowledged/);
      assert.equal(await evaluate(`document.querySelector('button[data-alert-id="${A1}"]').closest('tr').querySelector('[data-lifecycle]').dataset.lifecycle`), 'ACKNOWLEDGED');
      assert.equal(await evaluate('[...document.querySelectorAll(".alert-ops button")].some((b) => b.textContent === "Acknowledge")'), false);
      await shot('alerts-ops-01-acknowledged');
    }],

    ['[alerts-ops] assign validates the assignee inline, then assigns; notes are added to history', async () => {
      await openAlert('fixture-alert-2');
      await waitHistory();
      await clickText('.alert-ops button', 'Assign…');
      await waitFor('document.activeElement?.id === "alert-op-assigneeRef"', 'focus on assignee');
      await clickText('.alert-ops form button', 'Assign');
      await waitFor('document.getElementById("alert-op-assigneeRef-error")', 'assignee error');
      assert.equal(await evaluate('document.getElementById("alert-op-assigneeRef").getAttribute("aria-invalid")'), 'true');
      assert.match(await evaluate('document.getElementById("alert-op-assigneeRef").getAttribute("aria-describedby")'), /alert-op-assigneeRef-error/);
      assert.equal(await evaluate('document.querySelector("label[for=alert-op-assigneeRef]").textContent'), 'Assignee (required)');
      assert.equal((await opsCalls(':assign$')).length, 0, 'invalid assign is never sent');
      await fill('#alert-op-assigneeRef', 'noc-team-a (fixture)');
      await clickText('.alert-ops form button', 'Assign');
      await waitOutcome();
      assert.match(await outcomeText(), /Assigned to noc-team-a \(fixture\)/);
      const [assign] = await opsCalls(':assign$');
      assert.deepEqual(assign.body, { expectedVersion: 1, assigneeRef: 'noc-team-a (fixture)' });
      assert.equal(assign.ifMatch, '"1"');
      await clickText('.alert-ops button', 'Add note…');
      await waitFor('document.activeElement?.id === "alert-op-note"', 'focus on note');
      await fill('#alert-op-note', 'Carrier ticket opened (fixture)');
      await clickText('.alert-ops form button', 'Add note');
      await waitOutcome();
      assert.match(await outcomeText(), /Note added/);
      assert.equal((await opsCalls(':note$'))[0].ifMatch, '"2"');
      await waitFor('document.querySelector(".alert-ops__events").innerText.includes("Carrier ticket opened (fixture)")', 'note in history');
    }],

    ['[alerts-ops] mute needs a reason and confirmation; Escape returns focus; unmute shows the server overlay', async () => {
      await openAlert('fixture-alert-1');
      await waitHistory();
      await clickText('.alert-ops button', 'Mute…');
      await waitFor('document.activeElement?.id === "alert-op-until"', 'focus on mute end');
      await clickText('.alert-ops form button', 'Continue');
      await waitFor('document.getElementById("alert-op-reason-error")', 'reason required');
      await waitFor('document.activeElement?.id === "alert-op-reason"', 'focus moved to first invalid field');
      await fill('#alert-op-reason', 'Known carrier outage (fixture)');
      await clickText('.alert-ops form button', 'Continue');
      await waitFor('document.activeElement?.id === "alert-op-confirm-heading"', 'confirmation focused');
      await pressKey('Escape', 27);
      await waitFor('!document.querySelector("[data-alert-op]")', 'confirmation closed');
      await waitFor('document.activeElement?.textContent === "Mute…"', 'focus returned to Mute');
      assert.equal((await opsCalls(':mute$')).length, 0, 'Escape sends nothing');
      await clickText('.alert-ops button', 'Mute…');
      await fill('#alert-op-reason', 'Known carrier outage (fixture)');
      await clickText('.alert-ops form button', 'Continue');
      await waitFor('document.querySelector("[data-step=confirm]")', 'confirm step');
      assert.match(await evaluate('document.getElementById("alert-op-confirm-message").innerText'), /stays open/);
      await clickText('.alert-ops button', 'Confirm mute');
      await waitOutcome();
      const [mute] = await opsCalls(':mute$');
      assert.equal(mute.ifMatch, '"1"');
      assert.match(mute.body.until, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/);
      assert.equal(mute.body.reason, 'Known carrier outage (fixture)');
      assert.equal(await evaluate('document.querySelector("[data-testid=alert-detail-overlays]").textContent'), 'Muted');
      assert.match(await evaluate(`document.querySelector('button[data-alert-id="${A1}"]').closest('tr').innerText`), /Muted/);
      await shot('alerts-ops-02-muted');
      await clickText('.alert-ops button', 'Unmute');
      await waitOutcome();
      const [unmute] = await opsCalls('^DELETE .*/mute');
      assert.ok(unmute, 'DELETE /mute sent');
      assert.equal(await evaluate('document.querySelector("[data-testid=alert-detail-overlays]").textContent'), 'None');
      assert.match(await outcomeText(), /^Unmuted/);
    }],

    ['[alerts-ops] close requires a reason and a final confirmation, then the alert is terminal', async () => {
      await openAlert('fixture-alert-2');
      await waitHistory();
      await clickText('.alert-ops button', 'Close alert…');
      await waitFor('document.activeElement?.id === "alert-op-reason"', 'focus on reason');
      await clickText('.alert-ops form button', 'Continue');
      await waitFor('document.getElementById("alert-op-reason-error")', 'reason required');
      await fill('#alert-op-reason', 'Duplicate of carrier incident (fixture)');
      await clickText('.alert-ops form button', 'Continue');
      await waitFor('document.activeElement?.id === "alert-op-confirm-heading"', 'confirmation focused');
      assert.match(await evaluate('document.getElementById("alert-op-confirm-message").innerText'), /Closing is final/);
      await shot('alerts-ops-03-close-confirm');
      await clickText('.alert-ops button', 'Confirm close');
      await waitOutcome();
      assert.match(await outcomeText(), /^Closed/);
      assert.deepEqual((await opsCalls(':close$'))[0].body, { expectedVersion: 1, reason: 'Duplicate of carrier incident (fixture)' });
      assert.match(await evaluate('document.querySelector(".alert-ops__actions").innerText'), /closed alerts cannot be changed/i);
      assert.equal(await evaluate('document.querySelectorAll(".alert-ops__actions button").length'), 0);
    }],

    ['[alerts-ops] a stale version is reported as not applied and the latest alert is reloaded', async () => {
      await openAlert('fixture-alert-1', { mode: 'opsstale' });
      await waitHistory();
      await clickText('.alert-ops button', 'Acknowledge');
      await waitOutcome();
      const outcome = await outcomeText();
      assert.match(outcome, /changed by someone else/);
      assert.match(outcome, /nothing was applied/);
      assert.doesNotMatch(outcome, /^Acknowledged/);
      await waitFor('document.querySelector(".alert-console__detail").innerText.includes("other-operator (fixture)")', 'detail reloaded with concurrent assignee');
      assert.match(await evaluate('document.querySelector(".alert-ops__state").innerText'), /Assigned \(version 2\)/);
      assert.match(await evaluate('document.querySelector("[data-testid=alert-ops-outcome] details").textContent'), /STALE_VERSION/);
      await shot('alerts-ops-04-stale');
    }],

    ['[alerts-ops] idempotent no-op and closed-elsewhere outcomes are stated truthfully', async () => {
      await openAlert('fixture-alert-1', { mode: 'opsnoop' });
      await waitHistory();
      await clickText('.alert-ops button', 'Acknowledge');
      await waitOutcome();
      assert.match(await outcomeText(), /Already in effect — nothing changed/);
      await openAlert('fixture-alert-1', { mode: 'opsclosed' });
      await waitHistory();
      await clickText('.alert-ops button', 'Resolve…');
      await fill('#alert-op-reason', 'Recovered (fixture)');
      await clickText('.alert-ops form button', 'Continue');
      await clickText('.alert-ops button', 'Confirm resolve');
      await waitOutcome();
      // Core checks the version before the closed state, so an alert closed elsewhere is a stale conflict.
      assert.match(await outcomeText(), /changed by someone else/);
      assert.match(await outcomeText(), /nothing was applied/);
      await waitFor('document.querySelector(".alert-ops__state")?.innerText.includes("Closed")', 'closed state reloaded');
      assert.match(await evaluate('document.querySelector(".alert-ops").innerText'), /Closed alerts cannot be changed/);
      assert.equal(await evaluate('[...document.querySelectorAll(".alert-ops button")].some((b) => /Resolve|Close alert/.test(b.textContent))'), false);
    }],

    ['[alerts-ops] permission denials are shown, never hidden (concealed 404 and 403)', async () => {
      await openAlert('fixture-alert-1', { mode: 'opsdeny' });
      await waitHistory();
      await clickText('.alert-ops button', 'Close alert…');
      await fill('#alert-op-reason', 'Test (fixture)');
      await clickText('.alert-ops form button', 'Continue');
      await clickText('.alert-ops button', 'Confirm close');
      await waitOutcome();
      assert.match(await outcomeText(), /nothing was changed/);
      assert.match(await outcomeText(), /may not be permitted to resolve or close alerts/);
      await clickText('.alert-ops button', 'Assign…');
      await fill('#alert-op-assigneeRef', 'someone (fixture)');
      await clickText('.alert-ops form button', 'Assign');
      await waitOutcome();
      assert.match(await outcomeText(), /not permitted to assign alerts/);
      assert.match(await evaluate('document.querySelector("[data-testid=alert-ops-outcome] details").textContent'), /alerts\.assign/);
      await shot('alerts-ops-05-denied');
    }],

    ['[alerts-ops] bulk acknowledge reports per-alert applied and failed results with item versions', async () => {
      await open({ shims: SHIMS, route: '/alert-console' });
      await waitFor('document.querySelector(".alert-console__select")', 'row checkboxes');
      await evaluate(`document.querySelector('[data-select-alert="${A1}"]').click()`);
      await evaluate(`document.querySelector('[data-select-alert="${A3}"]').click()`);
      await clickText('.alert-console__bulk button', 'Acknowledge selected (2)');
      await waitFor('document.activeElement?.dataset?.testid === "alert-bulk-outcome"', 'bulk outcome focused');
      const text = await evaluate('document.querySelector("[data-testid=alert-bulk-outcome]").innerText');
      assert.match(text, /1 applied, 1 not applied/);
      assert.match(text, /fixture-alert-1: acknowledged \(version 2\)/);
      assert.match(text, /fixture-alert-3: not applied: it changed after the list was loaded/);
      const [bulk] = await opsCalls(':bulk-action$');
      assert.deepEqual(bulk.body, { items: [{ alertId: A1, expectedVersion: 1 }, { alertId: A3, expectedVersion: 1 }], action: 'ACKNOWLEDGE' });
      await waitFor(`document.querySelector('button[data-alert-id="${A1}"]').closest('tr').querySelector('[data-lifecycle]').dataset.lifecycle === 'ACKNOWLEDGED'`, 'list re-read after bulk');
      await shot('alerts-ops-06-bulk');
    }],

    ['[alerts-ops] unavailable operational routes show the notice while the live alert list keeps working', async () => {
      await openAlert('fixture-alert-1', { mode: 'ops404' });
      await waitFor('document.querySelector(".alert-ops [data-availability=unavailable]")', 'unavailable notice');
      assert.match(await evaluate('document.querySelector(".alert-ops .feature-availability").innerText'), /may not be enabled on this Core yet, or your account may not be permitted/);
      assert.equal(await evaluate('document.querySelectorAll(".alert-ops__actions").length'), 0);
      assert.ok(await evaluate('document.querySelectorAll(".alert-console__row-link").length >= 3'), 'list still shown');
      assert.match(await evaluate('document.querySelector(".alert-console__detail-fields").innerText'), /fixture:\/\/evidence\/1/);
      await shot('alerts-ops-07-unavailable');
      await clickText('.alert-console__detail-header button', 'Close');
      await evaluate(`document.querySelector('[data-select-alert="${A1}"]').click()`);
      await clickText('.alert-console__bulk button', 'Acknowledge selected (1)');
      await waitFor('document.activeElement?.dataset?.testid === "alert-bulk-outcome"', 'bulk failure focused');
      assert.match(await evaluate('document.querySelector("[data-testid=alert-bulk-outcome]").innerText'), /No selected alert was acknowledged/);
      await open({ shims: SHIMS, route: '/maintenance-suppression', mode: 'ops404' });
      await waitFor('document.querySelectorAll(".maintenance-ops [data-availability=unavailable]").length === 2', 'both sections unavailable');
      assert.equal(await evaluate('document.querySelector(".workspace-header__badges .status-pill").dataset.availability'), 'fixture');
      assert.equal(await evaluate('document.querySelector(".workspace-state-region").dataset.dataState'), 'source-unavailable');
      assert.equal(await evaluate('document.querySelectorAll(".maintenance-ops table").length'), 0, 'no empty estate in place of an unavailable source');
      await shot('alerts-ops-08-maintenance-unavailable');
    }],

    ['[alerts-ops] maintenance windows: list by tab, cancel with confirmation and If-Match, create with preview', async () => {
      await open({ shims: SHIMS, route: '/maintenance-suppression' });
      await waitFor('document.querySelector(".maintenance-ops__windows tbody tr")', 'active windows');
      assert.match(await evaluate('document.querySelector(".maintenance-ops__windows tbody").innerText'), /Core switch upgrade \(fixture\)/);
      assert.ok((await opsCalls('GET .*/maintenance-windows\\?state=ACTIVE$')).length >= 1);
      assert.equal(await evaluate('document.querySelector(".workspace-header__badges .status-pill").dataset.availability'), 'fixture');
      await clickText('.maintenance-ops__windows button', 'Cancel…');
      await waitFor('document.activeElement?.id === "mw-confirm-heading"', 'cancel confirmation focused');
      await pressKey('Escape', 27);
      await waitFor('document.activeElement?.textContent === "Cancel…"', 'focus back on Cancel');
      await clickText('.maintenance-ops__windows button', 'Cancel…');
      await clickText('.maintenance-ops__windows button', 'Confirm cancel');
      await waitFor('document.activeElement?.dataset?.testid === "mw-outcome"', 'outcome focused');
      assert.match(await evaluate('document.querySelector("[data-testid=mw-outcome]").innerText'), /cancelled \(version 2\)/);
      const [cancel] = await opsCalls(':cancel$');
      assert.equal(cancel.ifMatch, '"1"');
      await clickText('.maintenance-ops__windows button', 'New maintenance window');
      await waitFor('document.activeElement?.id === "mw-scopeKind"', 'form focused');
      await clickText('.maintenance-ops__windows form button', 'Create window');
      await waitFor('document.getElementById("mw-reason-error")', 'reason required');
      assert.equal(await evaluate('document.activeElement?.id'), 'mw-reason');
      await fill('#mw-scopeKind', 'SITE');
      await waitFor('document.querySelector("[data-testid=mw-site-pick-018f0e0a-0000-7000-8000-0000000000c8]")', 'site inventory pick');
      await evaluate('document.querySelector("[data-testid=mw-site-pick-018f0e0a-0000-7000-8000-0000000000c8]").click()');
      await waitFor('document.querySelector("#mw-scopeId")?.value === "018f0e0a-0000-7000-8000-0000000000c8"', 'site id filled');
      await clickText('.maintenance-ops__windows form button', 'Preview affected entities');
      await waitFor('document.querySelector("[data-testid=mw-preview]").textContent.includes("1 entity")', 'preview count');
      await fill('#mw-reason', 'Branch router swap (fixture)');
      await fill('#mw-ticketRef', 'CHG-2002');
      await fill('#mw-effect', 'EXPECTED_STATE');
      await clickText('.maintenance-ops__windows form button', 'Create window');
      await waitFor('document.activeElement?.dataset?.testid === "mw-outcome"', 'create outcome');
      const [create] = await opsCalls('^POST .*/maintenance-windows$');
      assert.deepEqual(create.body.scope, { scopeKind: 'SITE', scopeId: '018f0e0a-0000-7000-8000-0000000000c8' });
      assert.equal(create.body.effect, 'EXPECTED_STATE');
      assert.equal(create.body.ticketRef, 'CHG-2002');
      assert.match(create.body.startsAt, /Z$/);
      assert.ok(Date.parse(create.body.endsAt) > Date.parse(create.body.startsAt));
      assert.match(await evaluate('document.querySelector("[data-testid=mw-outcome]").innerText'), /created — Scheduled/);
      await clickText('[role=tab]', 'Scheduled');
      await waitFor('document.querySelector(".maintenance-ops__windows tbody")?.innerText.includes("Branch router swap (fixture)")', 'scheduled tab shows new window');
      await shot('alerts-ops-09-maintenance');
      await clickText('.maintenance-ops__windows button', 'New maintenance window');
      await waitFor('document.activeElement?.id === "mw-scopeKind"', 'entity form focused');
      await fill('#mw-scopeKind', 'ENTITY');
      await waitFor('document.querySelector("[data-testid=mw-entity-pick-018f0e0a-0000-7000-8000-0000000000e1]")', 'entity inventory pick');
      await evaluate('document.querySelector("[data-testid=mw-entity-pick-018f0e0a-0000-7000-8000-0000000000e1]").click()');
      await waitFor('document.querySelector("#mw-scopeId")?.value === "018f0e0a-0000-7000-8000-0000000000e1"', 'entity id filled');
      await clickText('.maintenance-ops__windows form button', 'Cancel');
      await clickText('[role=tab]', 'Recurring');
      await waitFor('document.querySelector(".maintenance-ops [data-availability=blocked]")', 'recurring blocked notice');
    }],

    ['[alerts-ops] suppression rules: toggle with If-Match, create without invented scope or definition, read denial is shown', async () => {
      await open({ shims: SHIMS, route: '/maintenance-suppression' });
      await waitFor('document.querySelector(".maintenance-ops__rules tbody tr")', 'rules');
      assert.match(await evaluate('document.querySelector(".maintenance-ops__rules tbody").innerText'), /not applied by this Core yet/);
      await evaluate('document.querySelector(".maintenance-ops__rules button[aria-label^=\\"Disable\\"]").click()');
      await waitFor('document.activeElement?.dataset?.testid === "sr-outcome"', 'toggle outcome');
      assert.match(await evaluate('document.querySelector("[data-testid=sr-outcome]").innerText'), /disabled \(version 2\)/);
      assert.equal((await opsCalls(':disable$'))[0].ifMatch, '"1"');
      await clickText('.maintenance-ops__rules button', 'New suppression rule');
      await waitFor('document.activeElement?.id === "sr-name"', 'name focused');
      await fill('#sr-name', 'Dedup syslog bursts (fixture)');
      await fill('#sr-type', 'DEDUP');
      await clickText('.maintenance-ops__rules form button', 'Create rule');
      await waitFor('document.activeElement?.dataset?.testid === "sr-outcome"', 'create outcome');
      const [create] = await opsCalls('^POST .*/suppression-rules$');
      assert.deepEqual(create.body, { name: 'Dedup syslog bursts (fixture)', type: 'DEDUP', scope: {}, definition: {}, enabled: true });
      await open({ shims: SHIMS, route: '/maintenance-suppression', mode: 'opsdeny' });
      await waitFor('document.querySelector(".maintenance-ops__rules [data-availability=unavailable]")', 'rules unavailable');
      await waitFor('document.querySelector(".maintenance-ops__windows tbody tr")', 'windows still live');
      await clickText('.maintenance-ops__windows button', 'New maintenance window');
      await fill('#mw-reason', 'Denied (fixture)');
      await clickText('.maintenance-ops__windows form button', 'Create window');
      await waitFor('document.activeElement?.dataset?.testid === "mw-outcome"', 'denied outcome');
      assert.match(await evaluate('document.querySelector("[data-testid=mw-outcome]").innerText'), /nothing was changed.*manage maintenance windows/s);
    }],

    ['[alerts-ops] 320px reflow: alert console (with detail open) and maintenance have no page-level horizontal scroll', async () => {
      try {
        await send('Emulation.setDeviceMetricsOverride', { width: 320, height: 800, deviceScaleFactor: 1, mobile: false });
        const noOverflow = 'document.documentElement.scrollWidth <= document.documentElement.clientWidth + 1';
        await openAlert('fixture-alert-1');
        await waitHistory();
        const widths = await evaluate('({ scroll: document.documentElement.scrollWidth, client: document.documentElement.clientWidth })');
        assert.ok(await evaluate(noOverflow), `alert console with detail overflows: ${JSON.stringify(widths)}`);
        assert.equal(await evaluate('document.querySelector(".alert-console__table-wrap").tabIndex'), 0);
        await clickText('.alert-ops button', 'Mute…');
        assert.ok(await evaluate(noOverflow), 'mute form overflows at 320px');
        await shot('alerts-ops-10-320-alert');
        await open({ shims: SHIMS, route: '/maintenance-suppression' });
        await waitFor('document.querySelector(".maintenance-ops__windows tbody tr")', 'windows');
        assert.ok(await evaluate(noOverflow), 'maintenance overflows at 320px');
        await shot('alerts-ops-11-320-maintenance');
      } finally {
        await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false });
      }
    }],

    ['[alerts-ops] action outcome and history text meet 4.5:1 contrast in both themes', async () => {
      for (const theme of ['dark', 'light']) {
        await openAlert('fixture-alert-1', { theme });
        await waitHistory();
        await clickText('.alert-ops button', 'Acknowledge');
        await waitOutcome();
        for (const sel of ['[data-testid=alert-ops-outcome] p', '.alert-ops__event-meta', '.alert-ops__state']) {
          const ratio = await contrastOf(sel);
          assert.ok(ratio >= 4.5, `${theme} ${sel} contrast ${ratio.toFixed(2)}`);
        }
        await shot(`alerts-ops-12-${theme}`);
      }
    }],
  ];
};
